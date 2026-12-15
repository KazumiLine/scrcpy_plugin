"""SCP2 multiplexed uplink + event transport."""

from __future__ import annotations

import socket
import struct
from typing import Tuple

MAGIC = b"SCP\x02"
TYPE_STREAM = 0x01
TYPE_CTRL = 0x02
TYPE_EVENT = 0x80
TYPE_STATUS = 0x81
HEADER_SIZE = 5


def handshake(sock: socket.socket) -> None:
    sock.sendall(MAGIC)


def pack_frame(frame_type: int, payload: bytes) -> bytes:
    return bytes([frame_type & 0xFF]) + struct.pack(">I", len(payload)) + payload


def send_frame(sock: socket.socket, frame_type: int, payload: bytes) -> None:
    sock.sendall(pack_frame(frame_type, payload))


def read_frame(sock: socket.socket) -> Tuple[int, bytes]:
    header = _read_exact(sock, HEADER_SIZE)
    frame_type = header[0]
    (size,) = struct.unpack(">I", header[1:5])
    if size < 0 or size > 4_000_000:
        raise ValueError(f"invalid mux payload size={size}")
    payload = _read_exact(sock, size) if size else b""
    return frame_type, payload


def _read_exact(sock: socket.socket, n: int) -> bytes:
    buf = bytearray()
    while len(buf) < n:
        chunk = sock.recv(n - len(buf))
        if not chunk:
            raise ConnectionError("EOF")
        buf.extend(chunk)
    return bytes(buf)
