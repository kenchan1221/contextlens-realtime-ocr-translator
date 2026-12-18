package com.contextlens.translator

import android.app.Application
import com.contextlens.translator.data.SettingsStore
import com.contextlens.translator.data.db.AppDatabase
import com.contextlens.translator.net.DeepSeekClient
import com.contextlens.translator.nlp.GlossaryEngine
import com.contextlens.translator.service.TranslationCoordinator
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

    override fun onCreate() {
        super.onCreate()
        database = AppDatabase.build(this)
        settingsStore = SettingsStore(this)
        glossaryEngine = GlossaryEngine(File(filesDir, "glossaries"))
        val initial = settingsStore.load()
        glossaryEngine.loadInitial(this, initial.activeGlossaryId)
        llmClient = DeepSeekClient()
        coordinator = TranslationCoordinator(database, glossaryEngine, llmClient)
    }
}
