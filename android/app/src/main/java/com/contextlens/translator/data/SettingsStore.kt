package com.contextlens.translator.data

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey

class SettingsStore(context: Context) {
    private val appCtx = context.applicationContext
    private val prefs: SharedPreferences =
        appCtx.getSharedPreferences("contextlens_prefs", Context.MODE_PRIVATE)

    private val securePrefs: SharedPreferences by lazy {
        runCatching {
            val masterKey = MasterKey.Builder(appCtx)
                .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                .build()
            EncryptedSharedPreferences.create(
                appCtx,
                "contextlens_secrets",
                masterKey,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
            )
        }.getOrElse {
            appCtx.getSharedPreferences("contextlens_secrets_fallback", Context.MODE_PRIVATE)
        }
    }

    private fun migrateModel(saved: String?): String {
        val m = saved?.trim().orEmpty()
        if (m.isEmpty() || m.startsWith("gemini-", ignoreCase = true)) {
            return RuntimeSettings.DEFAULT_MODEL
        }
        return m
    }

    fun load(): RuntimeSettings = RuntimeSettings(
        apiKey = securePrefs.getString("deepseek_api_key", "") ?: "",
        apiBaseUrl = (prefs.getString("api_base_url", RuntimeSettings.DEFAULT_BASE_URL) ?: RuntimeSettings.DEFAULT_BASE_URL)
            .trim().ifEmpty { RuntimeSettings.DEFAULT_BASE_URL },
        targetLanguage = prefs.getString("target_language", "繁體中文（書面語）") ?: "繁體中文（書面語）",
        userNickname = prefs.getString("user_nickname", "") ?: "",
        fandomName = prefs.getString("fandom_name", "") ?: "",
        liteModel = migrateModel(prefs.getString("lite_model", RuntimeSettings.DEFAULT_MODEL)),
        standardModel = migrateModel(prefs.getString("standard_model", RuntimeSettings.DEFAULT_MODEL)),
        strongModel = migrateModel(prefs.getString("strong_model", RuntimeSettings.DEFAULT_MODEL)),
        strongReasoningEffort = if (!prefs.getBoolean("effort_fast_migrated_v1", false)) {
            prefs.edit().putBoolean("effort_fast_migrated_v1", true).putString("strong_reasoning_effort", "none").apply()
            "none"
        } else {
            (prefs.getString("strong_reasoning_effort", "none") ?: "none")
                .lowercase().takeIf { it in VALID_EFFORTS } ?: "none"
        },
        enableModelRouting = prefs.getBoolean("enable_model_routing", true),
        enableNormalization = prefs.getBoolean("enable_normalization", true),
        enableHashCache = prefs.getBoolean("enable_hash_cache", true),
        preserveEmojis = prefs.getBoolean("preserve_emojis", true),
        requireHangul = prefs.getBoolean("require_hangul", true),
        contextWindowSize = prefs.getInt("context_window_size", 14),
        displayMode = runCatching {
            OverlayDisplayMode.valueOf(prefs.getString("display_mode", OverlayDisplayMode.OVERLAY.name) ?: OverlayDisplayMode.OVERLAY.name)
        }.getOrDefault(OverlayDisplayMode.OVERLAY),
        activeGlossaryId = prefs.getString("active_glossary_id", "korean_casual_v1") ?: "korean_casual_v1",
    )

    fun save(settings: RuntimeSettings) {
        securePrefs.edit().putString("deepseek_api_key", settings.apiKey.trim()).apply()
        val effort = settings.strongReasoningEffort.trim().lowercase().takeIf { it in VALID_EFFORTS } ?: "none"
        prefs.edit()
            .putBoolean("effort_fast_migrated_v1", true)
            .putString("api_base_url", settings.apiBaseUrl.trim().ifEmpty { RuntimeSettings.DEFAULT_BASE_URL })
            .putString("target_language", settings.targetLanguage.trim().ifEmpty { "繁體中文（書面語）" })
            .putString("user_nickname", settings.userNickname.trim())
            .putString("fandom_name", settings.fandomName.trim())
            .putString("lite_model", settings.liteModel.trim().ifEmpty { RuntimeSettings.DEFAULT_MODEL })
            .putString("standard_model", settings.standardModel.trim().ifEmpty { RuntimeSettings.DEFAULT_MODEL })
            .putString("strong_model", settings.strongModel.trim().ifEmpty { RuntimeSettings.DEFAULT_MODEL })
            .putString("strong_reasoning_effort", effort)
            .putBoolean("enable_model_routing", settings.enableModelRouting)
            .putBoolean("enable_normalization", settings.enableNormalization)
            .putBoolean("enable_hash_cache", settings.enableHashCache)
            .putBoolean("preserve_emojis", settings.preserveEmojis)
            .putBoolean("require_hangul", settings.requireHangul)
            .putInt("context_window_size", settings.contextWindowSize.coerceIn(2, 30))
            .putString("display_mode", settings.displayMode.name)
            .putString("active_glossary_id", settings.activeGlossaryId)
            .apply()
    }

    fun updateDisplayMode(mode: OverlayDisplayMode) {
        prefs.edit().putString("display_mode", mode.name).apply()
    }

    fun getLastGlossaryUrl(): String = prefs.getString("last_glossary_url", "") ?: ""

    fun setLastGlossaryUrl(url: String) {
        prefs.edit().putString("last_glossary_url", url.trim()).apply()
    }

    fun hasAcceptedConsent(): Boolean = prefs.getBoolean("privacy_consent_v1", false)

    fun setAcceptedConsent(accepted: Boolean) {
        prefs.edit().putBoolean("privacy_consent_v1", accepted).apply()
    }

    companion object {
        val VALID_EFFORTS = setOf("none", "low", "high", "max")
    }
}
