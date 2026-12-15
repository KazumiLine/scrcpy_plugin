#!/usr/bin/env python3
"""Send solid RED H.264 over scrcpy video uplink (Annex-B, SPS/PPS as config)."""
from __future__ import annotations

import socket
import struct
import subprocess
import sys
time = __import__("time")
from fractions import Fraction

import av
import numpy as np

SOCKET_NAME = "scrcpy_plugin_video_uplink"
PORT = 27185
CODEC_H264 = 0x68323634
WIDTH, HEIGHT, FPS = 640, 480, 15
FLAG_CONFIG = 1 << 62
FLAG_KEY = 1 << 61
PTS_MASK = (1 << 61) - 1


def adb_forward(serial: str) -> None:
    subprocess.check_call(
        ["adb", "-s", serial, "forward", f"tcp:{PORT}", f"localabstract:{SOCKET_NAME}"]
    )


def pack_meta() -> bytes:
    return struct.pack(">III", CODEC_H264, WIDTH, HEIGHT)


def pack_frame(payload: bytes, pts: int, config: bool, key: bool) -> bytes:
    flags = pts & PTS_MASK
    if config:
        flags |= FLAG_CONFIG
    if key:
        flags |= FLAG_KEY
    return struct.pack(">QI", flags, len(payload)) + payload


def nal_type(nal: bytes) -> int:
    i = 4 if nal.startswith(b"\x00\x00\x00\x01") else 3 if nal.startswith(b"\x00\x00\x01") else 0
    if i >= len(nal):
        return -1
    return nal[i] & 0x1F


def split_annexb(data: bytes) -> list[bytes]:
    starts = []
    i = 0
    while i + 3 < len(data):
        if data[i : i + 4] == b"\x00\x00\x00\x01":
            starts.append(i)
            i += 4
        elif data[i : i + 3] == b"\x00\x00\x01":
            starts.append(i)
            i += 3
        else:
            i += 1
    out = []
    for idx, s in enumerate(starts):
        e = starts[idx + 1] if idx + 1 < len(starts) else len(data)
        out.append(data[s:e])
    return out


def main() -> int:
    serial = sys.argv[1] if len(sys.argv) > 1 else "emulator-5554"
    duration = float(sys.argv[2]) if len(sys.argv) > 2 else 20.0
    adb_forward(serial)
    sock = socket.create_connection(("127.0.0.1", PORT), timeout=5)
    sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
    sock.sendall(pack_meta())
    print(f"connected, sending RED {WIDTH}x{HEIGHT}@{FPS} for {duration}s", flush=True)

    codec = av.CodecContext.create("libx264", "w")
    codec.width = WIDTH
    codec.height = HEIGHT
    codec.pix_fmt = "yuv420p"
    codec.time_base = Fraction(1, FPS)
    codec.framerate = Fraction(FPS, 1)
    codec.gop_size = FPS
    codec.options = {
        "preset": "ultrafast",
        "tune": "zerolatency",
        "profile": "baseline",
        "annexb": "1",
        "repeat-headers": "1",
    }
    codec.open()

    rgb = np.zeros((HEIGHT, WIDTH, 3), dtype=np.uint8)
    rgb[:, :, 0] = 255
    frame = av.VideoFrame.from_ndarray(rgb, format="rgb24").reformat(format="yuv420p")

    start = time.perf_counter()
    sent = 0
    i = 0
    try:
        while time.perf_counter() - start < duration:
            frame.pts = i
            for pkt in codec.encode(frame):
                data = bytes(pkt)
                if not (data.startswith(b"\x00\x00\x00\x01") or data.startswith(b"\x00\x00\x01")):
                    data = b"\x00\x00\x00\x01" + data
                nals = split_annexb(data) or [data]
                pts_ns = int(i * 1_000_000_000 / FPS)
                for nal in nals:
                    nt = nal_type(nal)
                    config = nt in (7, 8)  # SPS / PPS
                    key = nt == 5 or bool(pkt.is_keyframe and not config)
                    sock.sendall(pack_frame(nal, pts_ns, config=config, key=key))
                    sent += 1
            i += 1
            delay = start + i / FPS - time.perf_counter()
            if delay > 0:
                time.sleep(delay)
            if i % 15 == 0:
                print(f"sent {sent} packets / {i} frames", flush=True)
    except BrokenPipeError:
        print("device closed socket", flush=True)
    finally:
        sock.close()
        print(f"done, sent {sent} packets", flush=True)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
