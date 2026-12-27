# ContextLens — Android 即時聊天語境翻譯引擎

> **專為無法選取文字的 Android 第三方聊天 App 打造的即時語境感知 LLM 翻譯工具。**  
> 採用 **A1 無障礙直讀架構（免截圖、免 OCR）**，僅在記憶體中讀取聊天文字與原氣泡座標，**不上傳任何圖片或語音，只傳送純文字與對話脈絡給自備 LLM**。

### 為什麼先以高口語密度韓文聊天 App 作為驗證基準？
在真實機器翻譯場景中，**高口語密度、多輪短句、頻繁省略主詞、夾雜引用回覆（Reply-to）與網路縮寫的即時通訊**是最容易讓傳統機翻語意反轉與漏梗的壓力測試場景。本專案內建可熱更新的韓文口語詞彙庫（[`shared/glossaries/korean_casual_v1.json`](shared/glossaries/korean_casual_v1.json)）與 **120 條原創 Golden Dataset**，以 K-pop 聊天類 App（如 Dear U bubble）作為首波端到端驗證對象，架構本身可通用於任何第三方聊天或社群 App（WhatsApp、LINE、KakaoTalk、Weverse 等）。

---

## 直接下載 Android APK

- **最新版本（免登入直接下載）**：前往 **[GitHub Releases (Latest)](https://github.com/kenchan1221/contextlens-realtime-ocr-translator/releases/latest)** 下載 `ContextLens-v*-debug.apk`（附 `SHA256SUMS.txt` 校驗碼）。
- **最新開發版建置（CI Artifact）**：前往 **[GitHub Actions — ContextLens CI](https://github.com/kenchan1221/contextlens-realtime-ocr-translator/actions/workflows/ci.yml)** 點選最新一次綠勾建置，於頁面底部下載 `contextlens-debug-apk`。
- **適用系統**：Android 10+（API 29–35）；「綁定 App 免授權自動喚醒」建議 Android 11+。安裝後至 App 內 **設定** 分頁新增自己的 API Key（設定即時自動儲存，支援 DeepSeek / Qwen / Gemini / OpenAI / Anthropic / Kimi / 自訂端點）即可使用。

---

## Android 安裝與「受限設定」排解指南

本 App 透過側載 APK 安裝並使用 Android 官方 **無障礙服務（`AccessibilityService`）** 來實現「**免截圖直讀文字 + 綁定 App 後點通知自動喚醒翻譯、離開自動關閉**」。Android 13–15 會觸發以下兩道系統保護，只需解鎖一次：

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
1. **方法 A（推薦，無需關閉 Play Protect）**：手機連接電腦開啟「USB 偵錯」，透過指令安裝：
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

> **開啟後日常體驗**：在 ContextLens 主頁點 **「綁定 App」** 勾選目標聊天 App 後，即可直接關閉 ContextLens。之後收到通知點進聊天室就會**自動喚醒翻譯**，滑掉或切離聊天 App 時自動停止服務並清除通知；需要「螢幕錄影」時再由懸浮球就地授權即可。

---

## 核心功能與工程架構

| 模組 | 關鍵設計與特色 |
| :--- | :--- |
| **A1 無障礙直讀（免截圖、免 OCR）** | 以 `AccessibilityChatExtractor` 直接解析畫面 `AccessibilityNodeInfo`（~2ms／幀，零截圖耗電、零 OCR 錯字），精準取得聊天室標題、最內層氣泡框、引用回覆卡片、側邊 `HH:mm` 時間、日期分隔線與底部輸入框草稿；自動濾除使用者右側自發訊息與系統雜訊。 |
| **雙管線並行：邊滑邊預翻 ＋ 自動滑動極速收錄** | **一般模式**：滑動瞬間清空覆蓋層不閃爍，背景以 ~140ms 並行預抓時間軸；**慢速閱讀滑動**時自動背景預翻寫入快取（含 `inFlightTranslations` 請求合併，絕不重複呼叫 API），手停 200ms 秒出譯文；**高速甩頁**只收錄不預翻，避免浪費 Token；停留聊天室時亦可即時偵測新跳出的訊息，**免滑動 200ms 內自動貼譯**。<br>**極速純掃描（Burst）與自動滑動／自動尋找未校正**：35ms Producer → 64 幀 Channel → 背景 Room Consumer，支援 `dispatchGesture` **一鍵自動收錄**：啟動時先無慣性滑至聊天室最底端（Phase 1 期間暫停寫入以杜絕下滑順序污染）並重置錨點，再勻速上滑至上次銜接點或聊天室頂端自動停止並轉入背景批次翻譯；「自動尋找未校正」亦可一鍵補齊所有待校正氣泡。 |
| **嚴格模式時間軸引擎（零日期硬猜）** | Room SQLite 本地持久化與獨立分房；以 `adapterRowIndex` + `itemGroupId` 精準排序與配對時間，內建撕裂幀時間倒退防呆、Fractional Indexing (`orderRank`)、同日重複去重（保留同畫面合法連發與 `ㅋㅋㅋ` 純反應詞）；支援藝人間隔多日（1–14 天）在**單調時間戳驗證下自動跨日橋接（`BRIDGE_PROMO`）**，遇到無法驗證的缺口寧可留待校正，絕不硬猜日期。 |
| **1:1 原氣泡貼合覆蓋與防遮擋排版** | 100% 不透明獨立氣泡視窗池（避開 Android 12+ 半透明殘影）；將 `HH:mm` 時間座標作為障礙物傳入 `LayoutSolver`，優先於原氣泡寬度內微調字級維持 1:1 外框、還原左上聊天氣泡尖角與引用卡片樣式；支援點擊偷看原文、雙擊開語氣註解抽屜、可選防誤觸開關。 |
| **溫潤紙感介面、多語系與統一檔案輸出** | **純圖示無文字懸浮球**（暖宣紙底＋墨黑線條＋錄影呼吸朱紅指示燈）與毛玻璃感快捷選單；App 內即時切換 **繁體中文／日本語／English** 與 **跟隨系統／淺色／深色** 主題；螢幕錄影（支援「僅錄原 App」或「含翻譯與懸浮球」雙模式）、聊天室 JSON 與診斷 Log 統一輸出至 **`Download/ContextLens/`**；設定頁清除採勾選確認（預設不刪聊天室紀錄）。 |
| **多供應商加密金鑰庫與一鍵回覆助手** | 支援同時儲存多組加密 API Key 並一鍵切換（DeepSeek / Qwen / Gemini / OpenAI / Anthropic / Kimi / 自訂相容端點）、Room SQLite LRU 快取、複雜度智慧 `ModelRouter`、SSE 串流逐則渲染、**使用者暱稱防誤翻保護**與可熱更新 K-pop／口語詞彙庫（`korean_casual_v1` v1.1.0）；開啟鍵盤自動暫停翻譯，點懸浮球 **「韓文回覆助手」無彈窗一鍵直讀輸入框草稿**、結合聊天室脈絡譯成自然韓文後透過 `ACTION_SET_TEXT` **原地自動填入並同步複製剪貼簿**。 |

---

## 專案結構

- **`android/`** — **主產品：原生 Android App**（Kotlin + Jetpack Compose + Room SQLite + A1 Accessibility 直讀），詳細建置說明見 [`android/README.md`](android/README.md)。
- **`shared/glossaries/`** — 可熱更新的領域詞彙庫與正則標準化規則 JSON。
- **`eval/`** — 120 條原創合成 Golden Dataset（涵蓋 8 大高難度口語／縮寫／引用／反問類別）、離線回歸驗證與連線 Prompt A/B 評估腳本。
- **`app.py` + `bubble_translator/`** — **Windows 桌面測試／驗證入口**（PySide6 + Win32 `PrintWindow` + RapidOCR，搭配 Phone Link，供開發階段本機快速驗證翻譯管線與 Prompt）。
- **`.github/workflows/ci.yml`** — GitHub Actions CI/CD（Python `pytest` + Offline Eval + Android JVM 單元測試 + Debug APK 建置）。

---

## 快速開始（開發者建置）

### 1. Android App（主程式）
```powershell
cd android
.\gradlew.bat testDebugUnitTest assembleDebug --no-daemon
```
安裝 `android/app/build/outputs/apk/debug/app-debug.apk` 後：
1. 在 **設定** 分頁新增一組或多組 API Key（以 `EncryptedSharedPreferences` 本機加密儲存，修改即時自動生效）。
2. 開啟懸浮視窗與無障礙服務權限，回到首頁點擊 **綁定 App** 勾選目標聊天軟體，之後直接打開該聊天 App 即可自動翻譯。

### 2. 自動化測試與 LLM Eval
```powershell
# Android 單元測試（60+ 項）
cd android
.\gradlew.bat testDebugUnitTest --no-daemon

# Python 單元測試與 120 條離線回歸評估（免 API Key）
cd ..
& ".\.venv\Scripts\python.exe" -m pytest -q tests
& ".\.venv\Scripts\python.exe" eval/run_eval.py --mode offline

# 連線 Prompt A/B 評估（需設好 DEEPSEEK_API_KEY）
& ".\.venv\Scripts\python.exe" eval/run_eval.py --mode live --prompt-version v2 --limit 30 --out eval/reports/live_v2.json
& ".\.venv\Scripts\python.exe" eval/run_eval.py --compare eval/reports/live_v1.json eval/reports/live_v2.json
```

### 3. Windows 桌面測試入口（選用，僅供開發驗證）
若想在電腦端透過 Phone Link 快速測試翻譯效果與 Prompt，可啟用內建的桌面測試入口：
```powershell
# 複製 .env.example 為 .env 並填入 API Key；複製 config.example.yaml 為 config.yaml
python -m venv --system-site-packages .venv
& ".\.venv\Scripts\python.exe" -m pip install -r requirements.txt
& ".\.venv\Scripts\python.exe" app.py
```
*(快捷鍵：`Ctrl+Shift+T` 啟用／暫停、`按住 Alt` 透視原文、`Ctrl+Shift+S` 切換覆蓋模式、`Ctrl+Shift+R` 強制重掃)*

---

## 合規與隱私聲明
- 本專案僅使用 Android 官方 `AccessibilityService`、`MediaProjection`（僅於使用者主動錄影時請求）與 Windows `PrintWindow` 等作業系統標準 API，**不會**繞過 `FLAG_SECURE`、DRM 或任何保護機制，亦不讀取密碼欄位或上傳圖片。
- 本倉庫不包含任何付費內容、個人對話截圖或 API 金鑰；使用時請遵守各第三方 App 之服務條款，僅供個人即時閱讀輔助使用。
