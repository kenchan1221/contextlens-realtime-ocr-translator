package com.contextlens.translator.data

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

class SettingsStore(context: Context) {
    private val appCtx = context.applicationContext
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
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

    /**
     * Ultra-fast (<1ms) non-encrypted read for AccessibilityService foreground-app checks so cold
     * wakes never block on Android Keystore / EncryptedSharedPreferences initialization.
     */
    fun loadAutoWakeConfig(): Pair<Boolean, Set<String>> {
        val enabled = prefs.getBoolean("auto_wake_enabled", true)
        val pkgs = (prefs.getString("bound_app_packages", "") ?: "")
            .split('\n')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toSet()
        return enabled to pkgs
    }

    fun load(): RuntimeSettings {
        val baseUrl = (prefs.getString("api_base_url", RuntimeSettings.DEFAULT_BASE_URL) ?: RuntimeSettings.DEFAULT_BASE_URL)
            .trim().ifEmpty { RuntimeSettings.DEFAULT_BASE_URL }
        val rawProfilesJson = securePrefs.getString("api_profiles_json", null)
        val parsedProfiles: List<ApiKeyProfile> = if (!rawProfilesJson.isNullOrBlank()) {
            runCatching {
                json.decodeFromString(ListSerializer(ApiKeyProfile.serializer()), rawProfilesJson)
            }.getOrDefault(emptyList())
        } else {
            emptyList()
        }
        val legacySingle = (securePrefs.getString("deepseek_api_key", "") ?: "").trim()
        val profiles = if (parsedProfiles.isNotEmpty()) {
            parsedProfiles
        } else if (legacySingle.isNotEmpty()) {
            listOf(
                ApiKeyProfile(
                    id = "deepseek_default",
                    label = "DeepSeek",
                    providerId = "deepseek",
                    protocol = ApiProtocol.OPENAI,
                    endpoint = if (baseUrl.endsWith("/chat/completions")) baseUrl else "${baseUrl.trimEnd('/')}/chat/completions",
                    apiKey = legacySingle,
                    model = migrateModel(prefs.getString("standard_model", RuntimeSettings.DEFAULT_MODEL)),
                )
            )
        } else {
            emptyList()
        }
        val savedActiveId = prefs.getString("active_api_profile_id", "") ?: ""
        val activeId = profiles.firstOrNull { it.id == savedActiveId }?.id
            ?: profiles.firstOrNull()?.id.orEmpty()
        val active = profiles.firstOrNull { it.id == activeId }

        return RuntimeSettings(
            apiKey = active?.apiKey.orEmpty(),
            apiProfiles = profiles,
            activeApiProfileId = activeId,
            apiBaseUrl = active?.endpoint?.ifBlank { baseUrl } ?: baseUrl,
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
            recordIncludeOverlays = prefs.getBoolean("record_include_overlays", false),
            preventAccidentalDismiss = prefs.getBoolean("prevent_accidental_dismiss", false),
            autoScrollStopAtTop = prefs.getBoolean("auto_scroll_stop_at_top", false),
            contextWindowSize = prefs.getInt("context_window_size", 14),
            displayMode = runCatching {
                OverlayDisplayMode.valueOf(prefs.getString("display_mode", OverlayDisplayMode.OVERLAY.name) ?: OverlayDisplayMode.OVERLAY.name)
            }.getOrDefault(OverlayDisplayMode.OVERLAY),
            activeGlossaryId = prefs.getString("active_glossary_id", "korean_casual_v1") ?: "korean_casual_v1",
            boundAppPackages = (prefs.getString("bound_app_packages", "") ?: "")
                .split('\n')
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .distinct(),
            autoWakeEnabled = prefs.getBoolean("auto_wake_enabled", true),
            uiLanguage = prefs.getString("ui_language", "zh-TW") ?: "zh-TW",
            themeMode = prefs.getString("theme_mode", "system") ?: "system",
        )
    }

    fun save(settings: RuntimeSettings) {
        val cleanedProfiles = settings.apiProfiles
            .map {
                it.copy(
                    label = it.label.trim().ifEmpty { ProviderPresets.find(it.providerId).label },
                    endpoint = it.endpoint.trim(),
                    apiKey = it.apiKey.trim(),
                    model = it.model.trim(),
                )
            }
            .filter { it.apiKey.isNotEmpty() }
        val activeId = cleanedProfiles.firstOrNull { it.id == settings.activeApiProfileId }?.id
            ?: cleanedProfiles.firstOrNull()?.id.orEmpty()
        val active = cleanedProfiles.firstOrNull { it.id == activeId }

        val serialized = json.encodeToString(ListSerializer(ApiKeyProfile.serializer()), cleanedProfiles)
        securePrefs.edit()
            .putString("api_profiles_json", serialized)
            .putString("deepseek_api_key", active?.apiKey.orEmpty())
            .apply()
        val effort = settings.strongReasoningEffort.trim().lowercase().takeIf { it in VALID_EFFORTS } ?: "none"
        prefs.edit()
            .putBoolean("effort_fast_migrated_v1", true)
            .putString("active_api_profile_id", activeId)
            .putString("api_base_url", (active?.endpoint?.ifBlank { settings.apiBaseUrl } ?: settings.apiBaseUrl).trim().ifEmpty { RuntimeSettings.DEFAULT_BASE_URL })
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
            .putBoolean("record_include_overlays", settings.recordIncludeOverlays)
            .putBoolean("prevent_accidental_dismiss", settings.preventAccidentalDismiss)
            .putBoolean("auto_scroll_stop_at_top", settings.autoScrollStopAtTop)
            .putInt("context_window_size", settings.contextWindowSize.coerceIn(2, 30))
            .putString("display_mode", settings.displayMode.name)
            .putString("active_glossary_id", settings.activeGlossaryId)
            .putString("bound_app_packages", settings.boundAppPackages.map { it.trim() }.filter { it.isNotEmpty() }.distinct().joinToString("\n"))
            .putBoolean("auto_wake_enabled", settings.autoWakeEnabled)
            .putString("ui_language", settings.uiLanguage.trim().ifEmpty { "zh-TW" })
            .putString("theme_mode", settings.themeMode.trim().ifEmpty { "system" })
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
