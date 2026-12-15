"""Stoppable H.264 video uplink (webcam / red / pattern via ffmpeg or PyAV)."""

from __future__ import annotations

import os
import shutil
import struct
import subprocess
import sys
import threading
import time
from fractions import Fraction
from typing import Iterator, Optional, Tuple, TYPE_CHECKING

if TYPE_CHECKING:
    from scrcpy_common.mux_channel import MuxChannel

CODEC_H264 = 0x68323634
FLAG_CONFIG = 1 << 62
FLAG_KEY = 1 << 61
PTS_MASK = (1 << 61) - 1


def _pack_meta(width: int, height: int) -> bytes:
    return struct.pack(">III", CODEC_H264, width, height)


def _pack_frame(payload: bytes, pts: int, config: bool, key: bool) -> bytes:
    flags = pts & PTS_MASK
    if config:
        flags |= FLAG_CONFIG
    if key:
        flags |= FLAG_KEY
    return struct.pack(">QI", flags, len(payload)) + payload


def _nal_type(nal: bytes) -> int:
    i = 4 if nal.startswith(b"\x00\x00\x00\x01") else 3 if nal.startswith(b"\x00\x00\x01") else 0
    if i >= len(nal):
        return -1
    return nal[i] & 0x1F


def _split_annexb(data: bytes) -> Tuple[list[bytes], bytes]:
    starts: list[int] = []
    i = 0
    n = len(data)
    while i + 3 < n:
        if data[i : i + 4] == b"\x00\x00\x00\x01":
            starts.append(i)
            i += 4
        elif data[i : i + 3] == b"\x00\x00\x01":
            starts.append(i)
            i += 3
        else:
            i += 1
    if not starts:
        return [], data
    nals: list[bytes] = []
    for idx, start in enumerate(starts[:-1]):
        nals.append(data[start : starts[idx + 1]])
    rem = data[starts[-1] :]
    return nals, rem


def _find_ffmpeg() -> str:
    ff = shutil.which("ffmpeg")
    if ff:
        return ff
    raise RuntimeError(
        "ffmpeg not found in PATH. Install with:\n"
        "  brew install ffmpeg   # macOS\n"
        "  apt install ffmpeg    # Debian/Ubuntu"
    )


def _ffmpeg_input_args(source: str, width: int, height: int, fps: int) -> list[str]:
    if source in ("webcam", "camera", "default") or source.startswith("webcam:"):
        # avfoundation requires -video_size with -framerate, otherwise:
        # "Selected framerate is not supported by the device" and ffmpeg exits.
        size = f"{width}x{height}"
        if sys.platform == "darwin":
            device = "0" if source in ("webcam", "camera", "default") else source.split(":", 1)[1]
            return [
                "-f",
                "avfoundation",
                "-framerate",
                str(fps),
                "-video_size",
                size,
                "-i",
                f"{device}:none",
            ]
        device = "/dev/video0" if source in ("webcam", "camera", "default") else source.split(":", 1)[1]
        return [
            "-f",
            "v4l2",
            "-framerate",
            str(fps),
            "-video_size",
            size,
            "-i",
            device,
        ]
    if source.startswith("file://"):
        path = source[7:]
        if not os.path.isfile(path):
            raise RuntimeError(f"file not found: {path}")
        return ["-stream_loop", "-1", "-re", "-i", path]
    if source.startswith("pattern:") or source == "testsrc":
        return [
            "-f",
            "lavfi",
            "-i",
            f"testsrc=size={width}x{height}:rate={fps}",
        ]
    raise RuntimeError(f"unsupported video source: {source}")


def _drain_stderr(proc: subprocess.Popen) -> str:
    if proc.stderr is None:
        return ""
    try:
        raw = proc.stderr.read()
    except Exception:
        return ""
    if not raw:
        return ""
    return raw.decode("utf-8", errors="replace").strip()


def _ffmpeg_h264_nals(
    source: str,
    width: int,
    height: int,
    fps: int,
    bitrate: str,
    stop: threading.Event,
) -> Tuple[subprocess.Popen, Iterator[bytes]]:
    ff = _find_ffmpeg()
    input_args = _ffmpeg_input_args(source, width, height, fps)
    gop = max(fps, 1)
    cmd = [
        ff,
        "-hide_banner",
        "-loglevel",
        "error",
        *input_args,
        "-an",
        "-vf",
        f"scale={width}:{height}:force_original_aspect_ratio=decrease,"
        f"pad={width}:{height}:(ow-iw)/2:(oh-ih)/2",
        "-c:v",
        "libx264",
        "-pix_fmt",
        "yuv420p",
        "-preset",
        "ultrafast",
        "-tune",
        "zerolatency",
        "-profile:v",
        "baseline",
        "-b:v",
        bitrate,
        "-g",
        str(gop),
        "-keyint_min",
        str(gop),
        "-bf",
        "0",
        "-f",
        "h264",
        "pipe:1",
    ]
    print(f"[video] + {' '.join(cmd)}", flush=True)
    proc = subprocess.Popen(cmd, stdout=subprocess.PIPE, stderr=subprocess.PIPE)

    def gen() -> Iterator[bytes]:
        assert proc.stdout is not None
        buf = b""
        while not stop.is_set():
            chunk = proc.stdout.read(65536)
            if not chunk:
                if buf:
                    yield buf
                err = _drain_stderr(proc)
                code = proc.poll()
                if code not in (0, None) or err:
                    print(
                        f"[video] ffmpeg exited code={code}"
                        + (f"\n{err}" if err else ""),
                        flush=True,
                    )
                break
            buf += chunk
            nals, buf = _split_annexb(buf)
            for nal in nals:
                if stop.is_set():
                    return
                yield nal

    return proc, gen()


class VideoUplinkWorker:
    """Background H.264 uplink over a shared MuxChannel; start()/stop() are idempotent."""

    def __init__(
        self,
        channel: "MuxChannel",
        source: str = "webcam",
        width: int = 640,
        height: int = 480,
        fps: int = 30,
        bitrate: str = "2M",
    ) -> None:
        self._channel = channel
        self.source = source
        self.width = width - (width % 2)
        self.height = height - (height % 2)
        self.fps = max(fps, 1)
        self.bitrate = bitrate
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
                target=self._run, name="video-uplink", daemon=True
            )
            self._thread.start()

    def stop(self, join_timeout: float = 3.0) -> None:
        with self._lock:
            self._stop.set()
            t = self._thread
            self._thread = None
        if t is not None and t.is_alive():
            t.join(timeout=join_timeout)

    def _run(self) -> None:
        source = self.source
        if source in ("red", "solid-red"):
            self._run_red()
            return
        self._run_ffmpeg(source)

    def _send_codec_meta(self) -> bool:
        """Send codec meta at the start of each streaming session (matches iOS metaSent reset)."""
        ok = self._send_video_packet(_pack_meta(self.width, self.height))
        if ok:
            print(f"[video] sent codec meta {self.width}x{self.height}", flush=True)
        return ok

    def _send_video_packet(self, packet: bytes) -> bool:
        try:
            from scrcpy_common.mux_channel import DEFAULT_VIDEO_MAX_PENDING

            ok = self._channel.send_stream(
                packet,
                drop_if_busy=True,
                max_pending=DEFAULT_VIDEO_MAX_PENDING,
            )
            if not ok and not self._stop.is_set():
                return True  # drop frame, keep streaming (live ring like iOS)
            return ok
        except OSError as e:
            if not self._stop.is_set():
                print(f"[video] send failed: {e}", flush=True)
            return False

    def _run_ffmpeg(self, source: str) -> None:
        proc: Optional[subprocess.Popen] = None
        try:
            print(
                f"[video] streaming source={source} {self.width}x{self.height}@{self.fps}",
                flush=True,
            )
            if not self._send_codec_meta():
                return
            proc, nals = _ffmpeg_h264_nals(
                source, self.width, self.height, self.fps, self.bitrate, self._stop
            )
            frame_duration = 1.0 / self.fps
            start = time.perf_counter()
            sent = 0
            pts = 0
            for nal in nals:
                if self._stop.is_set():
                    break
                if not nal:
                    continue
                nt = _nal_type(nal)
                config = nt in (7, 8)
                key = nt == 5
                if not self._send_video_packet(
                    _pack_frame(nal, pts, config=config, key=key)
                ):
                    break
                sent += 1
                if not config:
                    pts += int(frame_duration * 1_000_000_000)
                    target = start + sent * frame_duration
                    delay = target - time.perf_counter()
                    if delay > 0 and self._stop.wait(delay):
                        break
                    if delay < -0.5:
                        start = time.perf_counter() - sent * frame_duration
                if sent % 60 == 0:
                    dropped = self._channel.stream_dropped
                    print(
                        f"[video] sent {sent} packets"
                        + (f" (dropped {dropped})" if dropped else ""),
                        flush=True,
                    )
        except Exception as e:
            print(f"[video] error: {e}", flush=True)
        finally:
            if proc is not None:
                try:
                    proc.kill()
                    proc.wait(timeout=2)
                except Exception:
                    pass
            print("[video] stopped", flush=True)

    def _run_red(self) -> None:
        try:
            import av  # type: ignore
            import numpy as np  # type: ignore
        except ImportError as e:
            print(
                f"[video] PyAV + numpy required for red source: pip install -r requirements.txt ({e})",
                flush=True,
            )
            return

        codec = None
        try:
            print(
                f"[video] streaming RED {self.width}x{self.height}@{self.fps}",
                flush=True,
            )
            if not self._send_codec_meta():
                return

            codec = av.CodecContext.create("libx264", "w")
            codec.width = self.width
            codec.height = self.height
            codec.pix_fmt = "yuv420p"
            codec.time_base = Fraction(1, self.fps)
            codec.framerate = Fraction(self.fps, 1)
            codec.gop_size = self.fps
            codec.options = {
                "preset": "ultrafast",
                "tune": "zerolatency",
                "profile": "baseline",
                "annexb": "1",
                "repeat-headers": "1",
            }
            codec.open()

            rgb = np.zeros((self.height, self.width, 3), dtype=np.uint8)
            rgb[:, :, 0] = 255
            frame = av.VideoFrame.from_ndarray(rgb, format="rgb24").reformat(format="yuv420p")

            start = time.perf_counter()
            sent = 0
            i = 0
            while not self._stop.is_set():
                frame.pts = i
                for pkt in codec.encode(frame):
                    if self._stop.is_set():
                        break
                    data = bytes(pkt)
                    if not (
                        data.startswith(b"\x00\x00\x00\x01")
                        or data.startswith(b"\x00\x00\x01")
                    ):
                        data = b"\x00\x00\x00\x01" + data
                    nals, _ = _split_annexb(data)
                    if not nals:
                        nals = [data]
                    pts_ns = int(i * 1_000_000_000 / self.fps)
                    for nal in nals:
                        nt = _nal_type(nal)
                        config = nt in (7, 8)
                        key = nt == 5 or bool(pkt.is_keyframe and not config)
                        if not self._send_video_packet(
                            _pack_frame(nal, pts_ns, config=config, key=key)
                        ):
                            return
                        sent += 1
                i += 1
                delay = start + i / self.fps - time.perf_counter()
                if delay > 0 and self._stop.wait(delay):
                    break
                if i % self.fps == 0:
                    dropped = self._channel.stream_dropped
                    print(
                        f"[video] sent {sent} packets / {i} frames"
                        + (f" (dropped {dropped})" if dropped else ""),
                        flush=True,
                    )
        except Exception as e:
            print(f"[video] error: {e}", flush=True)
        finally:
            if codec is not None:
                try:
                    codec.close()
                except Exception:
                    pass
            print("[video] stopped", flush=True)
