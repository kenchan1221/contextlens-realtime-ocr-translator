# ContextLens — 跨平台即時螢幕 OCR 與語境感知 LLM 翻譯引擎

> **針對無法選取文字的第三方 App，所設計的跨平台（Android 原生 + Windows 桌面）即時螢幕 OCR 與語境感知 LLM 翻譯引擎。**  
> 嚴格採用作業系統官方唯讀擷取 API，**全程本機記憶體 OCR，不上傳任何圖片或語音，僅傳送純文字與對話脈絡給 LLM**。

### 為什麼先以高口語密度韓文聊天 App 作為驗證基準？
在真實機器翻譯場景中，**高口語密度、多輪短句、頻繁省略主詞、夾雜引用回覆（Reply-to）與網路縮寫的即時通訊（High-slang conversational text）**是最容易造成傳統機翻語意反轉與漏梗的壓力測試場景。本專案因此內建可熱更新的韓文口語詞彙庫（[`shared/glossaries/korean_casual_v1.json`](shared/glossaries/korean_casual_v1.json)）與 **120 條原創 Golden Dataset**，以 K-pop 聊天類 App（如 Dear U bubble）作為首波端到端壓力測試對象，架構本身可通用於任何無法複製文字的第三方聊天或社群 App。

---

## 直接下載 Android APK

- **最新版本（免登入直接下載）**：前往 **[GitHub Releases (Latest)](https://github.com/kenchan1221/contextlens-realtime-ocr-translator/releases/latest)** 下載 `ContextLens-v*-debug.apk`（附 `SHA256SUMS.txt` 校驗碼）。
- **最新開發版建置（CI Artifact）**：前往 **[GitHub Actions — ContextLens CI](https://github.com/kenchan1221/contextlens-realtime-ocr-translator/actions/workflows/ci.yml)** 點選最新一次綠勾建置，於頁面底部下載 `contextlens-debug-apk`。
- **安裝提醒**：Android 10+（API 29–35）適用；於手機點開 APK 安裝時需允許「安裝未知應用程式」（Samsung 裝置若開啟「自動封鎖程式 Auto Blocker」需暫時關閉）。安裝後至 App 內 **設定** 分頁填入自己的 `DEEPSEEK_API_KEY` 即可使用。

---

## 核心工程架構

| 模組 | 關鍵設計與解決的痛點 |
| :--- | :--- |
| **本機視覺偵測與無閃爍原地覆蓋** | Android 端以純 Kotlin BFS 氣泡分割（免塞 OpenCV）搭配 **100% 不透明獨立氣泡視窗池**（避開 Android 12+ `FLAG_NOT_TOUCHABLE` 強制 0.80 半透明殘影）；4 級防重疊排版引擎（向右借寬 → 溫和縮字 → 避障間距 → 溢位標記）；本機保留彩色 Emoji 小圖。 |
| **多輪語境與嚴格模式時間軸引擎** | Room SQLite v4 本地持久化；以頂部標題列視覺雜湊快取（0ms）自動分房並隔離不同對話室上下文；以 **跨幀位置與 DP 單調錨點拼接 ＋ Fractional Indexing (`orderRank`) ＋ 日期線／`HH:mm` 批次 OCR** 重建發送順序。日期線上方只記錄日期上限，無法確定日期的訊息留在 `pendingBatchId` 待校正批次（有可靠重疊時分段歸位，或於 Bottom Sheet 多選一鍵校正）；內建 **極速純掃描（Burst Capture）＋ 銜接震動煞車 ＋ 背景每 18 則大包裝批次翻譯**，並支援自動匯出 JSON 至 `Download/ContextLens/`。 |
| **鍵盤感知雙向回覆助手** | 結合 1px 非搶焦點 `WindowInsets` 探針與 180px 視覺鍵盤偵測；開啟軟鍵盤自動暫停翻譯，點紫色懸浮球懶載入離線中文 ML Kit OCR 讀取輸入框（自動濾除彩色閃爍游標），結合該對話室近期脈絡產出「禮貌敬語／親切半語」供一鍵複製貼上。 |
| **延遲／成本優化與自動化 Eval CI** | Room SQLite LRU 雜湊快取、複雜度智慧 `ModelRouter`、靜態 System Prompt（最大化 DeepSeek KV Prefix Cache）、SSE 串流逐則渲染、批次拼圖 OCR、可熱更新 JSON 詞彙庫＋正則語氣標準化；GitHub Actions CI 自動執行 Python／Android 單元測試、120 條離線回歸 Eval 與 Debug APK 編譯。 |

---

## 專案結構

- **`android/`** — 原生 Android App（Kotlin + Jetpack Compose + Room v3 + ML Kit 離線韓／中文 OCR），詳細建置與安裝說明見 [`android/README.md`](android/README.md)。
- **`app.py` + `bubble_translator/`** — Windows 桌面層唯讀覆蓋版（PySide6 + Win32 `PrintWindow` + RapidOCR PP-OCRv5 韓文 ONNX），搭配 Microsoft Phone Link 使用。
- **`shared/glossaries/`** — 跨平台共用、可熱更新的領域詞彙庫與正則標準化規則 JSON。
- **`eval/`** — 120 條原創合成 Golden Dataset（涵蓋 8 大高難度口語／縮寫／引用／反問類別）、離線回歸驗證與連線 Prompt A/B 評估腳本。
- **`.github/workflows/ci.yml`** — GitHub Actions CI/CD（Python `pytest` + Offline Eval + Android JVM 單元測試 + Debug APK 建置，支援手動觸發 Live DeepSeek Eval）。

---

## 快速開始

### 1. Android 原生版（推薦）
```powershell
cd android
.\gradlew.bat testDebugUnitTest assembleDebug --no-daemon
```
安裝 `android/app/build/outputs/apk/debug/app-debug.apk` 後，在 App 的 **設定** 分頁填入 `DEEPSEEK_API_KEY`（以 `EncryptedSharedPreferences` 本機加密儲存，預設模型為 `deepseek-flash`），授權懸浮視窗與通知權限即可啟動。完整說明見 [`android/README.md`](android/README.md)。

### 2. Windows 桌面版（Phone Link 投影覆蓋）
1. 複製範例設定檔並填入環境變數：
   - 將 [`.env.example`](.env.example) 複製為 `.env`，填入 `DEEPSEEK_API_KEY=...`
   - 將 [`config.example.yaml`](config.example.yaml) 複製為 `config.yaml`（可自訂模型、熱鍵與顯示模式；`config.yaml` 已列入 `.gitignore`）
   - （選填）編輯 [`profiles/default.yaml`](profiles/default.yaml) 設定個人暱稱與詞彙表
2. 安裝依賴並啟動：
   ```powershell
   python -m venv --system-site-packages .venv
   & ".\.venv\Scripts\python.exe" -m pip install -r requirements.txt
   & ".\.venv\Scripts\python.exe" app.py
   ```
   *(或直接雙擊 [`run.bat`](run.bat) 常駐於右下角系統匣)*

| Windows 快捷鍵 | 功能 |
| :--- | :--- |
| **`Ctrl + Shift + T`** | 啟用／暫停翻譯覆蓋 |
| **`按住 Alt`** | 暫時淡化覆蓋層，對照原文 |
| **`Ctrl + Shift + S`** | 切換模式：原地覆蓋 → 混合（覆蓋＋側欄）→ 伴隨側欄 |
| **`Ctrl + Shift + R`** | 強制重新掃描目前畫面 |

### 3. 自動化測試與 LLM Eval
```powershell
# Python 單元測試
& ".\.venv\Scripts\python.exe" -m pytest -q tests

# 120 條離線回歸評估（免 API Key，CI 每次 push 自動執行）
& ".\.venv\Scripts\python.exe" eval/run_eval.py --mode offline

# 連線 Prompt A/B 評估（需設好 DEEPSEEK_API_KEY）
& ".\.venv\Scripts\python.exe" eval/run_eval.py --mode live --prompt-version v2 --limit 30 --out eval/reports/live_v2.json
& ".\.venv\Scripts\python.exe" eval/run_eval.py --compare eval/reports/live_v1.json eval/reports/live_v2.json
```

---

## 合規與隱私聲明
- 本專案僅使用 Android `MediaProjection` 與 Windows `PrintWindow` 等作業系統官方標準 API，**不會**繞過 `FLAG_SECURE`、DRM 或任何截圖／錄影保護機制。
- 本倉庫不包含任何付費內容、個人截圖或 API 金鑰；使用時請遵守各第三方 App 之服務條款，僅供個人即時閱讀輔助使用。
