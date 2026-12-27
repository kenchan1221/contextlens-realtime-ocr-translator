package com.contextlens.translator.service

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.InputMethodManager
import androidx.core.content.ContextCompat
import com.contextlens.translator.ContextLensApp
import com.contextlens.translator.data.DiagnosticLog
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.coroutines.resume

/**
 * Official Android AccessibilityService powering zero-prompt App Binding & Auto-Wake:
 *  - Detects when the user enters or leaves any user-selected bound app (e.g. from a notification tap)
 *    and automatically wakes or sleeps [TranslatorOverlayService] without opening ContextLens.
 *  - Delivers native scroll/content-change events for instant pill dismissal & 200ms settle scans.
 *  - Captures on-demand frames via Android 11+ [AccessibilityService.takeScreenshot] (zero MediaProjection
 *    consent dialogs) and probes [rootInActiveWindow] for A1 text-node availability.
 */
class ContextLensAccessibilityService : AccessibilityService() {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val screenshotMutex = Mutex()
    private var lastScreenshotAtMs = 0L
    private var lastContentNotifyMs = 0L
    private var lastContentWakeMs = 0L
    private var lastScrollLogMs = 0L
    private var lastAutoWakeMs = 0L
    private var activeBoundPackage: String? = null
    private var suppressedAutoWakePackage: String? = null
    private var pendingSleepRunnable: Runnable? = null
    private var cachedImePackages: Set<String> = emptySet()
    private var lastImeRefreshMs = 0L

    fun isInBoundApp(): Boolean = activeBoundPackage != null

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        _isConnected.value = true
        refreshImePackages()
        DiagnosticLog.log("A11Y", "ContextLensAccessibilityService connected")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        val pkg = event.packageName?.toString()?.trim().orEmpty()
        if (pkg.isEmpty()) return

        when (event.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> handleWindowStateChanged(pkg, event.className?.toString().orEmpty())
            AccessibilityEvent.TYPE_VIEW_SCROLLED -> {
                if (activeBoundPackage != null && pkg == activeBoundPackage) {
                    val dy = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) event.scrollDeltaY else 0
                    val now = System.currentTimeMillis()
                    if (now - lastScrollLogMs >= 600L) {
                        lastScrollLogMs = now
                        DiagnosticLog.log("A11Y_EVT", "SCROLL pkg=$pkg dy=$dy")
                    }
                    onTargetAppScrolled?.invoke(dy)
                }
            }
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> {
                if (activeBoundPackage != null && pkg == activeBoundPackage) {
                    val cls = event.className?.toString().orEmpty()
                    if (cls.contains("EditText", ignoreCase = true)) return
                    val now = System.currentTimeMillis()
                    if (now - lastContentNotifyMs >= 250L) {
                        lastContentNotifyMs = now
                        onTargetAppContentChanged?.invoke()
                    }
                } else if (activeBoundPackage == null && pkg != suppressedAutoWakePackage) {
                    val now = System.currentTimeMillis()
                    if (now - lastContentWakeMs >= 800L) {
                        lastContentWakeMs = now
                        val app = application as? ContextLensApp
                        val (autoWakeEnabled, bound) = app?.settingsStore?.loadAutoWakeConfig()
                            ?: (false to emptySet())
                        if (autoWakeEnabled && pkg in bound) {
                            val activeRootPkg = runCatching {
                                val r = rootInActiveWindow
                                val p = r?.packageName?.toString()?.trim().orEmpty()
                                @Suppress("DEPRECATION")
                                r?.recycle()
                                p
                            }.getOrDefault("")
                            if (activeRootPkg == pkg) {
                                DiagnosticLog.log("A11Y", "Fallback content-change auto-wake for bound app: $pkg")
                                handleWindowStateChanged(pkg, event.className?.toString().orEmpty())
                            }
                        }
                    }
                }
            }
        }
    }

    private fun handleWindowStateChanged(pkg: String, cls: String) {
        if (pkg == "com.android.systemui") {
            if (!isProjectionGrantActive()) {
                onSystemUiOpened?.invoke()
            }
            return
        }
        if (isProjectionGrantActive() && pkg !in ((application as? ContextLensApp)?.settingsStore?.loadAutoWakeConfig()?.second.orEmpty())) {
            return
        }
        if (shouldIgnorePackage(pkg, cls)) return
        val app = application as? ContextLensApp ?: return
        val (autoWakeEnabled, bound) = app.settingsStore.loadAutoWakeConfig()
        if (!autoWakeEnabled || bound.isEmpty()) {
            if (activeBoundPackage != null || suppressedAutoWakePackage != null) {
                pendingSleepRunnable?.let { mainHandler.removeCallbacks(it) }
                pendingSleepRunnable = null
                activeBoundPackage = null
                suppressedAutoWakePackage = null
                _currentBoundPackage.value = ""
                val snap = TranslatorOverlayService.state.value
                if (snap.isRunning && snap.isAccessibilityMode) {
                    val intent = Intent(this, TranslatorOverlayService::class.java).apply {
                        action = TranslatorOverlayService.ACTION_ACCESSIBILITY_SLEEP
                    }
                    runCatching { startService(intent) }
                }
            }
            return
        }

        if (pkg in bound) {
            pendingSleepRunnable?.let { mainHandler.removeCallbacks(it) }
            pendingSleepRunnable = null

            // User explicitly tapped "結束服務" while inside this app: stay off until they leave and re-enter
            if (pkg == suppressedAutoWakePackage) {
                activeBoundPackage = pkg
                DiagnosticLog.log("A11Y_EVT", "WIN pkg=$pkg cls=$cls (suppressed)")
                return
            }

            val wasBound = activeBoundPackage == pkg
            activeBoundPackage = pkg
            _currentBoundPackage.value = pkg

            if (!Settings.canDrawOverlays(this)) return

            val snap = TranslatorOverlayService.state.value
            if (!snap.isRunning || TranslatorOverlayService.isStopping) {
                val now = System.currentTimeMillis()
                if (now - lastAutoWakeMs < 350L) return
                lastAutoWakeMs = now
                DiagnosticLog.log("A11Y", "Auto-wake starting overlay for bound app: $pkg cls=$cls")
                val intent = Intent(this, TranslatorOverlayService::class.java).apply {
                    action = TranslatorOverlayService.ACTION_START_ACCESSIBILITY
                    putExtra(TranslatorOverlayService.EXTRA_BOUND_PACKAGE, pkg)
                }
                runCatching { ContextCompat.startForegroundService(this, intent) }
            } else if (snap.isAccessibilityMode) {
                if (!wasBound || snap.isPaused) {
                    DiagnosticLog.log("A11Y_EVT", "WAKE pkg=$pkg cls=$cls")
                    val intent = Intent(this, TranslatorOverlayService::class.java).apply {
                        action = TranslatorOverlayService.ACTION_ACCESSIBILITY_WAKE
                        putExtra(TranslatorOverlayService.EXTRA_BOUND_PACKAGE, pkg)
                    }
                    runCatching { startService(intent) }
                } else {
                    // Window transition inside the same bound app (e.g. chat list -> chatroom)
                    DiagnosticLog.log("A11Y_EVT", "WIN_SWITCH pkg=$pkg cls=$cls")
                    onTargetAppWindowSwitched?.invoke()
                }
            }
        } else if (activeBoundPackage != null || suppressedAutoWakePackage != null) {
            if (activeBoundPackage == null) {
                val activeRootPkg = runCatching {
                    val r = rootInActiveWindow
                    val p = r?.packageName?.toString()?.trim().orEmpty()
                    @Suppress("DEPRECATION")
                    r?.recycle()
                    p
                }.getOrDefault("")
                if (activeRootPkg.isEmpty() || activeRootPkg !in bound) {
                    suppressedAutoWakePackage = null
                }
                return
            }
            // Debounce sleep by 350ms so brief transient dialogs/activities or Samsung One UI
            // delayed launcher-exit animations don't prematurely kill the overlay.
            pendingSleepRunnable?.let { mainHandler.removeCallbacks(it) }
            val r = Runnable {
                pendingSleepRunnable = null
                val activeRootPkg = runCatching {
                    val root = rootInActiveWindow
                    val p = root?.packageName?.toString()?.trim().orEmpty()
                    @Suppress("DEPRECATION")
                    root?.recycle()
                    p
                }.getOrDefault("")
                val (_, currentBound) = (application as? ContextLensApp)?.settingsStore?.loadAutoWakeConfig()
                    ?: (false to emptySet())
                if (activeRootPkg.isNotEmpty() && activeRootPkg in currentBound) {
                    DiagnosticLog.log(
                        "A11Y",
                        "Ignored stray leave event ($pkg); active window is still $activeRootPkg",
                    )
                    return@Runnable
                }
                activeBoundPackage = null
                suppressedAutoWakePackage = null
                _currentBoundPackage.value = ""
                val snap = TranslatorOverlayService.state.value
                val recentlyWoken = System.currentTimeMillis() - lastAutoWakeMs in 0..2_500L
                if ((snap.isRunning && snap.isAccessibilityMode) || recentlyWoken) {
                    DiagnosticLog.log("A11Y", "Auto-stop leaving bound app -> $pkg (activeRoot=$activeRootPkg)")
                    val intent = Intent(this, TranslatorOverlayService::class.java).apply {
                        action = TranslatorOverlayService.ACTION_ACCESSIBILITY_SLEEP
                    }
                    runCatching { startService(intent) }
                }
            }
            pendingSleepRunnable = r
            mainHandler.postDelayed(r, 350L)
        }
    }

    private fun shouldIgnorePackage(pkg: String, cls: String = ""): Boolean {
        // Ignore our own overlay windows/dialogs/toasts, but DO NOT ignore switching to
        // ContextLens's MainActivity so activeBoundPackage cleanly transitions when the user
        // switches Bubble -> ContextLens -> Bubble!
        if (pkg == packageName) {
            return !cls.contains("MainActivity", ignoreCase = true)
        }
        if (pkg == "android" || pkg == "com.android.systemui") return true
        if (pkg.contains("permissioncontroller", ignoreCase = true)) return true
        if (pkg.contains("inputmethod", ignoreCase = true) || pkg.contains("keyboard", ignoreCase = true)) return true
        val now = System.currentTimeMillis()
        if (now - lastImeRefreshMs > 30_000L) refreshImePackages()
        return pkg in cachedImePackages
    }

    private fun refreshImePackages() {
        lastImeRefreshMs = System.currentTimeMillis()
        runCatching {
            val imm = getSystemService(INPUT_METHOD_SERVICE) as? InputMethodManager
            cachedImePackages = imm?.enabledInputMethodList?.map { it.packageName }?.toSet().orEmpty()
        }
    }

    /**
     * Zero-screenshot, zero-OCR A1 chat extractor: walks [rootInActiveWindow] in ~2ms and returns
     * exact room title, chat ROI, message bubbles with native screen coordinates, side timestamps,
     * centered date dividers, reply quote cards, and bottom EditText draft text.
     */
    fun extractCurrentChatScreen(
        screenW: Int,
        screenH: Int,
        requireHangul: Boolean,
    ): AccessibilityScreenSnapshot? {
        val root = runCatching { rootInActiveWindow }.getOrNull() ?: return null
        return try {
            AccessibilityChatExtractor.extract(root, screenW, screenH, requireHangul)
        } finally {
            @Suppress("DEPRECATION")
            runCatching { root.recycle() }
        }
    }

    /**
     * Finds the active chatroom's bottom EditText across `rootInActiveWindow` and interactive
     * application windows (ignoring ContextLens's own overlay windows and the IME window).
     * Caller MUST recycle the returned node.
     */
    private fun findActiveChatEditText(): AccessibilityNodeInfo? {
        var bestNode: AccessibilityNodeInfo? = null
        var bestScore = Int.MIN_VALUE
        val rect = Rect()

        fun walk(node: AccessibilityNodeInfo?, depth: Int, windowBonus: Int) {
            if (node == null || depth > 20) return
            val cls = node.className?.toString().orEmpty()
            val isEdit = node.isEditable || cls.contains("EditText", ignoreCase = true)
            if (isEdit && node.isVisibleToUser) {
                node.getBoundsInScreen(rect)
                if (rect.width() > 60 && rect.height() > 24) {
                    // Prefer focused EditText, otherwise the lowest visible EditText (chat input bar)
                    val score = windowBonus + (if (node.isFocused) 10_000 else 0) + rect.bottom
                    if (score > bestScore) {
                        bestNode?.let {
                            @Suppress("DEPRECATION")
                            runCatching { it.recycle() }
                        }
                        bestScore = score
                        bestNode = AccessibilityNodeInfo.obtain(node)
                    }
                }
            }
            val count = node.childCount
            for (i in 0 until count) {
                val child = runCatching { node.getChild(i) }.getOrNull() ?: continue
                walk(child, depth + 1, windowBonus)
                @Suppress("DEPRECATION")
                runCatching { child.recycle() }
            }
        }

        val activeRoot = runCatching { rootInActiveWindow }.getOrNull()
        if (activeRoot != null) {
            try {
                if (activeRoot.packageName?.toString() != packageName) {
                    walk(activeRoot, 0, windowBonus = 20_000)
                }
            } finally {
                @Suppress("DEPRECATION")
                runCatching { activeRoot.recycle() }
            }
        }

        if (bestNode == null) {
            val allWindows = runCatching { windows }.getOrNull().orEmpty()
            for (w in allWindows) {
                if (w.type != android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION) continue
                val wRoot = runCatching { w.root }.getOrNull() ?: continue
                try {
                    if (wRoot.packageName?.toString() == packageName) continue
                    walk(wRoot, 0, windowBonus = if (w.isActive || w.isFocused) 15_000 else 0)
                } finally {
                    @Suppress("DEPRECATION")
                    runCatching { wRoot.recycle() }
                }
            }
        }
        return bestNode
    }

    /**
     * Reads the current draft text from the active chatroom's bottom EditText directly via
     * Accessibility (~1ms, zero OCR), ignoring placeholder hint text.
     */
    fun readActiveInputText(): String {
        val target = findActiveChatEditText() ?: return ""
        return try {
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O && target.isShowingHintText) {
                ""
            } else {
                target.text?.toString()?.trim().orEmpty()
            }
        } finally {
            @Suppress("DEPRECATION")
            runCatching { target.recycle() }
        }
    }

    /**
     * Directly replaces the text inside the active chatroom's bottom EditText via Accessibility
     * `ACTION_SET_TEXT`, placing the caret at the end so the user can review and tap Send directly.
     */
    fun replaceActiveInputText(newText: String): Boolean {
        val target = findActiveChatEditText() ?: return false
        return try {
            val args = android.os.Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, newText)
            }
            val ok = target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
            if (ok) {
                val sel = android.os.Bundle().apply {
                    putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, newText.length)
                    putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, newText.length)
                }
                runCatching { target.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, sel) }
            }
            ok
        } finally {
            @Suppress("DEPRECATION")
            runCatching { target.recycle() }
        }
    }

    /**
     * Simulates a controlled, zero-fling drag downward (scrolling the chatroom UP toward older
     * messages by ~44% of screen height) via Accessibility `dispatchGesture`.
     *
     * On Android 8+, a 115ms stationary hold (`continueStroke`) exceeds Android VelocityTracker's
     * 100ms horizon, completely zeroing out RecyclerView's fling velocity so `getBoundsInScreen()`
     * never tears mid-fling, consecutive frames always overlap by >55%, and date dividers are
     * never skipped.
     */
    fun performSmoothScrollUp(
        screenW: Int,
        screenH: Int,
        onDone: (Boolean) -> Unit = {},
    ): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) {
            onDone(false)
            return false
        }
        val x = (screenW * 0.52f).coerceIn(100f, (screenW - 100).coerceAtLeast(100).toFloat())
        val startY = (screenH * 0.28f).coerceAtLeast(180f)
        val endY = (screenH * 0.72f).coerceAtMost((screenH - 220).coerceAtLeast(480).toFloat())
        val dragPath = android.graphics.Path().apply {
            moveTo(x, startY)
            lineTo(x, endY)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val dragStroke = android.accessibilityservice.GestureDescription.StrokeDescription(
                dragPath,
                0L,
                240L,
                true,
            )
            val dragGesture = android.accessibilityservice.GestureDescription.Builder()
                .addStroke(dragStroke)
                .build()
            return runCatching {
                dispatchGesture(
                    dragGesture,
                    object : GestureResultCallback() {
                        override fun onCompleted(gestureDescription: android.accessibilityservice.GestureDescription?) {
                            val holdPath = android.graphics.Path().apply {
                                moveTo(x, endY)
                                lineTo(x, endY)
                            }
                            val holdGesture = android.accessibilityservice.GestureDescription.Builder()
                                .addStroke(dragStroke.continueStroke(holdPath, 0L, 115L, false))
                                .build()
                            val holdOk = runCatching {
                                dispatchGesture(
                                    holdGesture,
                                    object : GestureResultCallback() {
                                        override fun onCompleted(g: android.accessibilityservice.GestureDescription?) {
                                            onDone(true)
                                        }
                                        override fun onCancelled(g: android.accessibilityservice.GestureDescription?) {
                                            onDone(false)
                                        }
                                    },
                                    null,
                                )
                            }.getOrDefault(false)
                            if (!holdOk) onDone(true)
                        }
                        override fun onCancelled(gestureDescription: android.accessibilityservice.GestureDescription?) {
                            onDone(false)
                        }
                    },
                    null,
                )
            }.getOrElse {
                onDone(false)
                false
            }
        }
        val gesture = android.accessibilityservice.GestureDescription.Builder()
            .addStroke(android.accessibilityservice.GestureDescription.StrokeDescription(dragPath, 0L, 280L))
            .build()
        return runCatching {
            dispatchGesture(
                gesture,
                object : GestureResultCallback() {
                    override fun onCompleted(gestureDescription: android.accessibilityservice.GestureDescription?) {
                        onDone(true)
                    }
                    override fun onCancelled(gestureDescription: android.accessibilityservice.GestureDescription?) {
                        onDone(false)
                    }
                },
                null,
            )
        }.getOrElse {
            onDone(false)
            false
        }
    }

    /**
     * Simulates a fast upward finger swipe (scrolling the chatroom DOWN toward the newest/bottom
     * messages) via Accessibility `dispatchGesture`. Used as Phase 1 before sweeping bottom -> top.
     */
    fun performFastScrollDown(
        screenW: Int,
        screenH: Int,
        onDone: (Boolean) -> Unit = {},
    ): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) {
            onDone(false)
            return false
        }
        val x = (screenW * 0.52f).coerceIn(100f, (screenW - 100).coerceAtLeast(100).toFloat())
        val startY = (screenH * 0.78f).coerceAtMost((screenH - 220).coerceAtLeast(480).toFloat())
        val endY = (screenH * 0.22f).coerceAtLeast(180f)
        val path = android.graphics.Path().apply {
            moveTo(x, startY)
            lineTo(x, endY)
        }
        val gesture = android.accessibilityservice.GestureDescription.Builder()
            .addStroke(android.accessibilityservice.GestureDescription.StrokeDescription(path, 0L, 140L))
            .build()
        return runCatching {
            dispatchGesture(
                gesture,
                object : GestureResultCallback() {
                    override fun onCompleted(gestureDescription: android.accessibilityservice.GestureDescription?) {
                        onDone(true)
                    }
                    override fun onCancelled(gestureDescription: android.accessibilityservice.GestureDescription?) {
                        onDone(false)
                    }
                },
                null,
            )
        }.getOrElse {
            onDone(false)
            false
        }
    }

    /*
     * Screenshot-based capture (A2) is intentionally commented out:
     * A1 direct AccessibilityNodeInfo tree extraction runs in ~2ms with zero OCR errors and zero
     * screenshot power/CPU overhead.
     *
    suspend fun captureScreenshotBitmap(targetW: Int, targetH: Int): Bitmap? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        return screenshotMutex.withLock {
            for (attempt in 0 until 2) {
                val elapsed = System.currentTimeMillis() - lastScreenshotAtMs
                if (elapsed in 0..340L) {
                    delay(350L - elapsed)
                }
                val (bmp, errCode) = takeScreenshotOnce(targetW, targetH)
                lastScreenshotAtMs = System.currentTimeMillis()
                if (bmp != null) return@withLock bmp
                if (errCode == ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT && attempt == 0) {
                    delay(420L)
                    continue
                }
                if (errCode != 0) {
                    DiagnosticLog.log("A11Y_SHOT", "takeScreenshot failed code=$errCode")
                }
                return@withLock null
            }
            null
        }
    }

    private suspend fun takeScreenshotOnce(targetW: Int, targetH: Int): Pair<Bitmap?, Int> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null to -1
        return suspendCancellableCoroutine { cont ->
            try {
                takeScreenshot(
                    Display.DEFAULT_DISPLAY,
                    mainExecutor,
                    object : TakeScreenshotCallback {
                        override fun onSuccess(screenshot: ScreenshotResult) {
                            val bmp = runCatching {
                                val hwBuf = screenshot.hardwareBuffer
                                val cs = screenshot.colorSpace
                                try {
                                    val hw = Bitmap.wrapHardwareBuffer(hwBuf, cs) ?: return@runCatching null
                                    try {
                                        val sw = hw.copy(Bitmap.Config.ARGB_8888, false) ?: return@runCatching null
                                        if (targetW > 0 && targetH > 0 && (sw.width != targetW || sw.height != targetH)) {
                                            val scaled = Bitmap.createScaledBitmap(sw, targetW, targetH, true)
                                            if (scaled !== sw) sw.recycle()
                                            scaled
                                        } else {
                                            sw
                                        }
                                    } finally {
                                        hw.recycle()
                                    }
                                } finally {
                                    hwBuf.close()
                                }
                            }.getOrNull()
                            if (cont.isActive) cont.resume(bmp to 0)
                        }

                        override fun onFailure(errorCode: Int) {
                            if (cont.isActive) cont.resume(null to errorCode)
                        }
                    },
                )
            } catch (_: Throwable) {
                if (cont.isActive) cont.resume(null to -2)
            }
        }
    }
    */

    /**
     * Lightweight A1 diagnostic probe: inspects whether the active window exposes readable
     * text nodes (and Hangul text) via [rootInActiveWindow].
     */
    fun probeTextTreeSummary(): String {
        val root = runCatching { rootInActiveWindow }.getOrNull() ?: return "root=null"
        var totalNodes = 0
        var textNodes = 0
        var hangulNodes = 0
        val samples = mutableListOf<String>()
        val rect = Rect()

        fun walk(node: AccessibilityNodeInfo?, depth: Int) {
            if (node == null || totalNodes >= 160 || depth > 14) return
            totalNodes++
            val t = node.text?.toString()?.trim().orEmpty()
            if (t.isNotEmpty()) {
                textNodes++
                val hasHangul = t.any { it in '\uAC00'..'\uD7A3' || it in '\u3131'..'\u3163' }
                if (hasHangul) {
                    hangulNodes++
                    if (samples.size < 3) {
                        node.getBoundsInScreen(rect)
                        samples.add("'${t.take(14)}'@(${rect.left},${rect.top})")
                    }
                }
            }
            val count = node.childCount
            for (i in 0 until count) {
                val child = runCatching { node.getChild(i) }.getOrNull() ?: continue
                walk(child, depth + 1)
                @Suppress("DEPRECATION")
                runCatching { child.recycle() }
            }
        }

        val rootPkg = root.packageName?.toString().orEmpty()
        try {
            walk(root, 0)
        } finally {
            @Suppress("DEPRECATION")
            runCatching { root.recycle() }
        }
        return "pkg=$rootPkg nodes=$totalNodes text=$textNodes hangul=$hangulNodes sample=$samples"
    }

    override fun onInterrupt() {
        // Required override; no-op.
    }

    override fun onDestroy() {
        pendingSleepRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingSleepRunnable = null
        activeBoundPackage = null
        _currentBoundPackage.value = ""
        if (instance === this) instance = null
        _isConnected.value = false
        DiagnosticLog.log("A11Y", "ContextLensAccessibilityService disconnected")
        super.onDestroy()
    }

    companion object {
        @Volatile
        var instance: ContextLensAccessibilityService? = null
            private set

        @Volatile
        var onTargetAppScrolled: ((Int) -> Unit)? = null

        @Volatile
        var onTargetAppContentChanged: (() -> Unit)? = null

        @Volatile
        var onTargetAppWindowSwitched: (() -> Unit)? = null

        @Volatile
        var onSystemUiOpened: (() -> Unit)? = null

        @Volatile
        private var projectionGrantUntilMs: Long = 0L

        fun setProjectionGrantInProgress(active: Boolean) {
            projectionGrantUntilMs = if (active) System.currentTimeMillis() + 25_000L else 0L
            if (active) {
                instance?.let { svc ->
                    svc.pendingSleepRunnable?.let { svc.mainHandler.removeCallbacks(it) }
                    svc.pendingSleepRunnable = null
                }
            }
        }

        private fun isProjectionGrantActive(): Boolean = System.currentTimeMillis() < projectionGrantUntilMs

        fun suppressAutoWakeForCurrentApp() {
            instance?.let { svc ->
                val cur = svc.activeBoundPackage
                if (!cur.isNullOrBlank()) {
                    svc.suppressedAutoWakePackage = cur
                    DiagnosticLog.log("A11Y", "Suppressed auto-wake for $cur until user leaves app")
                }
            }
        }

        private val _isConnected = MutableStateFlow(false)
        val isConnected: StateFlow<Boolean> = _isConnected.asStateFlow()

        private val _currentBoundPackage = MutableStateFlow("")
        val currentBoundPackage: StateFlow<String> = _currentBoundPackage.asStateFlow()
    }
}
