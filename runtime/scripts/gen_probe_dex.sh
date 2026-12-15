#!/usr/bin/env bash
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
PROBE_DIR="$ROOT/native/probe"
OUT="$PROBE_DIR/probe_dex.h"
BUILD="$PROBE_DIR/build"
ANDROID_JAR="${ANDROID_HOME:-$HOME/Library/Android/sdk}/platforms/android-35/android.jar"

mkdir -p "$BUILD"
javac -source 8 -target 8 -bootclasspath "$ANDROID_JAR" -d "$BUILD" "$PROBE_DIR/NativeProbe.java"
rm -rf "$BUILD/dex"
mkdir -p "$BUILD/dex"
D8="${ANDROID_HOME:-$HOME/Library/Android/sdk}/build-tools/35.0.0/d8"
if [[ ! -x "$D8" ]]; then
  D8="$(ls -1 "${ANDROID_HOME:-$HOME/Library/Android/sdk}/build-tools"/*/d8 2>/dev/null | tail -1)"
fi
"$D8" --min-api 29 --output "$BUILD/dex" "$BUILD/io/mo/scrcpy_plugin/agent/NativeProbe.class"
(
  cd "$BUILD/dex"
  xxd -i classes.dex > "$OUT"
)
cp "$BUILD/dex/classes.dex" "$PROBE_DIR/probe.dex"
mkdir -p "$ROOT/dist"
cp "$BUILD/dex/classes.dex" "$ROOT/dist/probe.dex"
echo "==> generated $OUT"
