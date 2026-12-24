package com.contextlens.translator.service

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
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
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.MediaStore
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
import com.contextlens.translator.vision.BatchOcrOutput
import com.contextlens.translator.vision.BubbleDetector
import com.contextlens.translator.vision.KeyboardState
import com.contextlens.translator.vision.KoreanOcrEngine
import com.contextlens.translator.vision.UnmaskedDiffTracker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

private data class ScanSignature(
    val header: String,
    val layout: List<Pair<String, BoxRect>>,
    val ocr: BatchOcrOutput,
)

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
    private var quickMenuView: View? = null
    private var quickMenuParams: WindowManager.LayoutParams? = null
    private var quickMenuPauseLabel: TextView? = null
    private var quickMenuPauseIcon: TextView? = null
    private var quickMenuPauseBadge: GradientDrawable? = null
    private var quickMenuBurstLabel: TextView? = null
    private var quickMenuRecordLabel: TextView? = null
    private var quickMenuRecordIcon: TextView? = null
    private var quickMenuRecordBadge: GradientDrawable? = null
    private var quickMenuVisible = false
    private var screenRecorder: MediaRecorder? = null
    private var recordPfd: ParcelFileDescriptor? = null
    private var recordUri: android.net.Uri? = null
    @Volatile
    private var isScreenRecording = false
    @Volatile
    private var recordIncludeOverlays = false
    @Volatile
    private var preventAccidentalDismiss = false
    private var recordStartedAtMs = 0L
    private var recordTickerJob: Job? = null
    private var emptyHeaderRetryCount = 0
    private var recordPumpJob: Job? = null
    private val captureLock = Any()
    private var lastSharedFrame: Bitmap? = null
    private var replyToastView: View? = null
    private var replyToastParams: WindowManager.LayoutParams? = null
    private var replyToastKorean: TextView? = null
    private var replyToastNote: TextView? = null
    private var replyToastDismissJob: Job? = null
    private var lastAutoReplyDraft: String = ""
    private var lastAutoReplySuggestions: List<ReplySuggestion> = emptyList()
    private var replyCardView: View? = null
    private var replyCardParams: WindowManager.LayoutParams? = null
    private var replyDraftInput: EditText? = null
    private var replyStatusView: TextView? = null
    private var replyListContainer: LinearLayout? = null
    private var replyScrollView: ScrollView? = null
    private var replyCardFocusable = false

    private var scanJob: Job? = null
    private var autoLoopJob: Job? = null
    private var burstProducerJob: Job? = null
    private var burstConsumerJob: Job? = null
    private var burstDrainJob: Job? = null
    private var burstFrameChannel: Channel<Bitmap>? = null
    private val burstQueuedCount = AtomicInteger(0)
    private var bgTranslateJob: Job? = null
    private var replyJob: Job? = null
    private var lastPlaced: List<PlacedBubble> = emptyList()
    private var lastScreenContext: List<ContextTurn> = emptyList()
    private var lastRoi: BoxRect = BoxRect(0, 150, 720, 1200)
    private var lastDetectedSig: ScanSignature? = null
    private var lastSettingsFp: String = ""
    private var lastInputBarCrop: Bitmap? = null
    private var lastInputBarRect: BoxRect? = null
    private var lastKeyboardTopY = -1
    private var isPaused = false
    private var isAccessibilityMode = false
    private var a11yProbedOnce = false
    private var isCapturedContentVisible = true
    private var isKeyboardOpen = false
    private var isBurstCapturing = false
    private var burstCapturedCount = 0
    private var burstSyncedAlerted = false
    private val burstTouchedSessions = linkedSetOf<Long>()
    private val burstBaselineBySession = hashMapOf<Long, Set<Long>>()
    private var bgTranslateDone = 0
    private var bgTranslateTotal = 0
    private var bgTranslateArtist = ""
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
                stopScreenRecording(announce = false)
                _state.update { it.copy(statusText = "螢幕擷取已停止") }
                stopSelf()
            }
        }

        override fun onCapturedContentVisibilityChanged(isVisible: Boolean) {
            mainHandler.post { handleCapturedContentVisibilityChanged(isVisible) }
        }
    }

    private fun handleCapturedContentVisibilityChanged(visible: Boolean) {
        if (isCapturedContentVisible == visible) return
        isCapturedContentVisible = visible
        if (!visible) {
            // Single-app screen share moved to Recents / Home / background — auto-hide ALL overlays immediately
            scanJob?.cancel()
            replyJob?.cancel()
            isScanning = false
            isTranslatingReply = false
            autoPendingScan = false
            pillPool?.clearAll()
            lastPlaced = emptyList()
            lastDetectedSig = null
            setNotesVisible(false)
            setQuickMenuVisible(false)
            setReplyCardVisible(false)
            hideReplyToast()
            bubbleView?.visibility = View.GONE
            _state.update {
                it.copy(
                    statusText = "目標應用程式在背景，已自動隱藏覆蓋層",
                    placedBubbles = emptyList(),
                )
            }
        } else {
            // User returned to the shared app — seamlessly restore floating orb & auto-translation
            updatePillAppearance()
            bubbleView?.visibility = View.VISIBLE
            _state.update {
                it.copy(
                    statusText = when {
                        isPaused -> "已暫停（點懸浮球開啟功能表即可恢復）"
                        isBurstCapturing -> "純掃描中（並行抓幀）"
                        else -> "自動監控中"
                    }
                )
            }
            if (!isPaused && !isBurstCapturing && !overlayHiddenByUser && !isKeyboardOpen) {
                diffTracker.reset()
                autoPendingScan = true
                lastAutoChangeMs = System.currentTimeMillis() - 250L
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
            ACTION_TOGGLE_BURST -> {
                if (isPaused) setPaused(false)
                if (isBurstCapturing) stopBurstCaptureAndTranslate() else startBurstCapture()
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
            ACTION_ACCESSIBILITY_WAKE -> {
                if (isAccessibilityMode) {
                    handleCapturedContentVisibilityChanged(true)
                }
                return START_STICKY
            }
            ACTION_ACCESSIBILITY_SLEEP -> {
                if (isAccessibilityMode) {
                    handleCapturedContentVisibilityChanged(false)
                }
                return START_STICKY
            }
            ACTION_UPGRADE_PROJECTION -> {
                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
                val resultData: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(EXTRA_RESULT_DATA)
                }
                if (resultCode != Activity.RESULT_OK || resultData == null) {
                    return START_STICKY
                }
                val afterAction = intent.getStringExtra(com.contextlens.translator.ProjectionGrantActivity.EXTRA_AFTER_ACTION)
                val incOverlays = intent.getBooleanExtra(com.contextlens.translator.ProjectionGrantActivity.EXTRA_INCLUDE_OVERLAYS, false)

                isAccessibilityMode = false
                unregisterAccessibilityHooks()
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
                if (bubbleView == null) attachOverlayViews()
                updatePillAppearance()
                applySettings()
                _state.update { it.copy(isRunning = true, isAccessibilityMode = false) }
                when (afterAction) {
                    com.contextlens.translator.ProjectionGrantActivity.ACTION_RECORD -> {
                        mainHandler.postDelayed({ startScreenRecording(includeOverlays = incOverlays) }, 120L)
                    }
                    com.contextlens.translator.ProjectionGrantActivity.ACTION_BURST -> {
                        mainHandler.postDelayed({ startBurstCapture() }, 120L)
                    }
                }
                return START_STICKY
            }
            ACTION_START_ACCESSIBILITY -> {
                if (!Settings.canDrawOverlays(this) || ContextLensAccessibilityService.instance == null) {
                    stopSelf()
                    return START_NOT_STICKY
                }
                isAccessibilityMode = true
                a11yProbedOnce = false
                isCapturedContentVisible = true
                isPaused = false
                isKeyboardOpen = false
                isBurstCapturing = false
                isScreenRecording = false
                burstCapturedCount = 0
                burstSyncedAlerted = false
                bgTranslateDone = 0
                bgTranslateTotal = 0
                bgTranslateArtist = ""
                keyboardClosedStreak = 0
                overlayHiddenByUser = false
                lastInputBarRect = null
                lastKeyboardTopY = -1
                osImeTopScreenY = -1
                cumulativeScrollDy = 0
                app.coordinator.resetScrollAnchor()
                recycleInputBarCrop()
                teardownProjection()
                updateDisplayMetrics()

                ServiceCompat.startForeground(
                    this,
                    NOTIF_ID,
                    buildNotification(),
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                    } else {
                        0
                    },
                )
                registerAccessibilityHooks()
                attachOverlayViews()
                updatePillAppearance()
                applySettings()
                val s = app.settingsStore.load()
                _state.update {
                    it.copy(
                        isRunning = true,
                        isAccessibilityMode = true,
                        isPaused = false,
                        isKeyboardOpen = false,
                        isScreenRecording = false,
                        statusText = "無障礙自動翻譯中",
                        displayMode = s.displayMode,
                    )
                }
                return START_STICKY
            }
            ACTION_START -> {
                if (!Settings.canDrawOverlays(this)) {
                    _state.update { it.copy(isRunning = false, statusText = "缺少懸浮視窗權限") }
                    stopSelf()
                    return START_NOT_STICKY
                }
                isAccessibilityMode = false
                unregisterAccessibilityHooks()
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
                isBurstCapturing = false
                isScreenRecording = false
                burstCapturedCount = 0
                burstSyncedAlerted = false
                bgTranslateDone = 0
                bgTranslateTotal = 0
                bgTranslateArtist = ""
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
                        isAccessibilityMode = false,
                        isPaused = false,
                        isKeyboardOpen = false,
                        isScreenRecording = false,
                        statusText = "自動監控中",
                        displayMode = s.displayMode,
                    )
                }
                return START_STICKY
            }
        }
        return START_NOT_STICKY
    }

    private fun registerAccessibilityHooks() {
        ContextLensAccessibilityService.onTargetAppScrolled = { dy ->
            mainHandler.post {
                if (!isAccessibilityMode || !isCapturedContentVisible || isPaused || overlayHiddenByUser) return@post
                if ((pillPool?.activeCount ?: 0) > 0) {
                    pillPool?.clearAll()
                    lastPlaced = emptyList()
                    lastDetectedSig = null
                }
                if (dy != 0) {
                    cumulativeScrollDy = (cumulativeScrollDy - dy).coerceIn(-1200, 1200)
                }
                lastAutoChangeMs = System.currentTimeMillis()
                autoPendingScan = true
            }
        }
        ContextLensAccessibilityService.onTargetAppWindowSwitched = {
            mainHandler.post {
                if (!isAccessibilityMode || !isCapturedContentVisible || isPaused || overlayHiddenByUser || isKeyboardOpen) return@post
                // Switching between chat list <-> chatroom inside the same app
                pillPool?.clearAll()
                lastPlaced = emptyList()
                lastDetectedSig = null
                lastAutoChangeMs = System.currentTimeMillis()
                autoPendingScan = true
            }
        }
        ContextLensAccessibilityService.onTargetAppContentChanged = {
            mainHandler.post {
                if (!isAccessibilityMode || !isCapturedContentVisible || isPaused || overlayHiddenByUser || isKeyboardOpen) return@post
                // CRITICAL: NEVER re-scan on generic content changes (e.g. blinking input cursor)
                // once pills are already rendered on screen — that causes an infinite hide/show flicker loop!
                // Only use content changes to catch chatroom messages finishing initial load while 0 pills are shown.
                if ((pillPool?.activeCount ?: 0) > 0 || isScanning) return@post
                val now = System.currentTimeMillis()
                if ((now - lastAutoChangeMs) >= 350L) {
                    lastAutoChangeMs = now
                    autoPendingScan = true
                }
            }
        }
    }

    private fun unregisterAccessibilityHooks() {
        ContextLensAccessibilityService.onTargetAppScrolled = null
        ContextLensAccessibilityService.onTargetAppContentChanged = null
        ContextLensAccessibilityService.onTargetAppWindowSwitched = null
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
        stopScreenRecording(announce = false)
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
            onDoubleTapBubble = {},
            onSwipeDismiss = { swipedOlder -> onUserSwipedOnBubble(swipedOlder) },
            onBringTopControlsToFront = { bringControlsToFront() },
            isPreventAccidentalDismiss = { preventAccidentalDismiss },
        )

        // 2. Sleek frosted floating orb (inspired by One UI 7 Air Command)
        val sizePx = dp(46)
        val container = FrameLayout(this)
        val bg = GradientDrawable(
            GradientDrawable.Orientation.TL_BR,
            intArrayOf(COLOR_PILL_TRANSLATE_START, COLOR_PILL_TRANSLATE_END),
        ).apply {
            shape = GradientDrawable.OVAL
            setStroke(dp(1), Color.argb(135, 255, 255, 255))
        }
        container.background = bg
        container.elevation = dp(8).toFloat()
        bubbleBg = bg

        val lbl = TextView(this).apply {
            text = "譯"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            gravity = Gravity.CENTER
            setShadowLayer(4f, 0f, 1f, Color.argb(90, 0, 0, 0))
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
            x = screenW - sizePx - dp(10)
            y = (screenH * 0.42f).roundToInt()
        }
        setupBubbleTouch(container, bp)
        windowManager.addView(container, bp)
        bubbleView = container
        bubbleParams = bp

        // 3. One UI 7 frosted quick-menu, auto-copy toast banner, notes drawer, & reply helper card
        buildQuickMenu()
        buildReplyToastBanner()
        buildNotesDrawer()
        buildReplyHelperCard()
    }

    private fun updatePillAppearance() {
        val lbl = bubbleLabel
        val bg = bubbleBg
        if (isPaused) {
            lbl?.text = "⏸"
            lbl?.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            bg?.colors = intArrayOf(COLOR_PILL_PAUSED_START, COLOR_PILL_PAUSED_END)
            bg?.setStroke(dp(1), Color.argb(100, 255, 255, 255))
            bubbleView?.alpha = 0.78f
            applyRecordingChrome()
            return
        }
        bubbleView?.alpha = 1.0f
        bg?.setStroke(dp(1), Color.argb(145, 255, 255, 255))
        if (isBurstCapturing) {
            val txt = when {
                burstSyncedAlerted -> "✓"
                burstCapturedCount > 0 -> "+${min(999, burstCapturedCount)}"
                else -> "錄"
            }
            lbl?.text = txt
            lbl?.setTextSize(TypedValue.COMPLEX_UNIT_SP, if (txt.length >= 3) 12f else 15.5f)
            bg?.colors = if (burstSyncedAlerted) {
                intArrayOf(COLOR_PILL_BURST_SYNCED_START, COLOR_PILL_BURST_SYNCED_END)
            } else {
                intArrayOf(COLOR_PILL_BURST_START, COLOR_PILL_BURST_END)
            }
            applyRecordingChrome()
            return
        }
        val label = when {
            isScanning || isTranslatingReply -> "…"
            isKeyboardOpen -> "韓"
            else -> "譯"
        }
        lbl?.text = label
        lbl?.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
        bg?.colors = if (isKeyboardOpen) {
            intArrayOf(COLOR_PILL_REPLY_START, COLOR_PILL_REPLY_END)
        } else {
            intArrayOf(COLOR_PILL_TRANSLATE_START, COLOR_PILL_TRANSLATE_END)
        }
        applyRecordingChrome()
    }

    private fun applyRecordingChrome() {
        if (isScreenRecording) {
            bubbleBg?.setStroke(dp(3), Color.rgb(244, 63, 94))
        } else {
            bubbleBg?.setStroke(dp(1), Color.argb(if (isPaused) 100 else 135, 255, 255, 255))
        }
    }

    private fun buildQuickMenu() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(16), dp(12))
            background = GradientDrawable().apply {
                setColor(Color.argb(232, 46, 48, 56)) // One UI 7 frosted dark slate
                cornerRadius = dp(24).toFloat()
                setStroke(dp(1), Color.argb(60, 255, 255, 255))
            }
            elevation = dp(12).toFloat()
            visibility = View.GONE
        }

        fun menuRow(
            iconText: String,
            badgeStart: Int,
            badgeEnd: Int,
            titleText: String,
            onClick: () -> Unit,
        ): Triple<LinearLayout, TextView, Pair<TextView, GradientDrawable>> {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(4), dp(8), dp(6), dp(8))
                setOnClickListener {
                    setQuickMenuVisible(false)
                    onClick()
                }
            }
            val badgeBg = GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                intArrayOf(badgeStart, badgeEnd),
            ).apply { shape = GradientDrawable.OVAL }
            val icon = TextView(this).apply {
                text = iconText
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                background = badgeBg
                layoutParams = LinearLayout.LayoutParams(dp(36), dp(36))
            }
            val title = TextView(this).apply {
                text = titleText
                setTextColor(Color.rgb(244, 246, 250))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { marginStart = dp(12) }
            }
            row.addView(icon)
            row.addView(title)
            return Triple(row, title, icon to badgeBg)
        }

        val (pauseRow, pauseTitle, pauseIconPair) = menuRow(
            "⏸", Color.rgb(245, 158, 11), Color.rgb(217, 119, 6), "暫停翻譯"
        ) { setPaused(!isPaused) }
        quickMenuPauseLabel = pauseTitle
        quickMenuPauseIcon = pauseIconPair.first
        quickMenuPauseBadge = pauseIconPair.second

        val (burstRow, burstTitle, _) = menuRow(
            "⚡", Color.rgb(16, 185, 129), Color.rgb(5, 150, 105), "極速純掃描"
        ) {
            if (isPaused) setPaused(false)
            if (isBurstCapturing) stopBurstCaptureAndTranslate() else startBurstCapture()
        }
        quickMenuBurstLabel = burstTitle

        val (recordRow, recordTitle, recordIconPair) = menuRow(
            "●", Color.rgb(244, 63, 94), Color.rgb(190, 18, 60), "錄影"
        ) {
            if (isScreenRecording) {
                stopScreenRecording(announce = true)
            } else {
                startScreenRecording(includeOverlays = app.settingsStore.load().recordIncludeOverlays)
            }
        }
        quickMenuRecordLabel = recordTitle
        quickMenuRecordIcon = recordIconPair.first
        quickMenuRecordBadge = recordIconPair.second

        val (replyRow, _, _) = menuRow(
            "韓", Color.rgb(139, 92, 246), Color.rgb(109, 40, 217), "韓文回覆助手"
        ) { openReplyHelperManual() }

        val (stopRow, _, _) = menuRow(
            "✕", Color.rgb(239, 68, 68), Color.rgb(185, 28, 28), "結束服務"
        ) { stopSelf() }

        root.addView(pauseRow)
        root.addView(burstRow)
        root.addView(recordRow)
        root.addView(replyRow)
        root.addView(stopRow)

        val mp = WindowManager.LayoutParams(
            dp(232),
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dp(16)
            y = (screenH * 0.35f).roundToInt()
        }
        root.setOnTouchListener { _, ev ->
            if (ev.action == MotionEvent.ACTION_OUTSIDE) {
                setQuickMenuVisible(false)
                true
            } else {
                false
            }
        }
        windowManager.addView(root, mp)
        quickMenuView = root
        quickMenuParams = mp
    }

    private fun setQuickMenuVisible(show: Boolean) {
        quickMenuVisible = show
        val mv = quickMenuView ?: return
        val mp = quickMenuParams ?: return
        if (show) {
            if (isPaused) {
                quickMenuPauseLabel?.text = "開啟翻譯"
                quickMenuPauseIcon?.text = "▶"
                quickMenuPauseBadge?.colors = intArrayOf(Color.rgb(34, 197, 94), Color.rgb(21, 128, 61))
            } else {
                quickMenuPauseLabel?.text = "暫停翻譯"
                quickMenuPauseIcon?.text = "⏸"
                quickMenuPauseBadge?.colors = intArrayOf(Color.rgb(245, 158, 11), Color.rgb(217, 119, 6))
            }
            quickMenuBurstLabel?.text = if (isBurstCapturing) "完成掃描並翻譯" else "極速純掃描"
            refreshRecordMenuLabel()

            // Position right next to the floating orb (left or right side, vertically clamped)
            val bp = bubbleParams
            val menuW = dp(232)
            val estMenuH = dp(296)
            if (bp != null) {
                val onLeft = bp.x + bp.width / 2 < screenW / 2
                mp.x = if (onLeft) dp(14) else max(dp(14), screenW - menuW - dp(14))
                mp.y = (bp.y - estMenuH / 3).coerceIn(dp(48), max(dp(48), screenH - estMenuH - dp(40)))
            }
            runCatching { windowManager.updateViewLayout(mv, mp) }
            mv.visibility = View.VISIBLE
        } else {
            mv.visibility = View.GONE
            diffTracker.reset()
        }
    }

    private fun refreshRecordMenuLabel() {
        if (isScreenRecording) {
            val modeTag = if (recordIncludeOverlays) "含翻譯" else "原畫面"
            quickMenuRecordLabel?.text = "停止錄影 $modeTag ${recordClock()}"
            quickMenuRecordIcon?.text = "■"
            quickMenuRecordBadge?.colors = intArrayOf(Color.rgb(244, 63, 94), Color.rgb(153, 27, 27))
        } else {
            val includeOv = app.settingsStore.load().recordIncludeOverlays
            quickMenuRecordLabel?.text = if (includeOv) "錄影（含翻譯）" else "錄影（僅原畫面）"
            quickMenuRecordIcon?.text = "●"
            quickMenuRecordBadge?.colors = intArrayOf(Color.rgb(244, 63, 94), Color.rgb(190, 18, 60))
        }
    }

    private fun recordClock(): String {
        val sec = ((System.currentTimeMillis() - recordStartedAtMs) / 1000L).toInt().coerceAtLeast(0)
        return "%d:%02d".format(sec / 60, sec % 60)
    }

    /**
     * Explicit user screen recording sharing the single active MediaProjection VirtualDisplay
     * (Android 14/15 prohibits creating a second VirtualDisplay on the same token).
     * When `includeOverlays = true`, composites active translation pills and the floating orb onto
     * the video frame so single-app screen shares (e.g. WhatsApp demos) capture the full translated UI.
     */
    private fun startScreenRecording(includeOverlays: Boolean = false) {
        if (mediaProjection == null || imageReader == null) {
            if (isAccessibilityMode) {
                val i = Intent(this, com.contextlens.translator.ProjectionGrantActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    putExtra(com.contextlens.translator.ProjectionGrantActivity.EXTRA_AFTER_ACTION, com.contextlens.translator.ProjectionGrantActivity.ACTION_RECORD)
                    putExtra(com.contextlens.translator.ProjectionGrantActivity.EXTRA_INCLUDE_OVERLAYS, includeOverlays)
                }
                runCatching { startActivity(i) }
            } else {
                Toast.makeText(this, "尚未取得螢幕擷取權限", Toast.LENGTH_SHORT).show()
            }
            return
        }
        if (isScreenRecording) return
        val (w, h) = recordSize()
        val stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss"))
        val suffix = if (includeOverlays) "overlay" else "raw"
        val name = "ContextLens_${suffix}_$stamp.mp4"
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, name)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/ContextLens")
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }
        val uri = runCatching {
            contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
        }.getOrNull()
        if (uri == null) {
            Toast.makeText(this, "無法建立影片檔", Toast.LENGTH_SHORT).show()
            return
        }
        val pfd = runCatching { contentResolver.openFileDescriptor(uri, "w") }.getOrNull()
        if (pfd == null) {
            runCatching { contentResolver.delete(uri, null, null) }
            Toast.makeText(this, "無法寫入影片檔", Toast.LENGTH_SHORT).show()
            return
        }
        val recorder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            MediaRecorder(this)
        } else {
            @Suppress("DEPRECATION")
            MediaRecorder()
        }
        try {
            recorder.setVideoSource(MediaRecorder.VideoSource.SURFACE)
            recorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            recorder.setVideoEncoder(MediaRecorder.VideoEncoder.H264)
            recorder.setVideoSize(w, h)
            recorder.setVideoFrameRate(20)
            recorder.setVideoEncodingBitRate(recordBitrate(w, h))
            recorder.setOutputFile(pfd.fileDescriptor)
            recorder.prepare()
            val surface = recorder.surface
            recorder.start()
            screenRecorder = recorder
            recordPfd = pfd
            recordUri = uri
            recordIncludeOverlays = includeOverlays
            isScreenRecording = true
            recordStartedAtMs = System.currentTimeMillis()
            startRecordPump(surface, w, h, includeOverlays)
            startRecordTicker()
            updatePillAppearance()
            refreshNotification()
            val modeLabel = if (includeOverlays) "含翻譯與懸浮球" else "僅原畫面"
            _state.update { it.copy(isScreenRecording = true, statusText = "螢幕錄影中（$modeLabel）") }
            Toast.makeText(this, "開始錄影（$modeLabel），再點功能表「停止錄影」結束", Toast.LENGTH_SHORT).show()
        } catch (t: Throwable) {
            runCatching { recorder.reset() }
            runCatching { recorder.release() }
            runCatching { pfd.close() }
            runCatching { contentResolver.delete(uri, null, null) }
            Toast.makeText(this, "無法開始錄影：${t.message ?: t.javaClass.simpleName}", Toast.LENGTH_LONG).show()
        }
    }

    private fun startRecordPump(
        surface: android.view.Surface,
        targetW: Int,
        targetH: Int,
        includeOverlays: Boolean,
    ) {
        recordPumpJob?.cancel()
        recordPumpJob = serviceScope.launch(Dispatchers.Default) {
            val dst = Rect(0, 0, targetW, targetH)
            val paint = Paint(Paint.FILTER_BITMAP_FLAG)
            while (isActive && isScreenRecording) {
                val frame = acquireLatestBitmap(forRecorder = true)
                if (frame != null) {
                    try {
                        val canvas = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                            runCatching { surface.lockHardwareCanvas() }.getOrNull()
                        } else {
                            null
                        } ?: runCatching { surface.lockCanvas(null) }.getOrNull()
                        if (canvas != null) {
                            try {
                                canvas.drawBitmap(frame, null, dst, paint)
                                if (includeOverlays && screenW > 0 && screenH > 0) {
                                    val sx = targetW.toFloat() / screenW
                                    val sy = targetH.toFloat() / screenH
                                    withContext(Dispatchers.Main.immediate) {
                                        compositeOverlaysForVideo(canvas, sx, sy)
                                    }
                                }
                            } finally {
                                runCatching { surface.unlockCanvasAndPost(canvas) }
                            }
                        }
                    } finally {
                        if (!frame.isRecycled) frame.recycle()
                    }
                }
                delay(50L) // ~20fps shared with live OCR / Burst Capture
            }
        }
    }

    /** Composites active translation pills, reply toast, and floating orb onto the recording Canvas. */
    private fun compositeOverlaysForVideo(canvas: Canvas, sx: Float, sy: Float) {
        pillPool?.drawIntoCanvas(canvas, sx, sy)
        val toast = replyToastView
        val tp = replyToastParams
        if (toast != null && tp != null && toast.visibility == View.VISIBLE && toast.width > 0 && toast.height > 0) {
            canvas.save()
            canvas.scale(sx, sy)
            canvas.translate(tp.x.toFloat(), tp.y.toFloat())
            runCatching { toast.draw(canvas) }
            canvas.restore()
        }
        val bv = bubbleView
        val bp = bubbleParams
        if (bv != null && bp != null && bv.visibility == View.VISIBLE && bv.width > 0 && bv.height > 0) {
            canvas.save()
            canvas.scale(sx, sy)
            canvas.translate(bp.x.toFloat(), bp.y.toFloat())
            runCatching { bv.draw(canvas) }
            canvas.restore()
        }
    }

    private fun stopScreenRecording(announce: Boolean) {
        if (!isScreenRecording && screenRecorder == null && recordUri == null) return
        val wasRecording = isScreenRecording
        isScreenRecording = false
        recordPumpJob?.cancel()
        recordPumpJob = null
        recordTickerJob?.cancel()
        recordTickerJob = null
        synchronized(captureLock) {
            lastSharedFrame?.let { if (!it.isRecycled) it.recycle() }
            lastSharedFrame = null
        }
        val recorder = screenRecorder
        screenRecorder = null
        val pfd = recordPfd
        recordPfd = null
        val uri = recordUri
        recordUri = null
        val saved = if (recorder != null) {
            runCatching { recorder.stop() }.isSuccess
        } else {
            false
        }
        runCatching { recorder?.reset() }
        runCatching { recorder?.release() }
        runCatching { pfd?.close() }
        if (uri != null) {
            if (saved) {
                val done = ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }
                runCatching { contentResolver.update(uri, done, null, null) }
            } else {
                runCatching { contentResolver.delete(uri, null, null) }
            }
        }
        updatePillAppearance()
        refreshNotification()
        if (wasRecording) {
            _state.update {
                it.copy(
                    isScreenRecording = false,
                    statusText = if (saved) "錄影已儲存到影片/ContextLens" else it.statusText,
                )
            }
        }
        if (announce) {
            Toast.makeText(
                this,
                if (saved) "錄影已儲存到「影片 / ContextLens」" else "錄影太短，未儲存",
                Toast.LENGTH_LONG,
            ).show()
        }
    }

    private fun startRecordTicker() {
        recordTickerJob?.cancel()
        recordTickerJob = serviceScope.launch {
            var ticks = 0
            while (isActive && isScreenRecording) {
                delay(1000)
                ticks++
                if (quickMenuVisible) refreshRecordMenuLabel()
                if (ticks % 5 == 0) refreshNotification()
            }
        }
    }

    private fun recordSize(): Pair<Int, Int> {
        var w = captureW.coerceAtLeast(16)
        var h = captureH.coerceAtLeast(16)
        w = (w / 16) * 16
        h = (h / 16) * 16
        if (w < 16) w = 16
        if (h < 16) h = 16
        return w to h
    }

    private fun recordBitrate(w: Int, h: Int): Int =
        (w.toLong() * h * 20 * 14 / 100).toInt().coerceIn(2_000_000, 8_000_000)

    /** Compact auto-dismissing confirmation toast shown above the input bar after 1-tap auto-copy. */
    private fun buildReplyToastBanner() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(10), dp(14), dp(10))
            background = GradientDrawable().apply {
                setColor(Color.argb(242, 26, 24, 42))
                cornerRadius = dp(16).toFloat()
                setStroke(dp(1), Color.argb(140, 167, 139, 250))
            }
            elevation = dp(10).toFloat()
            visibility = View.GONE
            setOnClickListener {
                hideReplyToast()
                replyDraftInput?.setText(lastAutoReplyDraft)
                replyDraftInput?.setSelection(lastAutoReplyDraft.length)
                renderReplySuggestions(lastAutoReplySuggestions, 0L)
                setReplyCardVisible(true)
            }
        }
        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        topRow.addView(TextView(this).apply {
            text = "✓ 已複製韓文回覆（點剪貼簿貼上）"
            setTextColor(Color.rgb(196, 181, 253))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        topRow.addView(TextView(this).apply {
            text = "修改 ›"
            setTextColor(Color.rgb(160, 170, 190))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
        })
        root.addView(topRow)

        val ko = TextView(this).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, dp(4), 0, dp(2))
        }
        root.addView(ko)
        replyToastKorean = ko

        val note = TextView(this).apply {
            setTextColor(Color.rgb(168, 176, 196))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
        }
        root.addView(note)
        replyToastNote = note

        val tp = WindowManager.LayoutParams(
            max(dp(240), screenW - dp(32)),
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dp(16)
            y = (screenH * 0.36f).roundToInt()
        }
        windowManager.addView(root, tp)
        replyToastView = root
        replyToastParams = tp
    }

    private fun showAutoCopiedBanner(draft: String, best: ReplySuggestion, all: List<ReplySuggestion>) {
        lastAutoReplyDraft = draft
        lastAutoReplySuggestions = all
        val tv = replyToastView ?: return
        val tp = replyToastParams ?: return
        replyToastKorean?.text = best.korean
        replyToastNote?.text = best.note.ifBlank { "親切自然韓文" }
        replyToastNote?.visibility = if (best.note.isBlank()) View.GONE else View.VISIBLE

        val sy = screenH.toFloat() / max(1, captureH)
        val inputTop = when {
            lastInputBarRect != null -> (lastInputBarRect!!.top * sy).roundToInt()
            lastKeyboardTopY > 0 -> ((lastKeyboardTopY - captureH * 0.065f) * sy).roundToInt()
            else -> (screenH * 0.52f).roundToInt()
        }
        tp.width = max(dp(240), screenW - dp(32))
        tp.y = (inputTop - dp(104)).coerceIn(dp(44), max(dp(44), screenH - dp(160)))
        runCatching { windowManager.updateViewLayout(tv, tp) }
        tv.visibility = View.VISIBLE

        replyToastDismissJob?.cancel()
        replyToastDismissJob = serviceScope.launch {
            delay(4500L)
            hideReplyToast()
        }
    }

    private fun hideReplyToast() {
        replyToastDismissJob?.cancel()
        replyToastView?.visibility = View.GONE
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
        val mv = quickMenuView
        val mp = quickMenuParams
        if (quickMenuVisible && mv != null && mp != null) {
            runCatching {
                windowManager.removeViewImmediate(mv)
                windowManager.addView(mv, mp)
            }
        }
        val tv = replyToastView
        val tp = replyToastParams
        if (tv != null && tp != null && tv.visibility == View.VISIBLE) {
            runCatching {
                windowManager.removeViewImmediate(tv)
                windowManager.addView(tv, tp)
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
        lastDetectedSig = null
        overlayHiddenByUser = false
        diffTracker.reset()
        lastAutoChangeMs = System.currentTimeMillis()
        autoPendingScan = true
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

        val btnRescan = chipBtn("重掃") {
            overlayHiddenByUser = false
            lastDetectedSig = null
            if (!isKeyboardOpen && !isBurstCapturing) triggerScan(isAuto = false)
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
        lastDetectedSig = null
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
        if (isPaused || isBurstCapturing) {
            setQuickMenuVisible(!quickMenuVisible)
            return
        }
        if (replyCardVisible) {
            setReplyCardVisible(false)
            return
        }
        if (quickMenuVisible) {
            setQuickMenuVisible(false)
            return
        }
        if (isTranslatingReply) return
        if (isKeyboardOpen || osHintKbTopCaptureY() != null) {
            triggerReplyTranslate(preCapturedFrame = null, preRect = lastInputBarRect)
            return
        }
        if (isScanning) {
            setQuickMenuVisible(true)
            return
        }

        // Quick live keyboard check in case user opened the keyboard right before tapping the pill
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
            // Keyboard is closed: open the One UI 7 style floating quick menu
            setQuickMenuVisible(true)
        }
    }

    private fun triggerReplyTranslate(preCapturedFrame: Bitmap?, preRect: BoxRect?) {
        replyJob?.cancel()
        replyJob = serviceScope.launch {
            isTranslatingReply = true
            hideReplyToast()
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
                    if (wasPillVisible) bubbleView?.visibility = View.VISIBLE
                }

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
                            withContext(Dispatchers.Main.immediate) { updateInputBarCrop(f, rect) }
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

                if (draft.isBlank()) {
                    // Couldn't read input box: open editable card so user can type directly
                    replyDraftInput?.setText("")
                    replyListContainer?.removeAllViews()
                    replyStatusView?.text = "未能從輸入框讀到文字，請直接輸入後點「翻譯」（會自動複製）。"
                    setReplyCardVisible(true)
                    return@launch
                }

                // 1-tap auto-copy mode: translate directly to the best friendly Korean & copy immediately!
                runReplyTranslationLocked(draft, autoCopyAndToast = !wasCardVisible)
            } catch (e: DeepSeekApiException) {
                Toast.makeText(this@TranslatorOverlayService, e.message ?: "DeepSeek 錯誤", Toast.LENGTH_LONG).show()
                if (replyCardVisible) replyStatusView?.text = e.message ?: "DeepSeek 錯誤"
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                Toast.makeText(this@TranslatorOverlayService, "讀取或翻譯失敗：${e.message?.take(50)}", Toast.LENGTH_SHORT).show()
            } finally {
                ownedFrame?.let { if (!it.isRecycled) it.recycle() }
                if (wasPillVisible) bubbleView?.visibility = View.VISIBLE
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
                runReplyTranslationLocked(draft, autoCopyAndToast = false)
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

    private suspend fun runReplyTranslationLocked(draft: String, autoCopyAndToast: Boolean) {
        val settings = app.settingsStore.load()
        if (!settings.hasAnyApiKey) {
            Toast.makeText(this, "尚未設定 DEEPSEEK_API_KEY", Toast.LENGTH_LONG).show()
            if (replyCardVisible) replyStatusView?.text = "尚未設定 DEEPSEEK_API_KEY，請先至主程式「設定」填入。"
            return
        }
        if (replyCardVisible) {
            replyListContainer?.removeAllViews()
            replyStatusView?.text = "依近期對話脈絡翻譯成親切韓文中…"
        }
        val extraCtx = lastScreenContext
        val result = withContext(Dispatchers.IO) {
            app.coordinator.translateUserReply(draft, settings, extraContext = extraCtx)
        }
        val best = result.suggestions.firstOrNull()
        if (best != null) {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            cm?.setPrimaryClip(ClipData.newPlainText("ContextLens reply", best.korean))
            vibrateShort()
        }
        if (autoCopyAndToast && best != null) {
            showAutoCopiedBanner(draft, best, result.suggestions)
        } else {
            replyDraftInput?.setText(draft)
            replyDraftInput?.setSelection(draft.length)
            renderReplySuggestions(result.suggestions, result.latencyMs)
            if (!replyCardVisible) setReplyCardVisible(true)
            if (best != null) {
                Toast.makeText(this, "已自動複製親切韓文回覆", Toast.LENGTH_SHORT).show()
            }
        }
        _state.update {
            it.copy(
                lastLatencyMs = result.latencyMs,
                apiCalls = it.apiCalls + 1,
                statusText = if (best != null) "已自動複製親切韓文（${result.latencyMs}ms）" else "未能產生韓文回覆",
            )
        }
    }

    private fun setPaused(paused: Boolean) {
        if (isPaused == paused) return
        isPaused = paused
        if (paused) {
            scanJob?.cancel()
            replyJob?.cancel()
            abortBurstPipeline()
            isScanning = false
            isTranslatingReply = false
            isBurstCapturing = false
            burstCapturedCount = 0
            burstSyncedAlerted = false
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
            lastDetectedSig = null
            setNotesVisible(false)
            setReplyCardVisible(false)
            setQuickMenuVisible(false)
            hideReplyToast()
            // Keep the subtle frosted gray orb visible when paused so the user can always tap to resume without needing the notification shade
            updatePillAppearance()
            bubbleView?.visibility = View.VISIBLE
            _state.update {
                it.copy(
                    isPaused = true,
                    isKeyboardOpen = false,
                    isBurstCapturing = false,
                    burstCapturedCount = 0,
                    burstSyncedToExisting = false,
                    statusText = "已暫停（點懸浮球開啟功能表即可恢復）",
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
        preventAccidentalDismiss = app.settingsStore.load().preventAccidentalDismiss
        autoLoopJob?.cancel()
        autoPendingScan = false
        diffTracker.reset()
        if (isPaused || isBurstCapturing) return
        autoLoopJob = serviceScope.launch {
            if (lastPlaced.isEmpty() && !overlayHiddenByUser && !isKeyboardOpen && !replyCardVisible && !isBurstCapturing) {
                delay(if (isAccessibilityMode) 60L else 300L)
                if (!isScanning && !overlayHiddenByUser && !isPaused && !isKeyboardOpen && !replyCardVisible && !isBurstCapturing) {
                    triggerScan(isAuto = true)
                }
            }
            runAutoWatchLoop()
        }
    }

    private fun vibrateShort() {
        runCatching {
            val effect = VibrationEffect.createOneShot(90L, VibrationEffect.DEFAULT_AMPLITUDE)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vm = getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
                vm?.defaultVibrator?.vibrate(effect)
            } else {
                @Suppress("DEPRECATION")
                val v = getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
                v?.vibrate(effect)
            }
        }
    }

    private fun abortBurstPipeline() {
        burstProducerJob?.cancel()
        burstConsumerJob?.cancel()
        burstDrainJob?.cancel()
        burstProducerJob = null
        burstConsumerJob = null
        burstDrainJob = null
        burstFrameChannel?.let { ch ->
            ch.close()
            while (true) {
                val bmp = ch.tryReceive().getOrNull() ?: break
                if (!bmp.isRecycled) bmp.recycle()
            }
        }
        burstFrameChannel = null
        burstQueuedCount.set(0)
    }

    private fun startBurstCapture() {
        if (isBurstCapturing || isPaused) return
        if (isAccessibilityMode && mediaProjection == null) {
            val i = Intent(this, com.contextlens.translator.ProjectionGrantActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                putExtra(com.contextlens.translator.ProjectionGrantActivity.EXTRA_AFTER_ACTION, com.contextlens.translator.ProjectionGrantActivity.ACTION_BURST)
            }
            runCatching { startActivity(i) }
            return
        }
        scanJob?.cancel()
        autoLoopJob?.cancel()
        replyJob?.cancel()
        abortBurstPipeline()
        app.coordinator.resetScrollAnchor()
        isScanning = false
        isTranslatingReply = false
        autoPendingScan = false
        overlayHiddenByUser = false
        pillPool?.clearAll()
        lastPlaced = emptyList()
        lastDetectedSig = null
        setNotesVisible(false)
        setReplyCardVisible(false)
        setQuickMenuVisible(false)

        isBurstCapturing = true
        burstCapturedCount = 0
        burstSyncedAlerted = false
        burstTouchedSessions.clear()
        burstBaselineBySession.clear()
        val channel = Channel<Bitmap>(capacity = 24)
        burstFrameChannel = channel
        burstQueuedCount.set(0)
        updatePillAppearance()
        _state.update {
            it.copy(
                isBurstCapturing = true,
                burstCapturedCount = 0,
                burstSyncedToExisting = false,
                statusText = "純掃描中（並行抓幀）：可用正常速度滑動，滑完點懸浮球開始翻譯",
                placedBubbles = emptyList(),
            )
        }
        refreshNotification()
        Toast.makeText(this, "極速純掃描開始（並行緩衝）：可正常速度滑動，滑完點懸浮球結束", Toast.LENGTH_SHORT).show()
        burstProducerJob = serviceScope.launch { runBurstProducer(channel) }
        burstConsumerJob = serviceScope.launch { runBurstConsumer(channel) }
    }

    /**
     * Ultra-lightweight Producer (~110ms cadence, ~1ms luma diff): grabs frames continuously without
     * ever blocking on ML Kit OCR, enqueueing only frames where the chat region actually moved.
     */
    private suspend fun runBurstProducer(channel: Channel<Bitmap>) {
        var lastGrid: IntArray? = null
        while (serviceScope.isActive && isBurstCapturing && !isPaused) {
            delay(110L)
            val frame = acquireLatestBitmap() ?: continue

            val grid = sampleChatLumaGrid(frame)
            val prev = lastGrid
            if (prev != null && meanGridDiff(prev, grid) < 4.5f) {
                frame.recycle()
                continue
            }

            if (channel.trySend(frame).isSuccess) {
                lastGrid = grid
                val queued = burstQueuedCount.incrementAndGet()
                if (queued >= 3) {
                    _state.update {
                        it.copy(statusText = "純掃描已收錄 $burstCapturedCount 則（緩衝待處理 $queued 幀）")
                    }
                }
            } else {
                // Bounded queue full (24 frames in RAM) — drop frame safely without leaking
                frame.recycle()
            }
        }
    }

    /** Samples a 16x24 luma grid over the central chat region (~1ms) for fast scroll-motion gating. */
    private fun sampleChatLumaGrid(frame: Bitmap): IntArray {
        val cols = 16
        val rows = 24
        val out = IntArray(cols * rows)
        val w = frame.width
        val h = frame.height
        val x0 = (w * 0.14f).roundToInt().coerceIn(0, max(0, w - 1))
        val x1 = (w * 0.86f).roundToInt().coerceIn(x0 + 1, w)
        val y0 = (h * 0.14f).roundToInt().coerceIn(0, max(0, h - 1))
        val y1 = (h * 0.86f).roundToInt().coerceIn(y0 + 1, h)
        var idx = 0
        for (r in 0 until rows) {
            val py = (y0 + (y1 - y0) * r / rows).coerceIn(0, h - 1)
            for (c in 0 until cols) {
                val px = (x0 + (x1 - x0) * c / cols).coerceIn(0, w - 1)
                val p = frame.getPixel(px, py)
                out[idx++] = (((p shr 16) and 0xFF) * 77 + ((p shr 8) and 0xFF) * 150 + (p and 0xFF) * 29) shr 8
            }
        }
        return out
    }

    /**
     * Samples the left avatar strip (x=1%..12%) and right edge (x=88%..98%) which are NEVER covered
     * by translation pills, allowing live scroll-drift detection even while partial pills are visible.
     */
    private fun sampleScrollAnchorGrid(frame: Bitmap): IntArray {
        val cols = 8
        val rows = 24
        val out = IntArray(cols * rows)
        val w = frame.width
        val h = frame.height
        val y0 = (h * 0.14f).roundToInt().coerceIn(0, max(0, h - 1))
        val y1 = (h * 0.86f).roundToInt().coerceIn(y0 + 1, h)
        val xs = intArrayOf(
            (w * 0.02f).roundToInt().coerceIn(0, w - 1),
            (w * 0.05f).roundToInt().coerceIn(0, w - 1),
            (w * 0.08f).roundToInt().coerceIn(0, w - 1),
            (w * 0.11f).roundToInt().coerceIn(0, w - 1),
            (w * 0.89f).roundToInt().coerceIn(0, w - 1),
            (w * 0.92f).roundToInt().coerceIn(0, w - 1),
            (w * 0.95f).roundToInt().coerceIn(0, w - 1),
            (w * 0.98f).roundToInt().coerceIn(0, w - 1),
        )
        var idx = 0
        for (r in 0 until rows) {
            val py = (y0 + (y1 - y0) * r / rows).coerceIn(0, h - 1)
            for (c in 0 until cols) {
                val p = frame.getPixel(xs[c], py)
                out[idx++] = (((p shr 16) and 0xFF) * 77 + ((p shr 8) and 0xFF) * 150 + (p and 0xFF) * 29) shr 8
            }
        }
        return out
    }

    private fun meanGridDiff(a: IntArray, b: IntArray): Float {
        if (a.size != b.size || a.isEmpty()) return 255f
        var sum = 0
        for (i in a.indices) sum += abs(a[i] - b[i])
        return sum.toFloat() / a.size
    }

    /**
     * Background Consumer: drains frames from the bounded channel in order, runs offline BubbleDetector
     * + ML Kit OCR + fuzzy timeline ingestion, and recycles every bitmap immediately after OCR.
     */
    private suspend fun runBurstConsumer(channel: Channel<Bitmap>) {
        var lastBurstSig: ScanSignature? = null
        val maxGap = (captureW * 0.065f).roundToInt()
        val maxDx = (captureW * 0.055f).roundToInt()

        for (frame in channel) {
            try {
                if (isPaused) continue
                val settings = app.settingsStore.load()
                val det = withContext(Dispatchers.Default) {
                    BubbleDetector.detect(frame, preserveEmojis = false)
                }
                if (det.isBlank) continue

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

                val rawHeaderTitle = withContext(Dispatchers.Default) {
                    ocrEngine.readHeaderTitle(frame, det.chatRoi.top)
                }
                val batchOcr = withContext(Dispatchers.Default) {
                    ocrEngine.readScreenBatch(frame, det.bubbles, pairedQuoteIndices, det.dateDividerRects)
                }
                val sig = ScanSignature(rawHeaderTitle, det.bubbles.map { it.visualHash to it.bodyRect }, batchOcr)
                if (sig == lastBurstSig) continue

                val validBubbles = mutableListOf<DetectedBubble>()
                for (i in det.bubbles.indices) {
                    val b = det.bubbles[i]
                    val ocr = batchOcr.bubbles[i]
                    if (KoreanOcrEngine.isVoiceNoteText(ocr.bodyText)) continue
                    if (!KoreanOcrEngine.isTranslatable(ocr.bodyText, requireHangul = settings.requireHangul)) continue
                    validBubbles.add(
                        b.copy(
                            ocrText = ocr.bodyText,
                            replyToText = ocr.replyToText,
                            quoteHeaderText = ocr.quoteHeaderText,
                            sentTimeMin = ocr.sentTimeMin,
                        )
                    )
                }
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
                if (validBubbles.isEmpty() && batchOcr.dateDividers.isEmpty()) continue
                if (com.contextlens.translator.nlp.ArtistNormalizer.normalizeKey(rawHeaderTitle).isEmpty()) continue

                val res = withContext(Dispatchers.IO) {
                    val packId = app.glossaryEngine.currentPack().id
                    val (sid, _) = app.coordinator.resolveArtistSession(rawHeaderTitle, packId)
                    val baseline = burstBaselineBySession.getOrPut(sid) {
                        app.coordinator.snapshotVerifiedIds(sid)
                    }
                    app.coordinator.ingestBurstScreen(
                        bubbles = validBubbles,
                        settings = settings,
                        rawArtistTitle = rawHeaderTitle,
                        dateDividers = batchOcr.dateDividers,
                        baselineVerifiedIds = baseline,
                    )
                }

                lastBurstSig = sig
                if (res.sessionId > 0L) burstTouchedSessions.add(res.sessionId)
                val prevCount = burstCapturedCount
                burstCapturedCount += res.newlyAddedCount
                val newlySynced = res.hitExistingVerifiedAnchor && !burstSyncedAlerted
                if (newlySynced) {
                    burstSyncedAlerted = true
                    vibrateShort()
                    Toast.makeText(
                        this@TranslatorOverlayService,
                        "✓ 已銜接上次紀錄（新增 $burstCapturedCount 則），點綠色懸浮球開始背景翻譯",
                        Toast.LENGTH_LONG,
                    ).show()
                }
                val remQ = (burstQueuedCount.get() - 1).coerceAtLeast(0)
                if (burstCapturedCount != prevCount || newlySynced || res.autoHealedCount > 0 || remQ > 0) {
                    updatePillAppearance()
                    val status = buildString {
                        if (res.artistName.isNotBlank() && res.artistName != "未分類") append(res.artistName).append(" · ")
                        append("純掃描已收錄 $burstCapturedCount 則")
                        if (remQ > 0) append("（緩衝 $remQ 幀）")
                        if (burstSyncedAlerted) append(" · ✓已銜接上次紀錄")
                        else if (res.autoHealedCount > 0) append(" · 自動歸位 ${res.autoHealedCount}")
                    }
                    _state.update {
                        it.copy(
                            activeArtistName = res.artistName,
                            burstCapturedCount = burstCapturedCount,
                            burstSyncedToExisting = burstSyncedAlerted,
                            statusText = status,
                        )
                    }
                    refreshNotification()
                }
            } finally {
                if (!frame.isRecycled) frame.recycle()
                burstQueuedCount.decrementAndGet().coerceAtLeast(0)
            }
        }
    }

    private fun stopBurstCaptureAndTranslate() {
        if (!isBurstCapturing) return
        isBurstCapturing = false
        burstProducerJob?.cancel()
        burstProducerJob = null

        val ch = burstFrameChannel
        val consumer = burstConsumerJob
        burstFrameChannel = null
        burstConsumerJob = null
        ch?.close()

        val pendingFrames = burstQueuedCount.get().coerceAtLeast(0)
        if (pendingFrames > 0) {
            _state.update {
                it.copy(
                    isBurstCapturing = false,
                    statusText = "正在消化最後 $pendingFrames 幀緩衝畫面，隨即開始背景翻譯…",
                )
            }
            refreshNotification()
        }

        burstDrainJob?.cancel()
        burstDrainJob = serviceScope.launch {
            if (consumer != null) {
                val finished = withTimeoutOrNull(8_000L) { consumer.join() }
                if (finished == null) {
                    consumer.cancel()
                    ch?.let {
                        while (true) {
                            val bmp = it.tryReceive().getOrNull() ?: break
                            if (!bmp.isRecycled) bmp.recycle()
                        }
                    }
                }
            }
            burstQueuedCount.set(0)
            val sessions = burstTouchedSessions.toList()
            val captured = burstCapturedCount
            burstCapturedCount = 0
            burstSyncedAlerted = false
            burstTouchedSessions.clear()
            burstBaselineBySession.clear()

            updatePillAppearance()
            _state.update {
                it.copy(
                    isBurstCapturing = false,
                    burstCapturedCount = 0,
                    burstSyncedToExisting = false,
                    statusText = if (captured > 0) "純掃描完成（收錄 $captured 則），啟動背景批次翻譯…" else "純掃描已結束",
                )
            }
            refreshNotification()
            applySettings()

            if (sessions.isNotEmpty()) {
                startBackgroundBatchTranslate(sessions)
            }
        }
    }

    private fun startBackgroundBatchTranslate(sessions: List<Long>) {
        app.startBackgroundBatchTranslate(sessions)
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
        var lastKbCheckMs = 0L
        while (serviceScope.isActive) {
            if (isAccessibilityMode) {
                // Event-driven Accessibility mode: zero 16ms polling; scroll/content events from
                // ContextLensAccessibilityService dismiss pills instantaneously and schedule a 200ms settled scan.
                delay(50L)
                if (!isCapturedContentVisible || isPaused || isScanning || notesVisible || replyCardVisible || quickMenuVisible || isTranslatingReply) continue
                val imeTop = osHintKbTopCaptureY()
                if (imeTop != null && imeTop > 0 && !isKeyboardOpen) {
                    val kbBox = BoxRect.fromLtrb(0, (imeTop - captureH * 0.08f).toInt().coerceAtLeast(0), captureW, imeTop)
                    handleKeyboardDetected(com.contextlens.translator.vision.KeyboardState(isOpen = true, keyboardTopY = imeTop, inputBarRect = kbBox))
                    continue
                } else if ((imeTop == null || imeTop <= 0) && isKeyboardOpen) {
                    keyboardClosedStreak++
                    if (keyboardClosedStreak >= 2) handleKeyboardClosed()
                    continue
                }
                if (overlayHiddenByUser) continue
                val now = System.currentTimeMillis()
                if (autoPendingScan && !isScanning && !isKeyboardOpen && (now - lastAutoChangeMs) >= 200L) {
                    autoPendingScan = false
                    val dir = when {
                        cumulativeScrollDy >= 24 -> ScrollDirection.OLDER
                        cumulativeScrollDy <= -24 -> ScrollDirection.NEWER
                        else -> ScrollDirection.NONE
                    }
                    cumulativeScrollDy = 0
                    triggerScan(isAuto = true, scrollDir = dir)
                }
                continue
            }

            val hasPillsNow = (pillPool?.activeCount ?: 0) > 0
            // Instant dismiss on any movement (16ms watch), then re-attach 200ms after scroll stops
            val loopDelay = when {
                hasPillsNow && !overlayHiddenByUser -> 16L
                autoPendingScan -> 25L
                else -> 80L
            }
            delay(loopDelay)
            if (!isCapturedContentVisible || isPaused || isScanning || notesVisible || replyCardVisible || quickMenuVisible || isTranslatingReply) continue
            val frame = acquireLatestBitmap() ?: continue

            val now = System.currentTimeMillis()
            val shouldCheckKb = isKeyboardOpen || (now - lastKbCheckMs) >= 180L
            if (shouldCheckKb) {
                lastKbCheckMs = now
                val hintY = osHintKbTopCaptureY()
                val kb = withContext(Dispatchers.Default) {
                    BubbleDetector.detectKeyboard(frame, hintY)
                }
                if (kb.isOpen) {
                    updateInputBarCrop(frame, kb.inputBarRect)
                    frame.recycle()
                    handleKeyboardDetected(kb)
                    continue
                } else {
                    // Visual detector confirmed no keyboard — purge any stale OS WindowInsets hint immediately
                    osImeTopScreenY = -1
                    if (isKeyboardOpen) {
                        frame.recycle()
                        keyboardClosedStreak++
                        if (keyboardClosedStreak >= 2) {
                            handleKeyboardClosed()
                        }
                        continue
                    }
                }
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

            if (stats.scrollDy != 0) {
                cumulativeScrollDy = (cumulativeScrollDy + stats.scrollDy).coerceIn(-1200, 1200)
            }
            val moved = stats.scrollDy != 0 || (stats.meanDiff >= 1.8f && stats.changedFrac >= 0.008f)
            if (moved) {
                if ((pillPool?.activeCount ?: 0) > 0) {
                    // Hide pills immediately on ANY movement (no scroll tracking)
                    pillPool?.clearAll()
                    lastPlaced = emptyList()
                    lastDetectedSig = null
                }
                lastAutoChangeMs = now
                autoPendingScan = true
            }
            if (autoPendingScan && !isScanning && !isKeyboardOpen && (now - lastAutoChangeMs) >= 200L) {
                autoPendingScan = false
                val dir = when {
                    cumulativeScrollDy >= 24 -> ScrollDirection.OLDER
                    cumulativeScrollDy <= -24 -> ScrollDirection.NEWER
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
                if (isAccessibilityMode) {
                    val a11y = ContextLensAccessibilityService.instance
                    if (a11y != null) {
                        if (!a11yProbedOnce) {
                            a11yProbedOnce = true
                            val summary = a11y.probeTextTreeSummary()
                            com.contextlens.translator.data.DiagnosticLog.log("A11Y_TREE", summary)
                        }
                        frame = a11y.captureScreenshotBitmap(captureW, captureH)
                    }
                } else {
                    for (attempt in 0 until 5) {
                        frame = acquireLatestBitmap()
                        if (frame != null) break
                        delay(28L)
                    }
                }

                if (wasNotes) notesView?.visibility = View.VISIBLE

                if (frame == null) {
                    if (hadActivePills) pillPool?.setTemporarilyHidden(false)
                    if (!isAuto) _state.update { it.copy(statusText = "尚無新畫面，請稍後再試") }
                    return@launch
                }

                // Snapshot lightweight luma grids of the captured frame (<1ms) so we can verify
                // before rendering that the user has NOT scrolled while OCR / LLM API was in flight.
                val capturedChatGrid = sampleChatLumaGrid(frame)
                val capturedAnchorGrid = sampleScrollAnchorGrid(frame)
                fun isScreenStillAligned(): Boolean {
                    if (isAccessibilityMode) {
                        // In Accessibility mode, TYPE_VIEW_SCROLLED immediately sets autoPendingScan = true
                        return !autoPendingScan && isCapturedContentVisible
                    }
                    val live = acquireLatestBitmap() ?: return true
                    return try {
                        val anchorDiff = meanGridDiff(capturedAnchorGrid, sampleScrollAnchorGrid(live))
                        if (anchorDiff >= 4.5f) return false
                        if ((pillPool?.activeCount ?: 0) == 0) {
                            val chatDiff = meanGridDiff(capturedChatGrid, sampleChatLumaGrid(live))
                            if (chatDiff >= 3.5f) return false
                        }
                        true
                    } finally {
                        if (!live.isRecycled) live.recycle()
                    }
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
                    lastDetectedSig = null
                    _state.update { it.copy(statusText = "畫面為全黑（可能受 FLAG_SECURE 保護）") }
                    return@launch
                }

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

                // The same bubble layout can have a newly readable date divider or side clock.
                val detSig = ScanSignature(rawHeaderTitle, det.bubbles.map { it.visualHash to it.bodyRect }, batchOcr)
                if (isAuto && hadActivePills && detSig == lastDetectedSig && settingsFp == lastSettingsFp && lastPlaced.isNotEmpty() && isScreenStillAligned()) {
                    pillPool?.setTemporarilyHidden(false)
                    return@launch
                }
                if (hadActivePills) pillPool?.clearAll()

                // Guard against transient room-entry banners (e.g. "HAPPY ANNIVERSARY D+10") that briefly
                // obscure the top chatroom title and would otherwise create a stray "未分類" room.
                if (com.contextlens.translator.nlp.ArtistNormalizer.normalizeKey(rawHeaderTitle).isEmpty()) {
                    if (isAuto && emptyHeaderRetryCount < 2) {
                        emptyHeaderRetryCount++
                        lastAutoChangeMs = System.currentTimeMillis()
                        autoPendingScan = true
                        return@launch
                    }
                } else {
                    emptyHeaderRetryCount = 0
                }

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
                    lastDetectedSig = null
                    if (notesVisible) renderNotesList()
                    _state.update { it.copy(statusText = "目前畫面未偵測到待翻譯韓文氣泡", placedBubbles = emptyList()) }
                    return@launch
                }

                if (!settings.hasAnyApiKey) {
                    _state.update { it.copy(statusText = "尚未設定 DEEPSEEK_API_KEY") }
                    return@launch
                }

                var screenMovedDuringScan = false
                suspend fun renderMap(
                    byId: Map<String, com.contextlens.translator.data.TranslationResult>,
                    keys: Map<String, String>,
                ): List<PlacedBubble> {
                    if (screenMovedDuringScan) return emptyList()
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
                        // Verify live screen hasn't scrolled while OCR/LLM was in flight so pills
                        // NEVER flash at stale coordinates or misalign with moved bubbles.
                        if (!isScreenStillAligned()) {
                            screenMovedDuringScan = true
                            pillPool?.clearAll()
                            lastPlaced = emptyList()
                            lastDetectedSig = null
                            diffTracker.reset()
                            lastAutoChangeMs = System.currentTimeMillis()
                            autoPendingScan = true
                            return@withContext
                        }
                        lastPlaced = placed
                        pillPool?.render(placed, det.chatRoi, screenW, screenH, captureW, captureH)
                    }
                    return if (screenMovedDuringScan) emptyList() else placed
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
                if (screenMovedDuringScan) {
                    // User scrolled during translation; translations are already saved in cache/DB,
                    // and autoPendingScan will immediately re-align on the settled screen.
                    return@launch
                }
                lastPlaced = finalPlaced
                lastScreenContext = validBubbles.map { ContextTurn(it.ocrText, it.replyToText) }
                lastDetectedSig = detSig
                lastSettingsFp = settingsFp
                diffTracker.reset()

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
                lastDetectedSig = null
                _state.update { it.copy(statusText = e.message ?: "DeepSeek 錯誤") }
                notesStatusView?.text = e.message
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                pillPool?.clearAll()
                lastDetectedSig = null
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

    private fun acquireLatestBitmap(forRecorder: Boolean = false): Bitmap? = synchronized(captureLock) {
        val reader = imageReader ?: return null
        val image: Image? = try {
            reader.acquireLatestImage()
        } catch (_: Exception) {
            null
        }
        val fresh = if (image != null) {
            try {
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
        } else {
            null
        }

        if (isScreenRecording) {
            if (fresh != null) {
                lastSharedFrame?.let { if (!it.isRecycled) it.recycle() }
                lastSharedFrame = fresh
            }
            val shared = lastSharedFrame
            if (shared != null && !shared.isRecycled) {
                return runCatching { shared.copy(Bitmap.Config.ARGB_8888, false) }.getOrNull()
            }
            return null
        }
        return fresh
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
        val toggleBurstIntent = PendingIntent.getService(
            this, 4, Intent(this, TranslatorOverlayService::class.java).apply { action = ACTION_TOGGLE_BURST },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val stopIntent = PendingIntent.getService(
            this, 1, Intent(this, TranslatorOverlayService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val title = when {
            isScreenRecording && !isBurstCapturing && bgTranslateTotal == 0 -> "ContextLens 錄影中 ${recordClock()}"
            isPaused && bgTranslateTotal > 0 -> "ContextLens 背景翻譯中（$bgTranslateDone/$bgTranslateTotal）"
            isPaused -> "ContextLens 已暫停"
            isBurstCapturing && burstSyncedAlerted -> "ContextLens 純掃描已銜接（+$burstCapturedCount 則）"
            isBurstCapturing -> "ContextLens 純掃描記錄中（+$burstCapturedCount 則）"
            bgTranslateTotal > 0 -> "ContextLens 背景翻譯中（$bgTranslateDone/$bgTranslateTotal）"
            isKeyboardOpen -> "ContextLens 暫停翻譯（鍵盤開啟中）"
            else -> "ContextLens 自動翻譯中"
        }
        val text = when {
            isScreenRecording && isBurstCapturing -> "錄影中 ${recordClock()}，同時純掃描。停止錄影後存到「影片/ContextLens」"
            isScreenRecording -> "正在錄製螢幕（無聲音），停止後存到「影片/ContextLens」"
            isBurstCapturing -> "僅本機離線 OCR（不打 API），滑完點「完成掃描」開始背景批次翻譯"
            bgTranslateTotal > 0 -> "正在背景大包裝翻譯「$bgTranslateArtist」，可切去其他 App 或鎖屏"
            isPaused -> "已隱藏譯文覆蓋層，點懸浮球或「開啟」免重授權恢復"
            isKeyboardOpen -> "點懸浮球「韓」一鍵翻成親切韓文並自動複製"
            else -> "僅本機記憶體 OCR，只傳送純文字（點懸浮球可開功能表）"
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
            .setOnlyAlertOnce(true)
            .setContentIntent(openIntent)
            .addAction(0, if (isPaused) "開啟" else "暫停", togglePauseIntent)
            .addAction(0, if (isBurstCapturing) "完成掃描" else "純掃描", toggleBurstIntent)
            .addAction(0, "結束", stopIntent)
            .build()
    }

    private fun dp(v: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).roundToInt()

    override fun onDestroy() {
        unregisterAccessibilityHooks()
        isAccessibilityMode = false
        stopScreenRecording(announce = false)
        autoLoopJob?.cancel()
        abortBurstPipeline()
        scanJob?.cancel()
        replyJob?.cancel()
        replyToastDismissJob?.cancel()
        serviceScope.cancel()
        recycleInputBarCrop()
        pillPool?.destroy()
        pillPool = null
        imeProbeView?.let { runCatching { windowManager.removeView(it) } }
        bubbleView?.let { runCatching { windowManager.removeView(it) } }
        quickMenuView?.let { runCatching { windowManager.removeView(it) } }
        replyToastView?.let { runCatching { windowManager.removeView(it) } }
        notesView?.let { runCatching { windowManager.removeView(it) } }
        replyCardView?.let { runCatching { windowManager.removeView(it) } }
        imeProbeView = null
        bubbleView = null
        bubbleBg = null
        quickMenuView = null
        quickMenuParams = null
        replyToastView = null
        replyToastParams = null
        notesView = null
        replyCardView = null
        replyCardParams = null
        ocrEngine.close()
        teardownProjection()
        _state.update {
            it.copy(
                isRunning = false,
                isAccessibilityMode = false,
                isPaused = false,
                isKeyboardOpen = false,
                isBurstCapturing = false,
                isScreenRecording = false,
                burstCapturedCount = 0,
                burstSyncedToExisting = false,
                bgTranslateDone = 0,
                bgTranslateTotal = 0,
                activeArtistName = "",
                placedBubbles = emptyList(),
            )
        }
        super.onDestroy()
    }

    companion object {
        const val ACTION_START = "com.contextlens.translator.START"
        const val ACTION_START_ACCESSIBILITY = "com.contextlens.translator.START_ACCESSIBILITY"
        const val ACTION_UPGRADE_PROJECTION = "com.contextlens.translator.UPGRADE_PROJECTION"
        const val ACTION_ACCESSIBILITY_WAKE = "com.contextlens.translator.A11Y_WAKE"
        const val ACTION_ACCESSIBILITY_SLEEP = "com.contextlens.translator.A11Y_SLEEP"
        const val ACTION_STOP = "com.contextlens.translator.STOP"
        const val ACTION_TOGGLE_PAUSE = "com.contextlens.translator.TOGGLE_PAUSE"
        const val ACTION_TOGGLE_BURST = "com.contextlens.translator.TOGGLE_BURST"
        const val ACTION_RESCAN = "com.contextlens.translator.RESCAN"
        const val ACTION_RELOAD_SETTINGS = "com.contextlens.translator.RELOAD"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"
        const val EXTRA_BOUND_PACKAGE = "bound_package"
        private const val LEGACY_CHANNEL_ID = "contextlens_projection"
        private const val CHANNEL_ID = "contextlens_controls_v2"
        private const val NOTIF_ID = 4201
        private val COLOR_PILL_TRANSLATE_START = Color.argb(226, 40, 120, 240)
        private val COLOR_PILL_TRANSLATE_END = Color.argb(226, 79, 70, 229)
        private val COLOR_PILL_PAUSED_START = Color.argb(192, 92, 96, 108)
        private val COLOR_PILL_PAUSED_END = Color.argb(192, 64, 68, 78)
        private val COLOR_PILL_REPLY_START = Color.argb(236, 124, 92, 255)
        private val COLOR_PILL_REPLY_END = Color.argb(236, 168, 85, 247)
        private val COLOR_PILL_BURST_START = Color.argb(236, 16, 185, 129)
        private val COLOR_PILL_BURST_END = Color.argb(236, 5, 150, 105)
        private val COLOR_PILL_BURST_SYNCED_START = Color.argb(242, 20, 184, 166)
        private val COLOR_PILL_BURST_SYNCED_END = Color.argb(242, 13, 148, 136)

        private val _state = MutableStateFlow(OverlaySnapshot())
        val state: StateFlow<OverlaySnapshot> = _state.asStateFlow()

        fun reportBgTranslateProgress(done: Int, total: Int, artist: String) {
            _state.update {
                it.copy(
                    bgTranslateDone = done,
                    bgTranslateTotal = total,
                    statusText = "背景批次翻譯中（$done/$total）· $artist",
                )
            }
        }

        fun reportBgTranslateDone(cacheHits: Int, apiCalls: Int, message: String?) {
            _state.update {
                it.copy(
                    bgTranslateDone = 0,
                    bgTranslateTotal = 0,
                    cacheHits = it.cacheHits + cacheHits,
                    apiCalls = it.apiCalls + apiCalls,
                    statusText = message ?: it.statusText,
                )
            }
        }

        fun reportBgTranslateError(message: String) {
            _state.update {
                it.copy(
                    bgTranslateDone = 0,
                    bgTranslateTotal = 0,
                    statusText = message,
                )
            }
        }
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
    private val isPreventAccidentalDismiss: () -> Boolean,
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
        val view = BubblePillView(context, onDoubleTapBubble, onSwipeDismiss, isPreventAccidentalDismiss).apply {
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
        val bleedX = 1
        val bleedY = 1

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

    fun shiftAllBy(dyScreenPx: Int, roiTopPx: Int, roiBotPx: Int) {
        if (dyScreenPx == 0) return
        for (slot in slots) {
            if (!slot.active) continue
            slot.expectedY += dyScreenPx
            slot.params.y = slot.expectedY + calibratedOffsetY
            slot.renderSig = "" // force exact resnap after scrolling stops
            val pillTop = slot.expectedY
            val pillBot = slot.expectedY + slot.params.height
            if (pillBot <= roiTopPx || pillTop >= roiBotPx) {
                if (slot.view.visibility != View.GONE) {
                    slot.view.visibility = View.GONE
                }
            } else {
                if (slot.view.visibility != View.VISIBLE) {
                    slot.view.visibility = View.VISIBLE
                }
                runCatching { windowManager.updateViewLayout(slot.view, slot.params) }
            }
        }
    }

    fun drawIntoCanvas(canvas: Canvas, sx: Float, sy: Float) {
        for (slot in slots) {
            if (!slot.active || slot.view.visibility != View.VISIBLE) continue
            if (slot.view.width <= 0 || slot.view.height <= 0) continue
            canvas.save()
            canvas.scale(sx, sy)
            canvas.translate(slot.expectedX.toFloat(), slot.expectedY.toFloat())
            runCatching { slot.view.draw(canvas) }
            canvas.restore()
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
    private val isPreventAccidentalDismiss: () -> Boolean,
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
                    val shouldDismiss = if (isPreventAccidentalDismiss()) {
                        dy > swipeSlopPx && dy > dx * 1.2f
                    } else {
                        dy > 2f || dx > 2f
                    }
                    if (!dismissed && !holding && shouldDismiss) {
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
