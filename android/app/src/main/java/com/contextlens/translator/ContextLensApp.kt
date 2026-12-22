package com.contextlens.translator

import android.app.Application
import android.widget.Toast
import com.contextlens.translator.data.DiagnosticLog
import com.contextlens.translator.data.SettingsStore
import com.contextlens.translator.data.db.AppDatabase
import com.contextlens.translator.net.DeepSeekApiException
import com.contextlens.translator.net.DeepSeekClient
import com.contextlens.translator.nlp.GlossaryEngine
import com.contextlens.translator.service.TranslationCoordinator
import com.contextlens.translator.service.TranslatorOverlayService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class ContextLensApp : Application() {
    lateinit var database: AppDatabase
        private set
    lateinit var settingsStore: SettingsStore
        private set
    lateinit var glossaryEngine: GlossaryEngine
        private set
    lateinit var llmClient: DeepSeekClient
        private set
    lateinit var coordinator: TranslationCoordinator
        private set

    /** Application-lived scope so background batch translation keeps running even after overlay service stops. */
    val bgScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var bgTranslateJob: Job? = null

    override fun onCreate() {
        super.onCreate()
        DiagnosticLog.init(filesDir)
        database = AppDatabase.build(this)
        settingsStore = SettingsStore(this)
        glossaryEngine = GlossaryEngine(File(filesDir, "glossaries"))
        val initial = settingsStore.load()
        glossaryEngine.loadInitial(this, initial.activeGlossaryId)
        llmClient = DeepSeekClient()
        coordinator = TranslationCoordinator(database, glossaryEngine, llmClient)
    }

    fun startBackgroundBatchTranslate(sessions: List<Long>) {
        if (sessions.isEmpty()) return
        val settings = settingsStore.load()
        if (settings.apiKey.isBlank()) {
            Toast.makeText(this, "尚未設定 DEEPSEEK_API_KEY，已保存原文待稍後翻譯", Toast.LENGTH_LONG).show()
            return
        }
        bgTranslateJob?.cancel()
        bgTranslateJob = bgScope.launch {
            try {
                val out = withContext(Dispatchers.IO) {
                    coordinator.translateUntranslatedForSessions(sessions, settings, chunkSize = 12) { done, total, artist ->
                        withContext(Dispatchers.Main.immediate) {
                            TranslatorOverlayService.reportBgTranslateProgress(done, total, artist)
                        }
                    }
                }
                if (out.translatedCount > 0) {
                    val msg = "背景翻譯完成（共 ${out.translatedCount} 則，API ${out.apiCalls} 次）"
                    TranslatorOverlayService.reportBgTranslateDone(out.cacheHits, out.apiCalls, msg)
                    Toast.makeText(this@ContextLensApp, msg, Toast.LENGTH_LONG).show()
                } else {
                    TranslatorOverlayService.reportBgTranslateDone(0, 0, null)
                }
            } catch (e: DeepSeekApiException) {
                TranslatorOverlayService.reportBgTranslateError("背景翻譯中止：${e.message}")
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                TranslatorOverlayService.reportBgTranslateError("背景翻譯失敗：${e.message?.take(50)}")
            }
        }
    }
}
