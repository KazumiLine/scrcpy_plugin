#!/usr/bin/env bash
# Build, push, run runtime server, then start PC client in demo mode.
set -euo pipefail
SERIAL="${SERIAL:-emulator-5554}"
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
CLIENT="$ROOT/../scrcpy_plugin/client"

export SERIAL
"$ROOT/scripts/build.sh"
"$ROOT/scripts/push.sh"
"$ROOT/scripts/run.sh"

echo "==> PC client (runtime mode, tone + red pattern)"
cd "$CLIENT"
if [[ -d .venv ]]; then source .venv/bin/activate; fi
python -m scrcpy_plugin_client --serial "$SERIAL" --runtime \
  --audio-source tone:440 --video-source red
