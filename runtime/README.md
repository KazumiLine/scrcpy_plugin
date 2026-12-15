# Scrcpy Plugin Runtime（實驗性，已擱置）

> **狀態：失敗的 Frida / ptrace 注入實驗版。** 主線已改為 LSPosed（`../scrcpy_plugin/`）。此專案保留供參考，不再積極維護。

Session-based **Root Runtime + scrcpy Extension** — 無 LSPosed / Magisk module。

## Layout

```
runtime/
  src/main/java/...     Control layer (app_process server)
  native/               libagent.so + JNI injector
  agent-bootstrap/      Pine ART hook bootstrap dex
  scripts/
    build.sh            Build jar + native libs → dist/
    push.sh             adb push to /data/local/tmp/scrcpy-plugin/
    run.sh              Start server via app_process
    test_client.sh      Full loop with PC client (../scrcpy_plugin/client)
  dist/                 Build output (gitignored)
```

依賴 `../scrcpy_plugin/core` 共用常數模組。

## Quick start

```bash
# 1. Build
./scripts/build.sh

# 2. Push to emulator
SERIAL=emulator-5554 ./scripts/push.sh

# 3. Start server on device
SERIAL=emulator-5554 ./scripts/run.sh

# 4. PC client (separate terminal)
cd ../scrcpy_plugin/client && python -m scrcpy_plugin_client \
  --serial emulator-5554 --runtime \
  --audio-source tone:440 --video-source red
```

Or one-shot: `./scripts/test_client.sh`

## Server entry

```bash
adb shell CLASSPATH=/data/local/tmp/scrcpy-plugin/scrcpy-plugin-server.jar \
  app_process / io.mo.scrcpy_plugin.runtime.Server demo=true
```

## Architecture (MVP)

| Layer | Component | Status |
|-------|-----------|--------|
| Control | `Server.kt`, SCP2 uplink sockets | ✅ |
| Media | MediaCodec Opus decode, video packet ring | ✅ |
| Instrumentation | `libagent.so`, ptrace attach stub | ❌ 未達預期 |

`demo=true` seeds mic+camera active so the PC client starts uplink without Xposed hooks.
