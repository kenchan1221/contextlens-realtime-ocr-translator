# ContextLens — 跨平台即時螢幕 OCR 與語境感知 LLM 翻譯引擎

> **針對無法選取文字的第三方 App，所設計的跨平台（Android 原生 + Windows 桌面）即時螢幕 OCR 與語境感知 LLM 翻譯引擎。**  
> 嚴格採用作業系統官方唯讀擷取 API，**全程本機記憶體 OCR，不上傳任何圖片或語音，僅傳送純文字與對話脈絡給 LLM**。

### 為什麼先以高口語密度韓文聊天 App 作為驗證基準？
在真實機器翻譯場景中，**高口語密度、多輪短句、頻繁省略主詞、夾雜引用回覆（Reply-to）與網路縮寫的即時通訊（High-slang conversational text）**是最容易造成傳統機翻語意反轉與漏梗的壓力測試場景。本專案因此內建可熱更新的韓文口語詞彙庫（[`shared/glossaries/korean_casual_v1.json`](shared/glossaries/korean_casual_v1.json)）與 **120 條原創 Golden Dataset**，以 K-pop 聊天類 App（如 Dear U bubble）作為首波端到端壓力測試對象，架構本身可通用於任何無法複製文字的第三方聊天或社群 App。

---

## 直接下載 Android APK

- **最新版本（免登入直接下載）**：前往 **[GitHub Releases (Latest)](https://github.com/kenchan1221/contextlens-realtime-ocr-translator/releases/latest)** 下載 `ContextLens-v*-debug.apk`（附 `SHA256SUMS.txt` 校驗碼）。
- **最新開發版建置（CI Artifact）**：前往 **[GitHub Actions — ContextLens CI](https://github.com/kenchan1221/contextlens-realtime-ocr-translator/actions/workflows/ci.yml)** 點選最新一次綠勾建置，於頁面底部下載 `contextlens-debug-apk`。
- **適用系統**：Android 10+（API 29–35）；「綁定 App 免授權自動喚醒」功能需 Android 11+（API 30+）。安裝後至 App 內 **設定** 分頁填入自己的 API Key（支援 DeepSeek / Qwen / Gemini / OpenAI / Kimi / Anthropic / 自訂供應商）即可使用。

---

## Android 安裝與「受限設定」排解指南

由於本 App 採用側載 APK 安裝並使用 Android 官方 **無障礙服務（`AccessibilityService`）** 來實現「**綁定 App 後點通知直接自動喚醒翻譯、不再每次彈出螢幕錄製確認框**」，Android 13–15 系統安全機制會觸發以下兩道保護，請依序解除（只需設定一次）：

<table>
  <tr>
    <td align="center" width="50%">
      <img src="docs/images/play-protect-block.jpg" width="260" alt="Google Play Protect 封鎖側載畫面" /><br/>
      <sub><b>情況 1：安裝 APK 時被 Google Play Protect 封鎖</b></sub>
    </td>
    <td align="center" width="50%">
      <img src="docs/images/restricted-settings.jpg" width="260" alt="Android 受限設定拒絕無障礙權限畫面" /><br/>
      <sub><b>情況 2：開啟無障礙權限時顯示「受限設定」</b></sub>
    </td>
  </tr>
</table>

### 情況 1：安裝 APK 時跳出「為保護裝置，系統已封鎖應用程式」
香港／台灣／新加坡等地區裝置預設開啟 Google Play Protect 防詐騙強化保護，凡是**非由 Play 商店安裝且含無障礙權限的 APK** 都會被擋下。可任選以下方式安裝：
1. **方法 A（推薦，無需關閉 Play Protect）**：手機連接電腦開啟「USB 偵錯」，透過開發者指令安裝：
   ```powershell
   adb install -r ContextLens-debug.apk
   ```
2. **方法 B（免電腦直接安裝）**：
   - 打開 **Google Play 商店 → 右上角頭像 → Play Protect → 右上角齒輪設定**，暫時關閉 **「使用 Play Protect 掃描應用程式」**。
   - 回到檔案管理員安裝 APK（安裝完成後可重新開啟 Play Protect）。
   - *Samsung 裝置若另跳阻擋，請至「設定 → 安全性與隱私權 → 自動封鎖程式（Auto Blocker）」暫時關閉。*

### 情況 2：開啟無障礙服務時跳出「系統已拒絕授予應用程式存取權（受限設定）」
Android 13+ 預設鎖定側載 App 的無障礙開關，請依以下 3 步解鎖：
1. 先至手機 **設定 → 協助工具（無障礙） → 已安裝的應用程式** 點一下 **ContextLens**（觸發如上圖右側的提示彈窗，系統才會顯示解鎖選項）。
2. 接著前往手機 **設定 → 應用程式 → ContextLens（應用程式資訊頁）** → 點右上角 **`⋮`（三個點）** → 選擇 **「允許受限設定」**，以指紋或解鎖密碼確認。
3. 回到 **設定 → 協助工具 → 已安裝的應用程式 → ContextLens**，即可順利開啟開關！

> **開啟後日常體驗**：在 ContextLens 主頁點 **「綁定 App」** 勾選目標聊天 App（如 Bubble、WhatsApp、LINE 等）即可關閉 ContextLens。之後收到通知直接點進去就會**自動喚醒翻譯**，離開 App 自動休眠；需要「極速純掃描」或「螢幕錄影」時，直接點懸浮球即可就地升級權限。

---

## 核心工程架構

| 模組 | 關鍵設計與解決的痛點 |
| :--- | :--- |
| **綁定 App 無障礙自動喚醒** | 以官方 `AccessibilityService` 監聽前景 App 切換與 `TYPE_VIEW_SCROLLED` 原生滑動事件，搭配 Android 11+ `takeScreenshot()` 實現**零彈窗自動喚醒／離開自動休眠**；在無障礙模式下亦可由懸浮球一鍵透過透明代理頁升級 `MediaProjection` 執行錄影或極速純掃描。 |
| **本機視覺偵測與無閃爍原地覆蓋** | Android 端以純 Kotlin BFS 氣泡分割（免塞 OpenCV）搭配 **100% 不透明獨立氣泡視窗池**（避開 Android 12+ `FLAG_NOT_TOUCHABLE` 強制 0.80 半透明殘影）；繪製前即時比對活體畫面亮度指紋（杜絕滑動途中舊座標錯位閃爍）；4 級防重疊排版引擎＋統一單行字級鎖定；本機保留彩色 Emoji 小圖。 |
| **多輪語境與嚴格模式時間軸引擎** | Room SQLite v4 本地持久化；以頂部標題列視覺雜湊快取（0ms）自動分房並隔離不同對話室上下文；以 **局部背景扣除（Excess Edge）日期線偵測 ＋ 跨幀位置與 DP 單調錨點拼接 ＋ Fractional Indexing (`orderRank`) ＋ 日期線／`HH:mm` 批次 OCR** 重建發送順序；支援**極速純掃描（Burst Capture）**、**離線匯入 MP4 影片批次重建**、持續診斷 Log 與設定頁一鍵清除 Log／JSON。 |
| **鍵盤感知雙向回覆助手** | 結合 1px 非搶焦點 `WindowInsets` 探針與 180px 視覺鍵盤偵測；開啟軟鍵盤自動暫停翻譯，點紫色懸浮球懶載入離線中文 ML Kit OCR 讀取輸入框（自動濾除彩色閃爍游標），結合該對話室近期脈絡產出自然韓文回覆並一鍵自動複製。 |
| **多供應商 LLM 路由與自動化 Eval CI** | 支援多組加密 API 金鑰切換（DeepSeek / Qwen / Gemini / OpenAI / Kimi / Anthropic / 自訂）、Room SQLite LRU 雜湊快取、複雜度智慧 `ModelRouter`、靜態 System Prompt、SSE 串流逐則渲染、可熱更新 JSON 詞彙庫；GitHub Actions CI 自動執行 Python／Android 單元測試、120 條離線回歸 Eval 與 Debug APK 編譯。 |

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
- 本專案僅使用 Android `AccessibilityService`（前景偵測與官方 `takeScreenshot()`）、`MediaProjection` 與 Windows `PrintWindow` 等作業系統官方標準 API，**不會**繞過 `FLAG_SECURE`、DRM 或任何截圖／錄影保護機制，亦不讀取密碼欄位或上傳圖片。
- 本倉庫不包含任何付費內容、個人對話截圖或 API 金鑰；使用時請遵守各第三方 App 之服務條款，僅供個人即時閱讀輔助使用。
