#!/usr/bin/env bash
set -euo pipefail
ADB="${ADB:-adb}"
SERIAL="${1:-}"

ADB_ARGS=()
[[ -n "$SERIAL" ]] && ADB_ARGS=(-s "$SERIAL")

echo "Removing legacy GlassMic if present..."
$ADB "${ADB_ARGS[@]}" uninstall io.mo.glassmic 2>/dev/null || true

APK="${APK:-app/build/outputs/apk/debug/app-debug.apk}"
if [[ ! -f "$APK" ]]; then
  echo "APK not found: $APK — run ./gradlew :app:assembleDebug first"
  exit 1
fi

echo "Installing Scrcpy Plugin..."
$ADB "${ADB_ARGS[@]}" install -r "$APK"

echo "Done. Enable io.mo.scrcpy_plugin in LSPosed (scope: android + system) and reboot."
