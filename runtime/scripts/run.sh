#!/usr/bin/env bash
# Start runtime server on device (scrcpy-style app_process).
set -euo pipefail
SERIAL="${SERIAL:-emulator-5554}"
REMOTE="/data/local/tmp/scrcpy-plugin"
DEMO="${DEMO:-false}"
WATCH="${WATCH:-true}"
INJECT="${INJECT:-true}"

adb -s "$SERIAL" root >/dev/null 2>&1 || true

echo "==> stop previous runtime server"
adb -s "$SERIAL" shell "am force-stop io.mo.scrcpy_plugin 2>/dev/null; true"
# Kill only our server by matching main class (avoid bare pkill app_process).
adb -s "$SERIAL" shell \
  "for pid in \$(pidof -s app_process64 2>/dev/null) \$(pidof -s app_process 2>/dev/null); do
     grep -q io.mo.scrcpy_plugin.runtime.Server /proc/\$pid/cmdline 2>/dev/null && kill \$pid;
   done; true"

echo "==> start server demo=$DEMO watch=$WATCH"
adb -s "$SERIAL" shell "rm -f $REMOTE/server.log"
adb -s "$SERIAL" shell \
  "nohup sh -c 'CLASSPATH=$REMOTE/scrcpy-plugin-server.jar LD_LIBRARY_PATH=$REMOTE /system/bin/app_process64 / io.mo.scrcpy_plugin.runtime.Server demo=$DEMO inject=$INJECT watch=$WATCH dir=$REMOTE' >>$REMOTE/server.log 2>&1 &"

echo "==> wait for uplink sockets"
for i in $(seq 1 30); do
  if adb -s "$SERIAL" shell "cat /proc/net/unix" | grep -q scrcpy_plugin_uplink; then
    echo "OK sockets ready (${i}s)"
    adb -s "$SERIAL" shell "cat /proc/net/unix" | grep scrcpy_plugin || true
    adb -s "$SERIAL" shell "tail -15 $REMOTE/server.log" 2>/dev/null || true
    exit 0
  fi
  sleep 1
done

echo "FAIL: sockets not ready — server.log:"
adb -s "$SERIAL" shell "cat $REMOTE/server.log" 2>/dev/null || true
exit 1
