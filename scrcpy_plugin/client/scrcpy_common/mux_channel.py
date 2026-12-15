"""Persistent SCP2 mux channel: events + stream on one TCP connection."""

from __future__ import annotations

import json
import socket
import threading
import time
from collections import deque
from typing import Any, Callable, Optional

from scrcpy_common import connect
from scrcpy_common.mux import (
    TYPE_CTRL,
    TYPE_EVENT,
    TYPE_STATUS,
    TYPE_STREAM,
    handshake,
    pack_frame,
    read_frame,
    send_frame,
)

# Matches iOS MicStreamClient / VideoStreamClient pipeline limits.
DEFAULT_AUDIO_MAX_PENDING = 64
DEFAULT_VIDEO_MAX_PENDING = 8
_AUDIO_QUEUE_HARD_CAP = 256

EventCallback = Callable[[dict[str, Any]], None]
DisconnectCallback = Callable[[Optional[Exception]], None]
ConnectCallback = Callable[[], None]

_STATUS_GET = json.dumps(
    {"v": 1, "type": "status", "action": "get", "ts": int(time.time() * 1000)}
).encode("utf-8")


class MuxChannel:
    """One adb-forwarded SCP2 mux socket (mic or camera lane)."""

    def __init__(
        self,
        port: int,
        label: str,
        on_event: EventCallback,
        *,
        connect_retries: int = 60,
        reconnect_delay: float = 1.0,
        on_disconnect: Optional[DisconnectCallback] = None,
        on_connect: Optional[ConnectCallback] = None,
    ) -> None:
        self.port = port
        self.label = label
        self.on_event = on_event
        self.connect_retries = connect_retries
        self.reconnect_delay = reconnect_delay
        self.on_disconnect = on_disconnect
        self.on_connect = on_connect

        self._sock: Optional[socket.socket] = None
        self._send_lock = threading.Lock()
        self._connection_id = 0
        self._stop = threading.Event()
        self._supervisor: Optional[threading.Thread] = None
        self._reader: Optional[threading.Thread] = None
        self._connected = threading.Event()
        self._stream_queue: deque[bytes] = deque()
        self._stream_cond = threading.Condition()
        self._stream_sender: Optional[threading.Thread] = None
        self._stream_dropped = 0

    @property
    def connected(self) -> bool:
        return self._sock is not None and self._connected.is_set()

    @property
    def connection_id(self) -> int:
        """Increments on each successful SCP2 connect (used to gate codec meta)."""
        return self._connection_id

    def start(self) -> None:
        with self._send_lock:
            if self._supervisor is not None and self._supervisor.is_alive():
                return
            self._stop.clear()
            self._supervisor = threading.Thread(
                target=self._supervise, name=f"mux-{self.label}", daemon=True
            )
            self._supervisor.start()

    def close(self) -> None:
        self._stop.set()
        self._close_socket()
        sup = self._supervisor
        if sup is not None and sup.is_alive():
            sup.join(timeout=3.0)
        self._supervisor = None

    @property
    def stream_dropped(self) -> int:
        with self._stream_cond:
            return self._stream_dropped

    def send_stream(
        self,
        payload: bytes,
        *,
        drop_if_busy: bool = False,
        max_pending: int = DEFAULT_AUDIO_MAX_PENDING,
    ) -> bool:
        """Enqueue SCP2 stream frame (fire-and-forget). Returns False if dropped."""
        if self._stop.is_set():
            raise OSError(f"[{self.label}] mux stopped")
        packed = pack_frame(TYPE_STREAM, payload)
        with self._stream_cond:
            if self._sock is None:
                raise OSError(f"[{self.label}] mux not connected")
            if drop_if_busy and len(self._stream_queue) >= max_pending:
                self._stream_dropped += 1
                return False
            if not drop_if_busy and len(self._stream_queue) >= _AUDIO_QUEUE_HARD_CAP:
                self._stream_queue.popleft()
            self._stream_queue.append(packed)
            self._stream_cond.notify()
        self._ensure_stream_sender()
        return True

    def _ensure_stream_sender(self) -> None:
        with self._stream_cond:
            if self._stream_sender is not None and self._stream_sender.is_alive():
                return
            self._stream_sender = threading.Thread(
                target=self._stream_send_loop,
                name=f"mux-send-{self.label}",
                daemon=True,
            )
            self._stream_sender.start()

    def _stream_send_loop(self) -> None:
        while not self._stop.is_set():
            with self._stream_cond:
                while not self._stream_queue and not self._stop.is_set():
                    self._stream_cond.wait(timeout=0.25)
                if self._stop.is_set() and not self._stream_queue:
                    return
                if not self._stream_queue:
                    continue
                frame = self._stream_queue.popleft()
                sock = self._sock
            if sock is None:
                continue
            try:
                sock.sendall(frame)
            except (ConnectionError, OSError):
                if not self._stop.is_set():
                    print(f"[{self.label}] stream send failed", flush=True)
                return

    def _supervise(self) -> None:
        while not self._stop.is_set():
            disconnect_err: Optional[Exception] = None
            try:
                self._connect_once()
                self._reader = threading.Thread(
                    target=self._read_loop, name=f"mux-read-{self.label}", daemon=True
                )
                self._reader.start()
                self._reader.join()
            except Exception as e:
                disconnect_err = e
                if self._stop.is_set():
                    return
                print(f"[{self.label}] mux error: {e}", flush=True)
            finally:
                self._connected.clear()
                self._close_socket()
                if not self._stop.is_set() and self.on_disconnect is not None:
                    self.on_disconnect(disconnect_err)

            if self._stop.is_set():
                return
            print(
                f"[{self.label}] reconnecting in {self.reconnect_delay:.1f}s ...",
                flush=True,
            )
            if self._stop.wait(self.reconnect_delay):
                return

    def _connect_once(self) -> None:
        print(f"[{self.label}] connecting 127.0.0.1:{self.port} (SCP2 mux) ...", flush=True)
        sock = connect(self.port, retries=self.connect_retries, timeout=5.0)
        handshake(sock)
        send_frame(sock, TYPE_CTRL, _STATUS_GET)
        try:
            frame_type, payload = read_frame(sock)
        except (ConnectionError, OSError, ValueError) as e:
            sock.close()
            raise OSError(
                f"[{self.label}] plugin not responding on port {self.port} "
                f"(is io.mo.scrcpy_plugin running with SCP2 mux? {e})"
            ) from e
        if frame_type not in (TYPE_EVENT, TYPE_STATUS):
            sock.close()
            raise OSError(
                f"[{self.label}] unexpected mux frame 0x{frame_type:02x} during handshake"
            )
        sock.settimeout(None)
        with self._send_lock:
            self._connection_id += 1
            self._sock = sock
        with self._stream_cond:
            self._stream_cond.notify_all()
        self._ensure_stream_sender()
        self._connected.set()
        print(f"[{self.label}] mux connected — events + stream", flush=True)
        if payload and payload[0:1] == b"{":
            try:
                ev = json.loads(payload.decode("utf-8"))
            except json.JSONDecodeError:
                ev = None
            if isinstance(ev, dict):
                self.on_event(ev)
        if self.on_connect is not None:
            self.on_connect()

    def _read_loop(self) -> None:
        while not self._stop.is_set():
            sock = self._sock
            if sock is None:
                return
            try:
                frame_type, payload = read_frame(sock)
            except (ConnectionError, OSError, ValueError):
                if not self._stop.is_set():
                    print(f"[{self.label}] mux disconnected", flush=True)
                return
            if frame_type not in (TYPE_EVENT, TYPE_STATUS):
                continue
            if not payload or payload[0:1] != b"{":
                continue
            try:
                ev = json.loads(payload.decode("utf-8"))
            except json.JSONDecodeError:
                continue
            if isinstance(ev, dict):
                self.on_event(ev)

    def _reset_stream_queue(self) -> None:
        with self._stream_cond:
            self._stream_queue.clear()
            self._stream_dropped = 0
            self._stream_cond.notify_all()

    def _close_socket(self) -> None:
        self._reset_stream_queue()
        with self._send_lock:
            sock = self._sock
            self._sock = None
        if sock is not None:
            try:
                sock.shutdown(socket.SHUT_RDWR)
            except OSError:
                pass
            try:
                sock.close()
            except OSError:
                pass
