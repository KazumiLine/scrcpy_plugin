"""ADB forward + TCP helpers shared by uplink / event clients."""

from __future__ import annotations

import os
import shutil
import socket
import subprocess
import time
from typing import Optional


def find_adb() -> str:
    adb = shutil.which("adb")
    if adb:
        return adb
    candidate = "/opt/homebrew/share/android-commandlinetools/platform-tools/adb"
    if os.path.isfile(candidate):
        return candidate
    raise SystemExit("adb not found in PATH")


def adb_forward(serial: str, port: int, socket_name: str) -> None:
    adb = find_adb()
    cmd = [adb, "-s", serial, "forward", f"tcp:{port}", f"localabstract:{socket_name}"]
    print(f"+ {' '.join(cmd)}", flush=True)
    subprocess.check_call(cmd, stdout=subprocess.DEVNULL)


def adb_forward_remove(serial: str, port: int) -> None:
    adb = find_adb()
    cmd = [adb, "-s", serial, "forward", "--remove", f"tcp:{port}"]
    subprocess.run(cmd, check=False, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)


def wake_plugin_service(serial: str) -> None:
    """Best-effort: start plugin process + uplink foreground service."""
    adb = find_adb()
    # Cold boot may leave keyguard up; BootstrapActivity fails to launch otherwise.
    subprocess.run(
        [adb, "-s", serial, "shell", "input", "keyevent", "82"],
        capture_output=True,
        text=True,
    )
    subprocess.run(
        [adb, "-s", serial, "shell", "wm", "dismiss-keyguard"],
        capture_output=True,
        text=True,
    )
    bootstrap = [
        adb,
        "-s",
        serial,
        "shell",
        "am",
        "start",
        "-n",
        "io.mo.scrcpy_plugin/.BootstrapActivity",
    ]
    r1 = subprocess.run(bootstrap, capture_output=True, text=True)
    fgs = [
        adb,
        "-s",
        serial,
        "shell",
        "am",
        "start-foreground-service",
        "-n",
        "io.mo.scrcpy_plugin/.service.UplinkForegroundService",
    ]
    subprocess.run(fgs, capture_output=True, text=True)
    out = (r1.stdout or "") + (r1.stderr or "")
    if r1.returncode != 0 and "Error" in out:
        print(
            "[plugin] bootstrap failed — open LSPosed, enable module, reboot device",
            flush=True,
        )
    else:
        print("[plugin] bootstrap activity started", flush=True)


def wait_plugin_sockets(serial: str, timeout_s: float = 90.0) -> bool:
    """Poll until uplink abstract sockets are listening (LSPosed APK mode)."""
    adb = find_adb()
    wake_plugin_service(serial)
    deadline = time.time() + timeout_s
    while time.time() < deadline:
        if _sockets_ready(serial):
            print("[plugin] uplink sockets ready", flush=True)
            return True
        time.sleep(2.0)
        wake_plugin_service(serial)
    print(f"[plugin] uplink sockets not ready after {timeout_s:.0f}s", flush=True)
    return False


def _sockets_ready(serial: str) -> bool:
    adb = find_adb()
    r = subprocess.run(
        [adb, "-s", serial, "shell", "cat", "/proc/net/unix"],
        capture_output=True,
        text=True,
    )
    out = r.stdout or ""
    return "scrcpy_plugin_uplink" in out and "scrcpy_plugin_video_uplink" in out


def start_runtime_server(
    serial: str,
    remote_dir: str = "/data/local/tmp/scrcpy-plugin",
    demo: bool = True,
) -> None:
    """Start push-and-run runtime server (no LSPosed)."""
    adb = find_adb()
    subprocess.run(
        [adb, "-s", serial, "root"],
        capture_output=True,
        text=True,
    )
    subprocess.run(
        [
            adb,
            "-s",
            serial,
            "shell",
            "pkill -f io.mo.scrcpy_plugin.runtime.Server || true",
        ],
        capture_output=True,
        text=True,
    )
    demo_arg = "demo=true" if demo else "demo=false"
    cmd = (
        f"CLASSPATH={remote_dir}/scrcpy-plugin-server.jar "
        f"app_process / io.mo.scrcpy_plugin.runtime.Server {demo_arg} "
        f"watch=true dir={remote_dir}"
    )
    subprocess.Popen(
        [adb, "-s", serial, "shell", cmd],
        stdout=subprocess.DEVNULL,
        stderr=subprocess.DEVNULL,
    )
    print("[runtime] started app_process server", flush=True)


def wait_runtime_sockets(
    serial: str,
    timeout_s: float = 30.0,
    remote_dir: str = "/data/local/tmp/scrcpy-plugin",
    demo: bool = True,
) -> bool:
    """Poll until runtime server sockets are up; start server if missing."""
    deadline = time.time() + timeout_s
    while time.time() < deadline:
        if _sockets_ready(serial):
            print("[runtime] uplink sockets ready", flush=True)
            return True
        start_runtime_server(serial, remote_dir=remote_dir, demo=demo)
        time.sleep(2.0)
    print(f"[runtime] uplink sockets not ready after {timeout_s:.0f}s", flush=True)
    return False


def connect(port: int, retries: int = 30, timeout: Optional[float] = None) -> socket.socket:
    last: Optional[Exception] = None
    for _ in range(retries):
        try:
            sock = socket.create_connection(("127.0.0.1", port), timeout=2.0)
            sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
            sock.settimeout(timeout)
            return sock
        except OSError as e:
            last = e
            time.sleep(0.25)
    raise OSError(f"cannot connect to 127.0.0.1:{port}: {last}")


def read_exact(sock: socket.socket, n: int) -> bytes:
    buf = bytearray()
    while len(buf) < n:
        chunk = sock.recv(n - len(buf))
        if not chunk:
            raise EOFError("socket closed")
        buf.extend(chunk)
    return bytes(buf)
