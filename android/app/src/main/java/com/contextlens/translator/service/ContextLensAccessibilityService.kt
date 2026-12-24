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
    private var activeBoundPackage: String? = null
    private var pendingSleepRunnable: Runnable? = null
    private var cachedImePackages: Set<String> = emptySet()
    private var lastImeRefreshMs = 0L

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
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> handleWindowStateChanged(pkg)
            AccessibilityEvent.TYPE_VIEW_SCROLLED -> {
                if (activeBoundPackage != null && pkg == activeBoundPackage) {
                    val dy = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) event.scrollDeltaY else 0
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
                }
            }
        }
    }

    private fun handleWindowStateChanged(pkg: String) {
        if (shouldIgnorePackage(pkg)) return
        val app = application as? ContextLensApp ?: return
        val (autoWakeEnabled, bound) = app.settingsStore.loadAutoWakeConfig()
        if (!autoWakeEnabled || bound.isEmpty()) return

        if (pkg in bound) {
            pendingSleepRunnable?.let { mainHandler.removeCallbacks(it) }
            pendingSleepRunnable = null

            val wasBound = activeBoundPackage == pkg
            activeBoundPackage = pkg
            _currentBoundPackage.value = pkg

            if (!Settings.canDrawOverlays(this)) return

            val snap = TranslatorOverlayService.state.value
            if (!snap.isRunning) {
                DiagnosticLog.log("A11Y", "Auto-wake starting overlay for bound app: $pkg")
                val intent = Intent(this, TranslatorOverlayService::class.java).apply {
                    action = TranslatorOverlayService.ACTION_START_ACCESSIBILITY
                    putExtra(TranslatorOverlayService.EXTRA_BOUND_PACKAGE, pkg)
                }
                runCatching { ContextCompat.startForegroundService(this, intent) }
            } else if (snap.isAccessibilityMode) {
                if (!wasBound || snap.isPaused) {
                    val intent = Intent(this, TranslatorOverlayService::class.java).apply {
                        action = TranslatorOverlayService.ACTION_ACCESSIBILITY_WAKE
                        putExtra(TranslatorOverlayService.EXTRA_BOUND_PACKAGE, pkg)
                    }
                    runCatching { startService(intent) }
                } else {
                    // Window transition inside the same bound app (e.g. chat list -> chatroom)
                    onTargetAppWindowSwitched?.invoke()
                }
            }
        } else if (activeBoundPackage != null) {
            // Debounce sleep by 250ms so brief transient dialogs/activities inside the bound app don't flicker
            pendingSleepRunnable?.let { mainHandler.removeCallbacks(it) }
            val r = Runnable {
                activeBoundPackage = null
                _currentBoundPackage.value = ""
                val snap = TranslatorOverlayService.state.value
                if (snap.isRunning && snap.isAccessibilityMode) {
                    DiagnosticLog.log("A11Y", "Auto-sleep leaving bound app -> $pkg")
                    val intent = Intent(this, TranslatorOverlayService::class.java).apply {
                        action = TranslatorOverlayService.ACTION_ACCESSIBILITY_SLEEP
                    }
                    runCatching { startService(intent) }
                }
            }
            pendingSleepRunnable = r
            mainHandler.postDelayed(r, 250L)
        }
    }

    private fun shouldIgnorePackage(pkg: String): Boolean {
        if (pkg == packageName) return true
        if (pkg == "android" || pkg == "com.android.systemui") return true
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
     * Captures a software ARGB_8888 bitmap scaled to [targetW] x [targetH] via Android 11+
     * official [AccessibilityService.takeScreenshot] (zero MediaProjection consent dialogs).
     */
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

        try {
            walk(root, 0)
        } finally {
            @Suppress("DEPRECATION")
            runCatching { root.recycle() }
        }
        return "pkg=${root.packageName} nodes=$totalNodes text=$textNodes hangul=$hangulNodes sample=$samples"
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

        private val _isConnected = MutableStateFlow(false)
        val isConnected: StateFlow<Boolean> = _isConnected.asStateFlow()

        private val _currentBoundPackage = MutableStateFlow("")
        val currentBoundPackage: StateFlow<String> = _currentBoundPackage.asStateFlow()
    }
}
