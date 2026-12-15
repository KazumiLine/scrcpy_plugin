"""Scrcpy Plugin video uplink client.

Protocol (scrcpy video socket, direction reversed PC → device):
  1) 12-byte codec meta: codec_id(u32 BE) + width(u32 BE) + height(u32 BE)
  2) repeating media packets: 12-byte frame header + Annex-B NAL payload

Frame header (scrcpy 4.x):
  bit62=config, bit61=keyframe, bits0-60=PTS(ns), bytes8-11=size(u32 BE)

Usage:
  python -m scrcpy_video_client --serial emulator-5554 --source file:///path/to.mp4
  python -m scrcpy_video_client --serial emulator-5554 --source webcam --codec h264
"""

from __future__ import annotations

import argparse
import os
import shutil
import socket
import struct
import subprocess
import sys
import time
from pathlib import Path
from typing import Iterator, Optional, Tuple

DEFAULT_SOCKET = "scrcpy_plugin_video_uplink"
DEFAULT_PORT = 27185

CODEC_IDS = {
    "h264": 0x68323634,
    "h265": 0x68323635,
    "hevc": 0x68323635,
}

FLAG_CONFIG = 1 << 62
FLAG_KEY_FRAME = 1 << 61
PTS_MASK = (1 << 61) - 1


def find_adb() -> str:
    adb = shutil.which("adb")
    if adb:
        return adb
    candidate = "/opt/homebrew/share/android-commandlinetools/platform-tools/adb"
    if os.path.isfile(candidate):
        return candidate
    raise SystemExit("adb not found in PATH")


def find_ffmpeg() -> str:
    ff = shutil.which("ffmpeg")
    if ff:
        return ff
    raise SystemExit(
        "ffmpeg not found in PATH. Install with:\n"
        "  brew install ffmpeg   # macOS\n"
        "  apt install ffmpeg    # Debian/Ubuntu"
    )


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
    for _ in range(retries):
        try:
            sock = socket.create_connection(("127.0.0.1", port), timeout=2.0)
            sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
            return sock
        except OSError as e:
            last = e
            time.sleep(0.25)
    raise SystemExit(f"cannot connect to 127.0.0.1:{port}: {last}")


def pack_meta(codec: str, width: int, height: int) -> bytes:
    codec_id = CODEC_IDS[codec]
    return struct.pack(">III", codec_id, width, height)


def pack_frame(payload: bytes, pts_ns: int, is_config: bool, is_key: bool) -> bytes:
    flags = pts_ns & PTS_MASK
    if is_config:
        flags |= FLAG_CONFIG
    if is_key:
        flags |= FLAG_KEY_FRAME
    return struct.pack(">QI", flags, len(payload)) + payload


def is_key_nal(codec: str, data: bytes) -> bool:
    # Find first NAL after start code
    i = 0
    if data.startswith(b"\x00\x00\x00\x01"):
        i = 4
    elif data.startswith(b"\x00\x00\x01"):
        i = 3
    if i >= len(data):
        return False
    if codec in ("h265", "hevc"):
        nal_type = (data[i] >> 1) & 0x3F
        return nal_type in (19, 20, 32, 33, 34)  # IDR / VPS / SPS / PPS
    nal_type = data[i] & 0x1F
    return nal_type in (5, 7, 8)  # IDR / SPS / PPS


def is_config_nal(codec: str, data: bytes) -> bool:
    i = 0
    if data.startswith(b"\x00\x00\x00\x01"):
        i = 4
    elif data.startswith(b"\x00\x00\x01"):
        i = 3
    if i >= len(data):
        return False
    if codec in ("h265", "hevc"):
        nal_type = (data[i] >> 1) & 0x3F
        return nal_type in (32, 33, 34)
    nal_type = data[i] & 0x1F
    return nal_type in (7, 8)


def split_annexb(buf: bytes) -> Tuple[list[bytes], bytes]:
    """Split Annex-B by start codes; return (complete_nals, remainder)."""
    starts: list[int] = []
    i = 0
    n = len(buf)
    while i + 3 < n:
        if buf[i : i + 4] == b"\x00\x00\x00\x01":
            starts.append(i)
            i += 4
        elif buf[i : i + 3] == b"\x00\x00\x01":
            starts.append(i)
            i += 3
        else:
            i += 1
    if not starts:
        return [], buf
    nals: list[bytes] = []
    for idx, start in enumerate(starts[:-1]):
        nals.append(buf[start : starts[idx + 1]])
    rem = buf[starts[-1] :]
    # Keep last incomplete chunk as remainder unless buffer ends cleanly —
    # caller flushes remainder at EOF.
    return nals, rem


def probe_size(path: str) -> Tuple[int, int]:
    ffprobe = shutil.which("ffprobe")
    if not ffprobe:
        return 1280, 720
    try:
        out = subprocess.check_output(
            [
                ffprobe,
                "-v",
                "error",
                "-select_streams",
                "v:0",
                "-show_entries",
                "stream=width,height",
                "-of",
                "csv=p=0:s=x",
                path,
            ],
            text=True,
        ).strip()
        w, h = out.split("x")
        return int(w), int(h)
    except Exception:
        return 1280, 720


def ffmpeg_annexb_stream(
    source: str,
    codec: str,
    width: int,
    height: int,
    fps: int,
    gop: int,
    bitrate: str,
) -> Tuple[subprocess.Popen, Iterator[bytes]]:
    ff = find_ffmpeg()
    enc = "libx264" if codec == "h264" else "libx265"
    pix = "yuv420p"
    input_args: list[str]
    if source == "webcam" or source.startswith("webcam:"):
        # macOS avfoundation needs -video_size with -framerate or it exits with
        # "Selected framerate is not supported by the device".
        size = f"{width}x{height}"
        if sys.platform == "darwin":
            device = "0" if source == "webcam" else source.split(":", 1)[1]
            input_args = [
                "-f",
                "avfoundation",
                "-framerate",
                str(fps),
                "-video_size",
                size,
                "-i",
                f"{device}:none",
            ]
        else:
            device = "/dev/video0" if source == "webcam" else source.split(":", 1)[1]
            input_args = [
                "-f",
                "v4l2",
                "-framerate",
                str(fps),
                "-video_size",
                size,
                "-i",
                device,
            ]
    elif source.startswith("file://"):
        path = source[7:]
        if not os.path.isfile(path):
            raise SystemExit(f"file not found: {path}")
        input_args = ["-stream_loop", "-1", "-re", "-i", path]
    elif source.startswith("pattern:"):
        # ffmpeg testsrc
        input_args = [
            "-f",
            "lavfi",
            "-i",
            f"testsrc=size={width}x{height}:rate={fps}",
        ]
    else:
        raise SystemExit(f"unsupported source: {source}")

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
        enc,
        "-pix_fmt",
        pix,
        "-b:v",
        bitrate,
        "-g",
        str(gop),
        "-keyint_min",
        str(gop),
        "-bf",
        "0",
        "-f",
        "h264" if codec == "h264" else "hevc",
        "pipe:1",
    ]
    # libx265 needs -tag / x265-params for annexb-ish; use hevc elementary via -f hevc
    if codec in ("h265", "hevc"):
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
            "libx265",
            "-pix_fmt",
            pix,
            "-b:v",
            bitrate,
            "-x265-params",
            f"keyint={gop}:min-keyint={gop}:bframes=0:repeat-headers=1",
            "-f",
            "hevc",
            "pipe:1",
        ]

    print(f"+ {' '.join(cmd)}")
    proc = subprocess.Popen(cmd, stdout=subprocess.PIPE, stderr=subprocess.PIPE)

    def gen() -> Iterator[bytes]:
        assert proc.stdout is not None
        buf = b""
        while True:
            chunk = proc.stdout.read(65536)
            if not chunk:
                if buf:
                    # flush last nal
                    yield buf
                break
            buf += chunk
            nals, buf = split_annexb(buf)
            for nal in nals:
                yield nal

    return proc, gen()


def send_stream(
    sock: socket.socket,
    nals: Iterator[bytes],
    codec: str,
    width: int,
    height: int,
    fps: int,
) -> None:
    sock.sendall(pack_meta(codec, width, height))
    print(f"sent codec meta {codec} {width}x{height}")
    frame_duration = 1.0 / max(fps, 1)
    start = time.perf_counter()
    sent = 0
    pts = 0
    try:
        for nal in nals:
            if not nal:
                continue
            config = is_config_nal(codec, nal)
            key = is_key_nal(codec, nal)
            pkt = pack_frame(nal, pts, is_config=config, is_key=key)
            sock.sendall(pkt)
            sent += 1
            if not config:
                pts += int(frame_duration * 1_000_000_000)
                target = start + (sent * frame_duration)
                delay = target - time.perf_counter()
                if delay > 0:
                    time.sleep(delay)
                elif delay < -0.5:
                    start = time.perf_counter() - sent * frame_duration
            if sent % 60 == 0:
                print(f"sent {sent} packets", flush=True)
    except BrokenPipeError:
        print("socket closed by device")
    except KeyboardInterrupt:
        print("\nstopped by user")


def main(argv: Optional[list[str]] = None) -> int:
    p = argparse.ArgumentParser(description="Scrcpy Plugin video uplink client")
    p.add_argument("--serial", default="emulator-5554", help="adb device serial")
    p.add_argument(
        "--source",
        default="pattern:testsrc",
        help='video source: "pattern:testsrc", "webcam", "webcam:0", or file:///path.mp4',
    )
    p.add_argument("--socket", default=DEFAULT_SOCKET, help="localabstract socket name")
    p.add_argument("--port", type=int, default=DEFAULT_PORT, help="local TCP forward port")
    p.add_argument("--codec", default="h264", choices=["h264", "h265", "hevc"])
    p.add_argument("--width", type=int, default=0, help="encode width (0=auto/1280)")
    p.add_argument("--height", type=int, default=0, help="encode height (0=auto/720)")
    p.add_argument("--fps", type=int, default=30)
    p.add_argument("--gop", type=int, default=60, help="keyframe interval in frames")
    p.add_argument("--bitrate", default="2M")
    args = p.parse_args(argv)

    codec = "h265" if args.codec in ("h265", "hevc") else "h264"
    width = args.width
    height = args.height
    if args.source.startswith("file://"):
        path = args.source[7:]
        pw, ph = probe_size(path)
        if width <= 0:
            width = pw
        if height <= 0:
            height = ph
    if width <= 0:
        width = 1280
    if height <= 0:
        height = 720

    # even dimensions for yuv420
    width -= width % 2
    height -= height % 2

    adb_forward(args.serial, args.port, args.socket)
    proc: Optional[subprocess.Popen] = None
    try:
        print(f"connecting to 127.0.0.1:{args.port} ...")
        sock = connect(args.port)
        print("connected")
        source = args.source
        if source == "pattern:testsrc" or source.startswith("pattern:"):
            source = "pattern:testsrc"
        proc, nals = ffmpeg_annexb_stream(
            source, codec, width, height, args.fps, args.gop, args.bitrate
        )
        send_stream(sock, nals, codec, width, height, args.fps)
        sock.close()
    finally:
        if proc is not None:
            proc.kill()
            proc.wait(timeout=2)
        adb_forward_remove(args.serial, args.port)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
