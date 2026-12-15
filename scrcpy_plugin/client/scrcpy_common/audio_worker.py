"""Stoppable Opus audio uplink (mic / tone / wav)."""

from __future__ import annotations

import math
import os
import threading
import time
import wave
from collections import deque
from typing import Iterator, Optional, TYPE_CHECKING

if TYPE_CHECKING:
    from scrcpy_common.mux_channel import MuxChannel

SAMPLE_RATE = 48_000
CHANNELS = 2
FRAME_SAMPLES = 960  # 20 ms @ 48 kHz
FRAME_BYTES = FRAME_SAMPLES * CHANNELS * 2
DEFAULT_TONE_HZ = 440.0
DEFAULT_TONE_AMP = 0.55  # match on-device TonePcmSource for MicDetector peaks
# Match iOS MicStreamClient — trim excess PCM backlog, never drop Opus frames.
MAX_PCM_REMAINDER_FRAMES = 4


def _make_encoder():
    try:
        import opuslib  # type: ignore
    except ImportError as e:
        raise RuntimeError(
            "opuslib is required. Install with: pip install -r requirements.txt"
        ) from e
    return opuslib.Encoder(SAMPLE_RATE, CHANNELS, opuslib.APPLICATION_AUDIO)


def parse_tone_hz(source: str) -> float:
    """Parse 'tone' / 'tone:400' / 'tone:400.5' → Hz."""
    if source == "tone":
        return DEFAULT_TONE_HZ
    if source.startswith("tone:"):
        raw = source.split(":", 1)[1].strip()
        if not raw:
            return DEFAULT_TONE_HZ
        hz = float(raw)
        if not (20.0 <= hz <= 12_000.0):
            raise ValueError(f"tone Hz out of range (20–12000): {hz}")
        return hz
    raise ValueError(f"not a tone source: {source}")


def _tone_frames(
    freq: float,
    stop: threading.Event,
    amplitude: float = DEFAULT_TONE_AMP,
) -> Iterator[bytes]:
    n = 0
    amp = max(0.01, min(0.9, amplitude))
    peak = int(amp * 32767)
    two_pi_f = 2.0 * math.pi * freq / SAMPLE_RATE
    while not stop.is_set():
        buf = bytearray(FRAME_BYTES)
        for i in range(FRAME_SAMPLES):
            sample_index = n * FRAME_SAMPLES + i
            val = int(peak * math.sin(two_pi_f * sample_index))
            val = max(-32768, min(32767, val))
            lo = val & 0xFF
            hi = (val >> 8) & 0xFF
            o = i * 4
            buf[o] = lo
            buf[o + 1] = hi
            buf[o + 2] = lo
            buf[o + 3] = hi
        n += 1
        yield bytes(buf)


def _pcm_stereo_frames_from_mono16(mono: bytes) -> Iterator[bytes]:
    if len(mono) % 2:
        mono = mono[:-1]
    out = bytearray()
    for i in range(0, len(mono), 2):
        sample = mono[i : i + 2]
        out.extend(sample)
        out.extend(sample)
    stereo = bytes(out)
    for i in range(0, len(stereo) - FRAME_BYTES + 1, FRAME_BYTES):
        yield stereo[i : i + FRAME_BYTES]
    rem = len(stereo) % FRAME_BYTES
    if rem:
        yield stereo[-rem:] + b"\x00" * (FRAME_BYTES - rem)


def _wav_frames(path: str, stop: threading.Event) -> Iterator[bytes]:
    with wave.open(path, "rb") as wf:
        ch = wf.getnchannels()
        sw = wf.getsampwidth()
        sr = wf.getframerate()
        if sw != 2:
            raise RuntimeError(f"only 16-bit WAV supported (got samplewidth={sw})")
        raw = wf.readframes(wf.getnframes())

    if ch == 2:
        mono = bytearray()
        for i in range(0, len(raw), 4):
            l = int.from_bytes(raw[i : i + 2], "little", signed=True)
            r = int.from_bytes(raw[i + 2 : i + 4], "little", signed=True)
            mono.extend(((l + r) // 2).to_bytes(2, "little", signed=True))
        raw_mono = bytes(mono)
    elif ch == 1:
        raw_mono = raw
    else:
        raise RuntimeError(f"unsupported channel count: {ch}")

    if sr != SAMPLE_RATE:
        src_frames = len(raw_mono) // 2
        dst_frames = int(src_frames * SAMPLE_RATE / sr)
        resampled = bytearray(dst_frames * 2)
        for i in range(dst_frames):
            src_i = min(int(i * sr / SAMPLE_RATE), src_frames - 1)
            resampled[i * 2 : i * 2 + 2] = raw_mono[src_i * 2 : src_i * 2 + 2]
        raw_mono = bytes(resampled)

    while not stop.is_set():
        for frame in _pcm_stereo_frames_from_mono16(raw_mono):
            if stop.is_set():
                return
            yield frame


def _mic_frames(device: Optional[str], stop: threading.Event) -> Iterator[bytes]:
    try:
        import sounddevice as sd  # type: ignore
    except ImportError as e:
        raise RuntimeError(
            "sounddevice + numpy required for microphone capture.\n"
            "  pip install -r requirements.txt\n"
            "Or use --audio-source tone\n"
            f"Import error: {e}"
        ) from e

    block = FRAME_SAMPLES
    kwargs: dict = {
        "samplerate": SAMPLE_RATE,
        "channels": 1,
        "dtype": "int16",
        "blocksize": block,
    }
    if device and device not in ("default", "mic", ":"):
        try:
            kwargs["device"] = int(device.lstrip(":"))
        except ValueError:
            kwargs["device"] = device

    chunks: deque[bytes] = deque()
    chunk_cond = threading.Condition()

    def callback(indata, frames, time_info, status):  # noqa: ARG001
        if status:
            print(f"[audio] mic status: {status}", flush=True)
        with chunk_cond:
            chunks.append(bytes(indata))
            chunk_cond.notify()

    stream = sd.InputStream(callback=callback, **kwargs)
    stream.start()
    print(
        f"[audio] microphone capture started (device={kwargs.get('device', 'default')})",
        flush=True,
    )
    try:
        while not stop.is_set():
            with chunk_cond:
                if not chunks:
                    chunk_cond.wait(timeout=0.02)
                    if not chunks:
                        continue
                batch = b"".join(chunks)
                chunks.clear()
            yield from _pcm_stereo_frames_from_mono16(batch)
    finally:
        stream.stop()
        stream.close()
        print("[audio] microphone capture stopped", flush=True)


class AudioUplinkWorker:
    """Background Opus uplink over a shared MuxChannel; start()/stop() are idempotent."""

    def __init__(
        self,
        channel: "MuxChannel",
        source: str = "default",
        amplitude: float = DEFAULT_TONE_AMP,
    ) -> None:
        self._channel = channel
        self.source = source
        self.amplitude = amplitude
        self._thread: Optional[threading.Thread] = None
        self._stop = threading.Event()
        self._lock = threading.Lock()

    @property
    def running(self) -> bool:
        t = self._thread
        return t is not None and t.is_alive()

    def start(self) -> None:
        with self._lock:
            if self.running:
                return
            self._stop.clear()
            self._thread = threading.Thread(
                target=self._run, name="audio-uplink", daemon=True
            )
            self._thread.start()

    def stop(self, join_timeout: float = 3.0) -> None:
        with self._lock:
            self._stop.set()
            t = self._thread
            self._thread = None
        if t is not None and t.is_alive():
            t.join(timeout=join_timeout)

    def _frames(self) -> Iterator[bytes]:
        source = self.source
        if source == "tone" or source.startswith("tone:"):
            try:
                freq = parse_tone_hz(source)
            except ValueError as e:
                freq = DEFAULT_TONE_HZ
                print(
                    f"[audio] invalid tone source {source!r} ({e}); "
                    f"fallback {freq:g} Hz",
                    flush=True,
                )
            print(
                f"[audio] tone {freq:g} Hz amp={self.amplitude:.2f}",
                flush=True,
            )
            return _tone_frames(freq, self._stop, amplitude=self.amplitude)
        if source.startswith("file://"):
            path = source[7:]
            if not os.path.isfile(path):
                print(
                    f"[audio] file not found: {path}; fallback tone {DEFAULT_TONE_HZ:g} Hz",
                    flush=True,
                )
                return _tone_frames(
                    DEFAULT_TONE_HZ, self._stop, amplitude=self.amplitude
                )
            print(f"[audio] file {path} (WAV → 48 kHz PCM16 stereo frames)", flush=True)
            return _wav_frames(path, self._stop)
        # default / mic / mic:N / numeric device
        device: Optional[str] = None
        if source.startswith("mic:"):
            device = source.split(":", 1)[1]
        elif source not in ("default", "mic"):
            device = source
        return _mic_frames(device, self._stop)

    def _append_pcm(self, pcm_remainder: bytearray, pcm: bytes) -> None:
        pcm_remainder.extend(pcm)
        max_bytes = FRAME_BYTES * MAX_PCM_REMAINDER_FRAMES
        if len(pcm_remainder) > max_bytes:
            del pcm_remainder[: len(pcm_remainder) - max_bytes]

    def _drain_pcm_frames(self, pcm_remainder: bytearray) -> Iterator[bytes]:
        while len(pcm_remainder) >= FRAME_BYTES:
            yield bytes(pcm_remainder[:FRAME_BYTES])
            del pcm_remainder[:FRAME_BYTES]

    def _run(self) -> None:
        try:
            enc = _make_encoder()
            frame_duration = FRAME_SAMPLES / SAMPLE_RATE
            start = time.perf_counter()
            sent = 0
            pcm_remainder = bytearray()
            print(f"[audio] streaming source={self.source}", flush=True)
            for pcm in self._frames():
                if self._stop.is_set():
                    return
                self._append_pcm(pcm_remainder, pcm)
                for frame in self._drain_pcm_frames(pcm_remainder):
                    if self._stop.is_set():
                        return
                    packet = enc.encode(frame, FRAME_SAMPLES)
                    try:
                        self._channel.send_stream(packet)
                    except OSError as e:
                        if self._stop.is_set():
                            return
                        print(f"[audio] send failed: {e}", flush=True)
                        return
                    sent += 1
                    target = start + sent * frame_duration
                    delay = target - time.perf_counter()
                    if delay > 0:
                        if self._stop.wait(delay):
                            return
                    elif delay < -0.2:
                        start = time.perf_counter() - sent * frame_duration
                    if sent % 50 == 0:
                        dropped = self._channel.stream_dropped
                        print(
                            f"[audio] sent {sent} frames ({sent * 20} ms)"
                            + (f" (dropped {dropped})" if dropped else ""),
                            flush=True,
                        )
        except Exception as e:
            print(f"[audio] error: {e}", flush=True)
        finally:
            print("[audio] stopped", flush=True)
