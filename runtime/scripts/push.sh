#!/usr/bin/env bash
set -euo pipefail
SERIAL="${SERIAL:-emulator-5554}"
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
DIST="$ROOT/dist"
REMOTE="/data/local/tmp/scrcpy-plugin"
MISC="/data/misc/scrcpy-plugin"

if [[ ! -f "$DIST/scrcpy-plugin-server.jar" ]]; then
  echo "dist missing — run scripts/build.sh first"
  exit 1
fi

echo "==> adb -s $SERIAL root"
adb -s "$SERIAL" root >/dev/null 2>&1 || true

echo "==> push to $REMOTE"
adb -s "$SERIAL" shell "mkdir -p $REMOTE"
adb -s "$SERIAL" push "$DIST/scrcpy-plugin-server.jar" "$REMOTE/"
[[ -f "$DIST/libagent.so" ]] && adb -s "$SERIAL" push "$DIST/libagent.so" "$REMOTE/"
[[ -f "$DIST/libshadowhook.so" ]] && adb -s "$SERIAL" push "$DIST/libshadowhook.so" "$REMOTE/"
[[ -f "$DIST/injector" ]] && adb -s "$SERIAL" push "$DIST/injector" "$REMOTE/"
[[ -f "$DIST/probe.dex" ]] && adb -s "$SERIAL" push "$DIST/probe.dex" "$REMOTE/"
[[ -f "$DIST/agent-bootstrap.dex" ]] && adb -s "$SERIAL" push "$DIST/agent-bootstrap.dex" "$REMOTE/"
[[ -f "$DIST/libpine.so" ]] && adb -s "$SERIAL" push "$DIST/libpine.so" "$REMOTE/"
adb -s "$SERIAL" push "$DIST/wrap.sh" "$REMOTE/"
adb -s "$SERIAL" shell "chmod 755 $REMOTE/wrap.sh $REMOTE/injector $REMOTE/*.so 2>/dev/null; \
  chmod 444 $REMOTE/agent-bootstrap.dex $REMOTE/probe.dex 2>/dev/null; \
  chmod 755 $REMOTE/libpine.so 2>/dev/null; \
  chcon u:object_r:shell_exec:s0 $REMOTE/wrap.sh 2>/dev/null; \
  chcon u:object_r:system_file:s0 $REMOTE/libagent.so $REMOTE/libshadowhook.so $REMOTE/libpine.so 2>/dev/null; \
  mkdir -p $REMOTE/opt"

echo "==> deploy agent to $MISC (cameraserver ptrace inject)"
adb -s "$SERIAL" shell "mkdir -p $MISC"
[[ -f "$DIST/libagent.so" ]] && adb -s "$SERIAL" push "$DIST/libagent.so" "$MISC/"
[[ -f "$DIST/libshadowhook.so" ]] && adb -s "$SERIAL" push "$DIST/libshadowhook.so" "$MISC/"
[[ -f "$DIST/injector" ]] && adb -s "$SERIAL" push "$DIST/injector" "$MISC/"
adb -s "$SERIAL" shell "chmod 755 $MISC/injector $MISC/*.so 2>/dev/null; \
  chcon u:object_r:system_lib_file:s0 $MISC/libagent.so $MISC/libshadowhook.so 2>/dev/null; \
  chcon u:object_r:system_data_file:s0 $MISC/injector 2>/dev/null; \
  ls -laZ $REMOTE; ls -laZ $MISC"
