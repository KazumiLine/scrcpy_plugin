"""Scrcpy Plugin uplink client.

Protocol (aligned with scrcpy PR #6439 client-audio):
  repeatedly send: [u32 big-endian packet_size][opus_payload]
  Opus: 48 kHz stereo, ~20 ms frames (960 samples)

Usage:
  python -m glassmic_client --serial emulator-5554 --socket scrcpy_plugin_uplink --source tone
  python -m glassmic_client --serial emulator-5554 --source default
  python -m glassmic_client --serial emulator-5554 --source file:///path/to/audio.wav
"""

from __future__ import annotations

import argparse
import math
import os
import shutil
import socket
import struct
import subprocess
import sys
import time
import wave
from pathlib import Path
from typing import Iterator, Optional

DEFAULT_SOCKET = "scrcpy_plugin_uplink"
DEFAULT_PORT = 27184
SAMPLE_RATE = 48_000
CHANNELS = 2
FRAME_SAMPLES = 960  # 20 ms @ 48 kHz
FRAME_BYTES = FRAME_SAMPLES * CHANNELS * 2  # PCM16 stereo


def find_adb() -> str:
    adb = shutil.which("adb")
    if adb:
        return adb
    # common Homebrew Android cmdline-tools path
    candidate = "/opt/homebrew/share/android-commandlinetools/platform-tools/adb"
    if os.path.isfile(candidate):
        return candidate
    raise SystemExit("adb not found in PATH")


def adb_forward(serial: str, port: int, socket_name: str) -> None:
    adb = find_adb()
    cmd = [adb, "-s", serial, "forward", f"tcp:{port}", f"localabstract:{socket_name}"]
    print(f"+ {' '.join(cmd)}")
    subprocess.check_call(cmd)


def adb_forward_remove(serial: str, port: int) -> None:
    adb = find_adb()
    cmd = [adb, "-s", serial, "forward", "--remove", f"tcp:{port}"]
    subprocess.run(cmd, check=False, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)


def connect(port: int, retries: int = 20) -> socket.socket:
    last: Optional[Exception] = None
    for i in range(retries):
        try:
            sock = socket.create_connection(("127.0.0.1", port), timeout=2.0)
            sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
            return sock
        except OSError as e:
            last = e
            time.sleep(0.25)
    raise SystemExit(f"cannot connect to 127.0.0.1:{port}: {last}")


def make_encoder():
    try:
        import opuslib  # type: ignore
    except ImportError as e:
        raise SystemExit(
            "opuslib is required. Install with:\n"
            "  pip install -r requirements.txt\n"
            f"Import error: {e}"
        ) from e
    return opuslib.Encoder(SAMPLE_RATE, CHANNELS, opuslib.APPLICATION_AUDIO)


def pcm_stereo_frames_from_mono16(mono: bytes) -> Iterator[bytes]:
    """Duplicate mono PCM16 into stereo frames of FRAME_BYTES."""
    # pad to even
    if len(mono) % 2:
        mono = mono[:-1]
    # expand mono -> stereo interleaved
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


def tone_frames(freq: float = 440.0, duration_s: float = 0.0) -> Iterator[bytes]:
    """Generate continuous stereo sine PCM16 frames. duration_s=0 means forever."""
    t0 = time.perf_counter()
    n = 0
    amp = 0.25
    while True:
        if duration_s > 0 and (time.perf_counter() - t0) >= duration_s:
            break
        buf = bytearray(FRAME_BYTES)
        for i in range(FRAME_SAMPLES):
            sample_index = n * FRAME_SAMPLES + i
            val = int(amp * 32767 * math.sin(2 * math.pi * freq * sample_index / SAMPLE_RATE))
            val = max(-32768, min(32767, val))
            lo = val & 0xFF
            hi = (val >> 8) & 0xFF
            # L
            buf[i * 4] = lo
            buf[i * 4 + 1] = hi
            # R
            buf[i * 4 + 2] = lo
            buf[i * 4 + 3] = hi
        n += 1
        yield bytes(buf)


def wav_frames(path: str) -> Iterator[bytes]:
    with wave.open(path, "rb") as wf:
        ch = wf.getnchannels()
        sw = wf.getsampwidth()
        sr = wf.getframerate()
        if sw != 2:
            raise SystemExit(f"only 16-bit WAV supported (got samplewidth={sw})")
        raw = wf.readframes(wf.getnframes())
    # resample / channel convert via naive nearest if needed
    if sr != SAMPLE_RATE or ch != 1:
        # convert to mono first
        if ch == 2:
            mono = bytearray()
            for i in range(0, len(raw), 4):
                # average L/R
                l = int.from_bytes(raw[i : i + 2], "little", signed=True)
                r = int.from_bytes(raw[i + 2 : i + 4], "little", signed=True)
                m = (l + r) // 2
                mono.extend(int(m).to_bytes(2, "little", signed=True))
            raw_mono = bytes(mono)
        elif ch == 1:
            raw_mono = raw
        else:
            raise SystemExit(f"unsupported channel count: {ch}")
        if sr != SAMPLE_RATE:
            # linear resample
            src_frames = len(raw_mono) // 2
            dst_frames = int(src_frames * SAMPLE_RATE / sr)
            resampled = bytearray(dst_frames * 2)
            for i in range(dst_frames):
                src_i = min(int(i * sr / SAMPLE_RATE), src_frames - 1)
                resampled[i * 2 : i * 2 + 2] = raw_mono[src_i * 2 : src_i * 2 + 2]
            raw_mono = bytes(resampled)
    else:
        raw_mono = raw

    while True:
        for frame in pcm_stereo_frames_from_mono16(raw_mono):
            yield frame


def mic_frames(device: Optional[str]) -> Iterator[bytes]:
    try:
        import sounddevice as sd  # type: ignore
        import numpy as np  # type: ignore
    except ImportError as e:
        raise SystemExit(
            "sounddevice + numpy required for microphone capture.\n"
            "  pip install -r requirements.txt\n"
            "Or use --source tone / --source file:///path.wav\n"
            f"Import error: {e}"
        ) from e

    # sounddevice returns float32 by default; request int16
    block = FRAME_SAMPLES
    kwargs = {
        "samplerate": SAMPLE_RATE,
        "channels": 1,
        "dtype": "int16",
        "blocksize": block,
    }
    if device and device not in ("default", ":"):
        # allow ":0" style or numeric
        try:
            kwargs["device"] = int(device.lstrip(":"))
        except ValueError:
            kwargs["device"] = device

    q: list = []

    def callback(indata, frames, time_info, status):  # noqa: ARG001
        if status:
            print(f"mic status: {status}", file=sys.stderr)
        q.append(bytes(indata))

    stream = sd.InputStream(callback=callback, **kwargs)
    stream.start()
    print(f"microphone capture started (device={kwargs.get('device', 'default')})")
    try:
        while True:
            while not q:
                time.sleep(0.005)
            chunk = q.pop(0)
            yield from pcm_stereo_frames_from_mono16(chunk)
    finally:
        stream.stop()
        stream.close()


def parse_source(source: str) -> Iterator[bytes]:
    if source == "tone" or source.startswith("tone:"):
        freq = 440.0
        if source.startswith("tone:"):
            freq = float(source.split(":", 1)[1])
        print(f"source=tone freq={freq} Hz")
        return tone_frames(freq=freq)
    if source.startswith("file://"):
        path = source[7:]
        if not os.path.isfile(path):
            raise SystemExit(f"file not found: {path}")
        if not path.lower().endswith(".wav"):
            raise SystemExit(
                "without ffmpeg, only WAV (PCM16) is supported for file:// sources"
            )
        print(f"source=file {path}")
        return wav_frames(path)
    # microphone
    print(f"source=mic {source}")
    return mic_frames(source)


def send_stream(sock: socket.socket, frames: Iterator[bytes]) -> None:
    enc = make_encoder()
    frame_duration = FRAME_SAMPLES / SAMPLE_RATE
    start = time.perf_counter()
    sent = 0
    try:
        for pcm in frames:
            if len(pcm) < FRAME_BYTES:
                pcm = pcm + b"\x00" * (FRAME_BYTES - len(pcm))
            packet = enc.encode(pcm, FRAME_SAMPLES)
            header = struct.pack(">I", len(packet))
            sock.sendall(header + packet)
            sent += 1
            # real-time pacing
            target = start + sent * frame_duration
            delay = target - time.perf_counter()
            if delay > 0:
                time.sleep(delay)
            elif delay < -0.2:
                start = time.perf_counter() - sent * frame_duration
            if sent % 50 == 0:
                print(f"sent {sent} opus frames ({sent * 20} ms)", flush=True)
    except BrokenPipeError:
        print("socket closed by device")
    except KeyboardInterrupt:
        print("\nstopped by user")


def main(argv: Optional[list[str]] = None) -> int:
    p = argparse.ArgumentParser(description="Scrcpy Plugin microphone uplink client")
    p.add_argument("--serial", default="emulator-5554", help="adb device serial")
    p.add_argument(
        "--source",
        default="tone",
        help='audio source: "tone", "tone:440", "default" (mic), or file:///path.wav',
    )
    p.add_argument("--socket", default=DEFAULT_SOCKET, help="localabstract socket name on device")
    p.add_argument("--port", type=int, default=DEFAULT_PORT, help="local TCP forward port")
    p.add_argument("--duration", type=float, default=0.0, help="seconds (0=until Ctrl+C)")
    args = p.parse_args(argv)

    adb_forward(args.serial, args.port, args.socket)
    try:
        print(f"connecting to 127.0.0.1:{args.port} ...")
        sock = connect(args.port)
        print("connected")
        frames = parse_source(args.source)
        if args.duration > 0 and (
            args.source == "tone" or args.source.startswith("tone:")
        ):
            freq = 440.0
            if args.source.startswith("tone:"):
                freq = float(args.source.split(":", 1)[1])
            frames = tone_frames(freq=freq, duration_s=args.duration)
        send_stream(sock, frames)
        sock.close()
    finally:
        adb_forward_remove(args.serial, args.port)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
