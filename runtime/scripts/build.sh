#!/usr/bin/env bash
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"

echo "==> Gradle: server jar + libagent"
chmod +x "$ROOT/scripts/gen_probe_dex.sh"
"$ROOT/scripts/gen_probe_dex.sh"
./gradlew assembleServerJar assembleRelease :agent-bootstrap:assembleBootstrapDex -q

JAR="$ROOT/build/outputs/server/scrcpy-plugin-server.jar"
OUT="$ROOT/dist"
ABI="$(adb -s "${SERIAL:-emulator-5554}" shell getprop ro.product.cpu.abi 2>/dev/null | tr -d '\r' || echo arm64-v8a)"

mkdir -p "$OUT"
cp "$JAR" "$OUT/scrcpy-plugin-server.jar"

cp "$ROOT/scripts/wrap.sh" "$OUT/wrap.sh"
chmod +x "$OUT/wrap.sh"
BOOTSTRAP="$ROOT/agent-bootstrap/build/outputs/bootstrap/agent-bootstrap.dex"
if [[ -f "$BOOTSTRAP" ]]; then
  cp "$BOOTSTRAP" "$OUT/agent-bootstrap.dex"
  echo "  copied agent-bootstrap.dex"
fi
mkdir -p "$OUT/opt"

for lib in libagent.so libshadowhook.so; do
  SRC="$ROOT/build/intermediates/stripped_native_libs/release/stripReleaseDebugSymbols/out/lib/$ABI/$lib"
  if [[ ! -f "$SRC" ]]; then
    SRC="$ROOT/build/intermediates/merged_native_libs/release/mergeReleaseNativeLibs/out/lib/$ABI/$lib"
  fi
  if [[ -f "$SRC" ]]; then
    cp "$SRC" "$OUT/$lib"
    echo "  copied $lib ($ABI)"
  else
    echo "  warn: missing $lib for $ABI"
  fi
done

INJECTOR=""
for candidate in \
  "$ROOT/build/intermediates/cxx"/*/obj/$ABI/injector \
  "$ROOT/build/intermediates/cmake/release/obj/$ABI/injector"; do
  if [[ -f $candidate ]]; then
    INJECTOR=$candidate
    break
  fi
done
if [[ -z "$INJECTOR" ]]; then
  INJECTOR=$(find "$ROOT/build" -name injector -type f 2>/dev/null | head -1)
fi
if [[ -n "$INJECTOR" && -f "$INJECTOR" ]]; then
  cp "$INJECTOR" "$OUT/injector"
  chmod +x "$OUT/injector"
  echo "  copied injector ($ABI)"
else
  echo "  warn: missing injector binary for $ABI"
fi

echo "==> dist/"
ls -la "$OUT"
