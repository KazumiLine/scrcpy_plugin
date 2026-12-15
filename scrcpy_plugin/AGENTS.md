# AGENTS.md

## Project

Scrcpy Plugin — LSPosed virtual microphone **and camera** module for rooted Android devices. Intercepts AudioRecord/AAudio and Camera1/Camera2, filling them from PC uplink (scrcpy-style Opus audio + H.264/H.265 video over ADB abstract sockets). Boots automatically; no local mic, camera, file library, or TTS.

## Code search

**Prefer the `codebase-memory` MCP knowledge graph over grep/ripgrep for structural questions.**

- Who calls X / what does X call → `trace_path`
- Find symbols by name → `search_graph(name_pattern=...)`
- Read a symbol's source → `get_code_snippet(qualified_name=...)`
- Architecture / modules at a glance → `get_architecture`
- Impact of local edits → `detect_changes`

Re-index after changing code (`index_repository`, `fast` mode is fine).

## Build

```bash
./gradlew assembleDebug
```

Output: `app/build/outputs/apk/debug/app-debug.apk`

Requirements: JDK 17, Android SDK API 35, Build-Tools 35.0.0, CMake 4.1.2, NDK 30.0.14904198 (rc1).

**No test suites configured.**

驗證與輔助 APK 為同層平行專案：`../micdetector/`、`../cameradetector/`、`../voicecapturefix/`。

## Module Structure

| Module | Purpose |
|--------|---------|
| `app` | Boot FGS, audio+video uplink servers, Opus decode, NAL fan-out, ContentProviders (no Activity UI) |
| `xposed` | LSPosed hooks (audio + Camera1/2), native AAudio via shadowhook — **arm64-v8a only** |
| `core` | Shared models/constants — **no androidx/Hilt** |
| `client` | Python PC uplink clients (`glassmic_client`, `scrcpy_video_client`) |

平行專案（各自獨立建置，見上層 `../README.md`）：

| 專案 | 用途 |
|------|------|
| `../micdetector` | 音訊驗證 APK |
| `../cameradetector` | 相機驗證 APK |
| `../voicecapturefix` | VoIP 擷取政策修正 LSPosed 模組 |

Dependency flow: `app` → `core`, `app` → `xposed` → `core`.

## Key Architecture

- **Zygote hook**: `ScrcpyPluginXposedModule` hooks `Application.attach`; blocklist in `XposedHookGate.kt`.
- **PCM pipe**: `PcmStreamProvider` + `XposedPcmReader`; per-consumer resampling on hook side.
- **Video NAL pipe**: `VideoStreamProvider` + `XposedVideoReader`; per-process `MediaCodec` decode to Surface/NV21.
- **Audio uplink**: `localabstract:scrcpy_plugin_uplink`, port `27184`, SCP2 mux (Opus + mic events).
- **Video uplink**: `localabstract:scrcpy_plugin_video_uplink`, port `27185`, SCP2 mux (H.264/H.265 + camera events).
- **Event ingest**: `127.0.0.1:27188` TCP from hooked processes → debounce → mux downlink on uplink sockets.
- **Boot**: `BootReceiver` / `Application.onCreate` → `UplinkForegroundService` → auto start audio + video uplink (no Activity UI).
- **Package**: `io.mo.scrcpy_plugin`

## Critical Constraints

- `core` must stay dependency-free (loads in hooked processes).
- `jniLibs.pickFirsts` for shadowhook `.so` duplicates.
- `minSdk = 29`, `targetSdk = 35`, `compileSdk = 35`.

## LSPosed Scope

Enable module with scope `android` and `system`.
