# ContextLens Android（原生 Kotlin 版）

針對**無法選取文字的第三方 App** 所設計的原生 Android（API 29–35）**即時螢幕 OCR 與語境感知 LLM 翻譯引擎**（以高口語密度韓文聊天 App 作為首波壓力測試基準）。

> **合規與隱私說明**：翻譯擷取使用 Android 官方 `MediaProjection` API，畫面只留在記憶體，不寫入相簿、不錄製／上傳語音、不上傳任何圖片；僅將本機 ML Kit OCR 辨識出的純文字送往你自行設定的 DeepSeek API（預設 `https://api.deepseek.com`）。懸浮球功能表的 **錄影** 是使用者主動開始的本機螢幕錄影（無聲音），結束後存到「影片 / ContextLens」，不會上傳。**不會**繞過 `FLAG_SECURE` 或隱藏系統錄影回呼（Android 15+ 若目標 App 註冊了 `addScreenRecordingCallback`，系統仍會如實通知）。

## 4 大核心架構

1. **Artist 自動分房、多輪滑動視窗與嚴格模式時間軸校正（Room SQLite v4）**：
   - 自動讀取聊天室頂部置中標題列（搭配視覺雜湊快取 0ms 跳過重複 OCR，並去除顏文字／符號抖動），為每位 Artist 建立獨立聊天室與隔離上下文（支援 **改名、合併聊天室＋別名記憶、刪除**；`MIGRATION_3_4` 只新增可空的日期上限欄位，不回填舊紀錄）。
   - **嚴格模式排序**：日期線只確認下方同日訊息，上方待校正批次的 `pendingBeforeDate` 只表示「早於這天」，不假定是昨天。跨頁須有能確定日期的正式紀錄重疊；單靠短句或重複笑聲不會轉正。相鄰畫面依位置與文字逐一對應，保留同畫面順序和獨立重複氣泡，矛盾的時間可留空。
   - **自動校正＋多選一鍵校正**：補讀日期線會先拆開跨界批次，只將有可靠重疊且符合日期限制的部分自動歸位。其餘留在 `pendingBatchId` 待校正批次，點聊天室頂部琥珀色橫幅開啟 **Bottom Sheet**，可單批或多選 **`今天`／`昨天`／`選日期`／`刪除`** 手動校正。
   - **極速純掃描與背景批次翻譯（Producer–Consumer 管線）**：點通知欄 **`純掃描`**（或雙擊懸浮球）切換至綠色純記錄模式，每 `240ms` 只做本機離線 OCR（不打 API，5～8 秒即可滑完百則長對話）；撞到上次已保存正式錨點時震動提示 **`✓`**，結束後於背景以 **18 則／批** 自動翻譯並寫入 SQLite 快取。
   - **「紀錄」分頁兩層介面與 JSON 匯出**：先顯示對話室列表（首字圓形頭像、最後譯文預覽、時間、`待校正` 徽章與正式則數），點入後預設**由舊到新並自動捲到最底**（右上角可一鍵切換由新到舊），並支援一鍵自動儲存 UTF-8 `.json` 檔至 `Download/ContextLens/`。
2. **可熱更新領域詞彙庫與正則預處理**：內建 `korean_casual_v1.json`，支援 **匯入 JSON 檔**、**HTTPS 網址熱更新**、**匯出分享**與**線上增刪詞彙**；送入 LLM 前先壓縮連打笑聲／標點並標準化撒嬌尾音與連音，同時保留 `tone_cues` 不失語氣。
3. **本地 Hash 快取與智慧 Model Routing**：
   - `translation_cache`（Room SQLite，LRU 1,500 筆）依「詞彙庫指紋 + 標準化文字 + 引用文字」快取，避免重複計費。
   - `ModelRouter` 依字數、引用鏈、詞彙密度、成語／方言／反問線索與長無空格字串，自動路由至 **Lite**／**Standard**／**Strong**（預設皆為 `deepseek-flash`、`reasoning_effort=none`，Strong 可於設定改為 `low`/`high` 或 `deepseek-v4-pro`），並搭配靜態 System Prompt KV 快取與 SSE 串流 JSON Output（`response_format={"type":"json_object"}`）。
4. **4 級防重疊覆蓋層、自動監控與鍵盤回覆助手**：
   - 純 Kotlin 氣泡偵測（免塞 OpenCV）、本機保留彩色 emoji 小圖、自動略過語音訊息（如 `0:04`）與貼圖；**單一自動模式**，畫面停止滑動後自動偵測並覆蓋翻譯，滑動時自動收起。
   - 偵測到系統軟鍵盤開啟時，自動暫停翻譯並收起覆蓋，懸浮球切換為紫色 **`韓`**；點一下會用本機離線中文 ML Kit OCR 讀取輸入框文字，並帶入近期對話脈絡與詞彙庫呼叫 DeepSeek，產出**禮貌敬語**與**親切半語**兩種自然韓文回覆供一鍵複製貼上。
   - 頂部常駐通知提供 **`暫停／開啟`** 與 **`結束`** 按鈕（暫停後免重新授權螢幕投放）。
   - 點懸浮球功能表的 **錄影** 會共用原本的 VirtualDisplay，以 H.264 錄下目前畫面（不含麥克風，支援邊翻譯／邊純掃描同時錄影，完全相容 Android 14/15），再點 **停止錄影** 後寫入 `Movies/ContextLens/`。

## 安裝到 Android 手機（如 Samsung Galaxy S24 Ultra）

### 方式 A：直接下載預編譯 APK（最快）
- 前往 **[GitHub Releases (Latest)](https://github.com/kenchan1221/contextlens-realtime-ocr-translator/releases/latest)** 直接下載 `ContextLens-v*-debug.apk` 到手機點開安裝（若 Samsung「自動封鎖程式 Auto Blocker」開啟，請先於 *設定 → 安全性與隱私權 → 自動封鎖程式* 暫時關閉）。

### 方式 B：從原始碼自行編譯
```powershell
$env:JAVA_HOME = "C:\Program Files\Android\Android Studio\jbr"
cd android
.\gradlew.bat testDebugUnitTest assembleDebug --no-daemon
```
產出位於：`android\app\build\outputs\apk\debug\app-debug.apk`，可透過 ADB 安裝：
```powershell
& "$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe" install -r android\app\build\outputs\apk\debug\app-debug.apk
```

### 3. 首次使用
1. 打開 **ContextLens** → **設定** 分頁 → 填入 `DEEPSEEK_API_KEY`（以 `EncryptedSharedPreferences` 加密儲存於本機，預設模型三層皆為 `deepseek-flash`）與你的暱稱 → **儲存設定**。
2. 切回 **主頁** → 授權「顯示在其他應用程式上層」與「通知權限」（顯示頂部暫停／結束按鈕）→ 點 **啟動自動翻譯** → 系統跳出投影確認時選 **「整個螢幕」→ 開始**。
3. 切到想翻譯的聊天 App 即會自動翻譯（點紫色 **`韓`** 懸浮球可在開啟鍵盤時依上下文將輸入翻成韓文；雙擊懸浮球可展開註解卡片與「回覆翻韓」備用入口）。
