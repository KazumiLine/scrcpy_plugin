# Scrcpy Plugin PC Clients

## 整合 Client（建議）

持續監聽裝置事件，自動開關上行：

| 事件 | 行為 |
|------|------|
| `mic.open` | 開始上傳 Opus 音訊（預設 440 Hz tone） |
| `mic.close` | 停止音訊上行（debounce 0.45s；忽略重複 close） |
| `camera.open` | 開始上傳紅色 H.264 畫面 |
| `camera.close` | 停止視訊上行 |

```bash
cd client
source .venv/bin/activate
python -m scrcpy_plugin_client --serial <device>
python -m scrcpy_plugin_client --serial <device> --audio-source tone:880
```

會自動 `adb forward` 兩個埠：`27184`（麥克風 SCP2 mux）、`27185`（相機 SCP2 mux）。事件與上行合併在同一條 TCP，**不再需要 27187**。
mux 斷線時只暫停上行、保留 session refs；重連後 handshake 的 `status.get` 回覆決定是否恢復（與 iOS 一致）。
上行採用與 iOS 相同的 fire-and-forget pipeline：音訊不丟 Opus 幀，視訊 backlog 超過 8 幀時丟棄舊幀以保持低延遲。
Ctrl+C 結束。事件通道斷線會自動重連。

## 麥克風上行（Opus）

對齊 [scrcpy PR #6439](https://github.com/Genymobile/scrcpy/pull/6439) client-audio：

```
[u32 big-endian size][opus payload]  (重複)
Opus 48 kHz stereo，約 20 ms / frame
```

ADB：`tcp:27184` → `localabstract:scrcpy_plugin_uplink`

```bash
python -m glassmic_client --serial <device> --source tone
python -m glassmic_client --serial <device> --source default
python -m glassmic_client --serial <device> --source file:///path/to/audio.wav
```

## 視訊上行（H.264 / H.265）

對齊 scrcpy 視訊 socket 封包（方向反轉：PC → 裝置）：

1. 12-byte codec meta：`codec_id` + `width` + `height`
2. 重複：12-byte frame header + Annex-B NAL

ADB：`tcp:27185` → `localabstract:scrcpy_plugin_video_uplink`

需系統安裝 **ffmpeg**（`brew install ffmpeg` / `apt install ffmpeg`）。

```bash
# 測試圖案（不需 webcam）
python -m scrcpy_video_client --serial <device> --source pattern:testsrc --codec h264

# 本地影片
python -m scrcpy_video_client --serial <device> --source file:///path/to.mp4 --width 1280 --height 720

# Webcam
python -m scrcpy_video_client --serial <device> --source webcam --codec h264

# H.265
python -m scrcpy_video_client --serial <device> --source pattern:testsrc --codec h265
```

## 裝置事件（開麥／開相機）

事件已合併進 SCP2 上行通道（與 iOS 一致），**無獨立 event client**：

- `tcp:27184` → mic 事件 + Opus 上行
- `tcp:27185` → camera 事件 + H.264 上行

使用整合 client 即可監聽事件（上行僅在 `mic.open` / `camera.open` 時才啟動）：

```bash
python -m scrcpy_plugin_client --serial <device>
```

事件例：`{"v":1,"type":"camera","action":"open","package":"com.android.camera2","ts":...,"api":"Camera2"}`

## 安裝

```bash
cd client
python3 -m venv .venv
source .venv/bin/activate
pip install -r requirements.txt
```

macOS 若 `opuslib` 編譯失敗：

```bash
brew install opus
export DYLD_LIBRARY_PATH="/opt/homebrew/lib:$DYLD_LIBRARY_PATH"
```

紅色視訊上行需要 **PyAV**（`av`，已在 requirements.txt）與系統 ffmpeg 函式庫。

需在 `client/` 目錄執行，或把 `client` 加到 `PYTHONPATH`。
