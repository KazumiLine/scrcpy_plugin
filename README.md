# Scrcpy Plugin 工作區

五個平行專案，各自獨立建置：

| 資料夾 | 套件名 | 版本 | 用途 |
|--------|--------|------|------|
| [`scrcpy_plugin/`](scrcpy_plugin/) | `io.mo.scrcpy_plugin` | 1.0.1 (versionCode 2) | 主模組：LSPosed 虛擬麥克風 + 相機，PC uplink（模組 `app`、`xposed`、`core`、`client`） |
| [`micdetector/`](micdetector/) | `io.mo.glassmic.micdetector` | 1.0 | 音訊注入驗證 APK |
| [`cameradetector/`](cameradetector/) | `io.mo.scrcpy_plugin.cameradetector` | 1.0 | 相機注入驗證 APK |
| [`voicecapturefix/`](voicecapturefix/) | `io.mo.voicecapturefix` | 1.1.0 (versionCode 2) | LSPosed 模組：修正 VoIP 音訊擷取政策（scrcpy audio_forward） |
| [`runtime/`](runtime/) | `io.mo.scrcpy_plugin.runtime` | — | **已擱置** — Frida/ptrace 注入實驗版（失敗，保留參考） |

## 版本說明

此處的 `scrcpy_plugin` 原始碼比模擬器上已安裝的 scrcpy_plugin 1.0.1 版本稍新：2026-08-06 之後又加入了一批相機相關修改（例如 `CameraInjectionSession`、`GlFrameCompositor`）。版本號仍為 1.0.1 (vc2)。

## 建置

各專案目錄內分別執行：

```bash
cd scrcpy_plugin && ./gradlew assembleDebug
cd micdetector && ./gradlew assembleDebug
cd cameradetector && ./gradlew assembleDebug
cd voicecapturefix && ./gradlew assembleDebug
cd runtime && ./scripts/build.sh   # 實驗性，非主線
```

主模組 APK 輸出：`scrcpy_plugin/app/build/outputs/apk/debug/app-debug.apk`

PC 端 Python client 在 `scrcpy_plugin/client/`（見該目錄 README）。

## 需求

JDK 17+、Android SDK API 35、Build-Tools 35.0.0。主模組與 runtime 另需 CMake、NDK。

若 `gradle.properties` 內的 `org.gradle.java.installations.paths` 指向 macOS Android Studio 的 JBR 路徑，在其他平台請自行調整或移除。

詳見各子專案的 `README.md` / `AGENTS.md`。

## License

`scrcpy_plugin/` 附有 GPL-3.0 `LICENSE`。
