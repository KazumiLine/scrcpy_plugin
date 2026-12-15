"""Scrcpy Plugin integrated client — SCP2 dual-channel (events + uplink merged).

  tcp:27184 mic lane  — mic events + Opus uplink
  tcp:27185 cam lane  — camera events + H.264 uplink

Usage:
  python -m scrcpy_plugin_client --serial <device>
  python -m scrcpy_plugin_client --serial <device> --list-devices
  python -m scrcpy_plugin_client --serial <device> --audio-source default --video-source webcam
  python -m scrcpy_plugin_client --serial <device> --audio-source tone --video-source red
"""

from __future__ import annotations

import argparse
import shutil
import subprocess
import threading
import time
from typing import Any, Optional

from scrcpy_common import (
    MuxChannel,
    adb_forward,
    adb_forward_remove,
    wait_plugin_sockets,
    wait_runtime_sockets,
)
from scrcpy_common.audio_worker import AudioUplinkWorker
from scrcpy_common.video_worker import VideoUplinkWorker

AUDIO_SOCKET = "scrcpy_plugin_uplink"
AUDIO_PORT = 27184
VIDEO_SOCKET = "scrcpy_plugin_video_uplink"
VIDEO_PORT = 27185

CLOSE_DEBOUNCE_S = 0.45


def format_event(ev: dict[str, Any]) -> str:
    typ = ev.get("type", "?")
    action = ev.get("action", "?")
    pkg = ev.get("package", "?")
    api = ev.get("api") or ""
    extras = ev.get("extras") or {}
    detail = extras.get("detail") if isinstance(extras, dict) else None
    bits = [f"{typ}.{action}", pkg]
    if typ == "status":
        if "mic" in ev:
            bits.append(f"mic={ev['mic']}")
        if "camera" in ev:
            bits.append(f"camera={ev['camera']}")
    if api:
        bits.append(api)
    if detail:
        bits.append(detail)
    return " | ".join(str(b) for b in bits)


class SessionController:
    """Ref-counted mic/camera sessions with close debounce (like iOS Gateway)."""

    def __init__(
        self,
        audio: AudioUplinkWorker,
        video: VideoUplinkWorker,
        close_debounce_s: float = CLOSE_DEBOUNCE_S,
    ) -> None:
        self.audio = audio
        self.video = video
        self._close_debounce_s = close_debounce_s
        self._lock = threading.Lock()
        self._mic_refs = 0
        self._cam_refs = 0
        self._mic_close_timer: Optional[threading.Timer] = None
        self._cam_close_timer: Optional[threading.Timer] = None

    def handle_mic(self, ev: dict[str, Any]) -> None:
        typ = ev.get("type")
        action = ev.get("action")
        if typ == "status" and action == "get":
            if ev.get("mic"):
                self._sync_mic_on(ev.get("package") or "")
            elif self._mic_refs > 0:
                self._mic_refs = 0
                self._schedule_mic_close()
            return
        if typ != "mic":
            return
        if action == "open":
            self._on_mic_open()
        elif action == "close":
            self._on_mic_close()

    def handle_camera(self, ev: dict[str, Any]) -> None:
        typ = ev.get("type")
        action = ev.get("action")
        if typ == "status" and action == "get":
            if ev.get("camera"):
                self._sync_cam_on(ev.get("package") or "")
            elif self._cam_refs > 0:
                self._cam_refs = 0
                self._schedule_cam_close()
            return
        if typ != "camera":
            return
        if action == "open":
            self._on_cam_open()
        elif action == "close":
            self._on_cam_close()

    def _sync_mic_on(self, package: str) -> None:
        with self._lock:
            self._cancel_timer(self._mic_close_timer)
            self._mic_close_timer = None
            if self._mic_refs == 0:
                self._mic_refs = 1
            refs = self._mic_refs
        print(f"→ status mic on (refs={refs}) {package}", flush=True)
        self.audio.start()

    def _sync_cam_on(self, package: str) -> None:
        with self._lock:
            self._cancel_timer(self._cam_close_timer)
            self._cam_close_timer = None
            if self._cam_refs == 0:
                self._cam_refs = 1
            refs = self._cam_refs
        print(f"→ status camera on (refs={refs}) {package}", flush=True)
        self.video.start()

    def _on_mic_open(self) -> None:
        with self._lock:
            self._cancel_timer(self._mic_close_timer)
            self._mic_close_timer = None
            self._mic_refs += 1
            refs = self._mic_refs
        print(f"→ mic open (refs={refs}) — start audio ({self.audio.source})", flush=True)
        self.audio.start()

    def _on_mic_close(self) -> None:
        with self._lock:
            prev = self._mic_refs
            self._mic_refs = max(0, self._mic_refs - 1)
            refs = self._mic_refs
            if prev == 0:
                print("→ mic close ignored (refs already 0)", flush=True)
                return
            print(f"→ mic close (refs={refs})", flush=True)
            if refs == 0:
                self._schedule_mic_close()

    def _schedule_mic_close(self) -> None:
        self._cancel_timer(self._mic_close_timer)
        t = threading.Timer(self._close_debounce_s, self._stop_audio_if_idle)
        t.daemon = True
        self._mic_close_timer = t
        t.start()
        print(
            f"→ mic idle scheduled — stop audio in {self._close_debounce_s:.2f}s",
            flush=True,
        )

    def _stop_audio_if_idle(self) -> None:
        with self._lock:
            self._mic_close_timer = None
            if self._mic_refs != 0:
                return
        print("→ stop audio (debounced)", flush=True)
        self.audio.stop()

    def _on_cam_open(self) -> None:
        with self._lock:
            self._cancel_timer(self._cam_close_timer)
            self._cam_close_timer = None
            self._cam_refs += 1
            refs = self._cam_refs
        print(f"→ camera open (refs={refs}) — start video ({self.video.source})", flush=True)
        self.video.start()

    def _on_cam_close(self) -> None:
        with self._lock:
            prev = self._cam_refs
            self._cam_refs = max(0, self._cam_refs - 1)
            refs = self._cam_refs
            if prev == 0:
                print("→ camera close ignored (refs already 0)", flush=True)
                return
            print(f"→ camera close (refs={refs})", flush=True)
            if refs == 0:
                self._schedule_cam_close()

    def _schedule_cam_close(self) -> None:
        self._cancel_timer(self._cam_close_timer)
        t = threading.Timer(self._close_debounce_s, self._stop_video_if_idle)
        t.daemon = True
        self._cam_close_timer = t
        t.start()
        print(
            f"→ camera idle scheduled — stop video in {self._close_debounce_s:.2f}s",
            flush=True,
        )

    def _stop_video_if_idle(self) -> None:
        with self._lock:
            self._cam_close_timer = None
            if self._cam_refs != 0:
                return
        print("→ stop video (debounced)", flush=True)
        self.video.stop()

    @staticmethod
    def _cancel_timer(timer: Optional[threading.Timer]) -> None:
        if timer is not None:
            timer.cancel()

    def pause_mic_transport(self) -> None:
        """Mux down: stop encoder thread but keep demand refs for status.get on reconnect."""
        with self._lock:
            self._cancel_timer(self._mic_close_timer)
            self._mic_close_timer = None
            refs = self._mic_refs
        if refs > 0:
            print(f"→ mic transport paused (refs={refs}, awaiting status.get)", flush=True)
        self.audio.stop()

    def pause_cam_transport(self) -> None:
        with self._lock:
            self._cancel_timer(self._cam_close_timer)
            self._cam_close_timer = None
            refs = self._cam_refs
        if refs > 0:
            print(f"→ camera transport paused (refs={refs}, awaiting status.get)", flush=True)
        self.video.stop()

    def stop_all(self) -> None:
        with self._lock:
            self._cancel_timer(self._mic_close_timer)
            self._cancel_timer(self._cam_close_timer)
            self._mic_close_timer = None
            self._cam_close_timer = None
            self._mic_refs = 0
            self._cam_refs = 0
        self.audio.stop()
        self.video.stop()


def list_capture_devices() -> None:
    print("=== Audio inputs (sounddevice) ===", flush=True)
    try:
        import sounddevice as sd  # type: ignore

        print(sd.query_devices(), flush=True)
        print(f"default input: {sd.default.device[0]}", flush=True)
    except Exception as e:
        print(f"(sounddevice unavailable: {e})", flush=True)

    print("\n=== Video/audio (ffmpeg avfoundation) ===", flush=True)
    ff = shutil.which("ffmpeg")
    if not ff:
        print("(ffmpeg not in PATH)", flush=True)
        return
    proc = subprocess.run(
        [ff, "-f", "avfoundation", "-list_devices", "true", "-i", ""],
        capture_output=True,
        text=True,
    )
    for line in (proc.stderr or "").splitlines():
        if "AVFoundation" in line or line.strip().startswith("["):
            print(line, flush=True)


def main(argv: Optional[list[str]] = None) -> int:
    p = argparse.ArgumentParser(
        description="Scrcpy Plugin integrated client (SCP2 dual-channel mux)"
    )
    p.add_argument("--serial", required=True, help="adb device serial")
    p.add_argument(
        "--list-devices",
        action="store_true",
        help="print Mac audio/video capture devices and exit",
    )
    p.add_argument(
        "--audio-source",
        default="default",
        help="default / mic / mic:N / tone / tone:440 / file:///path.wav",
    )
    p.add_argument(
        "--video-source",
        default="webcam",
        help="webcam / red / pattern:testsrc / file:///path.mp4",
    )
    p.add_argument("--audio-port", type=int, default=AUDIO_PORT)
    p.add_argument("--video-port", type=int, default=VIDEO_PORT)
    p.add_argument("--width", type=int, default=1280)
    p.add_argument("--height", type=int, default=720)
    p.add_argument("--fps", type=int, default=30)
    p.add_argument(
        "--close-debounce",
        type=float,
        default=CLOSE_DEBOUNCE_S,
    )
    p.add_argument(
        "--runtime",
        action="store_true",
        help="use push-and-run runtime server (no LSPosed APK)",
    )
    args = p.parse_args(argv)

    if args.list_devices:
        list_capture_devices()
        return 0

    controller_holder: list[Optional[SessionController]] = [None]

    def on_mic_event(ev: dict[str, Any]) -> None:
        print(f"[mic] {format_event(ev)}", flush=True)
        ctrl = controller_holder[0]
        if ctrl is not None:
            ctrl.handle_mic(ev)

    def on_cam_event(ev: dict[str, Any]) -> None:
        print(f"[cam] {format_event(ev)}", flush=True)
        ctrl = controller_holder[0]
        if ctrl is not None:
            ctrl.handle_camera(ev)

    def on_mic_disconnect(_err: Optional[Exception]) -> None:
        if _err is not None:
            print(f"[mic] transport disconnected: {_err}", flush=True)
        ctrl = controller_holder[0]
        if ctrl is not None:
            ctrl.pause_mic_transport()

    def on_cam_disconnect(_err: Optional[Exception]) -> None:
        if _err is not None:
            print(f"[cam] transport disconnected: {_err}", flush=True)
        ctrl = controller_holder[0]
        if ctrl is not None:
            ctrl.pause_cam_transport()

    mic_channel = MuxChannel(
        args.audio_port,
        "mic",
        on_mic_event,
        on_disconnect=on_mic_disconnect,
    )
    video_channel = MuxChannel(
        args.video_port,
        "cam",
        on_cam_event,
        on_disconnect=on_cam_disconnect,
    )

    audio = AudioUplinkWorker(mic_channel, source=args.audio_source)
    video = VideoUplinkWorker(
        video_channel,
        source=args.video_source,
        width=args.width,
        height=args.height,
        fps=args.fps,
    )
    controller = SessionController(
        audio, video, close_debounce_s=max(0.0, args.close_debounce)
    )
    controller_holder[0] = controller

    adb_forward(args.serial, args.audio_port, AUDIO_SOCKET)
    adb_forward(args.serial, args.video_port, VIDEO_SOCKET)
    if args.runtime:
        if not wait_runtime_sockets(args.serial):
            print(
                "error: runtime uplink not ready — run ../runtime/scripts/push.sh && run.sh",
                flush=True,
            )
            return 2
    elif not wait_plugin_sockets(args.serial):
        print(
            "error: plugin uplink not ready — install APK, reboot, enable LSPosed module",
            flush=True,
        )
        return 2

    print(
        f"listening on {args.serial} — "
        f"mic:{args.audio_port} ({args.audio_source}) "
        f"cam:{args.video_port} ({args.video_source}) "
        f"SCP2 dual-channel close_debounce={args.close_debounce:.2f}s",
        flush=True,
    )

    mic_channel.start()
    video_channel.start()
    try:
        while True:
            time.sleep(3600)
    except KeyboardInterrupt:
        print("\nstopping ...", flush=True)
    finally:
        controller.stop_all()
        mic_channel.close()
        video_channel.close()
        adb_forward_remove(args.serial, args.audio_port)
        adb_forward_remove(args.serial, args.video_port)
        print("stopped", flush=True)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
