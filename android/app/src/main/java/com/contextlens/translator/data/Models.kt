package com.contextlens.translator.data

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class BoxRect(
    val x: Int,
    val y: Int,
    val w: Int,
    val h: Int,
) {
    val left: Int get() = x
    val top: Int get() = y
    val right: Int get() = x + w
    val bottom: Int get() = y + h
    val area: Int get() = maxOf(0, w) * maxOf(0, h)

    fun intersects(other: BoxRect): Boolean =
        !(right <= other.left || other.right <= left || bottom <= other.top || other.bottom <= top)

    fun intersectionArea(other: BoxRect): Int {
        val ix = minOf(right, other.right) - maxOf(left, other.left)
        val iy = minOf(bottom, other.bottom) - maxOf(top, other.top)
        return if (ix > 0 && iy > 0) ix * iy else 0
    }

    companion object {
        fun fromLtrb(l: Int, t: Int, r: Int, b: Int): BoxRect =
            BoxRect(l, t, maxOf(0, r - l), maxOf(0, b - t))
    }
}

enum class BubbleAlignment { LEFT, CENTER, RIGHT }

enum class OverlayDisplayMode(val label: String) {
    OVERLAY("原地覆蓋"),
    NOTES_ONLY("僅顯示卡片清單"),
    HYBRID("覆蓋＋卡片清單"),
}

enum class RouteTier(val wireName: String, val badgeLabel: String) {
    LITE("lite", "Lite"),
    STANDARD("standard", "Std"),
    STRONG("strong", "Strong"),
}

@Serializable
enum class ApiProtocol(val label: String) {
    OPENAI("OpenAI 相容"),
    ANTHROPIC("Anthropic"),
    GEMINI("Gemini"),
}

data class ProviderPreset(
    val id: String,
    val label: String,
    val protocol: ApiProtocol,
    val defaultEndpoint: String,
    val defaultModel: String,
)

@Serializable
data class ApiKeyProfile(
    val id: String,
    val label: String,
    val providerId: String = "deepseek",
    val protocol: ApiProtocol = ApiProtocol.OPENAI,
    val endpoint: String = RuntimeSettings.DEFAULT_BASE_URL,
    val apiKey: String = "",
    val model: String = "",
)

object ProviderPresets {
    val ALL: List<ProviderPreset> = listOf(
        ProviderPreset(
            id = "deepseek",
            label = "DeepSeek",
            protocol = ApiProtocol.OPENAI,
            defaultEndpoint = "https://api.deepseek.com/chat/completions",
            defaultModel = "deepseek-flash",
        ),
        ProviderPreset(
            id = "qwen_intl",
            label = "Qwen 國際 (DashScope)",
            protocol = ApiProtocol.OPENAI,
            defaultEndpoint = "https://dashscope-intl.aliyuncs.com/compatible-mode/v1/chat/completions",
            defaultModel = "qwen3.8-flash",
        ),
        ProviderPreset(
            id = "qwen",
            label = "Qwen 中國 (DashScope)",
            protocol = ApiProtocol.OPENAI,
            defaultEndpoint = "https://dashscope.aliyuncs.com/compatible-mode/v1/chat/completions",
            defaultModel = "qwen3.8-flash",
        ),
        ProviderPreset(
            id = "gemini",
            label = "Google Gemini",
            protocol = ApiProtocol.GEMINI,
            defaultEndpoint = "https://generativelanguage.googleapis.com/v1beta/models/{model}:generateContent",
            defaultModel = "gemini-3.5-flash-lite",
        ),
        ProviderPreset(
            id = "openai",
            label = "OpenAI / ChatGPT",
            protocol = ApiProtocol.OPENAI,
            defaultEndpoint = "https://api.openai.com/v1/chat/completions",
            defaultModel = "gpt-4o-mini",
        ),
        ProviderPreset(
            id = "kimi",
            label = "Kimi (Moonshot)",
            protocol = ApiProtocol.OPENAI,
            defaultEndpoint = "https://api.moonshot.cn/v1/chat/completions",
            defaultModel = "moonshot-v1-8k",
        ),
        ProviderPreset(
            id = "anthropic",
            label = "Anthropic Claude",
            protocol = ApiProtocol.ANTHROPIC,
            defaultEndpoint = "https://api.anthropic.com/v1/messages",
            defaultModel = "claude-3-5-haiku-latest",
        ),
        ProviderPreset(
            id = "fugu",
            label = "Fugu",
            protocol = ApiProtocol.OPENAI,
            defaultEndpoint = "",
            defaultModel = "",
        ),
        ProviderPreset(
            id = "custom",
            label = "Custom",
            protocol = ApiProtocol.OPENAI,
            defaultEndpoint = "",
            defaultModel = "",
        ),
    )

    fun find(id: String): ProviderPreset = ALL.firstOrNull { it.id == id } ?: ALL.last()
}

data class RouteDecision(
    val tier: RouteTier,
    val model: String,
    val reasoningEffort: String?, // "none", "low", "high", "max" (null = omit)
    val reasons: List<String>,
)

@Serializable
data class RegexRule(
    val pattern: String,
    val replacement: String,
    val note: String = "",
    @SerialName("tone_cue") val toneCue: String = "",
)

@Serializable
data class GlossaryPack(
    @SerialName("schema_version") val schemaVersion: Int = 1,
    val id: String = "custom",
    val name: String = "自訂詞彙庫",
    val version: String = "1.0.0",
    @SerialName("target_language") val targetLanguage: String = "繁體中文（書面語）",
    val description: String = "",
    @SerialName("entity_nicknames") val entityNicknames: Map<String, String> = emptyMap(),
    @SerialName("fandom_name") val fandomName: String = "",
    @SerialName("style_instructions") val styleInstructions: String = "",
    val terms: Map<String, String> = emptyMap(),
    @SerialName("regex_rules") val regexRules: List<RegexRule> = emptyList(),
)

data class MatchedTerm(
    val term: String,
    val meaning: String,
)

data class NormalizedText(
    val original: String,
    val normalized: String,
    val appliedNotes: List<String>,
    val toneCues: Set<String>,
) {
    val charsSaved: Int get() = original.length - normalized.length
}

@Serializable
data class SlangNote(
    val term: String,
    val meaning: String,
)

data class TranslationResult(
    val id: String,
    val source: String,
    val translation: String,
    val toneNote: String = "",
    val slangNotes: List<SlangNote> = emptyList(),
    val replyToText: String = "",
    val routeTier: RouteTier = RouteTier.STANDARD,
    val modelUsed: String = "",
    val latencyMs: Long = 0L,
    val fromCache: Boolean = false,
)

data class ContextTurn(
    val text: String,
    val replyTo: String = "",
)

data class ReplySuggestion(
    val label: String,
    val korean: String,
    val note: String = "",
)

data class ReplyTranslationResult(
    val draft: String,
    val suggestions: List<ReplySuggestion>,
    val latencyMs: Long = 0L,
)

data class TranslationRequestItem(
    val id: String,
    val originalText: String,
    val normalizedText: String,
    val replyToText: String = "",
    val toneCues: Set<String> = emptySet(),
    val matchedTerms: List<MatchedTerm> = emptyList(),
)

data class DetectedBubble(
    val id: String,
    val bbox: BoxRect,
    val replyDividerY: Int? = null, // Display-relative y separating quoted reply-to from main reply
    val bgColor: Int,
    val fgColor: Int,
    val cornerRadius: Float,
    val alignment: BubbleAlignment,
    val clippedTop: Boolean = false,
    val clippedBottom: Boolean = false,
    val visualHash: String = "",
    val emojiRectsInBubble: List<BoxRect> = emptyList(),
    val emojiPixels: List<IntArray> = emptyList(), // RAM-only ARGB_8888, never persisted or uploaded
    val emojiSizes: List<Pair<Int, Int>> = emptyList(),
    val ocrText: String = "",
    val replyToText: String = "",
    val isQuoteCard: Boolean = false,
    val quoteHeaderText: String = "",
    val isMediaAnchor: Boolean = false,
    val sentTimeMin: Int? = null, // 0..1439 parsed from HH:mm beside bubble
    val sentDate: String? = null, // "YYYY-MM-DD" propagated from on-screen date divider
) {
    /** Rect of the main message body (excludes upper reply-to quote block if present). */
    val bodyRect: BoxRect
        get() = if (replyDividerY != null && replyDividerY in (bbox.top + 12)..(bbox.bottom - 18)) {
            BoxRect.fromLtrb(bbox.left, replyDividerY + 2, bbox.right, bbox.bottom)
        } else {
            bbox
        }

    val quoteRect: BoxRect?
        get() = if (replyDividerY != null && replyDividerY in (bbox.top + 12)..(bbox.bottom - 18)) {
            BoxRect.fromLtrb(bbox.left, bbox.top, bbox.right, replyDividerY - 1)
        } else {
            null
        }
}

data class DetectionResult(
    val chatRoi: BoxRect,
    val bubbles: List<DetectedBubble>,
    val obstacles: List<BoxRect>,
    val isBlank: Boolean = false,
    val dateDividerRects: List<BoxRect> = emptyList(),
)

data class PlacedBubble(
    val key: String,
    val source: String,
    val replyToText: String,
    val translation: String,
    val toneNote: String,
    val slangNotes: List<SlangNote>,
    val origRect: BoxRect,
    val drawRect: BoxRect,
    val textRect: BoxRect,
    val bgColor: Int,
    val fgColor: Int,
    val cornerRadius: Float,
    val fontSizePx: Float,
    val lines: List<String>,
    val lineHeightPx: Float,
    val truncated: Boolean = false,
    val hasNotes: Boolean = false,
    val isLoading: Boolean = false,
    val expandedHorizontally: Boolean = false,
    val clippedTop: Boolean = false,
    val clippedBottom: Boolean = false,
    val hasReplyQuoteAbove: Boolean = false,
    val isQuoteCard: Boolean = false,
    val quoteHeaderText: String = "",
    val quoteHeaderHeightPx: Float = 0f,
    val isRightAligned: Boolean = false,
    val routeTier: RouteTier = RouteTier.STANDARD,
    val fromCache: Boolean = false,
    val emojiPixels: List<IntArray> = emptyList(),
    val emojiSizes: List<Pair<Int, Int>> = emptyList(),
    val highlightText: String = "",
)

data class RuntimeSettings(
    val apiKey: String = "",
    val apiProfiles: List<ApiKeyProfile> = emptyList(),
    val activeApiProfileId: String = "",
    val apiBaseUrl: String = DEFAULT_BASE_URL,
    val targetLanguage: String = "繁體中文（書面語）",
    val userNickname: String = "",
    val fandomName: String = "",
    val liteModel: String = DEFAULT_MODEL,
    val standardModel: String = DEFAULT_MODEL,
    val strongModel: String = DEFAULT_MODEL,
    val strongReasoningEffort: String = "none", // none | low | high | max
    val enableModelRouting: Boolean = true,
    val enableNormalization: Boolean = true,
    val enableHashCache: Boolean = true,
    val preserveEmojis: Boolean = true,
    val requireHangul: Boolean = true,
    val recordIncludeOverlays: Boolean = false,
    val preventAccidentalDismiss: Boolean = false,
    val autoScrollStopAtTop: Boolean = false,
    val contextWindowSize: Int = 14,
    val displayMode: OverlayDisplayMode = OverlayDisplayMode.OVERLAY,
    val activeGlossaryId: String = "korean_casual_v1",
    val boundAppPackages: List<String> = emptyList(),
    val autoWakeEnabled: Boolean = true,
    val uiLanguage: String = "zh-TW",
    val themeMode: String = "system", // system | light | dark
) {
    /** Returns the single user-selected active API profile (never silently falls back to another key). */
    fun activeProfile(): ApiKeyProfile? {
        if (apiProfiles.isNotEmpty()) {
            val selected = apiProfiles.firstOrNull { it.id == activeApiProfileId } ?: apiProfiles.first()
            return selected.takeIf { it.apiKey.trim().isNotEmpty() }
        }
        val legacyKey = apiKey.trim()
        if (legacyKey.isEmpty()) return null
        return ApiKeyProfile(
            id = "legacy",
            label = "DeepSeek",
            providerId = "deepseek",
            protocol = ApiProtocol.OPENAI,
            endpoint = apiBaseUrl.trim().ifEmpty { DEFAULT_BASE_URL },
            apiKey = legacyKey,
        )
    }

    val hasAnyApiKey: Boolean get() = activeProfile() != null

    companion object {
        const val DEFAULT_BASE_URL = "https://api.deepseek.com"
        const val DEFAULT_MODEL = "deepseek-flash"
    }
}

data class OverlaySnapshot(
    val isRunning: Boolean = false,
    val isAccessibilityMode: Boolean = false,
    val isPaused: Boolean = false,
    val isKeyboardOpen: Boolean = false,
    val isBurstCapturing: Boolean = false,
    val isScreenRecording: Boolean = false,
    val burstCapturedCount: Int = 0,
    val burstSyncedToExisting: Boolean = false,
    val bgTranslateDone: Int = 0,
    val bgTranslateTotal: Int = 0,
    val activeArtistName: String = "",
    val statusText: String = "待命中",
    val lastRouteLabel: String = "",
    val lastLatencyMs: Long = 0L,
    val cacheHits: Int = 0,
    val apiCalls: Int = 0,
    val totalCharsSaved: Int = 0,
    val displayMode: OverlayDisplayMode = OverlayDisplayMode.OVERLAY,
    val placedBubbles: List<PlacedBubble> = emptyList(),
)
