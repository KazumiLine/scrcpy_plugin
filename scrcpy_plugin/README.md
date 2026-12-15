# Scrcpy Plugin

精簡版 LSPosed 模組：**PC→裝置麥克風與虛擬相機上行**，開機自動運行。不使用本地麥克風、相機、音檔庫或 TTS。

- **包名**: `io.mo.scrcpy_plugin`
- **音訊 Socket**: `localabstract:scrcpy_plugin_uplink`（TCP `27184`）
- **視訊 Socket**: `localabstract:scrcpy_plugin_video_uplink`（TCP `27185`）

## 建置

```bash
./gradlew assembleDebug
# 主模組 APK: app/build/outputs/apk/debug/app-debug.apk
```

驗證 APK 為同層平行專案，各自建置：

```bash
cd ../micdetector && ./gradlew assembleDebug
cd ../cameradetector && ./gradlew assembleDebug
cd ../voicecapturefix && ./gradlew assembleDebug
```

## 安裝

```bash
./install.sh [serial]
# 或手動:
adb uninstall io.mo.glassmic 2>/dev/null || true
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

LSPosed scope：**android** + **system**（zygote 級 hook），啟用後重啟。

## 使用

1. 重啟裝置 → 前台服務自動啟動並監聽音訊/視訊 uplink
2. PC 端音訊：

```bash
cd client && source .venv/bin/activate
export DYLD_LIBRARY_PATH="/opt/homebrew/lib:$DYLD_LIBRARY_PATH"
python -m glassmic_client --serial <device> --source tone
```

3. PC 端視訊（需系統 `ffmpeg`）：

```bash
python -m scrcpy_video_client --serial <device> --source pattern:testsrc --codec h264
# 或檔案 / webcam:
# python -m scrcpy_video_client --serial <device> --source file:///path/to.mp4
# python -m scrcpy_video_client --serial <device> --source webcam
```

4. （可選）安裝 `micdetector` / `cameradetector` 驗證注入。

## 架構

| 模組 | 用途 |
|------|------|
| `core` | 常數、SourceType、ComfortNoise、視訊封包協議 |
| `xposed` | AudioRecord / AAudio + Camera1/Camera2 hook（arm64-v8a） |
| `app` | Opus/視訊上行、LocalServerSocket、PCM/NAL 廣播、開機自啟 FGS |
| `client` | Python uplink client（音訊 Opus / 視訊 H.264·H.265） |

驗證與輔助模組見上層平行專案：`micdetector`、`cameradetector`、`voicecapturefix`。

### 視訊協議（scrcpy 風格，方向反轉）

1. 12-byte codec meta：`codec_id` + `width` + `height`
2. 重複 media packet：12-byte frame header + Annex-B NAL

### 已知限制

- MediaRecorder 通用錄影路徑不保證
- 第一版建議 PC 編碼解析度接近 App 預覽尺寸
- CameraX 多數走 Camera2，間接受益；未單獨 hook

## License

GPL-3.0 — see [LICENSE](LICENSE).
