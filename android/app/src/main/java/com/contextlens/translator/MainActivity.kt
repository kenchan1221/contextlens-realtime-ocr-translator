package com.contextlens.translator

import android.Manifest
import android.app.Activity
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Book
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.SwapVert
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.core.graphics.drawable.toBitmap
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.contextlens.translator.data.ApiKeyProfile
import com.contextlens.translator.data.ApiProtocol
import com.contextlens.translator.data.DiagnosticLog
import com.contextlens.translator.data.ProviderPresets
import com.contextlens.translator.data.OverlayDisplayMode
import com.contextlens.translator.data.RuntimeSettings
import com.contextlens.translator.service.VideoImportEngine
import com.contextlens.translator.service.VideoImportProgress
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import com.contextlens.translator.data.SlangNote
import com.contextlens.translator.data.db.MessageEntity
import com.contextlens.translator.data.db.RoomSummary
import com.contextlens.translator.nlp.ArtistNormalizer
import com.contextlens.translator.service.TranslatorOverlayService
import com.contextlens.translator.ui.AppLang
import com.contextlens.translator.ui.AppStrings
import com.contextlens.translator.ui.LocalAppStrings
import com.contextlens.translator.ui.theme.ContextLensTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import kotlin.math.abs
import kotlin.math.roundToInt

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val app = application as ContextLensApp
        setContent {
            ContextLensRoot(app = app)
        }
    }
}

private fun hasNotificationPermission(ctx: Context): Boolean {
    val nm = ctx.getSystemService(android.app.NotificationManager::class.java)
    if (nm != null && !nm.areNotificationsEnabled()) return false
    return Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
        ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ContextLensRoot(app: ContextLensApp) {
    val ctx = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    val overlayState by TranslatorOverlayService.state.collectAsState()
    val a11yConnected by com.contextlens.translator.service.ContextLensAccessibilityService.isConnected.collectAsState()

    var tab by remember { mutableIntStateOf(0) }
    var settings by remember { mutableStateOf(app.settingsStore.load()) }
    var glossaryPack by remember { mutableStateOf(app.glossaryEngine.currentPack()) }
    var cacheCount by remember { mutableIntStateOf(0) }
    var showConsent by remember { mutableStateOf(false) }
    var canOverlay by remember { mutableStateOf(Settings.canDrawOverlays(ctx)) }
    var canNotify by remember { mutableStateOf(hasNotificationPermission(ctx)) }
    var pendingStartAfterNotif by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        app.coordinator.ensureSession(glossaryPack.id)
        cacheCount = app.coordinator.cacheCount()
    }

    DisposableEffect(lifecycleOwner, overlayState.isRunning) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                canOverlay = Settings.canDrawOverlays(ctx)
                val nowNotify = hasNotificationPermission(ctx)
                val newlyGranted = nowNotify && !canNotify
                canNotify = nowNotify
                if (newlyGranted && overlayState.isRunning) {
                    ctx.startService(
                        Intent(ctx, TranslatorOverlayService::class.java).apply {
                            action = TranslatorOverlayService.ACTION_RELOAD_SETTINGS
                        }
                    )
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val overlayPermLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        canOverlay = Settings.canDrawOverlays(ctx)
    }

    val projectionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { res ->
        if (res.resultCode == Activity.RESULT_OK && res.data != null) {
            val svc = Intent(ctx, TranslatorOverlayService::class.java).apply {
                action = TranslatorOverlayService.ACTION_START
                putExtra(TranslatorOverlayService.EXTRA_RESULT_CODE, res.resultCode)
                putExtra(TranslatorOverlayService.EXTRA_RESULT_DATA, res.data)
            }
            ContextCompat.startForegroundService(ctx, svc)
        } else {
            Toast.makeText(ctx, "已取消螢幕擷取授權", Toast.LENGTH_SHORT).show()
        }
    }

    fun requestScreenProjection() {
        val mgr = ctx.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        projectionLauncher.launch(mgr.createScreenCaptureIntent())
    }

    // Request POST_NOTIFICATIONS sequentially BEFORE MediaProjection so the two system dialogs never preempt each other
    val notifLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        canNotify = granted || hasNotificationPermission(ctx)
        if (pendingStartAfterNotif) {
            pendingStartAfterNotif = false
            if (!canNotify) {
                Toast.makeText(ctx, "未開啟通知權限，頂部「暫停／結束」開關將無法顯示", Toast.LENGTH_LONG).show()
            }
            requestScreenProjection()
        }
    }

    fun openNotificationSettings() {
        val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, ctx.packageName)
        } else {
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${ctx.packageName}"))
        }
        runCatching { ctx.startActivity(intent) }
    }

    fun launchProjectionFlow() {
        canOverlay = Settings.canDrawOverlays(ctx)
        if (!canOverlay) {
            val i = Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${ctx.packageName}"))
            overlayPermLauncher.launch(i)
            return
        }
        canNotify = hasNotificationPermission(ctx)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !canNotify) {
            pendingStartAfterNotif = true
            notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            return
        }
        requestScreenProjection()
    }

    fun onStartClicked() {
        if (!app.settingsStore.hasAcceptedConsent()) {
            showConsent = true
            return
        }
        if (settings.apiKey.isBlank()) {
            Toast.makeText(ctx, "請先到「設定」填入 DEEPSEEK_API_KEY", Toast.LENGTH_LONG).show()
            tab = 3
            return
        }
        launchProjectionFlow()
    }

    fun notifyServiceReload() {
        if (overlayState.isRunning) {
            ctx.startService(
                Intent(ctx, TranslatorOverlayService::class.java).apply {
                    action = TranslatorOverlayService.ACTION_RELOAD_SETTINGS
                }
            )
        }
    }

    val str = remember(settings.uiLanguage) { AppStrings.forCode(settings.uiLanguage) }

    ContextLensTheme(themeMode = settings.themeMode) {
    CompositionLocalProvider(LocalAppStrings provides str) {
    if (showConsent) {
        AlertDialog(
            onDismissRequest = { showConsent = false },
            title = { Text(str.consentTitle) },
            text = {
                Text(
                    str.consentBody,
                    fontSize = 13.5.sp,
                )
            },
            confirmButton = {
                Button(onClick = {
                    app.settingsStore.setAcceptedConsent(true)
                    showConsent = false
                    onStartClicked()
                }) { Text(str.consentAgree) }
            },
            dismissButton = {
                TextButton(onClick = { showConsent = false }) { Text(str.cancel) }
            },
        )
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text("ContextLens", fontWeight = FontWeight.Bold, fontSize = 18.sp)
                        Text(str.appSubtitle, fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background),
            )
        },
        bottomBar = {
            NavigationBar(containerColor = MaterialTheme.colorScheme.surface) {
                NavigationBarItem(selected = tab == 0, onClick = { tab = 0; canOverlay = Settings.canDrawOverlays(ctx); canNotify = hasNotificationPermission(ctx) }, icon = { Icon(Icons.Default.Home, null) }, label = { Text(str.tabHome) })
                NavigationBarItem(selected = tab == 1, onClick = { tab = 1 }, icon = { Icon(Icons.Default.Book, null) }, label = { Text(str.tabGlossary) })
                NavigationBarItem(selected = tab == 2, onClick = { tab = 2 }, icon = { Icon(Icons.Default.History, null) }, label = { Text(str.tabHistory) })
                NavigationBarItem(selected = tab == 3, onClick = { tab = 3; scope.launch { cacheCount = app.coordinator.cacheCount() } }, icon = { Icon(Icons.Default.Settings, null) }, label = { Text(str.tabSettings) })
            }
        },
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .background(MaterialTheme.colorScheme.background)
        ) {
            when (tab) {
                0 -> HomeTab(
                    isRunning = overlayState.isRunning,
                    isAccessibilityMode = overlayState.isAccessibilityMode,
                    isPaused = overlayState.isPaused,
                    isKeyboardOpen = overlayState.isKeyboardOpen,
                    isBurstCapturing = overlayState.isBurstCapturing,
                    isScreenRecording = overlayState.isScreenRecording,
                    burstCapturedCount = overlayState.burstCapturedCount,
                    bgTranslateDone = overlayState.bgTranslateDone,
                    bgTranslateTotal = overlayState.bgTranslateTotal,
                    activeArtistName = overlayState.activeArtistName,
                    statusText = overlayState.statusText,
                    lastRoute = overlayState.lastRouteLabel,
                    lastLatencyMs = overlayState.lastLatencyMs,
                    cacheHits = overlayState.cacheHits,
                    apiCalls = overlayState.apiCalls,
                    charsSaved = overlayState.totalCharsSaved,
                    canOverlay = canOverlay,
                    canNotify = canNotify,
                    hasApiKey = settings.hasAnyApiKey,
                    a11yConnected = a11yConnected,
                    autoWakeEnabled = settings.autoWakeEnabled,
                    boundAppPackages = settings.boundAppPackages,
                    onToggleAutoWake = { enabled ->
                        val updated = settings.copy(autoWakeEnabled = enabled)
                        settings = updated
                        app.settingsStore.save(updated)
                    },
                    onUpdateBoundApps = { pkgs ->
                        val updated = settings.copy(boundAppPackages = pkgs)
                        settings = updated
                        app.settingsStore.save(updated)
                        Toast.makeText(ctx, "已更新綁定 App（${pkgs.size} 個）", Toast.LENGTH_SHORT).show()
                    },
                    onOpenAccessibilitySettings = {
                        runCatching { ctx.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
                    },
                    onStart = { onStartClicked() },
                    onStop = {
                        ctx.startService(
                            Intent(ctx, TranslatorOverlayService::class.java).apply {
                                action = TranslatorOverlayService.ACTION_STOP
                            }
                        )
                    },
                    onToggleBurst = {
                        ctx.startService(
                            Intent(ctx, TranslatorOverlayService::class.java).apply {
                                action = TranslatorOverlayService.ACTION_TOGGLE_BURST
                            }
                        )
                    },
                    onGrantOverlay = {
                        val i = Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${ctx.packageName}"))
                        overlayPermLauncher.launch(i)
                    },
                    onGrantNotify = { openNotificationSettings() },
                )

                1 -> GlossaryTab(
                    app = app,
                    pack = glossaryPack,
                    onPackUpdated = { updated ->
                        glossaryPack = updated
                        settings = settings.copy(activeGlossaryId = updated.id)
                        app.settingsStore.save(settings)
                        notifyServiceReload()
                    },
                )

                2 -> HistoryTab(
                    app = app,
                    onClearHistory = {
                        scope.launch {
                            app.coordinator.clearHistory()
                            Toast.makeText(ctx, "已清空全部 Artist 對話紀錄", Toast.LENGTH_SHORT).show()
                        }
                    },
                )

                3 -> SettingsTab(
                    initial = settings,
                    cacheCount = cacheCount,
                    onTestProfile = { prof, cur -> app.llmClient.testConnection(prof, cur) },
                    onSave = { updated ->
                        settings = updated
                        app.settingsStore.save(updated)
                        notifyServiceReload()
                        val act = updated.activeProfile()
                        DiagnosticLog.log(
                            "SETTINGS",
                            "save provider=${act?.providerId ?: "-"} model=${act?.model ?: updated.standardModel} lang=${updated.targetLanguage} ctx=${updated.contextWindowSize} route=${updated.enableModelRouting} norm=${updated.enableNormalization} cache=${updated.enableHashCache} hangul=${updated.requireHangul} antiDismiss=${updated.preventAccidentalDismiss} recOverlay=${updated.recordIncludeOverlays} autoWake=${updated.autoWakeEnabled} bound=${updated.boundAppPackages.size}",
                        )
                        Toast.makeText(ctx, "設定已儲存並套用", Toast.LENGTH_SHORT).show()
                    },
                    onSaveSilent = { updated ->
                        settings = updated
                        app.settingsStore.save(updated)
                        notifyServiceReload()
                        val act = updated.activeProfile()
                        DiagnosticLog.log(
                            "SETTINGS",
                            "autoSave provider=${act?.providerId ?: "-"} model=${act?.model ?: updated.standardModel} ctx=${updated.contextWindowSize} route=${updated.enableModelRouting} norm=${updated.enableNormalization} cache=${updated.enableHashCache} hangul=${updated.requireHangul} antiDismiss=${updated.preventAccidentalDismiss} recOverlay=${updated.recordIncludeOverlays} effort=${updated.strongReasoningEffort}",
                        )
                    },
                    onExportLog = {
                        scope.launch {
                            val stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss"))
                            val fileName = "contextlens_debug_$stamp.log"
                            saveJsonToDownloads(ctx, fileName, DiagnosticLog.dump())
                                .onSuccess { path ->
                                    Toast.makeText(ctx, "已匯出全部診斷 Log：$path", Toast.LENGTH_LONG).show()
                                }
                                .onFailure { err ->
                                    Toast.makeText(ctx, "匯出 Log 失敗：${err.message}", Toast.LENGTH_LONG).show()
                                }
                        }
                    },
                    onClearSelectedData = { clearLog, clearExports, clearCache, clearHistory ->
                        scope.launch {
                            val cleared = mutableListOf<String>()
                            if (clearLog) {
                                DiagnosticLog.clear()
                                cleared.add("Log")
                            }
                            if (clearExports) {
                                val deletedFiles = clearExportedJsonInDownloads(ctx).getOrDefault(0)
                                cleared.add("$deletedFiles 個匯出檔")
                            }
                            if (clearCache) {
                                app.coordinator.clearCache()
                                cacheCount = app.coordinator.cacheCount()
                                cleared.add("翻譯快取")
                            }
                            if (clearHistory) {
                                app.coordinator.clearHistory()
                                cleared.add("全部聊天室紀錄")
                            }
                            Toast.makeText(
                                ctx,
                                if (cleared.isNotEmpty()) "已清除：${cleared.joinToString("、")}" else "未勾選任何清除項目",
                                Toast.LENGTH_LONG,
                            ).show()
                        }
                    },
                )
            }
        }
    }
    }
    }
}

private data class InstalledAppItem(
    val packageName: String,
    val label: String,
    val isChatPriority: Boolean,
    val icon: ImageBitmap?,
)

private fun loadLaunchableApps(ctx: Context): List<InstalledAppItem> {
    val pm = ctx.packageManager
    val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
    val resolved = runCatching { pm.queryIntentActivities(intent, 0) }.getOrDefault(emptyList())
    val chatPkgHints = listOf(
        "dearu.bubble", "lysn", "bubble", "whatsapp", "jp.naver.line",
        "kakao.talk", "weverse", "fromm", "berriz", "instagram.android",
        "telegram", "discord", "twitter", "x.android", "messenger",
    )
    val seen = hashSetOf<String>()
    val list = mutableListOf<InstalledAppItem>()
    for (ri in resolved) {
        val pkg = ri.activityInfo?.packageName ?: continue
        if (pkg == ctx.packageName || !seen.add(pkg)) continue
        val label = runCatching { ri.loadLabel(pm).toString().trim() }.getOrDefault(pkg).ifEmpty { pkg }
        val lowerPkg = pkg.lowercase()
        val isChat = chatPkgHints.any { lowerPkg.contains(it) }
        val iconBmp = runCatching {
            ri.loadIcon(pm).toBitmap(width = 96, height = 96).asImageBitmap()
        }.getOrNull()
        list.add(InstalledAppItem(pkg, label, isChat, iconBmp))
    }
    return list.sortedWith(compareByDescending<InstalledAppItem> { it.isChatPriority }.thenBy { it.label.lowercase() })
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun HomeTab(
    isRunning: Boolean,
    isAccessibilityMode: Boolean,
    isPaused: Boolean,
    isKeyboardOpen: Boolean,
    isBurstCapturing: Boolean,
    isScreenRecording: Boolean,
    burstCapturedCount: Int,
    bgTranslateDone: Int,
    bgTranslateTotal: Int,
    activeArtistName: String,
    statusText: String,
    lastRoute: String,
    lastLatencyMs: Long,
    cacheHits: Int,
    apiCalls: Int,
    charsSaved: Int,
    canOverlay: Boolean,
    canNotify: Boolean,
    hasApiKey: Boolean,
    a11yConnected: Boolean,
    autoWakeEnabled: Boolean,
    boundAppPackages: List<String>,
    onToggleAutoWake: (Boolean) -> Unit,
    onUpdateBoundApps: (List<String>) -> Unit,
    onOpenAccessibilitySettings: () -> Unit,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onToggleBurst: () -> Unit,
    onGrantOverlay: () -> Unit,
    onGrantNotify: () -> Unit,
) {
    val ctx = LocalContext.current
    val str = LocalAppStrings.current
    var showAppPicker by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // Zero-prompt App Binding & Accessibility Auto-Wake card
        Card(
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            shape = RoundedCornerShape(16.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(str.autoWakeTitle, fontWeight = FontWeight.Bold, fontSize = 14.5.sp)
                    Switch(checked = autoWakeEnabled, onCheckedChange = onToggleAutoWake)
                }
                val ready = a11yConnected && autoWakeEnabled && boundAppPackages.isNotEmpty() && canOverlay && hasApiKey
                Text(
                    text = when {
                        ready -> str.autoWakeReady(boundAppPackages.size)
                        !a11yConnected -> str.autoWakeNeedA11y
                        boundAppPackages.isEmpty() -> str.autoWakeNeedBound
                        !canOverlay -> str.autoWakeNeedOverlay
                        !hasApiKey -> str.autoWakeNeedKey
                        else -> str.autoWakePaused
                    },
                    fontSize = 12.sp,
                    color = if (ready) Color(0xFF5CE1A0) else MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedButton(
                        onClick = { showAppPicker = true },
                        modifier = Modifier.weight(1f),
                    ) {
                        Text(str.bindAppsBtn(boundAppPackages.size), fontSize = 12.5.sp)
                    }
                    if (!a11yConnected) {
                        Button(
                            onClick = onOpenAccessibilitySettings,
                            modifier = Modifier.weight(1f),
                        ) {
                            Text(str.openA11yBtn, fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold)
                        }
                    } else {
                        OutlinedButton(
                            onClick = onOpenAccessibilitySettings,
                            modifier = Modifier.weight(1f),
                        ) {
                            Text(str.a11yEnabledBtn, fontSize = 12.5.sp, color = Color(0xFF5CE1A0))
                        }
                    }
                }
            }
        }

        Card(
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            shape = RoundedCornerShape(16.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = when {
                        isRunning && isBurstCapturing -> str.statusBurst(burstCapturedCount)
                        isRunning && isScreenRecording -> str.statusRecording
                        isRunning && bgTranslateTotal > 0 -> str.statusBgTranslate(bgTranslateDone, bgTranslateTotal)
                        isRunning && isPaused -> str.statusPaused
                        isRunning && isKeyboardOpen -> str.statusKeyboard
                        isRunning && isAccessibilityMode -> str.statusA11yActive
                        isRunning -> str.statusProjectionActive
                        else -> str.statusManualIdle
                    },
                    color = when {
                        isRunning && isBurstCapturing -> Color(0xFF10B981)
                        isRunning && isScreenRecording -> Color(0xFFF43F5E)
                        isRunning && bgTranslateTotal > 0 -> Color(0xFF60A5FA)
                        isRunning && isPaused -> Color(0xFFF5B963)
                        isRunning && isKeyboardOpen -> Color(0xFFA78BFA)
                        isRunning -> Color(0xFF5CE1A0)
                        else -> MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 14.sp,
                )
                Text(statusText, fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurface)
                if (isRunning && activeArtistName.isNotBlank()) {
                    Text(
                        str.currentRoom(activeArtistName),
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.secondary,
                    )
                }
                if (lastRoute.isNotBlank()) {
                    Text(
                        str.lastRoute(lastRoute) + if (lastLatencyMs > 0) " · ${lastLatencyMs}ms" else "",
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
                Button(
                    onClick = if (isRunning) onStop else onStart,
                    modifier = Modifier.fillMaxWidth().height(48.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (isRunning) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                    ),
                ) {
                    Icon(if (isRunning) Icons.Default.Stop else Icons.Default.PlayArrow, null)
                    Spacer(Modifier.width(8.dp))
                    Text(if (isRunning) str.stopServiceBtn else str.startTranslateBtn, fontWeight = FontWeight.Bold)
                }
                if (isRunning && !isPaused) {
                    OutlinedButton(onClick = onToggleBurst, modifier = Modifier.fillMaxWidth()) {
                        Text(if (isBurstCapturing) str.stopBurstBtn else str.startBurstBtn)
                    }
                }
                if (!canOverlay) {
                    OutlinedButton(onClick = onGrantOverlay, modifier = Modifier.fillMaxWidth()) {
                        Text(str.grantOverlayBtn)
                    }
                }
                if (!canNotify) {
                    OutlinedButton(onClick = onGrantNotify, modifier = Modifier.fillMaxWidth()) {
                        Text(str.grantNotifyBtn)
                    }
                }
                if (!hasApiKey) {
                    Text(
                        str.missingApiKeyHint,
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        }

        Card(
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            shape = RoundedCornerShape(16.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(str.perfTitle, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    StatCell(str.statCacheHits, "$cacheHits")
                    StatCell(str.statApiCalls, "$apiCalls")
                    val total = cacheHits + apiCalls
                    val rate = if (total > 0) "${(cacheHits * 100) / total}%" else "—"
                    StatCell(str.statCacheRate, rate)
                    StatCell(str.statCharsSaved, "$charsSaved")
                }
            }
        }

        Card(
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
            shape = RoundedCornerShape(14.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(str.gestureGuideTitle, fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                Text(str.gestureGuide1, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(str.gestureGuide2, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(str.gestureGuide3, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text("• 極速純掃描中：懸浮球變綠色計數，正常速度滑動不打 API，撞到上次紀錄時震動提示「✓」，再點一下立即背景大包裝翻譯", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text("• 長按懸浮球／點擊氣泡：暫時偷看韓文原文", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }

    if (showAppPicker) {
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        var allApps by remember { mutableStateOf<List<InstalledAppItem>>(emptyList()) }
        var loadingApps by remember { mutableStateOf(true) }
        var search by remember { mutableStateOf("") }
        var selected by remember(boundAppPackages) { mutableStateOf(boundAppPackages.toSet()) }

        LaunchedEffect(Unit) {
            allApps = withContext(Dispatchers.IO) { loadLaunchableApps(ctx) }
            loadingApps = false
        }

        val filtered = remember(allApps, search, selected) {
            val q = search.trim().lowercase()
            allApps
                .filter { q.isEmpty() || it.label.lowercase().contains(q) || it.packageName.lowercase().contains(q) }
                .sortedWith(
                    compareByDescending<InstalledAppItem> { it.packageName in selected }
                        .thenByDescending { it.isChatPriority }
                        .thenBy { it.label.lowercase() }
                )
        }

        ModalBottomSheet(
            onDismissRequest = { showAppPicker = false },
            sheetState = sheetState,
            containerColor = MaterialTheme.colorScheme.surface,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .fillMaxHeight(0.82f)
                    .padding(horizontal = 16.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column {
                        Text("選擇自動翻譯的 App", fontWeight = FontWeight.Bold, fontSize = 18.sp)
                        Text(
                            "進入已勾選的 App 時自動喚醒翻譯",
                            fontSize = 12.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (selected.isNotEmpty()) {
                        TextButton(onClick = { selected = emptySet() }) {
                            Text("清空", fontSize = 12.5.sp)
                        }
                    }
                }

                Spacer(Modifier.height(12.dp))

                OutlinedTextField(
                    value = search,
                    onValueChange = { search = it },
                    placeholder = { Text("搜尋 App…", fontSize = 13.5.sp) },
                    leadingIcon = { Icon(Icons.Default.Search, contentDescription = null, modifier = Modifier.size(18.dp)) },
                    trailingIcon = {
                        if (search.isNotEmpty()) {
                            IconButton(onClick = { search = "" }) {
                                Icon(Icons.Default.Close, contentDescription = "清除", modifier = Modifier.size(16.dp))
                            }
                        }
                    },
                    singleLine = true,
                    shape = RoundedCornerShape(24.dp),
                    modifier = Modifier.fillMaxWidth(),
                )

                Spacer(Modifier.height(10.dp))

                if (loadingApps) {
                    Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                        Text("載入已安裝的 App…", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                } else {
                    LazyColumn(
                        modifier = Modifier.weight(1f).fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                        contentPadding = PaddingValues(vertical = 4.dp),
                    ) {
                        items(filtered, key = { it.packageName }) { item ->
                            val checked = item.packageName in selected
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(14.dp))
                                    .background(
                                        if (checked) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.35f)
                                        else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.28f)
                                    )
                                    .clickable {
                                        selected = if (checked) selected - item.packageName else selected + item.packageName
                                    }
                                    .padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                if (item.icon != null) {
                                    Image(
                                        bitmap = item.icon,
                                        contentDescription = null,
                                        modifier = Modifier.size(38.dp).clip(RoundedCornerShape(10.dp)),
                                    )
                                } else {
                                    ArtistAvatar(name = item.label, key = item.packageName, sizeDp = 38)
                                }
                                Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                                    Text(
                                        text = item.label,
                                        fontSize = 14.5.sp,
                                        fontWeight = if (checked) FontWeight.SemiBold else FontWeight.Medium,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    if (item.isChatPriority && !checked) {
                                        Text("推薦聊天 App", fontSize = 11.sp, color = MaterialTheme.colorScheme.primary)
                                    } else if (search.isNotBlank()) {
                                        Text(
                                            item.packageName,
                                            fontSize = 11.sp,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                                Box(
                                    modifier = Modifier
                                        .size(24.dp)
                                        .clip(CircleShape)
                                        .background(if (checked) MaterialTheme.colorScheme.primary else Color.Transparent)
                                        .border(
                                            width = 1.5.dp,
                                            color = if (checked) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
                                            shape = CircleShape,
                                        ),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    if (checked) {
                                        Icon(
                                            Icons.Default.Check,
                                            contentDescription = null,
                                            tint = MaterialTheme.colorScheme.onPrimary,
                                            modifier = Modifier.size(15.dp),
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                Spacer(Modifier.height(10.dp))
                Button(
                    onClick = {
                        onUpdateBoundApps(selected.toList())
                        showAppPicker = false
                    },
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth().height(48.dp),
                ) {
                    Text(
                        text = if (selected.isEmpty()) "完成（未綁定）" else "儲存綁定（已選 ${selected.size} 個 App）",
                        fontWeight = FontWeight.Bold,
                        fontSize = 14.5.sp,
                    )
                }
                Spacer(Modifier.height(18.dp))
            }
        }
    }
}

@Composable
private fun StatCell(label: String, value: String) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(value, fontWeight = FontWeight.Bold, fontSize = 17.sp, color = MaterialTheme.colorScheme.primary)
        Text(label, fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun GlossaryTab(
    app: ContextLensApp,
    pack: com.contextlens.translator.data.GlossaryPack,
    onPackUpdated: (com.contextlens.translator.data.GlossaryPack) -> Unit,
) {
    val ctx = LocalContext.current
    val str = LocalAppStrings.current
    val scope = rememberCoroutineScope()
    var url by remember { mutableStateOf(app.settingsStore.getLastGlossaryUrl()) }
    var newTerm by remember { mutableStateOf("") }
    var newMeaning by remember { mutableStateOf("") }
    var query by remember { mutableStateOf("") }
    var loadingUrl by remember { mutableStateOf(false) }

    val importLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            runCatching {
                val raw = ctx.contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
                    ?: error("無法讀取檔案")
                val updated = app.glossaryEngine.parseAndActivate(raw, persist = true)
                onPackUpdated(updated)
                Toast.makeText(ctx, "已匯入：${updated.name}（${updated.terms.size} 詞）", Toast.LENGTH_SHORT).show()
            }.onFailure {
                Toast.makeText(ctx, "匯入失敗：${it.message}", Toast.LENGTH_LONG).show()
            }
        }
    }

    val entries = remember(pack.terms, query) {
        val q = query.trim().lowercase()
        pack.terms.entries
            .filter { q.isEmpty() || it.key.lowercase().contains(q) || it.value.lowercase().contains(q) }
            .sortedBy { it.key }
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item {
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("${pack.name}  v${pack.version}", fontWeight = FontWeight.Bold, fontSize = 15.sp)
                    Text(str.glossarySummary(pack.terms.size, pack.regexRules.size), fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = { importLauncher.launch(arrayOf("application/json", "text/*")) }) {
                            Text(str.importJson)
                        }
                        OutlinedButton(onClick = {
                            val send = Intent(Intent.ACTION_SEND).apply {
                                type = "text/plain"
                                putExtra(Intent.EXTRA_SUBJECT, "${pack.id}.json")
                                putExtra(Intent.EXTRA_TEXT, app.glossaryEngine.exportActiveJson())
                            }
                            ctx.startActivity(Intent.createChooser(send, str.exportShare))
                        }) { Text(str.exportShare) }
                    }
                    OutlinedTextField(
                        value = url,
                        onValueChange = { url = it },
                        label = { Text(str.hotReloadUrlLabel) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Button(
                        enabled = !loadingUrl && url.trim().startsWith("https://"),
                        onClick = {
                            loadingUrl = true
                            app.settingsStore.setLastGlossaryUrl(url)
                            scope.launch {
                                runCatching { app.glossaryEngine.fetchFromHttpsUrl(url) }
                                    .onSuccess {
                                        onPackUpdated(it)
                                        Toast.makeText(ctx, "✓ ${it.terms.size}", Toast.LENGTH_SHORT).show()
                                    }
                                    .onFailure {
                                        Toast.makeText(ctx, "${it.message}", Toast.LENGTH_LONG).show()
                                    }
                                loadingUrl = false
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text(if (loadingUrl) str.downloading else str.hotReloadBtn) }
                }
            }
        }
        item {
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(str.addCustomTermTitle, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(value = newTerm, onValueChange = { newTerm = it }, label = { Text(str.sourceTermLabel) }, singleLine = true, modifier = Modifier.weight(1f))
                        OutlinedTextField(value = newMeaning, onValueChange = { newMeaning = it }, label = { Text(str.meaningLabel) }, singleLine = true, modifier = Modifier.weight(1.4f))
                    }
                    Button(
                        enabled = newTerm.isNotBlank() && newMeaning.isNotBlank(),
                        onClick = {
                            onPackUpdated(app.glossaryEngine.upsertTerm(newTerm, newMeaning))
                            newTerm = ""; newMeaning = ""
                        },
                    ) { Text(str.addToGlossaryBtn) }
                }
            }
        }
        item {
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                label = { Text(str.searchGlossaryLabel(entries.size)) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
        }
        items(entries, key = { it.key }) { (term, meaning) ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(MaterialTheme.colorScheme.surface, RoundedCornerShape(10.dp))
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(term, fontWeight = FontWeight.SemiBold, fontSize = 13.5.sp, color = MaterialTheme.colorScheme.primary)
                    Text(meaning, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurface)
                }
                IconButton(onClick = { onPackUpdated(app.glossaryEngine.removeTerm(term)) }) {
                    Icon(Icons.Default.Delete, contentDescription = "刪除", tint = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}

private val AVATAR_PALETTE = listOf(
    Color(0xFF4C8DF6),
    Color(0xFF8B6CF6),
    Color(0xFFE06C9F),
    Color(0xFF34B399),
    Color(0xFFF09A4A),
    Color(0xFF47B5D6),
    Color(0xFFA3B842),
    Color(0xFFEC7063),
)

@Composable
private fun ArtistAvatar(name: String, key: String, sizeDp: Int = 44) {
    val bg = AVATAR_PALETTE[abs(key.hashCode()) % AVATAR_PALETTE.size]
    val initial = name.trim().firstOrNull()?.uppercase() ?: "?"
    Box(
        modifier = Modifier
            .size(sizeDp.dp)
            .clip(CircleShape)
            .background(bg),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = initial,
            color = Color.White,
            fontWeight = FontWeight.Bold,
            fontSize = (sizeDp * 0.40f).sp,
        )
    }
}

private fun formatRoomDateHeader(dateStr: String): String =
    dateStr.replace('-', '/')

/**
 * Deletes exported JSON / diagnostic log files created by this app inside `Download/ContextLens/`
 * via Android's official MediaStore.Downloads API (zero extra storage permissions required).
 */
private suspend fun clearExportedJsonInDownloads(ctx: Context): Result<Int> =
    withContext(Dispatchers.IO) {
        runCatching {
            val resolver = ctx.contentResolver
            val selection = "${MediaStore.Downloads.RELATIVE_PATH} LIKE ? AND ${MediaStore.Downloads.DISPLAY_NAME} LIKE ?"
            val args = arrayOf("%ContextLens%", "%.json")
            resolver.delete(MediaStore.Downloads.EXTERNAL_CONTENT_URI, selection, args)
        }
    }

/**
 * Automatically saves an exported UTF-8 JSON file into `Download/ContextLens/<fileName>` via
 * Android's official MediaStore.Downloads API (API 29+, zero extra storage permissions needed).
 */
private suspend fun saveJsonToDownloads(ctx: Context, fileName: String, jsonContent: String): Result<String> =
    withContext(Dispatchers.IO) {
        runCatching {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                put(MediaStore.Downloads.MIME_TYPE, "application/json")
                put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/ContextLens")
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val resolver = ctx.contentResolver
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: error("無法建立下載檔案")
            resolver.openOutputStream(uri)?.use { out ->
                out.write(jsonContent.toByteArray(Charsets.UTF_8))
                out.flush()
            } ?: error("無法寫入檔案串流")
            values.clear()
            values.put(MediaStore.Downloads.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            "Download/ContextLens/$fileName"
        }
    }

@Composable
private fun HistoryTab(
    app: ContextLensApp,
    onClearHistory: () -> Unit,
) {
    val ctx = LocalContext.current
    val str = LocalAppStrings.current
    val scope = rememberCoroutineScope()
    val rooms by app.coordinator.observeRoomSummaries().collectAsState(initial = emptyList())

    var selectedRoomId by remember { mutableStateOf<Long?>(null) }
    val selectedRoom = rooms.firstOrNull { it.id == selectedRoomId }

    var renameTarget by remember { mutableStateOf<RoomSummary?>(null) }
    var mergeSource by remember { mutableStateOf<RoomSummary?>(null) }
    var deleteTarget by remember { mutableStateOf<RoomSummary?>(null) }
    var showClearAllConfirm by remember { mutableStateOf(false) }

    /*
     * Video import UI commented out — A1 Accessibility direct text-tree mode handles fast history
     * ingestion natively without decoding/OCR-ing screen recordings.
     *
    var importJob by remember { mutableStateOf<Job?>(null) }
    var importProgress by remember { mutableStateOf<VideoImportProgress?>(null) }
    val videoPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        importJob?.cancel()
        importProgress = VideoImportProgress(0, 1, 0, 0, "準備解碼影片…")
        importJob = scope.launch {
            try {
                val curSettings = app.settingsStore.load()
                val glossaryId = app.glossaryEngine.currentPack().id
                val outcome = VideoImportEngine.importVideo(
                    context = ctx,
                    uri = uri,
                    coordinator = app.coordinator,
                    glossaryId = glossaryId,
                    settings = curSettings,
                    onProgress = { prog -> importProgress = prog },
                )
                val sec = outcome.elapsedMs / 1000.0
                Toast.makeText(
                    ctx,
                    "✓ 影片匯入完成（%.1fs）：新增 %d 則（%d 個聊天室）".format(
                        sec, outcome.newlyAdded, outcome.touchedSessionIds.size
                    ),
                    Toast.LENGTH_LONG,
                ).show()
            } catch (_: CancellationException) {
                Toast.makeText(ctx, "已取消影片匯入", Toast.LENGTH_SHORT).show()
            } catch (err: Throwable) {
                Toast.makeText(ctx, "影片匯入失敗：${err.message ?: err.javaClass.simpleName}", Toast.LENGTH_LONG).show()
            } finally {
                importProgress = null
                importJob = null
            }
        }
    }
    */

    renameTarget?.let { target ->
        var text by remember(target.id) { mutableStateOf(target.effectiveName) }
        AlertDialog(
            onDismissRequest = { renameTarget = null },
            title = { Text("重新命名聊天室") },
            text = {
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it },
                    label = { Text("顯示名稱") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            },
            confirmButton = {
                Button(
                    enabled = text.isNotBlank(),
                    onClick = {
                        scope.launch {
                            app.coordinator.renameRoom(target.id, text)
                            Toast.makeText(ctx, "已更新名稱為「${text.trim()}」", Toast.LENGTH_SHORT).show()
                        }
                        renameTarget = null
                    },
                ) { Text("儲存") }
            },
            dismissButton = {
                TextButton(onClick = { renameTarget = null }) { Text("取消") }
            },
        )
    }

    mergeSource?.let { src ->
        val candidates = rooms.filter { it.id != src.id }
        AlertDialog(
            onDismissRequest = { mergeSource = null },
            title = { Text("合併聊天室") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    val totalMove = src.messageCount + src.pendingCount
                    Text(
                        "將「${src.effectiveName}」的 $totalMove 則訊息（含待校正）合併至下方目標聊天室（會自動去重並記住舊名稱作為別名）：",
                        fontSize = 12.5.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    LazyColumn(
                        modifier = Modifier.height((minOf(candidates.size, 5) * 58).dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        items(candidates, key = { it.id }) { dst ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(MaterialTheme.colorScheme.surfaceVariant)
                                    .clickable {
                                        scope.launch {
                                            app.coordinator.mergeRooms(src.id, dst.id)
                                            if (selectedRoomId == src.id) selectedRoomId = dst.id
                                            Toast.makeText(ctx, "已合併至「${dst.effectiveName}」", Toast.LENGTH_SHORT).show()
                                        }
                                        mergeSource = null
                                    }
                                    .padding(horizontal = 10.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                ArtistAvatar(dst.effectiveName, dst.artistKey, sizeDp = 34)
                                Spacer(Modifier.width(10.dp))
                                Text(dst.effectiveName, fontWeight = FontWeight.SemiBold, fontSize = 13.5.sp, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text("${dst.messageCount} 則", fontSize = 11.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                }
            },
            confirmButton = {},
            dismissButton = {
                TextButton(onClick = { mergeSource = null }) { Text("取消") }
            },
        )
    }

    deleteTarget?.let { target ->
        AlertDialog(
            onDismissRequest = { deleteTarget = null },
            title = { Text("刪除「${target.effectiveName}」？") },
            text = {
                val desc = if (target.pendingCount > 0) {
                    "正式 ${target.messageCount} 則 ＋ 待校正 ${target.pendingCount} 則"
                } else {
                    "${target.messageCount} 則"
                }
                Text("此操作會刪除該聊天室內的 $desc 本地翻譯紀錄（不影響原 App）。", fontSize = 13.sp)
            },
            confirmButton = {
                Button(
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                    onClick = {
                        scope.launch {
                            app.coordinator.deleteRoom(target.id)
                            if (selectedRoomId == target.id) selectedRoomId = null
                            Toast.makeText(ctx, "已刪除「${target.effectiveName}」", Toast.LENGTH_SHORT).show()
                        }
                        deleteTarget = null
                    },
                ) { Text("刪除") }
            },
            dismissButton = {
                TextButton(onClick = { deleteTarget = null }) { Text("取消") }
            },
        )
    }

    if (showClearAllConfirm) {
        AlertDialog(
            onDismissRequest = { showClearAllConfirm = false },
            title = { Text("清空全部對話紀錄？") },
            text = { Text("將刪除所有 Artist 聊天室與本地歷史訊息（不影響翻譯快取與詞彙庫）。", fontSize = 13.sp) },
            confirmButton = {
                Button(
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                    onClick = {
                        showClearAllConfirm = false
                        selectedRoomId = null
                        onClearHistory()
                    },
                ) { Text("全部清空") }
            },
            dismissButton = {
                TextButton(onClick = { showClearAllConfirm = false }) { Text("取消") }
            },
        )
    }

    if (selectedRoom == null) {
        // Level 1: Artist Chatroom List
        Column(Modifier.fillMaxSize().padding(horizontal = 16.dp, vertical = 12.dp)) {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    str.historyRoomsTitle(rooms.size),
                    fontWeight = FontWeight.Bold,
                    fontSize = 15.sp,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                    // TextButton(
                    //     enabled = importJob == null,
                    //     onClick = { videoPickerLauncher.launch(arrayOf("video/*")) },
                    // ) {
                    //     Text("匯入影片", fontSize = 12.sp)
                    // }
                    if (rooms.isNotEmpty()) {
                        TextButton(onClick = {
                            scope.launch {
                                val (fileName, jsonText) = app.coordinator.exportAllRoomsJson()
                                saveJsonToDownloads(ctx, fileName, jsonText)
                                    .onSuccess { path ->
                                        Toast.makeText(ctx, "✓ $path", Toast.LENGTH_LONG).show()
                                    }
                                    .onFailure { err ->
                                        Toast.makeText(ctx, "${err.message}", Toast.LENGTH_LONG).show()
                                    }
                            }
                        }) {
                            Text(str.exportJsonBtn, fontSize = 12.sp)
                        }
                        TextButton(onClick = { showClearAllConfirm = true }) {
                            Text(str.clearAllBtn, fontSize = 12.sp, color = MaterialTheme.colorScheme.error)
                        }
                    }
                }
            }
            /*
            importProgress?.let { prog ->
                Spacer(Modifier.height(6.dp))
                Card(
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(Modifier.fillMaxWidth().padding(12.dp)) {
                        Row(
                            Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(
                                "離線解析影片中（${prog.processedFrames}/${prog.totalFrames} 幀）",
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold,
                            )
                            TextButton(
                                onClick = { importJob?.cancel() },
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                            ) {
                                Text("取消", fontSize = 12.sp, color = MaterialTheme.colorScheme.error)
                            }
                        }
                        LinearProgressIndicator(
                            progress = {
                                if (prog.totalFrames > 0) prog.processedFrames.toFloat() / prog.totalFrames else 0f
                            },
                            modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                        )
                        Text(
                            "目前：${prog.currentArtist.ifBlank { "掃描中…" }} · 新增 ${prog.newlyAdded} 則 · ${prog.touchedRooms} 間聊天室",
                            fontSize = 11.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
            */
            Spacer(Modifier.height(6.dp))
            if (rooms.isEmpty()) {
                Card(
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        "尚無對話紀錄。\n\n啟動自動翻譯並開啟聊天室後，系統會依頂部標題自動為每位 Artist 建立專屬房間。嚴格模式下，只有讀到日期分隔線或接上正式紀錄錨點的訊息才會寫入正式時間軸；其餘會先收進該房間的「待校正」批次，滑到日期線會自動歸位，也可一鍵手動選日期。",
                        fontSize = 13.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(16.dp),
                    )
                }
            } else {
                LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(rooms, key = { it.id }) { room ->
                        var menuOpen by remember { mutableStateOf(false) }
                        Card(
                            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { selectedRoomId = room.id },
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                ArtistAvatar(room.effectiveName, room.artistKey, sizeDp = 44)
                                Spacer(Modifier.width(12.dp))
                                Column(Modifier.weight(1f)) {
                                    Text(
                                        text = room.effectiveName,
                                        fontWeight = FontWeight.SemiBold,
                                        fontSize = 15.sp,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Spacer(Modifier.height(2.dp))
                                    val preview = room.lastTranslation.orEmpty().ifBlank {
                                        if (room.pendingCount > 0) "${room.pendingCount} 則待確認日期（點此校正）" else "（無內容）"
                                    }
                                    Text(
                                        text = preview,
                                        fontSize = 12.5.sp,
                                        color = if (room.lastTranslation.isNullOrBlank() && room.pendingCount > 0) Color(0xFFF5B963) else MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                Spacer(Modifier.width(8.dp))
                                Column(horizontalAlignment = Alignment.End) {
                                    val timeLabel = ArtistNormalizer.formatTimeMin(room.lastSentTimeMin)
                                    if (timeLabel.isNotEmpty()) {
                                        Text(timeLabel, fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                        Spacer(Modifier.height(4.dp))
                                    }
                                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                        if (room.pendingCount > 0) {
                                            Box(
                                                modifier = Modifier
                                                    .clip(RoundedCornerShape(10.dp))
                                                    .background(Color(0x2EF5B963))
                                                    .padding(horizontal = 6.dp, vertical = 2.dp),
                                            ) {
                                                Text(
                                                    "待校正 ${room.pendingCount}",
                                                    fontSize = 10.sp,
                                                    fontWeight = FontWeight.SemiBold,
                                                    color = Color(0xFFF5B963),
                                                )
                                            }
                                        }
                                        if (room.messageCount > 0) {
                                            Box(
                                                modifier = Modifier
                                                    .clip(RoundedCornerShape(10.dp))
                                                    .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.18f))
                                                    .padding(horizontal = 7.dp, vertical = 2.dp),
                                            ) {
                                                Text(
                                                    "${room.messageCount}",
                                                    fontSize = 11.sp,
                                                    fontWeight = FontWeight.SemiBold,
                                                    color = MaterialTheme.colorScheme.primary,
                                                )
                                            }
                                        }
                                    }
                                }
                                Box {
                                    IconButton(onClick = { menuOpen = true }, modifier = Modifier.size(32.dp)) {
                                        Icon(Icons.Default.MoreVert, contentDescription = "更多", tint = MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                    DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                                        DropdownMenuItem(text = { Text("重新命名") }, onClick = { menuOpen = false; renameTarget = room })
                                        DropdownMenuItem(
                                            text = { Text("合併到其他聊天室") },
                                            enabled = rooms.size >= 2,
                                            onClick = { menuOpen = false; mergeSource = room },
                                        )
                                        DropdownMenuItem(text = { Text("刪除聊天室") }, onClick = { menuOpen = false; deleteTarget = room })
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    } else {
        // Level 2: Single Artist Chatroom Detail (default old -> new, toggleable)
        ArtistRoomDetail(
            app = app,
            room = selectedRoom,
            canMerge = rooms.size >= 2,
            onBack = { selectedRoomId = null },
            onRename = { renameTarget = selectedRoom },
            onMerge = { mergeSource = selectedRoom },
            onDelete = { deleteTarget = selectedRoom },
        )
    }
}

private data class PendingBatchUi(
    val batchId: Long,
    val messages: List<MessageEntity>,
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ArtistRoomDetail(
    app: ContextLensApp,
    room: RoomSummary,
    canMerge: Boolean,
    onBack: () -> Unit,
    onRename: () -> Unit,
    onMerge: () -> Unit,
    onDelete: () -> Unit,
) {
    BackHandler { onBack() }

    val ctx = LocalContext.current
    val str = LocalAppStrings.current
    val scope = rememberCoroutineScope()
    val json = remember { Json { ignoreUnknownKeys = true } }
    var ascending by remember(room.id) { mutableStateOf(true) }
    var editingDateHeader by remember(room.id) { mutableStateOf<String?>(null) }
    var editingDateInput by remember(room.id) { mutableStateOf("") }
    var menuOpen by remember { mutableStateOf(false) }
    var showPendingSheet by remember(room.id) { mutableStateOf(false) }
    val messages: List<MessageEntity> by app.coordinator
        .observeMessages(room.id, ascending = ascending)
        .collectAsState(initial = emptyList())
    val pendingRaw: List<MessageEntity> by app.coordinator
        .observePendingMessages(room.id)
        .collectAsState(initial = emptyList())
    val pendingBatches = remember(pendingRaw) {
        pendingRaw
            .filter { it.pendingBatchId != null }
            .groupBy { it.pendingBatchId!! }
            .entries
            .sortedByDescending { it.key }
            .map { PendingBatchUi(it.key, it.value) }
    }
    val listState = rememberLazyListState()

    LaunchedEffect(room.id, ascending, messages.isNotEmpty()) {
        if (messages.isNotEmpty()) {
            if (ascending) listState.scrollToItem(messages.lastIndex)
            else listState.scrollToItem(0)
        }
    }

    LaunchedEffect(pendingBatches.isEmpty()) {
        if (pendingBatches.isEmpty()) showPendingSheet = false
    }

    if (showPendingSheet && pendingBatches.isNotEmpty()) {
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        var selectedBatchIds by remember(room.id) { mutableStateOf(emptySet<Long>()) }
        val activeIds = remember(pendingBatches) { pendingBatches.map { it.batchId }.toSet() }
        val validSelected = selectedBatchIds.intersect(activeIds)

        fun assignMultiple(ids: List<Long>, dateStr: String) {
            if (ids.isEmpty()) return
            scope.launch {
                val moved = app.coordinator.assignPendingBatchesDate(room.id, ids, dateStr)
                selectedBatchIds = emptySet()
                Toast.makeText(ctx, "已將 ${ids.size} 批（$moved 則）歸入 ${dateStr.replace('-', '/')}", Toast.LENGTH_SHORT).show()
            }
        }

        fun pickDateFor(ids: List<Long>) {
            val init = java.time.LocalDate.now().minusDays(1)
            val dlg = android.app.DatePickerDialog(
                ctx,
                { _, y, m, d ->
                    assignMultiple(ids, java.time.LocalDate.of(y, m + 1, d).toString())
                },
                init.year,
                init.monthValue - 1,
                init.dayOfMonth,
            )
            dlg.datePicker.maxDate = System.currentTimeMillis()
            dlg.show()
        }

        ModalBottomSheet(
            onDismissRequest = { showPendingSheet = false },
            sheetState = sheetState,
            containerColor = MaterialTheme.colorScheme.background,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp)
                    .padding(bottom = 24.dp),
            ) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "待確認日期（${pendingBatches.size} 批 · ${pendingRaw.size} 則）",
                        fontWeight = FontWeight.Bold,
                        fontSize = 16.sp,
                        modifier = Modifier.weight(1f),
                    )
                    if (pendingBatches.size >= 2) {
                        val allSel = validSelected.size == pendingBatches.size
                        TextButton(onClick = {
                            selectedBatchIds = if (allSel) emptySet() else activeIds
                        }) {
                            Text(if (allSel) "取消全選" else "全選", fontSize = 12.sp)
                        }
                    }
                }
                Text(
                    "在原 App 滑過日期線會自動歸位；或直接勾選多批一鍵指定日期：",
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (validSelected.isNotEmpty()) {
                    Spacer(Modifier.height(8.dp))
                    val barPad = PaddingValues(horizontal = 11.dp, vertical = 0.dp)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(Color(0xFF2B2418))
                            .padding(horizontal = 10.dp, vertical = 7.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("已選 ${validSelected.size} 批", fontSize = 12.sp, fontWeight = FontWeight.Bold, color = Color(0xFFF5B963))
                        Spacer(Modifier.weight(1f))
                        OutlinedButton(
                            onClick = { assignMultiple(validSelected.toList(), java.time.LocalDate.now().toString()) },
                            contentPadding = barPad,
                            modifier = Modifier.height(32.dp),
                        ) { Text("今天", fontSize = 11.sp) }
                        OutlinedButton(
                            onClick = { assignMultiple(validSelected.toList(), java.time.LocalDate.now().minusDays(1).toString()) },
                            contentPadding = barPad,
                            modifier = Modifier.height(32.dp),
                        ) { Text("昨天", fontSize = 11.sp) }
                        Button(
                            onClick = { pickDateFor(validSelected.toList()) },
                            contentPadding = barPad,
                            modifier = Modifier.height(32.dp),
                        ) { Text("選日期", fontSize = 11.sp) }
                    }
                }
                Spacer(Modifier.height(10.dp))
                LazyColumn(
                    modifier = Modifier.fillMaxWidth().height((minOf(pendingBatches.size, 3) * 210).coerceAtLeast(220).dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    itemsIndexed(pendingBatches, key = { _, b -> b.batchId }) { idx, batch ->
                        var expanded by remember(batch.batchId) { mutableStateOf(false) }
                        val checked = batch.batchId in validSelected
                        val firstTime = ArtistNormalizer.formatTimeMin(batch.messages.firstNotNullOfOrNull { it.sentTimeMin })
                        val lastTime = ArtistNormalizer.formatTimeMin(batch.messages.lastOrNull { it.sentTimeMin != null }?.sentTimeMin)
                        val spanLabel = when {
                            firstTime.isNotEmpty() && lastTime.isNotEmpty() && firstTime != lastTime -> "$firstTime–$lastTime"
                            firstTime.isNotEmpty() -> firstTime
                            else -> "未讀到時間"
                        }

                        fun assignDate(dateStr: String) = assignMultiple(listOf(batch.batchId), dateStr)
                        fun pickDate() = pickDateFor(listOf(batch.batchId))

                        Card(
                            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                    if (pendingBatches.size >= 2) {
                                        Checkbox(
                                            checked = checked,
                                            onCheckedChange = { isChk ->
                                                selectedBatchIds = if (isChk) selectedBatchIds + batch.batchId else selectedBatchIds - batch.batchId
                                            },
                                            modifier = Modifier.size(28.dp).padding(end = 4.dp),
                                        )
                                    }
                                    Text(
                                        "批次 ${idx + 1} · $spanLabel · 共 ${batch.messages.size} 則",
                                        fontWeight = FontWeight.SemiBold,
                                        fontSize = 12.5.sp,
                                        color = Color(0xFFF5B963),
                                        modifier = Modifier.weight(1f),
                                    )
                                    if (batch.messages.size > 2) {
                                        TextButton(onClick = { expanded = !expanded }) {
                                            Text(if (expanded) "收合" else "展開", fontSize = 11.5.sp)
                                        }
                                    }
                                }
                                val shown = if (expanded) batch.messages else batch.messages.take(2)
                                shown.forEach { m ->
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clip(RoundedCornerShape(8.dp))
                                            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f))
                                            .padding(horizontal = 9.dp, vertical = 6.dp),
                                        verticalAlignment = Alignment.Bottom,
                                    ) {
                                        Column(Modifier.weight(1f)) {
                                            Text(
                                                m.translation.ifBlank { "（待背景翻譯…）" },
                                                fontSize = 13.sp,
                                                maxLines = if (expanded) 10 else 2,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                            Text(m.sourceText, fontSize = 10.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        }
                                        val tl = ArtistNormalizer.formatTimeMin(m.sentTimeMin)
                                        if (tl.isNotEmpty()) {
                                            Spacer(Modifier.width(6.dp))
                                            Text(tl, fontSize = 10.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                        }
                                    }
                                }
                                if (!expanded && batch.messages.size > 2) {
                                    Text(
                                        "… 還有 ${batch.messages.size - 2} 則（點「展開」檢視全文）",
                                        fontSize = 11.sp,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                Spacer(Modifier.height(2.dp))
                                val btnPad = PaddingValues(horizontal = 12.dp, vertical = 0.dp)
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    OutlinedButton(
                                        onClick = { assignDate(java.time.LocalDate.now().toString()) },
                                        contentPadding = btnPad,
                                        modifier = Modifier.height(34.dp),
                                    ) { Text("今天", fontSize = 11.5.sp) }
                                    OutlinedButton(
                                        onClick = { assignDate(java.time.LocalDate.now().minusDays(1).toString()) },
                                        contentPadding = btnPad,
                                        modifier = Modifier.height(34.dp),
                                    ) { Text("昨天", fontSize = 11.5.sp) }
                                    Button(
                                        onClick = { pickDate() },
                                        contentPadding = btnPad,
                                        modifier = Modifier.height(34.dp),
                                    ) { Text("選日期", fontSize = 11.5.sp) }
                                    Spacer(Modifier.weight(1f))
                                    IconButton(
                                        modifier = Modifier.size(34.dp),
                                        onClick = {
                                            scope.launch {
                                                app.coordinator.discardPendingBatch(room.id, batch.batchId)
                                                Toast.makeText(ctx, "已刪除該待校正批次", Toast.LENGTH_SHORT).show()
                                            }
                                        },
                                    ) {
                                        Icon(Icons.Default.Delete, contentDescription = "刪除批次", tint = MaterialTheme.colorScheme.error, modifier = Modifier.size(19.dp))
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    Column(Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(MaterialTheme.colorScheme.surface)
                .padding(horizontal = 6.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = onBack) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
            }
            ArtistAvatar(room.effectiveName, room.artistKey, sizeDp = 34)
            Spacer(Modifier.width(10.dp))
            Column(
                modifier = Modifier.weight(1f).clickable { onRename() },
            ) {
                Text(
                    room.effectiveName,
                    fontWeight = FontWeight.Bold,
                    fontSize = 15.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                val sub = if (room.pendingCount > 0) {
                    "正式 ${room.messageCount} 則 · 待校正 ${room.pendingCount} 則"
                } else {
                    "共 ${room.messageCount} 則 · 點名稱可改名"
                }
                Text(sub, fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            TextButton(onClick = { ascending = !ascending }) {
                Icon(Icons.Default.SwapVert, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(2.dp))
                Text(if (ascending) "舊→新" else "新→舊", fontSize = 12.sp)
            }
            Box {
                IconButton(onClick = { menuOpen = true }) {
                    Icon(Icons.Default.MoreVert, contentDescription = "更多")
                }
                DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                    DropdownMenuItem(
                        text = { Text("補翻未譯訊息") },
                        onClick = {
                            menuOpen = false
                            app.startBackgroundBatchTranslate(listOf(room.id))
                            Toast.makeText(ctx, "已啟動背景補翻，可自由切到其他頁面", Toast.LENGTH_SHORT).show()
                        },
                    )
                    DropdownMenuItem(
                        text = { Text("清理重複並重排時間") },
                        onClick = {
                            menuOpen = false
                            scope.launch {
                                val removed = app.coordinator.deduplicateSession(room.id)
                                val msg = if (removed > 0) "已刪除 $removed 則重複訊息並重新按時間排序" else "已按時間重新排序（無重複訊息）"
                                Toast.makeText(ctx, msg, Toast.LENGTH_SHORT).show()
                            }
                        },
                    )
                    DropdownMenuItem(
                        text = { Text("匯出 JSON 檔") },
                        onClick = {
                            menuOpen = false
                            scope.launch {
                                val (fileName, jsonText) = app.coordinator.exportRoomJson(room.id)
                                saveJsonToDownloads(ctx, fileName, jsonText)
                                    .onSuccess { path ->
                                        Toast.makeText(ctx, "已儲存：$path", Toast.LENGTH_LONG).show()
                                    }
                                    .onFailure { err ->
                                        Toast.makeText(ctx, "匯出失敗：${err.message}", Toast.LENGTH_LONG).show()
                                    }
                            }
                        },
                    )
                    DropdownMenuItem(text = { Text("重新命名") }, onClick = { menuOpen = false; onRename() })
                    DropdownMenuItem(text = { Text("合併到其他聊天室") }, enabled = canMerge, onClick = { menuOpen = false; onMerge() })
                    DropdownMenuItem(text = { Text("刪除聊天室") }, onClick = { menuOpen = false; onDelete() })
                }
            }
        }

        // Amber correction banner (shown ONLY when unverified pending batches exist)
        if (pendingBatches.isNotEmpty()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(Color(0xFF2B2418))
                    .clickable { showPendingSheet = true }
                    .padding(horizontal = 14.dp, vertical = 9.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Icons.Default.Schedule, contentDescription = null, tint = Color(0xFFF5B963), modifier = Modifier.size(17.dp))
                Spacer(Modifier.width(8.dp))
                Text(
                    "有 ${pendingBatches.size} 批（${pendingRaw.size} 則）待確認日期",
                    fontSize = 12.5.sp,
                    color = Color(0xFFFDE6B8),
                    modifier = Modifier.weight(1f),
                )
                Text("去校正", fontSize = 12.5.sp, fontWeight = FontWeight.Bold, color = Color(0xFFF5B963))
                Icon(Icons.Default.ChevronRight, contentDescription = null, tint = Color(0xFFF5B963), modifier = Modifier.size(18.dp))
            }
        }

        if (messages.isEmpty()) {
            Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(
                        if (pendingBatches.isNotEmpty()) {
                            "目前尚無已確認日期的正式紀錄。\n你可在原 App 滑過日期分隔線自動歸位，或點下方手動指定日期。"
                        } else {
                            "此聊天室尚無訊息。"
                        },
                        fontSize = 13.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (pendingBatches.isNotEmpty()) {
                        Button(onClick = { showPendingSheet = true }) {
                            Text("開啟待校正清單（${pendingBatches.size} 批）")
                        }
                    }
                }
            }
        } else {
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize().padding(horizontal = 14.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                itemsIndexed(messages, key = { _, m -> m.id }) { idx, m ->
                    val prevDate = messages.getOrNull(idx - 1)?.sentDate
                    if (!m.sentDate.isNullOrBlank() && m.sentDate != prevDate) {
                        Box(
                            modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = "${formatRoomDateHeader(m.sentDate)} ✎",
                                fontSize = 11.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(MaterialTheme.colorScheme.surfaceVariant)
                                    .clickable {
                                        editingDateHeader = m.sentDate
                                        editingDateInput = LocalDate.now().toString()
                                    }
                                    .padding(horizontal = 12.dp, vertical = 3.dp),
                            )
                        }
                    }

                    val notes = remember(m.slangNotesJson) {
                        runCatching { json.decodeFromString<List<SlangNote>>(m.slangNotesJson) }.getOrDefault(emptyList())
                    }
                    val timeLabel = ArtistNormalizer.formatTimeMin(m.sentTimeMin)

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.Bottom,
                    ) {
                        Card(
                            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                            shape = RoundedCornerShape(topStart = 4.dp, topEnd = 16.dp, bottomEnd = 16.dp, bottomStart = 16.dp),
                            modifier = Modifier.weight(1f, fill = false),
                        ) {
                            Column(Modifier.padding(horizontal = 12.dp, vertical = 9.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                if (m.replyToText.isNotBlank()) {
                                    Text(
                                        text = "↳ 回覆：${m.replyToText}",
                                        fontSize = 11.sp,
                                        color = MaterialTheme.colorScheme.secondary,
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(8.dp))
                                            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.7f))
                                            .padding(horizontal = 8.dp, vertical = 4.dp),
                                    )
                                }
                                Text(
                                    m.translation.ifBlank { "（背景批次翻譯中…）" },
                                    fontSize = 14.5.sp,
                                    fontWeight = FontWeight.Medium,
                                    color = if (m.translation.isBlank()) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface,
                                )
                                Text(m.sourceText, fontSize = 11.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                val meta = buildList {
                                    if (m.toneNote.isNotBlank()) add("語氣：${m.toneNote}")
                                    add(if (m.fromCache) "快取" else m.routeTier.uppercase())
                                }.joinToString(" · ")
                                if (meta.isNotBlank()) {
                                    Text(meta, fontSize = 10.sp, color = MaterialTheme.colorScheme.primary)
                                }
                                notes.forEach { n ->
                                    Text("• ${n.term}：${n.meaning}", fontSize = 11.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                        }
                        if (timeLabel.isNotEmpty()) {
                            Spacer(Modifier.width(6.dp))
                            Text(
                                text = timeLabel,
                                fontSize = 10.5.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(bottom = 2.dp),
                            )
                        }
                    }
                }
            }
        }
    }

    editingDateHeader?.let { oldDate ->
        val today = LocalDate.now()
        AlertDialog(
            onDismissRequest = { editingDateHeader = null },
            title = { Text("修正日期（$oldDate）", fontSize = 16.sp) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("將此日期底下所有訊息改為正確日期，並自動重新排序：", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf("今天" to today, "昨天" to today.minusDays(1), "前天" to today.minusDays(2)).forEach { (lbl, d) ->
                            OutlinedButton(
                                onClick = {
                                    val target = d.toString()
                                    editingDateHeader = null
                                    scope.launch {
                                        val n = app.coordinator.reassignVerifiedDate(room.id, oldDate, target)
                                        Toast.makeText(ctx, "已將 $n 則訊息改為 $target 並重新排序", Toast.LENGTH_SHORT).show()
                                    }
                                },
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                            ) { Text(lbl, fontSize = 12.sp) }
                        }
                    }
                    OutlinedTextField(
                        value = editingDateInput,
                        onValueChange = { editingDateInput = it },
                        label = { Text("手動輸入（YYYY-MM-DD）") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val parsed = runCatching { LocalDate.parse(editingDateInput.trim()) }.getOrNull()
                    if (parsed == null) {
                        Toast.makeText(ctx, "日期格式需為 YYYY-MM-DD", Toast.LENGTH_SHORT).show()
                    } else {
                        val target = parsed.toString()
                        editingDateHeader = null
                        scope.launch {
                            val n = app.coordinator.reassignVerifiedDate(room.id, oldDate, target)
                            Toast.makeText(ctx, "已將 $n 則訊息改為 $target 並重新排序", Toast.LENGTH_SHORT).show()
                        }
                    }
                }) { Text("套用") }
            },
            dismissButton = {
                TextButton(onClick = { editingDateHeader = null }) { Text("取消") }
            },
        )
    }
}

@Composable
private fun SettingsTab(
    initial: RuntimeSettings,
    cacheCount: Int,
    onTestProfile: suspend (ApiKeyProfile, RuntimeSettings) -> Pair<Boolean, String>,
    onSave: (RuntimeSettings) -> Unit,
    onSaveSilent: (RuntimeSettings) -> Unit,
    onExportLog: () -> Unit,
    onClearSelectedData: (clearLog: Boolean, clearExports: Boolean, clearCache: Boolean, clearHistory: Boolean) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val str = LocalAppStrings.current
    var s by remember(initial) { mutableStateOf(initial) }
    var showKeys by remember { mutableStateOf(false) }
    var editingProfile by remember { mutableStateOf<ApiKeyProfile?>(null) }
    var isNewProfile by remember { mutableStateOf(false) }
    var logLineCount by remember { mutableIntStateOf(DiagnosticLog.count()) }
    var showClearAllDialog by remember { mutableStateOf(false) }

    // Debounced auto-save for text fields (switches/slider/chips already save immediately)
    LaunchedEffect(
        s.targetLanguage,
        s.userNickname,
        s.fandomName,
        s.liteModel,
        s.standardModel,
        s.strongModel,
    ) {
        if (s != initial) {
            kotlinx.coroutines.delay(450L)
            onSaveSilent(s)
        }
    }
    DisposableEffect(Unit) {
        onDispose {
            if (s != initial) onSaveSilent(s)
        }
    }

    fun maskKey(k: String): String {
        val t = k.trim()
        if (showKeys) return t
        return if (t.length <= 10) "••••••••" else "${t.take(6)}••••${t.takeLast(4)}"
    }

    fun selectProfile(profile: ApiKeyProfile) {
        val updated = s.copy(
            activeApiProfileId = profile.id,
            apiKey = profile.apiKey,
            apiBaseUrl = profile.endpoint.ifBlank { s.apiBaseUrl },
        )
        s = updated
        onSave(updated)
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // App Interface Language Switcher (繁體中文 / 日本語 / English)
        Text(str.uiLanguageTitle, fontWeight = FontWeight.Bold, fontSize = 15.sp)
        Text(str.uiLanguageDesc, fontSize = 11.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            AppLang.entries.forEach { langOpt ->
                FilterChip(
                    selected = AppLang.fromCode(s.uiLanguage) == langOpt,
                    onClick = {
                        val updated = s.copy(uiLanguage = langOpt.code)
                        s = updated
                        onSaveSilent(updated)
                    },
                    label = { Text(langOpt.nativeName, fontSize = 13.sp, fontWeight = FontWeight.Medium) },
                )
            }
        }

        // Theme Mode Switcher (System / Light / Dark)
        Text(str.themeModeTitle, fontWeight = FontWeight.Bold, fontSize = 15.sp)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf(
                "system" to str.themeSystem,
                "light" to str.themeLight,
                "dark" to str.themeDark,
            ).forEach { (modeKey, modeLabel) ->
                FilterChip(
                    selected = s.themeMode.equals(modeKey, ignoreCase = true),
                    onClick = {
                        val updated = s.copy(themeMode = modeKey)
                        s = updated
                        onSaveSilent(updated)
                    },
                    label = { Text(modeLabel, fontSize = 12.5.sp, fontWeight = FontWeight.Medium) },
                )
            }
        }

        HorizontalDivider()
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(str.apiKeysTitle(s.apiProfiles.size), fontWeight = FontWeight.Bold, fontSize = 15.sp)
            if (s.apiProfiles.isNotEmpty()) {
                TextButton(onClick = { showKeys = !showKeys }) {
                    Text(if (showKeys) str.hideKeys else str.showKeys, fontSize = 11.sp)
                }
            }
        }
        Text(
            text = str.apiKeysDesc,
            fontSize = 11.5.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        if (s.apiProfiles.isNotEmpty()) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                s.apiProfiles.forEach { prof ->
                    val isActive = prof.id == s.activeApiProfileId || (s.activeApiProfileId.isEmpty() && prof == s.apiProfiles.first())
                    Card(
                        colors = CardDefaults.cardColors(
                            containerColor = if (isActive) {
                                MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f)
                            } else {
                                MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f)
                            }
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { selectProfile(prof) },
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    Text(
                                        text = if (isActive) "● ${prof.label}" else prof.label,
                                        fontSize = 13.5.sp,
                                        fontWeight = if (isActive) FontWeight.Bold else FontWeight.Medium,
                                        color = if (isActive) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                                    )
                                    Text(
                                        text = prof.protocol.label,
                                        fontSize = 10.5.sp,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                val modelInfo = prof.model.ifBlank { "沿用下方路由模型" }
                                Text(
                                    text = "$modelInfo · ${maskKey(prof.apiKey)}",
                                    fontSize = 11.5.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            TextButton(
                                onClick = {
                                    isNewProfile = false
                                    editingProfile = prof
                                },
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                            ) { Text("編輯", fontSize = 11.5.sp) }
                            IconButton(
                                onClick = {
                                    val kept = s.apiProfiles.filterNot { it.id == prof.id }
                                    val nextActive = if (s.activeApiProfileId == prof.id) kept.firstOrNull() else kept.firstOrNull { it.id == s.activeApiProfileId }
                                    val updated = s.copy(
                                        apiProfiles = kept,
                                        activeApiProfileId = nextActive?.id.orEmpty(),
                                        apiKey = nextActive?.apiKey.orEmpty(),
                                        apiBaseUrl = nextActive?.endpoint?.ifBlank { s.apiBaseUrl } ?: s.apiBaseUrl,
                                    )
                                    s = updated
                                    onSave(updated)
                                },
                                modifier = Modifier.size(32.dp),
                            ) {
                                Icon(Icons.Filled.Delete, contentDescription = "刪除", modifier = Modifier.size(16.dp))
                            }
                        }
                    }
                }
            }
        }

        OutlinedButton(
            onClick = {
                val preset = ProviderPresets.ALL.first()
                isNewProfile = true
                editingProfile = ApiKeyProfile(
                    id = "prof_${System.currentTimeMillis()}",
                    label = preset.label,
                    providerId = preset.id,
                    protocol = preset.protocol,
                    endpoint = preset.defaultEndpoint,
                    apiKey = "",
                    model = preset.defaultModel,
                )
            },
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(str.addApiKeyBtn)
        }

        HorizontalDivider()
        Text(str.personalizationTitle, fontWeight = FontWeight.Bold, fontSize = 15.sp)
        OutlinedTextField(
            value = s.targetLanguage,
            onValueChange = { s = s.copy(targetLanguage = it) },
            label = { Text(str.targetLanguageLabel) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = s.userNickname,
            onValueChange = { s = s.copy(userNickname = it) },
            label = { Text(str.nicknameLabel) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = s.fandomName,
            onValueChange = { s = s.copy(fandomName = it) },
            label = { Text(str.fandomLabel) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )

        HorizontalDivider()
        Text(str.pipelineTitle, fontWeight = FontWeight.Bold, fontSize = 15.sp)
        SwitchRow(str.swSmartRouting, s.enableModelRouting) {
            val u = s.copy(enableModelRouting = it); s = u; onSaveSilent(u)
        }
        SwitchRow(str.swNormalization, s.enableNormalization) {
            val u = s.copy(enableNormalization = it); s = u; onSaveSilent(u)
        }
        SwitchRow(str.swHashCache, s.enableHashCache) {
            val u = s.copy(enableHashCache = it); s = u; onSaveSilent(u)
        }
        SwitchRow(str.swPreserveEmojis, s.preserveEmojis) {
            val u = s.copy(preserveEmojis = it); s = u; onSaveSilent(u)
        }
        SwitchRow(str.swRequireHangul, s.requireHangul) {
            val u = s.copy(requireHangul = it); s = u; onSaveSilent(u)
        }
        SwitchRow(str.swAntiDismiss, s.preventAccidentalDismiss) {
            val u = s.copy(preventAccidentalDismiss = it); s = u; onSaveSilent(u)
        }
        SwitchRow(str.swAutoScrollTop, s.autoScrollStopAtTop) {
            val u = s.copy(autoScrollStopAtTop = it); s = u; onSaveSilent(u)
        }
        SwitchRow(str.swRecordOverlays, s.recordIncludeOverlays) {
            val u = s.copy(recordIncludeOverlays = it); s = u; onSaveSilent(u)
        }

        Text(str.contextWindowLabel(s.contextWindowSize), fontSize = 13.sp)
        Slider(
            value = s.contextWindowSize.toFloat(),
            onValueChange = { s = s.copy(contextWindowSize = it.roundToInt()) },
            onValueChangeFinished = { onSaveSilent(s) },
            valueRange = 4f..24f,
            steps = 9,
        )

        OutlinedTextField(value = s.liteModel, onValueChange = { s = s.copy(liteModel = it) }, label = { Text(str.liteModelLabel) }, singleLine = true, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(value = s.standardModel, onValueChange = { s = s.copy(standardModel = it) }, label = { Text(str.standardModelLabel) }, singleLine = true, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(value = s.strongModel, onValueChange = { s = s.copy(strongModel = it) }, label = { Text(str.strongModelLabel) }, singleLine = true, modifier = Modifier.fillMaxWidth())
        Text(str.strongEffortLabel, fontSize = 13.sp)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf("none", "low", "high").forEach { eff ->
                FilterChip(
                    selected = s.strongReasoningEffort == eff,
                    onClick = { val u = s.copy(strongReasoningEffort = eff); s = u; onSaveSilent(u) },
                    label = { Text(eff, fontSize = 12.sp) },
                )
            }
        }

        Text(
            text = str.autoSaveNotice,
            fontSize = 11.5.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        OutlinedButton(
            onClick = {
                logLineCount = DiagnosticLog.count()
                onExportLog()
            },
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(str.exportLogBtn(logLineCount))
        }
        OutlinedButton(
            onClick = { showClearAllDialog = true },
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(
                str.clearAllDataBtn(cacheCount, logLineCount),
                fontSize = 12.5.sp,
                color = MaterialTheme.colorScheme.error,
            )
        }
        Spacer(Modifier.height(12.dp))
    }

    if (showClearAllDialog) {
        var clearLog by remember { mutableStateOf(true) }
        var clearExports by remember { mutableStateOf(true) }
        var clearCache by remember { mutableStateOf(false) }
        var clearHistory by remember { mutableStateOf(false) }

        AlertDialog(
            onDismissRequest = { showClearAllDialog = false },
            title = { Text(str.clearAllDialogTitle, fontSize = 16.sp, fontWeight = FontWeight.Bold) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        "請勾選要清除的項目（預設不會刪除聊天室紀錄）：",
                        fontSize = 12.5.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth().clickable { clearLog = !clearLog },
                    ) {
                        Checkbox(checked = clearLog, onCheckedChange = { clearLog = it })
                        Text("診斷 Log（目前 $logLineCount 行）", fontSize = 13.sp)
                    }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth().clickable { clearExports = !clearExports },
                    ) {
                        Checkbox(checked = clearExports, onCheckedChange = { clearExports = it })
                        Text("Download/ContextLens 匯出檔（JSON / Log）", fontSize = 13.sp)
                    }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth().clickable { clearCache = !clearCache },
                    ) {
                        Checkbox(checked = clearCache, onCheckedChange = { clearCache = it })
                        Text("翻譯快取（$cacheCount 筆，清除後會重叫 API）", fontSize = 13.sp)
                    }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth().clickable { clearHistory = !clearHistory },
                    ) {
                        Checkbox(checked = clearHistory, onCheckedChange = { clearHistory = it })
                        Text(
                            "全部聊天室歷史紀錄（無法復原）",
                            fontSize = 13.sp,
                            color = MaterialTheme.colorScheme.error,
                            fontWeight = FontWeight.Medium,
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = clearLog || clearExports || clearCache || clearHistory,
                    onClick = {
                        showClearAllDialog = false
                        onClearSelectedData(clearLog, clearExports, clearCache, clearHistory)
                        if (clearLog) logLineCount = 0
                    },
                ) {
                    Text(str.confirmClear, color = MaterialTheme.colorScheme.error, fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(onClick = { showClearAllDialog = false }) {
                    Text(str.cancel)
                }
            },
        )
    }

    val editTarget = editingProfile
    if (editTarget != null) {
        var draft by remember(editTarget.id) { mutableStateOf(editTarget) }
        var showDraftKey by remember(editTarget.id) { mutableStateOf(false) }
        var testing by remember(editTarget.id) { mutableStateOf(false) }
        var testStatus by remember(editTarget.id) { mutableStateOf<Pair<Boolean, String>?>(null) }

        AlertDialog(
            onDismissRequest = { editingProfile = null },
            title = { Text(if (isNewProfile) "新增 API 金鑰／供應商" else "編輯 API 設定", fontSize = 16.sp) },
            text = {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text("選擇供應商預設", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                    Row(
                        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        ProviderPresets.ALL.forEach { p ->
                            FilterChip(
                                selected = draft.providerId == p.id,
                                onClick = {
                                    testStatus = null
                                    draft = draft.copy(
                                        providerId = p.id,
                                        label = p.label,
                                        protocol = p.protocol,
                                        endpoint = p.defaultEndpoint,
                                        model = p.defaultModel,
                                    )
                                },
                                label = { Text(p.label, fontSize = 11.5.sp) },
                            )
                        }
                    }

                    Text("API 協議（Call 法）", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        ApiProtocol.entries.forEach { proto ->
                            FilterChip(
                                selected = draft.protocol == proto,
                                onClick = { draft = draft.copy(protocol = proto) },
                                label = { Text(proto.label, fontSize = 11.sp) },
                            )
                        }
                    }

                    OutlinedTextField(
                        value = draft.label,
                        onValueChange = { draft = draft.copy(label = it) },
                        label = { Text("顯示名稱（如 DeepSeek、我的 Qwen）") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = draft.apiKey,
                        onValueChange = { draft = draft.copy(apiKey = it) },
                        label = { Text("API Key（本機加密儲存）") },
                        singleLine = true,
                        visualTransformation = if (showDraftKey) VisualTransformation.None else PasswordVisualTransformation(),
                        trailingIcon = {
                            TextButton(onClick = { showDraftKey = !showDraftKey }) {
                                Text(if (showDraftKey) "隱藏" else "顯示", fontSize = 11.sp)
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = draft.endpoint,
                        onValueChange = { draft = draft.copy(endpoint = it) },
                        label = { Text("Endpoint URL") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = draft.model,
                        onValueChange = { draft = draft.copy(model = it) },
                        label = { Text("模型名稱（如 qwen3.8-flash / gemini-4-neon / deepseek-flash）") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        OutlinedButton(
                            enabled = !testing && draft.apiKey.isNotBlank(),
                            onClick = {
                                testing = true
                                testStatus = null
                                scope.launch {
                                    val res = onTestProfile(draft, s)
                                    testStatus = res
                                    testing = false
                                }
                            },
                        ) {
                            Text(if (testing) "測試中…" else "測試連線", fontSize = 12.sp)
                        }
                        testStatus?.let { (ok, msg) ->
                            Text(
                                text = msg,
                                fontSize = 11.sp,
                                color = if (ok) Color(0xFF34D399) else MaterialTheme.colorScheme.error,
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = draft.apiKey.isNotBlank(),
                    onClick = {
                        val cleaned = draft.copy(
                            label = draft.label.trim().ifEmpty { ProviderPresets.find(draft.providerId).label },
                            endpoint = draft.endpoint.trim(),
                            apiKey = draft.apiKey.trim(),
                            model = draft.model.trim(),
                        )
                        val nextList = if (isNewProfile) {
                            s.apiProfiles + cleaned
                        } else {
                            s.apiProfiles.map { if (it.id == cleaned.id) cleaned else it }
                        }
                        val activeId = if (isNewProfile || s.activeApiProfileId.isEmpty() || s.activeApiProfileId == cleaned.id) {
                            cleaned.id
                        } else {
                            s.activeApiProfileId
                        }
                        val active = nextList.firstOrNull { it.id == activeId } ?: cleaned
                        val updated = s.copy(
                            apiProfiles = nextList,
                            activeApiProfileId = active.id,
                            apiKey = active.apiKey,
                            apiBaseUrl = active.endpoint.ifBlank { s.apiBaseUrl },
                        )
                        s = updated
                        editingProfile = null
                        onSave(updated)
                    },
                ) { Text("儲存") }
            },
            dismissButton = {
                TextButton(onClick = { editingProfile = null }) { Text("取消") }
            },
        )
    }
}

@Composable
private fun SwitchRow(label: String, checked: Boolean, onCheckedChange: (Boolean) -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(label, fontSize = 13.sp, modifier = Modifier.weight(1f).padding(end = 12.dp))
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}
