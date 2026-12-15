#!/usr/bin/env python3
"""Automated dual camera-open test for scrcpy_plugin_client."""

from __future__ import annotations

import argparse
import re
import signal
import subprocess
import sys
import threading
import time
from pathlib import Path

CLIENT_DIR = Path(__file__).resolve().parents[1]
MIN_FRAMES_PER_OPEN = 90  # ~3s @ 30fps
OPEN_WAIT_S = 6.0
CLOSE_WAIT_S = 2.5
BOOT_WAIT_S = 60.0
MUX_SETTLE_S = 4.0


def adb(serial: str, *args: str, check: bool = False) -> subprocess.CompletedProcess[str]:
    return subprocess.run(
        ["adb", "-s", serial, *args],
        capture_output=True,
        text=True,
        check=check,
    )


def wait_device(serial: str, timeout_s: float = 120.0) -> bool:
    deadline = time.time() + timeout_s
    while time.time() < deadline:
        r = adb(serial, "get-state")
        if "device" in (r.stdout or ""):
            return True
        time.sleep(2.0)
    return False


def reboot_device(serial: str) -> None:
    print(f"[test] rebooting {serial} ...", flush=True)
    adb(serial, "reboot")
    time.sleep(8.0)
    if not wait_device(serial, 180.0):
        raise RuntimeError(f"device {serial} did not come back online")
    print(f"[test] waiting {BOOT_WAIT_S:.0f}s for boot ...", flush=True)
    time.sleep(BOOT_WAIT_S)


def install_apk(serial: str, apk: Path) -> None:
    print(f"[test] installing {apk} ...", flush=True)
    r = adb(serial, "install", "-r", str(apk))
    if r.returncode != 0:
        raise RuntimeError(f"install failed: {r.stdout}\n{r.stderr}")


def wake_plugin(serial: str) -> None:
    sys.path.insert(0, str(CLIENT_DIR))
    from scrcpy_common.adb import wait_plugin_sockets

    wait_plugin_sockets(serial, timeout_s=90.0)


def open_camera(serial: str) -> None:
    adb(
        serial,
        "shell",
        "am",
        "start",
        "-n",
        "com.android.camera2/com.android.camera.CameraLauncher",
    )


def close_camera(serial: str) -> None:
    adb(serial, "shell", "input", "keyevent", "KEYCODE_BACK")
    time.sleep(0.4)
    adb(serial, "shell", "input", "keyevent", "KEYCODE_HOME")


def parse_session(lines: list[str], open_idx: int) -> dict[str, int | bool]:
    """Parse one camera open session starting at camera.open line."""
    sent_meta = False
    max_frames = 0
    saw_close = False
    for line in lines[open_idx + 1 :]:
        if "sent codec meta" in line:
            sent_meta = True
        m = re.search(r"sent (\d+) packets / (\d+) frames", line)
        if m:
            max_frames = max(max_frames, int(m.group(2)))
        if "camera.close" in line and "[cam]" in line:
            saw_close = True
        if "[video] stopped" in line and saw_close:
            break
        if "camera.open" in line and "[cam]" in line:
            break
    return {"sent_meta": sent_meta, "max_frames": max_frames, "saw_close": saw_close}


def run_client_once(serial: str, video_source: str) -> tuple[list[str], int]:
  lines: list[str] = []
  lock = threading.Lock()

  proc = subprocess.Popen(
      [sys.executable, "-m", "scrcpy_plugin_client", "--serial", serial, "--video-source", video_source],
      cwd=str(CLIENT_DIR),
      stdout=subprocess.PIPE,
      stderr=subprocess.STDOUT,
      text=True,
  )

  def reader() -> None:
      assert proc.stdout is not None
      for line in proc.stdout:
          line = line.rstrip("\n")
          with lock:
              lines.append(line)
          print(line, flush=True)

  t = reader_thread = threading.Thread(target=reader, daemon=True)
  t.start()

  try:
      # Wait for mux (plugin bootstrap runs before client start in __main__)
      deadline = time.time() + 60.0
      while time.time() < deadline:
          with lock:
              if any("mux connected" in x for x in lines):
                  break
          if proc.poll() is not None:
              with lock:
                  tail = "\n".join(lines[-20:])
              raise RuntimeError(f"client exited before mux connect:\n{tail}")
          time.sleep(0.2)
      else:
          raise RuntimeError("client mux never connected")

      print(f"[test] mux ready — settling {MUX_SETTLE_S:.0f}s ...", flush=True)
      time.sleep(MUX_SETTLE_S)

      for i in range(2):
          print(f"[test] === camera open #{i + 1} ===", flush=True)
          open_camera(serial)
          time.sleep(OPEN_WAIT_S)
          close_camera(serial)
          time.sleep(CLOSE_WAIT_S)

      time.sleep(1.0)
  finally:
      proc.send_signal(signal.SIGINT)
      try:
          proc.wait(timeout=8.0)
      except subprocess.TimeoutExpired:
          proc.kill()
      reader_thread.join(timeout=3.0)

  open_indices = [i for i, ln in enumerate(lines) if "[cam] camera.open" in ln]
  return lines, len(open_indices)


def evaluate(lines: list[str]) -> tuple[bool, str]:
    open_indices = [i for i, ln in enumerate(lines) if "[cam] camera.open" in ln]
    if len(open_indices) < 2:
        return False, f"expected 2 camera.open events, got {len(open_indices)}"

    results = [parse_session(lines, idx) for idx in open_indices[:2]]
    msgs = []
    ok = True
    for i, r in enumerate(results, 1):
        msgs.append(
            f"open#{i}: meta={r['sent_meta']} frames={r['max_frames']} close={r['saw_close']}"
        )
        if not r["sent_meta"]:
            ok = False
        if r["max_frames"] < MIN_FRAMES_PER_OPEN:
            ok = False
    return ok, "; ".join(msgs)


def main() -> int:
    p = argparse.ArgumentParser()
    p.add_argument("--serial", default="emulator-5554")
    p.add_argument("--video-source", default="red")
    p.add_argument("--apk", default=str(CLIENT_DIR.parent / "app/build/outputs/apk/debug/app-debug.apk"))
    p.add_argument("--max-attempts", type=int, default=5)
    p.add_argument("--skip-reboot", action="store_true")
    p.add_argument("--skip-install", action="store_true")
    args = p.parse_args()

    apk = Path(args.apk)
    if not apk.is_file():
        print(f"APK not found: {apk}", file=sys.stderr)
        return 2

    for attempt in range(1, args.max_attempts + 1):
        print(f"\n[test] ===== attempt {attempt}/{args.max_attempts} =====", flush=True)
        if not args.skip_install:
            install_apk(args.serial, apk)
        if not args.skip_reboot:
            reboot_device(args.serial)
        wake_plugin(args.serial)
        time.sleep(3.0)

        lines, n_opens = run_client_once(args.serial, args.video_source)
        ok, summary = evaluate(lines)
        print(f"[test] result: {'PASS' if ok else 'FAIL'} — {summary}", flush=True)
        if ok:
            return 0

    return 1


if __name__ == "__main__":
    raise SystemExit(main())
