package com.contextlens.translator.service

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.text.InputType
import android.util.DisplayMetrics
import android.util.TypedValue
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.contextlens.translator.ContextLensApp
import com.contextlens.translator.MainActivity
import com.contextlens.translator.data.BoxRect
import com.contextlens.translator.data.ContextTurn
import com.contextlens.translator.data.DetectedBubble
import com.contextlens.translator.data.OverlayDisplayMode
import com.contextlens.translator.data.OverlaySnapshot
import com.contextlens.translator.data.PlacedBubble
import com.contextlens.translator.data.ReplySuggestion
import com.contextlens.translator.layout.LayoutSolver
import com.contextlens.translator.layout.TextMeasurer
import com.contextlens.translator.net.DeepSeekApiException
import com.contextlens.translator.nlp.ScrollDirection
import com.contextlens.translator.vision.BubbleDetector
import com.contextlens.translator.vision.KeyboardState
import com.contextlens.translator.vision.KoreanOcrEngine
import com.contextlens.translator.vision.UnmaskedDiffTracker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Standard Android Foreground Service (mediaProjection) for in-memory screen capture and
 * per-bubble 100%-opaque overlay windows.
 *
 * Uses one tightly-sized TYPE_APPLICATION_OVERLAY window per translated bubble (WITHOUT
 * FLAG_NOT_TOUCHABLE) so Android 12+ / Samsung One UI renders at full alpha = 1.0 (zero
 * Korean bleed-through) while leaving the rest of the screen completely uncovered for native
 * scrolling and taps — using only sanctioned Android APIs with zero security bypasses.
 */
class TranslatorOverlayService : Service() {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private lateinit var app: ContextLensApp
    private lateinit var windowManager: WindowManager
    private lateinit var ocrEngine: KoreanOcrEngine
    private val textMeasurer: TextMeasurer = PaintTextMeasurer()
    private val diffTracker = UnmaskedDiffTracker()

    private var imageThread: HandlerThread? = null
    private var imageHandler: Handler? = null
    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null

    private var screenW = 1080
    private var screenH = 2340
    private var screenDpi = 420
    private var captureW = 720
    private var captureH = 1560

    private var pillPool: BubbleWindowPool? = null
    private var imeProbeView: View? = null
    @Volatile
    private var osImeTopScreenY = -1
    private var bubbleView: View? = null
    private var bubbleBg: GradientDrawable? = null
    private var bubbleLabel: TextView? = null
    private var bubbleParams: WindowManager.LayoutParams? = null
    private var notesView: View? = null
    private var notesListContainer: LinearLayout? = null
    private var notesStatusView: TextView? = null
    private var replyCardView: View? = null
    private var replyCardParams: WindowManager.LayoutParams? = null
    private var replyDraftInput: EditText? = null
    private var replyStatusView: TextView? = null
    private var replyListContainer: LinearLayout? = null
    private var replyScrollView: ScrollView? = null
    private var replyCardFocusable = false

    private var scanJob: Job? = null
    private var autoLoopJob: Job? = null
    private var replyJob: Job? = null
    private var lastPlaced: List<PlacedBubble> = emptyList()
    private var lastScreenContext: List<ContextTurn> = emptyList()
    private var lastRoi: BoxRect = BoxRect(0, 150, 720, 1200)
    private var lastDetectedSig: List<Pair<String, BoxRect>> = emptyList()
    private var lastSettingsFp: String = ""
    private var lastInputBarCrop: Bitmap? = null
    private var lastInputBarRect: BoxRect? = null
    private var lastKeyboardTopY = -1
    private var isPaused = false
    private var isKeyboardOpen = false
    private var keyboardClosedStreak = 0
    private var overlayHiddenByUser = false
    private var notesVisible = false
    private var replyCardVisible = false
    private var isScanning = false
    private var isTranslatingReply = false
    private var lastAutoChangeMs = 0L
    private var autoPendingScan = false
    private var cumulativeScrollDy = 0

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            mainHandler.post {
                _state.update { it.copy(statusText = "螢幕擷取已停止") }
                stopSelf()
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        app = application as ContextLensApp
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        ocrEngine = KoreanOcrEngine()
        ensureNotificationChannel()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_TOGGLE_PAUSE -> {
                setPaused(!isPaused)
                return START_STICKY
            }
            ACTION_RESCAN -> {
                if (isPaused) setPaused(false)
                overlayHiddenByUser = false
                if (!isKeyboardOpen) triggerScan(isAuto = false)
                return START_STICKY
            }
            ACTION_RELOAD_SETTINGS -> {
                applySettings()
                refreshNotification()
                return START_STICKY
            }
            ACTION_START -> {
                if (!Settings.canDrawOverlays(this)) {
                    _state.update { it.copy(isRunning = false, statusText = "缺少懸浮視窗權限") }
                    stopSelf()
                    return START_NOT_STICKY
                }
                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
                val resultData: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(EXTRA_RESULT_DATA)
                }
                if (resultCode != Activity.RESULT_OK || resultData == null) {
                    stopSelf()
                    return START_NOT_STICKY
                }

                isPaused = false
                isKeyboardOpen = false
                keyboardClosedStreak = 0
                overlayHiddenByUser = false
                lastInputBarRect = null
                lastKeyboardTopY = -1
                osImeTopScreenY = -1
                cumulativeScrollDy = 0
                app.coordinator.resetScrollAnchor()
                recycleInputBarCrop()

                // Android 14+ requires startForeground(MEDIA_PROJECTION) BEFORE getMediaProjection
                ServiceCompat.startForeground(
                    this,
                    NOTIF_ID,
                    buildNotification(),
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                    } else {
                        0
                    },
                )
                startProjection(resultCode, resultData)
                attachOverlayViews()
                updatePillAppearance()
                applySettings()
                val s = app.settingsStore.load()
                _state.update {
                    it.copy(
                        isRunning = true,
                        isPaused = false,
                        isKeyboardOpen = false,
                        statusText = "自動監控中",
                        displayMode = s.displayMode,
                    )
                }
                return START_STICKY
            }
        }
        return START_NOT_STICKY
    }

    private fun startProjection(resultCode: Int, data: Intent) {
        teardownProjection()
        updateDisplayMetrics()
        val mgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val proj = mgr.getMediaProjection(resultCode, data) ?: run {
            stopSelf(); return
        }
        mediaProjection = proj

        val thread = HandlerThread("contextlens-capture").apply { start() }
        imageThread = thread
        val handler = Handler(thread.looper)
        imageHandler = handler

        // Android 14+ requires registering callback BEFORE createVirtualDisplay
        proj.registerCallback(projectionCallback, mainHandler)

        val reader = ImageReader.newInstance(captureW, captureH, PixelFormat.RGBA_8888, 2)
        imageReader = reader
        virtualDisplay = proj.createVirtualDisplay(
            "ContextLensCapture",
            captureW,
            captureH,
            screenDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader.surface,
            null,
            handler,
        )
    }

    private fun updateDisplayMetrics() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = windowManager.maximumWindowMetrics.bounds
            screenW = bounds.width()
            screenH = bounds.height()
            screenDpi = resources.configuration.densityDpi
        } else {
            val dm = DisplayMetrics()
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay.getRealMetrics(dm)
            screenW = dm.widthPixels
            screenH = dm.heightPixels
            screenDpi = dm.densityDpi
        }
        // 720px wide cuts ImageReader pixel copy by 36% vs 900px while keeping Hangul crisp for ML Kit
        val maxCapW = 720
        if (screenW > maxCapW) {
            val ratio = maxCapW.toFloat() / screenW
            captureW = maxCapW
            captureH = max(320, (screenH * ratio).roundToInt())
        } else {
            captureW = screenW
            captureH = screenH
        }
    }

    private fun teardownProjection() {
        runCatching { virtualDisplay?.release() }
        runCatching { imageReader?.close() }
        runCatching { mediaProjection?.unregisterCallback(projectionCallback) }
        runCatching { mediaProjection?.stop() }
        runCatching { imageThread?.quitSafely() }
        virtualDisplay = null
        imageReader = null
        mediaProjection = null
        imageThread = null
        imageHandler = null
    }

    private fun attachOverlayViews() {
        if (pillPool != null) return

        // 0. Non-focusable, invisible 1px IME inset probe (never steals focus; supplements visual detection)
        val probe = View(this).apply { alpha = 0f }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            probe.setOnApplyWindowInsetsListener { v, insets ->
                val imeBottom = insets.getInsets(WindowInsets.Type.ime()).bottom
                if (imeBottom > screenH * 0.18f && imeBottom < screenH * 0.65f) {
                    val topY = screenH - imeBottom
                    osImeTopScreenY = topY
                    if (!isKeyboardOpen && !isPaused) {
                        val capY = (topY.toFloat() * captureH / max(1, screenH)).roundToInt()
                        handleKeyboardDetected(KeyboardState(isOpen = true, keyboardTopY = capY, inputBarRect = lastInputBarRect))
                    }
                } else if (imeBottom <= screenH * 0.10f) {
                    osImeTopScreenY = -1
                }
                v.onApplyWindowInsets(insets)
            }
        }
        val probeParams = WindowManager.LayoutParams(
            1,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 0
            y = 0
            alpha = 0f
            @Suppress("DEPRECATION")
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
        }
        runCatching {
            windowManager.addView(probe, probeParams)
            imeProbeView = probe
        }

        // 1. Pooled per-bubble 100%-opaque overlay windows (added FIRST so pill & cards stay above)
        pillPool = BubbleWindowPool(
            context = this,
            windowManager = windowManager,
            initialSize = 20,
            onDoubleTapBubble = { toggleNotesDrawer() },
            onSwipeDismiss = { swipedOlder -> onUserSwipedOnBubble(swipedOlder) },
            onBringTopControlsToFront = { bringControlsToFront() },
        )

        // 2. Draggable floating control pill (closed keyboard: tap=toggle show; open keyboard: tap=translate reply)
        val sizePx = dp(48)
        val container = FrameLayout(this)
        val bg = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(COLOR_PILL_TRANSLATE)
            setStroke(dp(1), Color.argb(160, 255, 255, 255))
        }
        container.background = bg
        container.elevation = dp(6).toFloat()
        bubbleBg = bg

        val lbl = TextView(this).apply {
            text = "譯"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
        }
        container.addView(lbl, FrameLayout.LayoutParams(sizePx, sizePx))
        bubbleLabel = lbl

        val bp = WindowManager.LayoutParams(
            sizePx,
            sizePx,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = screenW - sizePx - dp(12)
            y = (screenH * 0.42f).roundToInt()
        }
        setupBubbleTouch(container, bp)
        windowManager.addView(container, bp)
        bubbleView = container
        bubbleParams = bp

        // 3. Bottom floating notes drawer & floating Reply Helper Card (initially GONE)
        buildNotesDrawer()
        buildReplyHelperCard()
    }

    private fun updatePillAppearance() {
        val label = when {
            isScanning || isTranslatingReply -> "…"
            isKeyboardOpen -> "韓"
            else -> "譯"
        }
        bubbleLabel?.text = label
        bubbleBg?.setColor(if (isKeyboardOpen) COLOR_PILL_REPLY else COLOR_PILL_TRANSLATE)
    }

    private fun bringControlsToFront() {
        val bv = bubbleView
        val bp = bubbleParams
        if (bv != null && bp != null) {
            runCatching {
                windowManager.removeViewImmediate(bv)
                windowManager.addView(bv, bp)
            }
        }
        val nv = notesView
        val np = nv?.layoutParams
        if (notesVisible && nv != null && np != null) {
            runCatching {
                windowManager.removeViewImmediate(nv)
                windowManager.addView(nv, np)
            }
        }
        val rv = replyCardView
        val rp = replyCardParams
        if (replyCardVisible && rv != null && rp != null) {
            runCatching {
                windowManager.removeViewImmediate(rv)
                windowManager.addView(rv, rp)
            }
        }
    }

    private fun onUserSwipedOnBubble(swipedOlder: Boolean) {
        cumulativeScrollDy += if (swipedOlder) 24 else -24
        pillPool?.clearAll()
        lastPlaced = emptyList()
        lastDetectedSig = emptyList()
        overlayHiddenByUser = false
        diffTracker.reset()
        autoPendingScan = false
    }

    private fun setupBubbleTouch(view: View, params: WindowManager.LayoutParams) {
        var downX = 0f
        var downY = 0f
        var startX = 0
        var startY = 0
        var dragging = false
        var peeking = false
        val slop = dp(8)

        val gesture = GestureDetector(
            this,
            object : GestureDetector.SimpleOnGestureListener() {
                override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                    onBubbleTap()
                    return true
                }

                override fun onDoubleTap(e: MotionEvent): Boolean {
                    toggleNotesDrawer()
                    return true
                }

                override fun onLongPress(e: MotionEvent) {
                    if (!dragging) {
                        peeking = true
                        pillPool?.setPeekAll(true)
                    }
                }
            },
        )

        view.setOnTouchListener { _, ev ->
            gesture.onTouchEvent(ev)
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = ev.rawX; downY = ev.rawY
                    startX = params.x; startY = params.y
                    dragging = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (ev.rawX - downX).roundToInt()
                    val dy = (ev.rawY - downY).roundToInt()
                    if (!dragging && (abs(dx) > slop || abs(dy) > slop)) {
                        dragging = true
                        if (peeking) { peeking = false; pillPool?.setPeekAll(false) }
                    }
                    if (dragging) {
                        params.x = (startX + dx).coerceIn(0, max(0, screenW - params.width))
                        params.y = (startY + dy).coerceIn(dp(24), max(dp(24), screenH - params.height - dp(24)))
                        runCatching { windowManager.updateViewLayout(view, params) }
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (peeking) {
                        peeking = false
                        pillPool?.setPeekAll(false)
                    }
                    if (dragging) {
                        params.x = if (params.x + params.width / 2 < screenW / 2) dp(8) else screenW - params.width - dp(8)
                        runCatching { windowManager.updateViewLayout(view, params) }
                        diffTracker.reset()
                    }
                    dragging = false
                    true
                }
                else -> false
            }
        }
    }

    private fun buildNotesDrawer() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(14))
            background = GradientDrawable().apply {
                setColor(Color.argb(246, 18, 22, 29))
                cornerRadii = floatArrayOf(dp(18).toFloat(), dp(18).toFloat(), dp(18).toFloat(), dp(18).toFloat(), 0f, 0f, 0f, 0f)
                setStroke(dp(1), Color.rgb(46, 54, 68))
            }
            visibility = View.GONE
        }

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val title = TextView(this).apply {
            text = "ContextLens 譯文與語氣註解"
            setTextColor(Color.rgb(236, 241, 248))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        header.addView(title)

        fun chipBtn(label: String, onClick: () -> Unit): TextView = TextView(this).apply {
            text = label
            setTextColor(Color.rgb(124, 203, 245))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(dp(10), dp(5), dp(10), dp(5))
            background = GradientDrawable().apply {
                setColor(Color.rgb(28, 42, 56))
                cornerRadius = dp(10).toFloat()
            }
            setOnClickListener { onClick() }
        }

        val btnReply = chipBtn("回覆翻韓") {
            setNotesVisible(false)
            openReplyHelperManual()
        }
        val btnRescan = chipBtn("重掃") {
            overlayHiddenByUser = false
            lastDetectedSig = emptyList()
            if (!isKeyboardOpen) triggerScan(isAuto = false)
        }.apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                marginStart = dp(6)
            }
        }
        val btnClear = chipBtn("隱藏") {
            overlayHiddenByUser = true
            pillPool?.clearAll()
            setNotesVisible(false)
        }.apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                marginStart = dp(6)
            }
        }
        val btnClose = chipBtn("關閉") { setNotesVisible(false) }.apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                marginStart = dp(6)
            }
        }
        header.addView(btnReply)
        header.addView(btnRescan)
        header.addView(btnClear)
        header.addView(btnClose)
        root.addView(header)

        val status = TextView(this).apply {
            text = "自動翻譯中；開啟鍵盤時點紫色「韓」翻回覆，長按可偷看原文。"
            setTextColor(Color.rgb(142, 154, 172))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setPadding(0, dp(4), 0, dp(8))
        }
        root.addView(status)
        notesStatusView = status

        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(list)
        root.addView(scroll)
        notesListContainer = list

        val np = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            (screenH * 0.48f).roundToInt(),
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.START
        }
        root.setOnTouchListener { _, ev ->
            if (ev.action == MotionEvent.ACTION_OUTSIDE) {
                setNotesVisible(false)
                true
            } else {
                false
            }
        }
        windowManager.addView(root, np)
        notesView = root
    }

    private fun buildReplyHelperCard() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = GradientDrawable().apply {
                setColor(Color.argb(248, 20, 22, 32))
                cornerRadius = dp(16).toFloat()
                setStroke(dp(1), Color.rgb(92, 74, 152))
            }
            elevation = dp(8).toFloat()
            visibility = View.GONE
        }

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(TextView(this).apply {
            text = "韓文回覆助手"
            setTextColor(Color.rgb(218, 206, 255))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })

        fun chip(label: String, bgColor: Int, fgColor: Int, marginStartDp: Int = 6, onClick: () -> Unit): TextView =
            TextView(this).apply {
                text = label
                setTextColor(fgColor)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                typeface = Typeface.DEFAULT_BOLD
                setPadding(dp(10), dp(5), dp(10), dp(5))
                background = GradientDrawable().apply {
                    setColor(bgColor)
                    cornerRadius = dp(10).toFloat()
                }
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { marginStart = dp(marginStartDp) }
                setOnClickListener { onClick() }
            }

        header.addView(chip("重讀", Color.rgb(38, 36, 62), Color.rgb(196, 181, 253)) {
            setReplyCardFocusable(false)
            triggerReplyTranslate(preCapturedFrame = null, preRect = lastInputBarRect)
        })
        header.addView(chip("關閉", Color.rgb(42, 46, 58), Color.rgb(200, 208, 220)) {
            setReplyCardVisible(false)
        })
        root.addView(header)

        val inputRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(8) }
        }
        val edit = EditText(this).apply {
            hint = "輸入或修改要回覆的中文／英文…"
            setTextColor(Color.WHITE)
            setHintTextColor(Color.rgb(132, 142, 160))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            maxLines = 3
            minLines = 1
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            setPadding(dp(10), dp(8), dp(10), dp(8))
            background = GradientDrawable().apply {
                setColor(Color.rgb(30, 34, 46))
                cornerRadius = dp(10).toFloat()
                setStroke(dp(1), Color.rgb(66, 72, 92))
            }
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnTouchListener { v, ev ->
                if (ev.action == MotionEvent.ACTION_DOWN) {
                    setReplyCardFocusable(true)
                    v.requestFocus()
                    val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                    imm?.showSoftInput(v, InputMethodManager.SHOW_IMPLICIT)
                }
                false
            }
        }
        val btnGo = chip("翻譯", Color.rgb(124, 92, 255), Color.WHITE, marginStartDp = 8) {
            val txt = edit.text?.toString().orEmpty().trim()
            if (txt.isEmpty()) {
                replyStatusView?.text = "請先輸入想回覆的內容，或點「重讀」讀取輸入框。"
            } else {
                translateReplyDraft(txt)
            }
        }.apply {
            setPadding(dp(12), dp(8), dp(12), dp(8))
        }
        inputRow.addView(edit)
        inputRow.addView(btnGo)
        root.addView(inputRow)
        replyDraftInput = edit

        val status = TextView(this).apply {
            text = "依近期對話脈絡翻譯成自然韓文。"
            setTextColor(Color.rgb(152, 162, 182))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setPadding(0, dp(6), 0, dp(6))
        }
        root.addView(status)
        replyStatusView = status

        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
        }
        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(list)
        root.addView(scroll)
        replyScrollView = scroll
        replyListContainer = list

        val cardW = max(dp(260), screenW - dp(24))
        // Starts NOT_FOCUSABLE so opening the card does not steal focus or dismiss the chat app's keyboard
        val rp = WindowManager.LayoutParams(
            cardW,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dp(12)
            y = dp(44)
        }
        windowManager.addView(root, rp)
        replyCardView = root
        replyCardParams = rp
    }

    private fun setReplyCardFocusable(focusable: Boolean) {
        val rv = replyCardView ?: return
        val rp = replyCardParams ?: return
        if (replyCardFocusable == focusable) return
        replyCardFocusable = focusable
        rp.flags = if (focusable) {
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
        } else {
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
        }
        if (!focusable) {
            replyDraftInput?.clearFocus()
        }
        runCatching { windowManager.updateViewLayout(rv, rp) }
    }

    private fun positionReplyCardAboveInput() {
        val rv = replyCardView ?: return
        val rp = replyCardParams ?: return
        val scroll = replyScrollView ?: return
        val sy = screenH.toFloat() / max(1, captureH)
        val inputTopScreen = when {
            lastInputBarRect != null -> (lastInputBarRect!!.top * sy).roundToInt()
            lastKeyboardTopY > 0 -> ((lastKeyboardTopY - captureH * 0.065f) * sy).roundToInt()
            else -> (screenH * 0.52f).roundToInt()
        }.coerceIn(dp(260), (screenH * 0.72f).roundToInt())
        val topY = dp(42)
        val availH = max(dp(180), inputTopScreen - topY - dp(12))
        val maxScrollH = max(dp(100), availH - dp(124))
        rp.width = max(dp(260), screenW - dp(24))
        rp.y = topY
        val slp = scroll.layoutParams
        slp.height = min(maxScrollH, (screenH * 0.28f).roundToInt())
        scroll.layoutParams = slp
        runCatching { windowManager.updateViewLayout(rv, rp) }
    }

    private fun setReplyCardVisible(show: Boolean) {
        replyCardVisible = show
        if (show) {
            setNotesVisible(false)
            positionReplyCardAboveInput()
            replyCardView?.visibility = View.VISIBLE
        } else {
            replyJob?.cancel()
            isTranslatingReply = false
            setReplyCardFocusable(false)
            replyCardView?.visibility = View.GONE
            diffTracker.reset()
            updatePillAppearance()
        }
    }

    private fun openReplyHelperManual() {
        replyListContainer?.removeAllViews()
        replyStatusView?.text = "直接輸入想回覆的內容後點「翻譯」（會自動帶入近期對話脈絡）。"
        setReplyCardVisible(true)
        setReplyCardFocusable(true)
        replyDraftInput?.requestFocus()
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        replyDraftInput?.let { imm?.showSoftInput(it, InputMethodManager.SHOW_IMPLICIT) }
    }

    private fun renderReplySuggestions(suggestions: List<ReplySuggestion>, latencyMs: Long) {
        val list = replyListContainer ?: return
        list.removeAllViews()
        if (suggestions.isEmpty()) {
            replyStatusView?.text = "未產生韓文建議，請稍後再試。"
            return
        }
        replyStatusView?.text = "已依近期語境翻譯 · ${latencyMs}ms（點「複製」後於鍵盤剪貼簿貼上）"
        for (item in suggestions) {
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(11), dp(9), dp(11), dp(9))
                background = GradientDrawable().apply {
                    setColor(Color.rgb(30, 34, 48))
                    cornerRadius = dp(10).toFloat()
                    setStroke(dp(1), Color.rgb(62, 58, 96))
                }
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { bottomMargin = dp(8) }
            }
            val topRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            topRow.addView(TextView(this).apply {
                text = item.label
                setTextColor(Color.rgb(196, 181, 253))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                typeface = Typeface.DEFAULT_BOLD
                setPadding(dp(7), dp(2), dp(7), dp(2))
                background = GradientDrawable().apply {
                    setColor(Color.rgb(52, 42, 86))
                    cornerRadius = dp(6).toFloat()
                }
            })
            topRow.addView(View(this).apply {
                layoutParams = LinearLayout.LayoutParams(0, 1, 1f)
            })
            val copyBtn = TextView(this).apply {
                text = "複製"
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                typeface = Typeface.DEFAULT_BOLD
                setPadding(dp(11), dp(4), dp(11), dp(4))
                background = GradientDrawable().apply {
                    setColor(Color.rgb(106, 78, 226))
                    cornerRadius = dp(8).toFloat()
                }
            }
            copyBtn.setOnClickListener {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                cm?.setPrimaryClip(ClipData.newPlainText("ContextLens reply", item.korean))
                copyBtn.text = "已複製 ✓"
                setReplyCardFocusable(false)
                Toast.makeText(this, "已複製，點鍵盤剪貼簿即可貼上", Toast.LENGTH_SHORT).show()
                mainHandler.postDelayed({ copyBtn.text = "複製" }, 1400L)
            }
            topRow.addView(copyBtn)
            card.addView(topRow)

            card.addView(TextView(this).apply {
                text = item.korean
                setTextColor(Color.rgb(246, 248, 252))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f)
                setPadding(0, dp(5), 0, dp(2))
                setTextIsSelectable(true)
            })
            if (item.note.isNotBlank()) {
                card.addView(TextView(this).apply {
                    text = item.note
                    setTextColor(Color.rgb(156, 166, 186))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                })
            }
            list.addView(card)
        }
    }

    private fun toggleNotesDrawer() = setNotesVisible(!notesVisible)

    private fun setNotesVisible(show: Boolean) {
        notesVisible = show
        if (show && replyCardVisible) setReplyCardVisible(false)
        notesView?.visibility = if (show) View.VISIBLE else View.GONE
        if (show) renderNotesList()
        else diffTracker.reset()
    }

    private fun renderNotesList() {
        val list = notesListContainer ?: return
        list.removeAllViews()
        if (lastPlaced.isEmpty()) {
            notesStatusView?.text = _state.value.statusText
            return
        }
        for (pb in lastPlaced) {
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(11), dp(8), dp(11), dp(8))
                background = GradientDrawable().apply {
                    setColor(Color.rgb(28, 33, 42))
                    cornerRadius = dp(10).toFloat()
                    setStroke(dp(1), Color.rgb(44, 52, 66))
                }
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = dp(8)
                }
            }
            if (pb.replyToText.isNotBlank()) {
                card.addView(TextView(this).apply {
                    text = "↳ 回覆：${pb.replyToText}"
                    setTextColor(Color.rgb(124, 178, 212))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                    setPadding(0, 0, 0, dp(3))
                })
            }
            if (pb.source.isNotBlank()) {
                card.addView(TextView(this).apply {
                    text = pb.source
                    setTextColor(Color.rgb(154, 165, 180))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                    setTextIsSelectable(true)
                })
            }
            card.addView(TextView(this).apply {
                text = pb.translation.ifBlank { "（尚未翻譯）" }
                setTextColor(Color.rgb(244, 247, 251))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                setPadding(0, dp(2), 0, dp(3))
                setTextIsSelectable(true)
            })
            val metaParts = buildList {
                if (pb.isQuoteCard) add("引用原文")
                if (pb.toneNote.isNotBlank()) add("語氣：${pb.toneNote}")
                if (pb.truncated) add("已展開全文")
                add(if (pb.fromCache) "快取" else pb.routeTier.badgeLabel)
            }
            if (metaParts.isNotEmpty()) {
                card.addView(TextView(this).apply {
                    text = metaParts.joinToString(" · ")
                    setTextColor(Color.rgb(118, 198, 240))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
                })
            }
            for (n in pb.slangNotes) {
                card.addView(TextView(this).apply {
                    text = "• ${n.term}：${n.meaning}"
                    setTextColor(Color.rgb(186, 196, 210))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                    setPadding(0, dp(2), 0, 0)
                })
            }
            list.addView(card)
        }
    }

    private fun recycleInputBarCrop() {
        lastInputBarCrop?.let { if (!it.isRecycled) it.recycle() }
        lastInputBarCrop = null
    }

    private fun updateInputBarCrop(frame: Bitmap, rect: BoxRect?) {
        if (rect == null || rect.w < 16 || rect.h < 12) return
        val x0 = rect.left.coerceIn(0, frame.width - 1)
        val y0 = rect.top.coerceIn(0, frame.height - 1)
        val w = rect.w.coerceIn(1, frame.width - x0)
        val h = rect.h.coerceIn(1, frame.height - y0)
        if (w < 16 || h < 12) return
        val copy = runCatching { Bitmap.createBitmap(frame, x0, y0, w, h) }.getOrNull() ?: return
        recycleInputBarCrop()
        lastInputBarCrop = copy
    }

    private fun osHintKbTopCaptureY(): Int? {
        if (screenH <= 0 || captureH <= 0) return null
        var topScreen = osImeTopScreenY
        if (topScreen < 0) {
            val probe = imeProbeView
            if (probe != null && probe.isAttachedToWindow) {
                val r = Rect()
                probe.getWindowVisibleDisplayFrame(r)
                val imeH = screenH - r.bottom
                if (imeH > screenH * 0.18f && imeH < screenH * 0.65f) {
                    topScreen = r.bottom
                }
            }
        }
        if (topScreen < 0) return null
        val capY = (topScreen.toFloat() * captureH / screenH).roundToInt()
        return capY.takeIf { it in (captureH * 0.35f).toInt()..(captureH * 0.82f).toInt() }
    }

    private fun handleKeyboardDetected(kb: KeyboardState) {
        keyboardClosedStreak = 0
        if (kb.keyboardTopY > 0) lastKeyboardTopY = kb.keyboardTopY
        if (kb.inputBarRect != null) lastInputBarRect = kb.inputBarRect
        if (isKeyboardOpen) return
        isKeyboardOpen = true
        scanJob?.cancel()
        autoPendingScan = false
        pillPool?.clearAll()
        lastPlaced = emptyList()
        lastDetectedSig = emptyList()
        if (notesVisible) setNotesVisible(false)
        updatePillAppearance()
        _state.update {
            it.copy(
                isKeyboardOpen = true,
                statusText = "鍵盤已開啟，已暫停翻譯（點「韓」將輸入翻成韓文）",
                placedBubbles = emptyList(),
            )
        }
        refreshNotification()
    }

    private fun handleKeyboardClosed() {
        if (!isKeyboardOpen) return
        isKeyboardOpen = false
        keyboardClosedStreak = 0
        lastInputBarRect = null
        lastKeyboardTopY = -1
        osImeTopScreenY = -1
        recycleInputBarCrop()
        updatePillAppearance()
        _state.update {
            it.copy(
                isKeyboardOpen = false,
                statusText = if (overlayHiddenByUser) "已隱藏覆蓋（點「譯」恢復自動翻譯）" else "自動監控中",
            )
        }
        refreshNotification()
        if (!isPaused && !overlayHiddenByUser && !replyCardVisible) {
            diffTracker.reset()
            lastAutoChangeMs = System.currentTimeMillis()
            autoPendingScan = true
        }
    }

    private fun onBubbleTap() {
        if (isPaused) return
        if (replyCardVisible) {
            setReplyCardVisible(false)
            return
        }
        if (isTranslatingReply) return
        if (isKeyboardOpen || osHintKbTopCaptureY() != null) {
            triggerReplyTranslate(preCapturedFrame = null, preRect = lastInputBarRect)
            return
        }
        if (isScanning) return

        // Quick live keyboard check in case the user opened the keyboard between 260ms watcher ticks
        serviceScope.launch {
            val frame = acquireLatestBitmap()
            if (frame != null) {
                val kb = withContext(Dispatchers.Default) {
                    BubbleDetector.detectKeyboard(frame, osHintKbTopCaptureY())
                }
                if (kb.isOpen) {
                    updateInputBarCrop(frame, kb.inputBarRect)
                    frame.recycle()
                    handleKeyboardDetected(kb)
                    triggerReplyTranslate(preCapturedFrame = null, preRect = kb.inputBarRect)
                    return@launch
                }
                frame.recycle()
            }
            // Keyboard is closed: toggle visibility of automatic overlays (no manual-scan mode)
            if (overlayHiddenByUser || (pillPool?.activeCount ?: 0) == 0) {
                overlayHiddenByUser = false
                lastDetectedSig = emptyList()
                diffTracker.reset()
                triggerScan(isAuto = true)
            } else {
                overlayHiddenByUser = true
                pillPool?.clearAll()
                _state.update { it.copy(statusText = "已隱藏覆蓋（再點「譯」恢復自動翻譯）") }
            }
        }
    }

    private fun triggerReplyTranslate(preCapturedFrame: Bitmap?, preRect: BoxRect?) {
        replyJob?.cancel()
        replyJob = serviceScope.launch {
            isTranslatingReply = true
            updatePillAppearance()
            val wasCardVisible = replyCardVisible
            val wasPillVisible = bubbleView?.visibility == View.VISIBLE
            var ownedFrame: Bitmap? = preCapturedFrame
            try {
                if (ownedFrame == null) {
                    if (wasCardVisible) replyCardView?.visibility = View.INVISIBLE
                    if (wasPillVisible) bubbleView?.visibility = View.INVISIBLE
                    drainImageReader()
                    delay(44L)
                    for (attempt in 0 until 4) {
                        ownedFrame = acquireLatestBitmap()
                        if (ownedFrame != null) break
                        delay(26L)
                    }
                    if (wasPillVisible && !isPaused) bubbleView?.visibility = View.VISIBLE
                }

                replyListContainer?.removeAllViews()
                replyStatusView?.text = "讀取輸入框文字中…"
                setReplyCardFocusable(false)
                positionReplyCardAboveInput()
                replyCardVisible = true
                replyCardView?.visibility = View.VISIBLE

                val hintY = osHintKbTopCaptureY()
                val draft = withContext(Dispatchers.Default) {
                    val f = ownedFrame
                    if (f != null) {
                        val kb = BubbleDetector.detectKeyboard(f, hintY)
                        val rect = kb.inputBarRect ?: preRect ?: lastInputBarRect
                        if (kb.isOpen) {
                            withContext(Dispatchers.Main.immediate) { handleKeyboardDetected(kb) }
                        }
                        if (rect != null) {
                            withContext(Dispatchers.Main.immediate) {
                                updateInputBarCrop(f, rect)
                                positionReplyCardAboveInput()
                            }
                            ocrEngine.readInputDraft(f, rect)
                        } else {
                            ""
                        }
                    } else {
                        val cached = lastInputBarCrop
                        if (cached != null && !cached.isRecycled) {
                            ocrEngine.readInputDraft(cached, BoxRect(0, 0, cached.width, cached.height))
                        } else {
                            ""
                        }
                    }
                }
                ownedFrame?.recycle()
                ownedFrame = null

                replyDraftInput?.setText(draft)
                replyDraftInput?.setSelection(draft.length)

                if (draft.isBlank()) {
                    replyStatusView?.text = "未能從輸入框讀到文字，請直接輸入或貼上後點「翻譯」。"
                    return@launch
                }
                runReplyTranslationLocked(draft)
            } catch (e: DeepSeekApiException) {
                replyStatusView?.text = e.message ?: "DeepSeek 錯誤"
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                replyStatusView?.text = "讀取或翻譯失敗：${e.message?.take(60)}"
            } finally {
                ownedFrame?.let { if (!it.isRecycled) it.recycle() }
                if (wasPillVisible && !isPaused) bubbleView?.visibility = View.VISIBLE
                isTranslatingReply = false
                updatePillAppearance()
            }
        }
    }

    private fun translateReplyDraft(draft: String) {
        replyJob?.cancel()
        replyJob = serviceScope.launch {
            isTranslatingReply = true
            updatePillAppearance()
            try {
                runReplyTranslationLocked(draft)
            } catch (e: DeepSeekApiException) {
                replyStatusView?.text = e.message ?: "DeepSeek 錯誤"
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                replyStatusView?.text = "翻譯失敗：${e.message?.take(60)}"
            } finally {
                isTranslatingReply = false
                updatePillAppearance()
            }
        }
    }

    private suspend fun runReplyTranslationLocked(draft: String) {
        val settings = app.settingsStore.load()
        if (settings.apiKey.isBlank()) {
            replyStatusView?.text = "尚未設定 DEEPSEEK_API_KEY，請先至主程式「設定」填入。"
            return
        }
        replyListContainer?.removeAllViews()
        replyStatusView?.text = "依近期對話脈絡翻譯成韓文中…"
        val extraCtx = lastScreenContext
        val result = withContext(Dispatchers.IO) {
            app.coordinator.translateUserReply(draft, settings, extraContext = extraCtx)
        }
        renderReplySuggestions(result.suggestions, result.latencyMs)
        _state.update {
            it.copy(
                lastLatencyMs = result.latencyMs,
                apiCalls = it.apiCalls + 1,
                statusText = "已產生韓文回覆建議（${result.latencyMs}ms）",
            )
        }
    }

    private fun setPaused(paused: Boolean) {
        if (isPaused == paused) return
        isPaused = paused
        if (paused) {
            scanJob?.cancel()
            replyJob?.cancel()
            isScanning = false
            isTranslatingReply = false
            autoLoopJob?.cancel()
            autoPendingScan = false
            isKeyboardOpen = false
            keyboardClosedStreak = 0
            lastInputBarRect = null
            lastKeyboardTopY = -1
            cumulativeScrollDy = 0
            app.coordinator.resetScrollAnchor()
            recycleInputBarCrop()
            pillPool?.clearAll()
            lastPlaced = emptyList()
            lastDetectedSig = emptyList()
            setNotesVisible(false)
            setReplyCardVisible(false)
            bubbleView?.visibility = View.GONE
            _state.update {
                it.copy(
                    isPaused = true,
                    isKeyboardOpen = false,
                    statusText = "已暫停（點通知欄「開啟」恢復）",
                    placedBubbles = emptyList(),
                )
            }
        } else {
            overlayHiddenByUser = false
            updatePillAppearance()
            bubbleView?.visibility = View.VISIBLE
            _state.update {
                it.copy(
                    isPaused = false,
                    isKeyboardOpen = false,
                    statusText = "自動監控中",
                )
            }
            applySettings()
        }
        refreshNotification()
    }

    private fun applySettings() {
        val s = app.settingsStore.load()
        _state.update { it.copy(displayMode = s.displayMode) }
        autoLoopJob?.cancel()
        autoPendingScan = false
        diffTracker.reset()
        if (isPaused) return
        autoLoopJob = serviceScope.launch {
            if (lastPlaced.isEmpty() && !overlayHiddenByUser && !isKeyboardOpen && !replyCardVisible) {
                delay(300L)
                if (!isScanning && !overlayHiddenByUser && !isPaused && !isKeyboardOpen && !replyCardVisible) {
                    triggerScan(isAuto = true)
                }
            }
            runAutoWatchLoop()
        }
        if (s.displayMode == OverlayDisplayMode.NOTES_ONLY) {
            pillPool?.clearAll()
        }
    }

    private fun floatingButtonCaptureRect(): BoxRect? {
        val bv = bubbleView ?: return null
        if (bv.width <= 0 || bv.height <= 0 || screenW <= 0 || screenH <= 0) return null
        val loc = IntArray(2)
        bv.getLocationOnScreen(loc)
        val rx = captureW.toFloat() / screenW
        val ry = captureH.toFloat() / screenH
        return BoxRect.fromLtrb(
            (loc[0] * rx).toInt() - 4,
            (loc[1] * ry).toInt() - 4,
            ((loc[0] + bv.width) * rx).toInt() + 4,
            ((loc[1] + bv.height) * ry).toInt() + 4,
        )
    }

    private suspend fun runAutoWatchLoop() {
        while (serviceScope.isActive) {
            delay(260L)
            if (isPaused || isScanning || notesVisible || replyCardVisible || isTranslatingReply) continue
            val frame = acquireLatestBitmap() ?: continue

            val hintY = osHintKbTopCaptureY()
            val kb = withContext(Dispatchers.Default) {
                BubbleDetector.detectKeyboard(frame, hintY)
            }
            if (kb.isOpen) {
                updateInputBarCrop(frame, kb.inputBarRect)
                frame.recycle()
                handleKeyboardDetected(kb)
                continue
            } else if (isKeyboardOpen) {
                frame.recycle()
                keyboardClosedStreak++
                if (keyboardClosedStreak >= 2) {
                    handleKeyboardClosed()
                }
                continue
            }

            if (overlayHiddenByUser) {
                frame.recycle()
                continue
            }

            val masks = ArrayList<BoxRect>(lastPlaced.size + 1)
            for (pb in lastPlaced) masks.add(pb.drawRect)
            floatingButtonCaptureRect()?.let { masks.add(it) }

            val stats = withContext(Dispatchers.Default) {
                diffTracker.update(frame, masks, captureW, captureH)
            }
            frame.recycle()

            val now = System.currentTimeMillis()
            if (stats.scrollDy != 0) {
                cumulativeScrollDy = (cumulativeScrollDy + stats.scrollDy).coerceIn(-400, 400)
            }
            if (stats.meanDiff >= 4.0f && stats.changedFrac >= 0.025f) {
                // Only clear existing pills on substantial scroll so tiny jitter never flickers
                if (stats.changedFrac >= 0.10f && (pillPool?.activeCount ?: 0) > 0) {
                    pillPool?.clearAll()
                    lastPlaced = emptyList()
                    lastDetectedSig = emptyList()
                    diffTracker.reset()
                }
                lastAutoChangeMs = now
                autoPendingScan = true
            }
            if (autoPendingScan && !isScanning && !isKeyboardOpen && (now - lastAutoChangeMs) >= 420L) {
                autoPendingScan = false
                val dir = when {
                    cumulativeScrollDy >= 6 -> ScrollDirection.OLDER
                    cumulativeScrollDy <= -6 -> ScrollDirection.NEWER
                    else -> ScrollDirection.NONE
                }
                cumulativeScrollDy = 0
                triggerScan(isAuto = true, scrollDir = dir)
            }
        }
    }

    private fun triggerScan(isAuto: Boolean, scrollDir: ScrollDirection = ScrollDirection.NONE) {
        if (isScanning || isPaused || isKeyboardOpen || replyCardVisible) return
        scanJob?.cancel()
        scanJob = serviceScope.launch {
            isScanning = true
            autoPendingScan = false
            bubbleLabel?.text = "…"
            val settings = app.settingsStore.load()
            val settingsFp = app.glossaryEngine.fingerprint(settings)
            val hadActivePills = (pillPool?.activeCount ?: 0) > 0
            val wasNotes = notesVisible

            try {
                // Briefly hide our own opaque pills & notes and drain stale frames so we read clean Korean
                if (hadActivePills) pillPool?.setTemporarilyHidden(true)
                if (wasNotes) notesView?.visibility = View.INVISIBLE
                if (hadActivePills || wasNotes) {
                    drainImageReader()
                    delay(48L) // ~6 vsyncs on 120Hz display
                }

                var frame: Bitmap? = null
                for (attempt in 0 until 5) {
                    frame = acquireLatestBitmap()
                    if (frame != null) break
                    delay(28L)
                }

                if (wasNotes) notesView?.visibility = View.VISIBLE

                if (frame == null) {
                    if (hadActivePills) pillPool?.setTemporarilyHidden(false)
                    if (!isAuto) _state.update { it.copy(statusText = "尚無新畫面，請稍後再試") }
                    return@launch
                }

                val kb = withContext(Dispatchers.Default) {
                    BubbleDetector.detectKeyboard(frame, osHintKbTopCaptureY())
                }
                if (kb.isOpen) {
                    updateInputBarCrop(frame, kb.inputBarRect)
                    frame.recycle()
                    handleKeyboardDetected(kb)
                    return@launch
                }

                val det = withContext(Dispatchers.Default) {
                    BubbleDetector.detect(frame, preserveEmojis = settings.preserveEmojis)
                }
                if (det.isBlank) {
                    frame.recycle()
                    pillPool?.clearAll()
                    lastPlaced = emptyList()
                    lastDetectedSig = emptyList()
                    _state.update { it.copy(statusText = "畫面為全黑（可能受 FLAG_SECURE 保護）") }
                    return@launch
                }

                // Skip OCR & API completely if the exact same bubbles are still at the same coordinates
                val detSig = det.bubbles.map { it.visualHash to it.bodyRect }
                if (isAuto && hadActivePills && detSig == lastDetectedSig && settingsFp == lastSettingsFp && lastPlaced.isNotEmpty()) {
                    frame.recycle()
                    pillPool?.setTemporarilyHidden(false)
                    return@launch
                }

                // Keep pills hidden while OCR + DeepSeek run so stale text never sits on wrong bubbles
                if (hadActivePills) pillPool?.clearAll()

                // Pre-identify quote cards directly stacked above a white bubble to skip redundant header OCR
                val maxGap = (captureW * 0.065f).roundToInt()
                val maxDx = (captureW * 0.055f).roundToInt()
                val pairedQuoteIndices = hashSetOf<Int>()
                for (i in det.bubbles.indices) {
                    val cur = det.bubbles[i]
                    val next = det.bubbles.getOrNull(i + 1) ?: continue
                    if (cur.isQuoteCard && !next.isQuoteCard &&
                        next.alignment == cur.alignment &&
                        abs(next.bbox.left - cur.bbox.left) <= maxDx &&
                        (next.bbox.top - cur.bbox.bottom) in -6..maxGap
                    ) {
                        pairedQuoteIndices.add(i)
                    }
                }

                // Read centered chatroom title (0ms from visual-hash cache while scrolling inside same room)
                val rawHeaderTitle = withContext(Dispatchers.Default) {
                    ocrEngine.readHeaderTitle(frame, det.chatRoi.top)
                }

                // Stitched single-call batch OCR for bubbles + side HH:mm timestamps + centered date dividers
                val batchOcr = withContext(Dispatchers.Default) {
                    ocrEngine.readScreenBatch(frame, det.bubbles, pairedQuoteIndices, det.dateDividerRects)
                }
                val ocrResults = batchOcr.bubbles
                frame.recycle()

                val validBubbles = mutableListOf<DetectedBubble>()
                val obstacles = det.obstacles.toMutableList()
                for (i in det.bubbles.indices) {
                    val b = det.bubbles[i]
                    val ocr = ocrResults[i]
                    if (KoreanOcrEngine.isVoiceNoteText(ocr.bodyText)) {
                        obstacles.add(b.bbox)
                        continue
                    }
                    if (!KoreanOcrEngine.isTranslatable(ocr.bodyText, requireHangul = settings.requireHangul)) {
                        obstacles.add(b.bbox)
                        continue
                    }
                    validBubbles.add(
                        b.copy(
                            ocrText = ocr.bodyText,
                            replyToText = ocr.replyToText,
                            quoteHeaderText = ocr.quoteHeaderText,
                            sentTimeMin = ocr.sentTimeMin,
                        )
                    )
                }

                // Validate quote cards & link each quote card directly above a reply bubble as replyToText
                for (i in validBubbles.indices) {
                    val cur = validBubbles[i]
                    if (!cur.isQuoteCard) continue
                    val next = validBubbles.getOrNull(i + 1)
                    val stackedAboveReply = next != null &&
                        !next.isQuoteCard &&
                        next.alignment == cur.alignment &&
                        abs(next.bbox.left - cur.bbox.left) <= maxDx &&
                        (next.bbox.top - cur.bbox.bottom) in -6..maxGap
                    if (cur.quoteHeaderText.isBlank() && !stackedAboveReply) {
                        validBubbles[i] = cur.copy(isQuoteCard = false, replyDividerY = null)
                    } else if (cur.quoteHeaderText.isBlank() && cur.replyDividerY != null && stackedAboveReply) {
                        validBubbles[i] = cur.copy(quoteHeaderText = "ARTIST的回覆")
                    }
                    if (stackedAboveReply && next!!.replyToText.isBlank()) {
                        validBubbles[i + 1] = next.copy(replyToText = cur.ocrText)
                    }
                }

                lastRoi = det.chatRoi
                if (validBubbles.isEmpty()) {
                    pillPool?.clearAll()
                    lastPlaced = emptyList()
                    lastDetectedSig = emptyList()
                    if (notesVisible) renderNotesList()
                    _state.update { it.copy(statusText = "目前畫面未偵測到待翻譯韓文氣泡", placedBubbles = emptyList()) }
                    return@launch
                }

                if (settings.apiKey.isBlank()) {
                    _state.update { it.copy(statusText = "尚未設定 DEEPSEEK_API_KEY") }
                    return@launch
                }

                suspend fun renderMap(
                    byId: Map<String, com.contextlens.translator.data.TranslationResult>,
                    keys: Map<String, String>,
                ): List<PlacedBubble> {
                    val placed = LayoutSolver.solve(
                        inputs = validBubbles.map { b ->
                            LayoutSolver.LayoutInput(
                                key = keys[b.id] ?: b.id,
                                bubble = b,
                                translation = byId[b.id],
                                isLoading = byId[b.id] == null,
                            )
                        },
                        chatRoi = det.chatRoi,
                        obstacles = obstacles,
                        measurer = textMeasurer,
                    )
                    withContext(Dispatchers.Main.immediate) {
                        if (isPaused || isKeyboardOpen || replyCardVisible) return@withContext
                        lastPlaced = placed
                        if (settings.displayMode != OverlayDisplayMode.NOTES_ONLY) {
                            pillPool?.render(placed, det.chatRoi, screenW, screenH, captureW, captureH)
                        }
                        if (notesVisible) renderNotesList()
                    }
                    return placed
                }

                // Stream cached hits (0ms) and each completed DeepSeek bubble immediately on arrival
                val outcome = withContext(Dispatchers.IO) {
                    app.coordinator.translateBubbles(
                        bubbles = validBubbles,
                        settings = settings,
                        rawArtistTitle = rawHeaderTitle,
                        dateDividers = batchOcr.dateDividers,
                        scrollDir = scrollDir,
                    ) { partialMap, partialKeys ->
                        renderMap(partialMap, partialKeys)
                    }
                }

                val finalPlaced = renderMap(outcome.byBubbleId, outcome.cacheKeyByBubbleId)
                lastPlaced = finalPlaced
                lastScreenContext = validBubbles.map { ContextTurn(it.ocrText, it.replyToText) }
                lastDetectedSig = detSig
                lastSettingsFp = settingsFp

                if (settings.displayMode == OverlayDisplayMode.NOTES_ONLY) {
                    pillPool?.clearAll()
                    setNotesVisible(true)
                } else if (settings.displayMode == OverlayDisplayMode.HYBRID) {
                    setNotesVisible(true)
                }

                val routeLabel = outcome.route?.let {
                    val eff = it.reasoningEffort?.takeIf { e -> e != "none" }?.let { e -> " ($e)" }.orEmpty()
                    "${it.tier.badgeLabel} · ${it.model}$eff"
                } ?: if (outcome.cacheHits > 0) "全部命中快取" else ""
                val status = buildString {
                    if (outcome.artistName.isNotBlank() && outcome.artistName != "未分類") {
                        append(outcome.artistName).append(" · ")
                    }
                    append("已翻譯 ${finalPlaced.size} 則")
                    if (outcome.cacheHits > 0) append("（快取 ${outcome.cacheHits}）")
                    if (outcome.autoHealedCount > 0) append(" · 已自動歸位 ${outcome.autoHealedCount} 則")
                    if (outcome.pendingAddedCount > 0) append(" · +${outcome.pendingAddedCount} 待校正")
                    if (outcome.apiCalled) append(" · ${outcome.route?.tier?.badgeLabel} · ${outcome.latencyMs}ms")
                }
                notesStatusView?.text = status
                _state.update {
                    it.copy(
                        activeArtistName = outcome.artistName,
                        statusText = status,
                        lastRouteLabel = routeLabel.ifBlank { it.lastRouteLabel },
                        lastLatencyMs = if (outcome.apiCalled) outcome.latencyMs else it.lastLatencyMs,
                        cacheHits = it.cacheHits + outcome.cacheHits,
                        apiCalls = it.apiCalls + if (outcome.apiCalled) 1 else 0,
                        totalCharsSaved = it.totalCharsSaved + outcome.charsSaved,
                        placedBubbles = finalPlaced,
                    )
                }
            } catch (e: DeepSeekApiException) {
                pillPool?.clearAll()
                lastDetectedSig = emptyList()
                _state.update { it.copy(statusText = e.message ?: "DeepSeek 錯誤") }
                notesStatusView?.text = e.message
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                pillPool?.clearAll()
                lastDetectedSig = emptyList()
                _state.update { it.copy(statusText = "處理失敗：${e.message?.take(60)}") }
            } finally {
                isScanning = false
                updatePillAppearance()
                if (!isPaused && isActive) {
                    // Wait for the restored pills to composite, drain buffered frames, then seed fresh baseline
                    runCatching { delay(120L) }
                    drainImageReader()
                    diffTracker.reset()
                }
            }
        }
    }

    private fun drainImageReader() {
        val reader = imageReader ?: return
        while (true) {
            val img = try {
                reader.acquireLatestImage()
            } catch (_: Exception) {
                null
            } ?: break
            img.close()
        }
    }

    private fun acquireLatestBitmap(): Bitmap? {
        val reader = imageReader ?: return null
        val image: Image = try {
            reader.acquireLatestImage() ?: return null
        } catch (_: Exception) {
            return null
        }
        return try {
            val plane = image.planes[0]
            val buffer = plane.buffer
            val pixelStride = plane.pixelStride
            val rowStride = plane.rowStride
            val rowPadding = rowStride - pixelStride * captureW
            val fullW = captureW + rowPadding / max(1, pixelStride)
            val raw = Bitmap.createBitmap(fullW, captureH, Bitmap.Config.ARGB_8888)
            raw.copyPixelsFromBuffer(buffer)
            if (fullW == captureW) {
                raw
            } else {
                val cropped = Bitmap.createBitmap(raw, 0, 0, captureW, captureH)
                raw.recycle()
                cropped
            }
        } catch (_: Exception) {
            null
        } finally {
            image.close()
        }
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java)
            runCatching { nm.deleteNotificationChannel(LEGACY_CHANNEL_ID) }
            val ch = NotificationChannel(
                CHANNEL_ID,
                "螢幕翻譯控制列",
                NotificationManager.IMPORTANCE_DEFAULT,
            ).apply {
                description = "顯示 ContextLens 狀態與頂部「暫停／開啟／結束」控制按鈕"
                setSound(null, null)
                enableVibration(false)
                enableLights(false)
                setShowBadge(false)
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            }
            nm.createNotificationChannel(ch)
        }
    }

    private fun refreshNotification() {
        val nm = getSystemService(NotificationManager::class.java)
        runCatching { nm.notify(NOTIF_ID, buildNotification()) }
    }

    private fun buildNotification(): Notification {
        val openIntent = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        val togglePauseIntent = PendingIntent.getService(
            this, 2, Intent(this, TranslatorOverlayService::class.java).apply { action = ACTION_TOGGLE_PAUSE },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val stopIntent = PendingIntent.getService(
            this, 1, Intent(this, TranslatorOverlayService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val title = when {
            isPaused -> "ContextLens 已暫停"
            isKeyboardOpen -> "ContextLens 暫停翻譯（鍵盤開啟中）"
            else -> "ContextLens 自動翻譯中"
        }
        val text = when {
            isPaused -> "已隱藏懸浮球與覆蓋層，點「開啟」免重授權恢復"
            isKeyboardOpen -> "點懸浮球「韓」可依上下文將輸入翻成韓文"
            else -> "僅本機記憶體 OCR，只傳送純文字（不含語音與圖片）"
        }
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_edit)
            .setContentTitle(title)
            .setContentText(text)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setOngoing(true)
            .setSilent(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openIntent)
            .addAction(0, if (isPaused) "開啟" else "暫停", togglePauseIntent)
            .addAction(0, "結束", stopIntent)
            .build()
    }

    private fun dp(v: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).roundToInt()

    override fun onDestroy() {
        autoLoopJob?.cancel()
        scanJob?.cancel()
        replyJob?.cancel()
        serviceScope.cancel()
        recycleInputBarCrop()
        pillPool?.destroy()
        pillPool = null
        imeProbeView?.let { runCatching { windowManager.removeView(it) } }
        bubbleView?.let { runCatching { windowManager.removeView(it) } }
        notesView?.let { runCatching { windowManager.removeView(it) } }
        replyCardView?.let { runCatching { windowManager.removeView(it) } }
        imeProbeView = null
        bubbleView = null
        bubbleBg = null
        notesView = null
        replyCardView = null
        replyCardParams = null
        ocrEngine.close()
        teardownProjection()
        _state.update {
            it.copy(isRunning = false, isPaused = false, isKeyboardOpen = false, activeArtistName = "", placedBubbles = emptyList())
        }
        super.onDestroy()
    }

    companion object {
        const val ACTION_START = "com.contextlens.translator.START"
        const val ACTION_STOP = "com.contextlens.translator.STOP"
        const val ACTION_TOGGLE_PAUSE = "com.contextlens.translator.TOGGLE_PAUSE"
        const val ACTION_RESCAN = "com.contextlens.translator.RESCAN"
        const val ACTION_RELOAD_SETTINGS = "com.contextlens.translator.RELOAD"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"
        private const val LEGACY_CHANNEL_ID = "contextlens_projection"
        private const val CHANNEL_ID = "contextlens_controls_v2"
        private const val NOTIF_ID = 4201
        private val COLOR_PILL_TRANSLATE = Color.argb(235, 42, 148, 209)
        private val COLOR_PILL_REPLY = Color.argb(242, 124, 92, 255)

        private val _state = MutableStateFlow(OverlaySnapshot())
        val state: StateFlow<OverlaySnapshot> = _state.asStateFlow()
    }
}

private class PaintTextMeasurer : TextMeasurer {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Typeface.DEFAULT }
    override fun measureWidth(text: String, fontSizePx: Float): Float {
        if (text.isEmpty()) return 0f
        paint.textSize = fontSizePx
        return paint.measureText(text)
    }
}

/**
 * Pool of tightly-sized, 100%-opaque per-bubble overlay windows.
 * Avoiding FLAG_NOT_TOUCHABLE prevents Android 12+ / Samsung One UI from clamping alpha to 0.80,
 * while keeping the windows strictly bounded to each bubble leaves the rest of the screen interactive.
 */
private class BubbleWindowPool(
    private val context: Context,
    private val windowManager: WindowManager,
    initialSize: Int,
    private val onDoubleTapBubble: () -> Unit,
    private val onSwipeDismiss: (Boolean) -> Unit,
    private val onBringTopControlsToFront: () -> Unit,
) {
    private data class Slot(
        val view: BubblePillView,
        val params: WindowManager.LayoutParams,
        var active: Boolean = false,
        var expectedX: Int = 0,
        var expectedY: Int = 0,
        var renderSig: String = "",
    )

    private val slots = mutableListOf<Slot>()
    private var calibratedOffsetX = 0
    private var calibratedOffsetY = 0
    private var calibratedOnce = false

    val activeCount: Int get() = slots.count { it.active }

    init {
        repeat(initialSize) { slots.add(createSlot()) }
    }

    private fun createSlot(): Slot {
        val view = BubblePillView(context, onDoubleTapBubble, onSwipeDismiss).apply {
            visibility = View.GONE
        }
        val params = WindowManager.LayoutParams(
            1,
            1,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            alpha = 1.0f
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                fitInsetsTypes = 0
                fitInsetsSides = 0
                isFitInsetsIgnoringVisibility = true
            }
        }
        windowManager.addView(view, params)
        return Slot(view, params)
    }

    private fun ensureCapacity(needed: Int) {
        if (needed <= slots.size) return
        val extra = needed - slots.size
        repeat(extra) { slots.add(createSlot()) }
        onBringTopControlsToFront()
    }

    fun render(
        bubbles: List<PlacedBubble>,
        chatRoi: BoxRect,
        screenW: Int,
        screenH: Int,
        capW: Int,
        capH: Int,
    ) {
        // Keep stable slot indices matching `bubbles` so already-rendered pills never swap or flicker during streaming
        ensureCapacity(bubbles.size)

        val sx = screenW.toFloat() / max(1, capW)
        val sy = screenH.toFloat() / max(1, capH)
        val roiTopPx = (chatRoi.top * sy).roundToInt().coerceIn(0, screenH)
        val roiBotPx = (chatRoi.bottom * sy).roundToInt().coerceIn(roiTopPx + 1, screenH)
        val bleedX = 4
        val bleedY = 4

        var firstSlot: Slot? = null
        for (i in slots.indices) {
            val slot = slots[i]
            val pb = bubbles.getOrNull(i)?.takeIf { !it.isLoading && it.translation.isNotBlank() }
            if (pb == null) {
                if (slot.active || slot.view.visibility != View.GONE) {
                    slot.active = false
                    slot.renderSig = ""
                    slot.view.visibility = View.GONE
                    slot.params.width = 1
                    slot.params.height = 1
                    runCatching { windowManager.updateViewLayout(slot.view, slot.params) }
                }
                continue
            }

            val sig = "${pb.key}|${pb.translation}|${pb.drawRect}|${pb.isQuoteCard}|${pb.quoteHeaderHeightPx}|${pb.truncated}|$roiTopPx|$roiBotPx"
            if (slot.active && slot.renderSig == sig && slot.view.visibility == View.VISIBLE) {
                if (firstSlot == null) firstSlot = slot
                continue
            }

            val r = pb.drawRect
            val pillL = (r.left * sx).roundToInt() - bleedX
            val pillT = (r.top * sy).roundToInt() - bleedY
            val pillR = (r.right * sx).roundToInt() + bleedX
            val pillB = (r.bottom * sy).roundToInt() + bleedY

            val winL = pillL.coerceIn(0, max(0, screenW - 2))
            val winT = max(roiTopPx, pillT).coerceIn(0, max(0, screenH - 2))
            val winR = pillR.coerceIn(winL + 2, screenW)
            val winB = min(roiBotPx, pillB).coerceIn(winT + 2, screenH)

            slot.expectedX = winL
            slot.expectedY = winT
            slot.renderSig = sig
            slot.params.x = winL + calibratedOffsetX
            slot.params.y = winT + calibratedOffsetY
            slot.params.width = winR - winL
            slot.params.height = winB - winT
            slot.params.alpha = 1.0f
            slot.active = true

            slot.view.alpha = 1.0f
            slot.view.bind(pb, winL, winT, sx, sy, bleedX / sx, bleedY / sy)
            slot.view.visibility = View.VISIBLE
            runCatching { windowManager.updateViewLayout(slot.view, slot.params) }
            if (firstSlot == null) firstSlot = slot
        }

        // One-shot OEM offset calibration (handles any vendor WM status-bar shift automatically)
        if (!calibratedOnce && firstSlot != null) {
            val probe = firstSlot
            probe.view.post {
                if (!probe.active || probe.view.visibility != View.VISIBLE) return@post
                val loc = IntArray(2)
                probe.view.getLocationOnScreen(loc)
                val dx = probe.expectedX - loc[0]
                val dy = probe.expectedY - loc[1]
                calibratedOnce = true
                if ((abs(dx) in 2..200) || (abs(dy) in 2..200)) {
                    calibratedOffsetX += dx
                    calibratedOffsetY += dy
                    for (s in slots) {
                        if (s.active) {
                            s.params.x = s.expectedX + calibratedOffsetX
                            s.params.y = s.expectedY + calibratedOffsetY
                            runCatching { windowManager.updateViewLayout(s.view, s.params) }
                        }
                    }
                }
            }
        }
    }

    fun setTemporarilyHidden(hidden: Boolean) {
        val vis = if (hidden) View.INVISIBLE else View.VISIBLE
        for (slot in slots) {
            if (slot.active) slot.view.visibility = vis
        }
    }

    fun setPeekAll(peek: Boolean) {
        val a = if (peek) 0.0f else 1.0f
        for (slot in slots) {
            if (slot.active) {
                slot.params.alpha = a
                slot.view.alpha = a
                runCatching { windowManager.updateViewLayout(slot.view, slot.params) }
            }
        }
    }

    fun clearAll() {
        for (slot in slots) {
            if (slot.active || slot.view.visibility != View.GONE) {
                slot.active = false
                slot.renderSig = ""
                slot.view.visibility = View.GONE
            }
        }
    }

    fun destroy() {
        for (slot in slots) {
            runCatching { windowManager.removeView(slot.view) }
        }
        slots.clear()
    }
}

private class BubblePillView(
    context: Context,
    private val onDoubleTap: () -> Unit,
    private val onSwipeDismiss: (Boolean) -> Unit,
) : View(context) {

    private var bubble: PlacedBubble? = null
    private var winL = 0
    private var winT = 0
    private var sx = 1f
    private var sy = 1f
    private var bleedCapX = 3f
    private var bleedCapY = 3f
    private var peekingToggle = false

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 1.2f }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Typeface.DEFAULT }
    private val headerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Typeface.DEFAULT_BOLD }
    private val badgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val badgeTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        typeface = Typeface.DEFAULT_BOLD
        textAlign = Paint.Align.CENTER
    }
    private val imgPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)

    // Anti-accidental-touch: require a deliberate vertical swipe (>= 26dp) before dismissing
    private val swipeSlopPx = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP, 26f, context.resources.displayMetrics
    )

    init {
        var downX = 0f
        var downY = 0f
        var holding = false
        var dismissed = false

        val gesture = GestureDetector(
            context,
            object : GestureDetector.SimpleOnGestureListener() {
                override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                    peekingToggle = !peekingToggle
                    alpha = if (peekingToggle) 0.08f else 1.0f
                    return true
                }

                override fun onDoubleTap(e: MotionEvent): Boolean {
                    peekingToggle = false
                    alpha = 1.0f
                    onDoubleTap()
                    return true
                }

                override fun onLongPress(e: MotionEvent) {
                    holding = true
                    alpha = 0.0f
                }
            },
        )

        setOnTouchListener { _, ev ->
            gesture.onTouchEvent(ev)
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = ev.rawX
                    downY = ev.rawY
                    holding = false
                    dismissed = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = abs(ev.rawX - downX)
                    val dy = abs(ev.rawY - downY)
                    if (!dismissed && !holding && dy > swipeSlopPx && dy > dx * 1.4f) {
                        dismissed = true
                        onSwipeDismiss(ev.rawY > downY)
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (holding) {
                        holding = false
                        alpha = if (peekingToggle) 0.08f else 1.0f
                    }
                    true
                }
                else -> false
            }
        }
    }

    fun bind(
        pb: PlacedBubble,
        winLeft: Int,
        winTop: Int,
        scaleX: Float,
        scaleY: Float,
        bleedX: Float,
        bleedY: Float,
    ) {
        bubble = pb
        winL = winLeft
        winT = winTop
        sx = scaleX
        sy = scaleY
        bleedCapX = bleedX
        bleedCapY = bleedY
        peekingToggle = false
        alpha = 1.0f
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val pb = bubble ?: return
        val r = pb.drawRect

        canvas.save()
        canvas.translate(-winL.toFloat(), -winT.toFloat())
        canvas.scale(sx, sy)

        val rad = max(8f, min(pb.cornerRadius, min(r.w, r.h) * 0.45f))
        val sharpCorner = rad * 0.18f
        val tlR = when {
            pb.clippedTop || pb.hasReplyQuoteAbove -> 0f
            !pb.isRightAligned -> sharpCorner
            else -> rad
        }
        val trR = when {
            pb.clippedTop || pb.hasReplyQuoteAbove -> 0f
            pb.isRightAligned -> sharpCorner
            else -> rad
        }
        val botR = if (pb.clippedBottom) 0f else rad
        val radii = floatArrayOf(tlR, tlR, trR, trR, botR, botR, botR, botR)
        val rectF = RectF(
            r.left - bleedCapX,
            r.top - bleedCapY,
            r.right + bleedCapX,
            r.bottom + bleedCapY,
        )
        val path = Path().apply { addRoundRect(rectF, radii, Path.Direction.CW) }

        fillPaint.color = pb.bgColor or (0xFF shl 24)
        canvas.drawPath(path, fillPaint)

        if (pb.expandedHorizontally) {
            val luma = 0.299f * Color.red(pb.bgColor) + 0.587f * Color.green(pb.bgColor) + 0.114f * Color.blue(pb.bgColor)
            strokePaint.color = if (luma > 140f) Color.argb(28, 0, 0, 0) else Color.argb(36, 255, 255, 255)
            canvas.drawPath(path, strokePaint)
        }

        // Draw bold quote-card header ('ARTIST的回覆') when present
        val headerH = if (pb.isQuoteCard && pb.quoteHeaderHeightPx > 4f && pb.quoteHeaderText.isNotBlank()) {
            pb.quoteHeaderHeightPx
        } else {
            0f
        }
        if (headerH > 0f) {
            val luma = 0.299f * Color.red(pb.bgColor) + 0.587f * Color.green(pb.bgColor) + 0.114f * Color.blue(pb.bgColor)
            headerPaint.color = if (luma > 140f) Color.rgb(22, 24, 30) else Color.rgb(244, 246, 250)
            headerPaint.textSize = pb.fontSizePx * 0.94f
            val hfm = headerPaint.fontMetrics
            val hCenterY = r.top + headerH * 0.58f
            canvas.drawText(
                pb.quoteHeaderText,
                pb.textRect.left.toFloat(),
                hCenterY - (hfm.ascent + hfm.descent) * 0.5f,
                headerPaint,
            )
        }

        textPaint.color = pb.fgColor or (0xFF shl 24)
        textPaint.textSize = pb.fontSizePx
        val fm = textPaint.fontMetrics
        val singleH = fm.descent - fm.ascent
        val lines = pb.lines.ifEmpty { listOf("") }
        val totalH = (lines.size - 1) * pb.lineHeightPx + singleH
        val bodyTop = r.top + headerH
        val bodyH = max(singleH, r.h - headerH)
        val startY = if (headerH > 0f) {
            bodyTop + max(0f, (bodyH - totalH) * 0.42f)
        } else {
            bodyTop + (bodyH - totalH) * 0.5f
        }

        for (idx in lines.indices) {
            val baseline = startY + idx * pb.lineHeightPx - fm.ascent
            canvas.drawText(lines[idx], pb.textRect.left.toFloat(), baseline, textPaint)
        }

        if (pb.emojiPixels.isNotEmpty() && !pb.truncated) {
            val lastIdx = lines.lastIndex
            val lastLine = lines[lastIdx]
            var cx = pb.textRect.left + textPaint.measureText(lastLine)
            if (lastLine.isNotEmpty()) cx += pb.fontSizePx * 0.22f
            val emojiSz = pb.fontSizePx * 1.04f
            val ey = startY + lastIdx * pb.lineHeightPx + (singleH - emojiSz) * 0.5f
            for (i in 0 until min(3, min(pb.emojiPixels.size, pb.emojiSizes.size))) {
                if (cx + emojiSz > pb.textRect.right + 4) break
                val (ew, eh) = pb.emojiSizes[i]
                if (ew <= 0 || eh <= 0) continue
                val bmp = Bitmap.createBitmap(pb.emojiPixels[i], ew, eh, Bitmap.Config.ARGB_8888)
                canvas.drawBitmap(bmp, null, RectF(cx, ey, cx + emojiSz, ey + emojiSz), imgPaint)
                bmp.recycle()
                cx += emojiSz + 4f
            }
        }

        if (pb.truncated) {
            val bw = max(22f, pb.fontSizePx * 0.85f)
            val bh = max(16f, pb.fontSizePx * 0.62f)
            val br = RectF(r.right - bw, r.bottom - bh, r.right.toFloat(), r.bottom.toFloat())
            badgePaint.color = Color.argb(240, 235, 130, 40)
            canvas.drawRoundRect(br, 6f, 6f, badgePaint)
            badgeTextPaint.textSize = bh * 0.85f
            val bfm = badgeTextPaint.fontMetrics
            canvas.drawText("…", br.centerX(), br.centerY() - (bfm.ascent + bfm.descent) * 0.5f, badgeTextPaint)
        } else if (pb.hasNotes) {
            val dot = max(7f, min(11f, pb.fontSizePx * 0.30f))
            badgePaint.color = Color.argb(220, 86, 180, 233)
            canvas.drawCircle(r.right - dot - 4f, r.top + dot + 3f, dot * 0.5f, badgePaint)
        }

        canvas.restore()
    }
}
