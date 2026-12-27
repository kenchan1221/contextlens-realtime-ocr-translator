package com.contextlens.translator.net

import com.contextlens.translator.data.ApiKeyProfile
import com.contextlens.translator.data.ApiProtocol
import com.contextlens.translator.data.ContextTurn
import com.contextlens.translator.data.GlossaryPack
import com.contextlens.translator.data.MatchedTerm
import com.contextlens.translator.data.ReplySuggestion
import com.contextlens.translator.data.ReplyTranslationResult
import com.contextlens.translator.data.RouteDecision
import com.contextlens.translator.data.RuntimeSettings
import com.contextlens.translator.data.SlangNote
import com.contextlens.translator.data.TranslationRequestItem
import com.contextlens.translator.data.TranslationResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.ConnectionPool
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.net.URLEncoder
import java.util.Collections
import java.util.concurrent.TimeUnit

class DeepSeekApiException(message: String, val httpCode: Int = 0) : RuntimeException(message)

/**
 * Strictly text-only DeepSeek (OpenAI-compatible /chat/completions) REST client.
 * Performance optimizations:
 *   - Keeps system_instruction 100% static across calls (moves per-batch matched glossary into
 *     the user JSON message) to maximize DeepSeek automatic KV prefix-cache hits.
 *   - Supports SSE streaming (stream=true) and emits each completed translation item via
 *     onPartial as soon as its JSON object finishes generating (much faster perceived latency).
 *   - Allows omitting empty tone_note / slang_notes to cut wasted output tokens.
 *   - Keeps TLS connections warm with an explicit ConnectionPool.
 */
class DeepSeekClient(
    private val overrideBaseUrl: String? = null,
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectionPool(ConnectionPool(4, 5, TimeUnit.MINUTES))
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(35, TimeUnit.SECONDS)
        .writeTimeout(12, TimeUnit.SECONDS)
        .build(),
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val modelsWithoutReasoningEffort = Collections.synchronizedSet(hashSetOf<String>())

    internal fun resolveEndpoint(profile: ApiKeyProfile, model: String, settings: RuntimeSettings): String {
        val raw = (overrideBaseUrl ?: profile.endpoint.ifBlank { settings.apiBaseUrl }).trim().trimEnd('/')
        return when (profile.protocol) {
            ApiProtocol.OPENAI -> {
                val base = raw.ifEmpty { RuntimeSettings.DEFAULT_BASE_URL }
                if (base.endsWith("/chat/completions")) base else "$base/chat/completions"
            }
            ApiProtocol.ANTHROPIC -> {
                val base = raw.ifEmpty { "https://api.anthropic.com/v1/messages" }
                if (base.endsWith("/messages")) base else "$base/v1/messages"
            }
            ApiProtocol.GEMINI -> {
                val base = raw.ifEmpty { "https://generativelanguage.googleapis.com/v1beta/models/{model}:generateContent" }
                val encodedModel = URLEncoder.encode(model, "UTF-8").replace("+", "%20")
                when {
                    base.contains("{model}") -> base.replace("{model}", encodedModel)
                    base.contains("%7Bmodel%7D", ignoreCase = true) ->
                        base.replace("%7Bmodel%7D", encodedModel, ignoreCase = true)
                    base.endsWith(":generateContent") -> base
                    else -> "$base/v1beta/models/$encodedModel:generateContent"
                }
            }
        }
    }

    private fun buildProtocolRequest(
        profile: ApiKeyProfile,
        url: String,
        model: String,
        systemInstruction: String,
        userContent: String,
        temperature: Double,
        openaiPayload: JsonObject,
        useStream: Boolean,
    ): Request {
        val builder = Request.Builder()
            .url(url)
            .header("Content-Type", "application/json")
        return when (profile.protocol) {
            ApiProtocol.OPENAI -> {
                builder
                    .header("Accept", if (useStream) "text/event-stream" else "application/json")
                    .header("Authorization", "Bearer ${profile.apiKey.trim()}")
                    .post(openaiPayload.toString().toRequestBody(JSON_MEDIA))
                    .build()
            }
            ApiProtocol.ANTHROPIC -> {
                val body = buildJsonObject {
                    put("model", model)
                    put("max_tokens", 6144)
                    put("temperature", temperature)
                    put("system", systemInstruction)
                    putJsonArray("messages") {
                        add(buildJsonObject {
                            put("role", "user")
                            put("content", userContent)
                        })
                    }
                }
                builder
                    .header("Accept", "application/json")
                    .header("x-api-key", profile.apiKey.trim())
                    .header("anthropic-version", "2023-06-01")
                    .post(body.toString().toRequestBody(JSON_MEDIA))
                    .build()
            }
            ApiProtocol.GEMINI -> {
                val body = buildJsonObject {
                    putJsonObject("systemInstruction") {
                        putJsonArray("parts") {
                            add(buildJsonObject { put("text", systemInstruction) })
                        }
                    }
                    putJsonArray("contents") {
                        add(buildJsonObject {
                            put("role", "user")
                            putJsonArray("parts") {
                                add(buildJsonObject { put("text", userContent) })
                            }
                        })
                    }
                    putJsonObject("generationConfig") {
                        put("temperature", temperature)
                        put("maxOutputTokens", 6144)
                        put("responseMimeType", "application/json")
                    }
                }
                builder
                    .header("Accept", "application/json")
                    .header("x-goog-api-key", profile.apiKey.trim())
                    .post(body.toString().toRequestBody(JSON_MEDIA))
                    .build()
            }
        }
    }

    private fun extractProtocolContent(bodyStr: String, protocol: ApiProtocol): String = when (protocol) {
        ApiProtocol.OPENAI -> extractMessageContent(bodyStr)
        ApiProtocol.ANTHROPIC -> {
            val root = runCatching { json.parseToJsonElement(bodyStr).jsonObject }.getOrNull() ?: return ""
            val arr = root["content"]?.jsonArray ?: return ""
            arr.mapNotNull { el ->
                val obj = el as? JsonObject ?: return@mapNotNull null
                if (obj["type"]?.jsonPrimitive?.contentOrNull == "text") {
                    obj["text"]?.jsonPrimitive?.contentOrNull
                } else null
            }.joinToString("")
        }
        ApiProtocol.GEMINI -> {
            val root = runCatching { json.parseToJsonElement(bodyStr).jsonObject }.getOrNull() ?: return ""
            val cand = root["candidates"]?.jsonArray?.firstOrNull() as? JsonObject ?: return ""
            val parts = cand["content"]?.jsonObject?.get("parts")?.jsonArray ?: return ""
            parts.mapNotNull { el ->
                val obj = el as? JsonObject ?: return@mapNotNull null
                if (obj["thought"]?.jsonPrimitive?.booleanOrNull == true) return@mapNotNull null
                obj["text"]?.jsonPrimitive?.contentOrNull
            }.joinToString("")
        }
    }

    /** Lightweight 1-call connectivity check for the API Profile editor dialog. */
    suspend fun testConnection(
        profile: ApiKeyProfile,
        settings: RuntimeSettings,
    ): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        if (profile.apiKey.trim().isEmpty()) return@withContext false to "請先填入 API Key"
        val model = profile.model.trim().ifEmpty { settings.standardModel.trim().ifEmpty { RuntimeSettings.DEFAULT_MODEL } }
        val url = resolveEndpoint(profile, model, settings)
        val openaiPayload = buildJsonObject {
            put("model", model)
            put("stream", false)
            put("max_tokens", 16)
            put("temperature", 0.0)
            putJsonArray("messages") {
                add(buildJsonObject { put("role", "system"); put("content", "Reply with OK.") })
                add(buildJsonObject { put("role", "user"); put("content", "ping") })
            }
        }
        val req = buildProtocolRequest(
            profile = profile,
            url = url,
            model = model,
            systemInstruction = "Reply with OK.",
            userContent = "ping",
            temperature = 0.0,
            openaiPayload = openaiPayload,
            useStream = false,
        )
        val startNs = System.nanoTime()
        try {
            client.newCall(req).execute().use { resp ->
                val ms = (System.nanoTime() - startNs) / 1_000_000L
                val bodyStr = resp.body?.string().orEmpty()
                if (resp.isSuccessful) {
                    val txt = extractProtocolContent(bodyStr, profile.protocol).trim()
                    if (txt.isNotEmpty()) {
                        true to "✓ 連線成功（${ms}ms · $model）"
                    } else {
                        false to "HTTP 200 但回傳內容為空"
                    }
                } else {
                    val msg = extractErrorMessage(bodyStr)
                    val hint = if (resp.code in listOf(401, 403) && url.contains("dashscope.aliyuncs.com")) {
                        "（若為海外／香港阿里雲帳號，請改選「Qwen 國際」）"
                    } else if (resp.code in listOf(401, 403) && url.contains("dashscope-intl.aliyuncs.com")) {
                        "（若為中國大陸阿里雲帳號，請改選「Qwen 中國」）"
                    } else ""
                    false to "HTTP ${resp.code}: ${msg.take(120)}$hint"
                }
            }
        } catch (e: Exception) {
            false to "連線失敗：${e.javaClass.simpleName} (${e.message?.take(80).orEmpty()})"
        }
    }

    suspend fun translateBatch(
        items: List<TranslationRequestItem>,
        contextWindow: List<ContextTurn>,
        glossary: GlossaryPack,
        settings: RuntimeSettings,
        route: RouteDecision,
        maxRetries: Int = 2,
        onPartial: (suspend (TranslationResult) -> Unit)? = null,
    ): List<TranslationResult> = withContext(Dispatchers.IO) {
        if (items.isEmpty()) return@withContext emptyList()
        val profile = settings.activeProfile()
            ?: throw DeepSeekApiException("尚未設定 API Key，請先到「設定」新增並選取一組金鑰")

        val effectiveModel = profile.model.trim().ifEmpty { route.model }
        val effectiveRoute = route.copy(model = effectiveModel)
        val url = resolveEndpoint(profile, effectiveModel, settings)
        val useStream = onPartial != null && profile.protocol == ApiProtocol.OPENAI
        val reqById = items.associateBy { it.id }
        val startNs = System.nanoTime()
        var lastError: Exception? = null

        for (attempt in 0..maxRetries) {
            val useEffort = profile.protocol == ApiProtocol.OPENAI &&
                profile.providerId == "deepseek" &&
                effectiveRoute.reasoningEffort != null &&
                effectiveModel !in modelsWithoutReasoningEffort
            val payload = buildPayload(items, contextWindow, glossary, settings, effectiveRoute, useEffort, useStream)
            val sysText = buildSystemInstruction(glossary, settings)
            val userText = payload["messages"]?.jsonArray?.getOrNull(1)?.jsonObject?.get("content")?.jsonPrimitive?.contentOrNull.orEmpty()
            val req = buildProtocolRequest(
                profile = profile,
                url = url,
                model = effectiveModel,
                systemInstruction = sysText,
                userContent = userText,
                temperature = 0.2,
                openaiPayload = payload,
                useStream = useStream,
            )

            var shouldRetry = false
            var retryDelayMs = 0L

            try {
                client.newCall(req).execute().use { resp ->
                    val code = resp.code
                    val ok = resp.isSuccessful
                    val body = resp.body

                    if (ok && body != null) {
                        val contentType = resp.header("Content-Type").orEmpty()
                        if (useStream && contentType.contains("text/event-stream", ignoreCase = true)) {
                            val scanner = IncrementalTranslationsScanner()
                            val emitted = linkedMapOf<String, TranslationResult>()
                            val reader = body.charStream().buffered()
                            while (true) {
                                val line = reader.readLine() ?: break
                                if (!line.startsWith("data:")) continue
                                val data = line.removePrefix("data:").trim()
                                if (data == "[DONE]") break
                                if (data.isEmpty()) continue
                                val delta = extractStreamDelta(data)
                                if (delta.isNotEmpty()) {
                                    val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
                                    for (rawObj in scanner.append(delta)) {
                                        val parsed = parseSingleObject(rawObj, reqById, effectiveRoute, elapsedMs, settings.userNickname)
                                        if (parsed != null && parsed.id !in emitted) {
                                            emitted[parsed.id] = parsed
                                            onPartial?.invoke(parsed)
                                        }
                                    }
                                }
                            }
                            val finalMs = (System.nanoTime() - startNs) / 1_000_000L
                            val fullText = scanner.fullText()
                            if (emitted.size < items.size && fullText.isNotBlank()) {
                                runCatching {
                                    parseTranslations(fullText, items, effectiveRoute, finalMs, settings.userNickname)
                                }.getOrDefault(emptyList()).forEach { tr ->
                                    if (tr.id !in emitted) {
                                        emitted[tr.id] = tr
                                        onPartial?.invoke(tr)
                                    }
                                }
                            }
                            if (emitted.isNotEmpty()) {
                                return@withContext items.mapNotNull { emitted[it.id] }
                            }
                            lastError = DeepSeekApiException("DeepSeek 串流回傳空白內容")
                            if (attempt < maxRetries) { shouldRetry = true; retryDelayMs = 450L }
                            else throw lastError!!
                        } else {
                            val bodyStr = body.string()
                            val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
                            val rawText = extractProtocolContent(bodyStr, profile.protocol)
                            if (rawText.isBlank()) {
                                lastError = DeepSeekApiException("${profile.label} 回傳空白內容")
                                if (attempt < maxRetries) { shouldRetry = true; retryDelayMs = 450L }
                                else throw lastError!!
                            } else {
                                val parsed = parseTranslations(rawText, items, effectiveRoute, elapsedMs, settings.userNickname)
                                if (onPartial != null) {
                                    for (tr in parsed) onPartial.invoke(tr)
                                }
                                return@withContext parsed
                            }
                        }
                    } else {
                        val bodyStr = body?.string().orEmpty()
                        val errMsg = extractErrorMessage(bodyStr)
                        if (code == 400 && useEffort && (errMsg.contains("reasoning", ignoreCase = true) || errMsg.contains("unknown", ignoreCase = true))) {
                            modelsWithoutReasoningEffort.add(effectiveModel)
                            shouldRetry = true
                            retryDelayMs = 0L
                        } else if (code in listOf(429, 500, 502, 503, 504) && attempt < maxRetries) {
                            lastError = DeepSeekApiException("DeepSeek HTTP $code: $errMsg", code)
                            shouldRetry = true
                            retryDelayMs = 700L * (1 shl attempt)
                        } else {
                            when (code) {
                                401, 403 -> throw DeepSeekApiException("DEEPSEEK_API_KEY 無效或無權限", code)
                                402 -> throw DeepSeekApiException("DeepSeek 帳戶餘額不足（HTTP 402）", code)
                                404 -> throw DeepSeekApiException("找不到模型「$effectiveModel」或端點（HTTP 404）", code)
                                else -> throw DeepSeekApiException("DeepSeek HTTP $code: $errMsg", code)
                            }
                        }
                    }
                }
            } catch (e: DeepSeekApiException) {
                throw e
            } catch (e: IOException) {
                lastError = DeepSeekApiException("網路連線失敗：${e.javaClass.simpleName}")
                if (attempt < maxRetries) { shouldRetry = true; retryDelayMs = 700L * (1 shl attempt) }
            } catch (e: Exception) {
                lastError = DeepSeekApiException("解析 JSON 回應失敗：${e.message}")
                if (attempt < maxRetries) { shouldRetry = true; retryDelayMs = 350L }
            }

            if (shouldRetry) {
                if (retryDelayMs > 0L) delay(retryDelayMs)
                continue
            }
        }
        throw lastError ?: DeepSeekApiException("DeepSeek 翻譯失敗")
    }

    /**
     * Translates the user's draft reply (Chinese/English/mixed) into natural, idiomatic Korean
     * informed by recent conversation context and glossary terms. Strictly text-only JSON.
     */
    suspend fun translateReplyToKorean(
        draft: String,
        contextWindow: List<ContextTurn>,
        matchedTerms: List<MatchedTerm>,
        glossary: GlossaryPack,
        settings: RuntimeSettings,
        maxRetries: Int = 1,
    ): ReplyTranslationResult = withContext(Dispatchers.IO) {
        val cleanDraft = draft.trim()
        if (cleanDraft.isEmpty()) return@withContext ReplyTranslationResult("", emptyList(), 0L)
        val profile = settings.activeProfile()
            ?: throw DeepSeekApiException("尚未設定 API Key，請先到「設定」新增並選取一組金鑰")

        val model = profile.model.trim().ifEmpty { settings.standardModel.trim().ifEmpty { RuntimeSettings.DEFAULT_MODEL } }
        val url = resolveEndpoint(profile, model, settings)
        val startNs = System.nanoTime()
        var lastError: Exception? = null

        for (attempt in 0..maxRetries) {
            val useEffort = profile.protocol == ApiProtocol.OPENAI &&
                profile.providerId == "deepseek" &&
                model !in modelsWithoutReasoningEffort
            val payload = buildReplyPayload(cleanDraft, contextWindow, matchedTerms, glossary, settings, model, useEffort)
            val sysText = buildReplySystemInstruction(glossary, settings)
            val userText = payload["messages"]?.jsonArray?.getOrNull(1)?.jsonObject?.get("content")?.jsonPrimitive?.contentOrNull.orEmpty()
            val req = buildProtocolRequest(
                profile = profile,
                url = url,
                model = model,
                systemInstruction = sysText,
                userContent = userText,
                temperature = 0.4,
                openaiPayload = payload,
                useStream = false,
            )

            var shouldRetry = false
            var retryDelayMs = 0L

            try {
                client.newCall(req).execute().use { resp ->
                    val code = resp.code
                    val bodyStr = resp.body?.string().orEmpty()
                    if (resp.isSuccessful) {
                        val rawText = extractProtocolContent(bodyStr, profile.protocol)
                        if (rawText.isBlank()) {
                            lastError = DeepSeekApiException("DeepSeek 回傳空白內容")
                            if (attempt < maxRetries) { shouldRetry = true; retryDelayMs = 350L }
                            else throw lastError!!
                        } else {
                            val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
                            val suggestions = parseReplySuggestions(rawText)
                            if (suggestions.isNotEmpty()) {
                                return@withContext ReplyTranslationResult(cleanDraft, suggestions, elapsedMs)
                            }
                            lastError = DeepSeekApiException("未能解析韓文回覆建議")
                            if (attempt < maxRetries) { shouldRetry = true; retryDelayMs = 300L }
                            else throw lastError!!
                        }
                    } else {
                        val errMsg = extractErrorMessage(bodyStr)
                        if (code == 400 && useEffort && (errMsg.contains("reasoning", ignoreCase = true) || errMsg.contains("unknown", ignoreCase = true))) {
                            modelsWithoutReasoningEffort.add(model)
                            shouldRetry = true
                            retryDelayMs = 0L
                        } else if (code in listOf(429, 500, 502, 503, 504) && attempt < maxRetries) {
                            lastError = DeepSeekApiException("DeepSeek HTTP $code: $errMsg", code)
                            shouldRetry = true
                            retryDelayMs = 600L * (1 shl attempt)
                        } else {
                            when (code) {
                                401, 403 -> throw DeepSeekApiException("DEEPSEEK_API_KEY 無效或無權限", code)
                                402 -> throw DeepSeekApiException("DeepSeek 帳戶餘額不足（HTTP 402）", code)
                                404 -> throw DeepSeekApiException("找不到模型「$model」或端點（HTTP 404）", code)
                                else -> throw DeepSeekApiException("DeepSeek HTTP $code: $errMsg", code)
                            }
                        }
                    }
                }
            } catch (e: DeepSeekApiException) {
                throw e
            } catch (e: IOException) {
                lastError = DeepSeekApiException("網路連線失敗：${e.javaClass.simpleName}")
                if (attempt < maxRetries) { shouldRetry = true; retryDelayMs = 600L * (1 shl attempt) }
            } catch (e: Exception) {
                lastError = DeepSeekApiException("解析 JSON 回應失敗：${e.message}")
                if (attempt < maxRetries) { shouldRetry = true; retryDelayMs = 300L }
            }

            if (shouldRetry) {
                if (retryDelayMs > 0L) delay(retryDelayMs)
                continue
            }
        }
        throw lastError ?: DeepSeekApiException("韓文回覆翻譯失敗")
    }

    /** Static system prompt for reply-to-Korean translation (maximizes DeepSeek KV prefix cache). */
    internal fun buildReplySystemInstruction(
        glossary: GlossaryPack,
        settings: RuntimeSettings,
    ): String = buildString {
        appendLine("你是韓文即時通訊回覆助手，負責將使用者的草稿（中文、英文或中英夾雜）翻譯成道地、自然、符合對話脈絡的韓文訊息。")
        if (settings.userNickname.isNotBlank()) {
            appendLine("使用者暱稱：「${settings.userNickname.trim()}」。")
        }
        val fandom = settings.fandomName.ifBlank { glossary.fandomName }
        if (fandom.isNotBlank()) {
            appendLine("粉絲名：「${fandom.trim()}」。")
        }
        if (glossary.entityNicknames.isNotEmpty()) {
            append("暱稱對照：")
            appendLine(glossary.entityNicknames.entries.joinToString("；") { "${it.key}=${it.value}" })
        }
        appendLine("規則：")
        appendLine("1. 仔細參考 `context`（對方近期訊息）決定稱呼、指代、省略主詞與語氣，確保回覆自然接得上話。")
        appendLine("2. 若 `draft` 來自螢幕 OCR 且有輕微錯字、漏字或專有名詞缺字母，依語境自然修正後再翻譯。")
        appendLine("3. 若 `glossary` 有對應韓文詞彙／縮寫，請優先使用道地韓文原詞。")
        appendLine("4. 只輸出 **1 個**最適合直接傳送的親切自然韓文版本（`label` 填 `親切自然`）：以韓國即時聊天室常見的活潑親切口語呈現，善用自然語尾（如 `~네`、`~거야?`、`~지?`、`~어/아` 或依情境用親切 `~요`）與適度情緒標點（如 `!!!`、`~`、`ㅋㅋ`），避免生硬書面翻譯腔，讓不懂韓文的使用者一鍵複製即可安心發送。")
        appendLine("5. 風格參考：像「오늘 같이 하트 했네!!! 미리 약속한 거야?」這類帶反應與溫度、像朋友聊天般自然生動的語氣。")
        appendLine("6. `note` 用 6～16 字標準繁體中文書面語簡述這句的語氣與大意。")
        appendLine("7. 僅輸出一個合法 JSON 物件（無 Markdown 圍欄）。")
        appendLine("""EXAMPLE JSON: {"suggestions":[{"label":"親切自然","korean":"오늘 같이 하트 했네!!! 미리 약속한 거야?","note":"活潑親切地驚喜提問"}]}""")
    }

    internal fun buildReplyPayload(
        draft: String,
        contextWindow: List<ContextTurn>,
        matchedTerms: List<MatchedTerm>,
        glossary: GlossaryPack,
        settings: RuntimeSettings,
        model: String,
        includeReasoningEffort: Boolean,
    ): JsonObject {
        val userPayload = buildJsonObject {
            if (matchedTerms.isNotEmpty()) {
                putJsonObject("glossary") {
                    matchedTerms.forEach { put(it.term, it.meaning) }
                }
            }
            if (contextWindow.isNotEmpty()) {
                putJsonArray("context") {
                    contextWindow.forEach { turn ->
                        if (turn.replyTo.isNotBlank()) {
                            add(JsonPrimitive("[回覆:${turn.replyTo}] ${turn.text}"))
                        } else {
                            add(JsonPrimitive(turn.text))
                        }
                    }
                }
            }
            put("draft", draft)
        }
        return buildJsonObject {
            put("model", model)
            put("stream", false)
            putJsonArray("messages") {
                add(buildJsonObject {
                    put("role", "system")
                    put("content", buildReplySystemInstruction(glossary, settings))
                })
                add(buildJsonObject {
                    put("role", "user")
                    put("content", userPayload.toString())
                })
            }
            putJsonObject("response_format") { put("type", "json_object") }
            if (includeReasoningEffort) {
                put("reasoning_effort", "none")
            } else if (model.contains("qwen", ignoreCase = true)) {
                put("enable_thinking", false)
            }
            put("temperature", 0.4)
        }
    }

    internal fun parseReplySuggestions(rawText: String): List<ReplySuggestion> {
        val cleaned = FENCE_RE.replace(rawText.trim(), "").trim()
        val root = json.parseToJsonElement(cleaned).jsonObject
        val arr = root["suggestions"]?.jsonArray ?: return emptyList()
        val out = mutableListOf<ReplySuggestion>()
        for (el in arr) {
            val obj = el as? JsonObject ?: continue
            val korean = obj["korean"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            if (korean.isEmpty()) continue
            val label = obj["label"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                .ifEmpty { if (out.isEmpty()) "禮貌敬語" else "親切半語" }
            val note = obj["note"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            out.add(ReplySuggestion(label = label, korean = korean, note = note))
            if (out.size >= 3) break
        }
        return out
    }

    /**
     * Static byte-for-byte system prompt for a given (glossary, settings) so DeepSeek's
     * automatic KV prefix cache hits on every consecutive translation batch.
     */
    internal fun buildSystemInstruction(
        glossary: GlossaryPack,
        settings: RuntimeSettings,
    ): String = buildString {
        appendLine("你是韓文日常即時通訊、美食文化、流行縮寫與多輪語境翻譯員。")
        appendLine("目標語言：${settings.targetLanguage.ifBlank { glossary.targetLanguage }}。")
        val style = glossary.styleInstructions.ifBlank {
            "請使用自然、流暢、準確的標準繁體中文書面語（避免粵語口語字與生硬機翻腔），忠實傳達語氣。"
        }
        appendLine("風格：$style")
        if (settings.userNickname.isNotBlank()) {
            val nick = settings.userNickname.trim()
            appendLine("讀者暱稱：「$nick」。若訊息中出現 [[USER]] 或「$nick」，代表對方正在稱呼讀者本人（第二人稱對象），請自然融入句中語序，並在譯文中原樣保留 [[USER]]，絕對不要翻譯、改寫或省略其中的文字與 Emoji。")
        }
        val fandom = settings.fandomName.ifBlank { glossary.fandomName }
        if (fandom.isNotBlank()) {
            appendLine("粉絲名：「${fandom.trim()}」。")
        }
        if (glossary.entityNicknames.isNotEmpty()) {
            append("暱稱對照：")
            appendLine(glossary.entityNicknames.entries.joinToString("；") { "${it.key}=${it.value}" })
        }
        appendLine("規則：")
        appendLine("1. `context` 僅供理解語境勿輸出；`glossary` 為本批命中詞彙請優先採用。")
        appendLine("2. 含 `reply_to` 時務必嚴格結合引用立場，短句勿把肯定／否定翻反。")
        appendLine("3. 韓文常省略主詞，請嚴格承接上一則氣泡或 `context` 的主詞與人稱，切勿擅自腦補成「我／你」；遇 `-아/어 주다`（如 `와줬어`、`해줬어`、`사줬어`）受惠語態時，代表「別人為說話者做某事」，絕對不可反轉主客體。")
        appendLine("4. `translation` 精煉自然、勿加括號解釋、勿用粵語口語字（係/咁/咗/唔/嘅）、勿殘留韓文字母；子音詞（ㅋㅋㅋ/ㅠㅠ/ㅂㅂ/ㄱㅇㅇ/ㄹㅇ）譯為自然中文；常見韓文日常與偶像圈縮寫須準確意譯（如 `헤메`=妝髮、`혈스`=血糖飆升／飯氣攻心想睡、`가대축`=歌謠大祝祭、`계후`=煎荷包蛋、`자컨`=自製內容／團綜）。")
        appendLine("5. 僅在有明顯語氣時填 `tone_note`（2～6 字），僅有值得補充的梗／縮寫時填 `slang_notes`；無則省略該欄位以加快速度。")
        appendLine("6. 依上下文修補輕微 OCR 錯字或漏空格。")
        appendLine("7. 僅輸出一個合法 JSON 物件（無 Markdown 圍欄），依 `items` 順序逐一輸出 `translations`。")
        appendLine("""EXAMPLE JSON: {"translations":[{"id":"b_01","translation":"三點半了","tone_note":"驚訝"},{"id":"b_02","translation":"午餐推薦","slang_notes":[{"term":"점메추","meaning":"午餐菜單推薦"}]}]}""")
    }

    internal fun buildPayload(
        items: List<TranslationRequestItem>,
        contextWindow: List<ContextTurn>,
        glossary: GlossaryPack,
        settings: RuntimeSettings,
        route: RouteDecision,
        includeReasoningEffort: Boolean,
        stream: Boolean = false,
    ): JsonObject {
        val matchedMap = linkedMapOf<String, String>()
        items.forEach { it.matchedTerms.forEach { m -> matchedMap[m.term] = m.meaning } }
        val nick = settings.userNickname.trim()

        val userPayload = buildJsonObject {
            if (matchedMap.isNotEmpty()) {
                putJsonObject("glossary") {
                    matchedMap.forEach { (k, v) -> put(k, v) }
                }
            }
            if (contextWindow.isNotEmpty()) {
                putJsonArray("context") {
                    contextWindow.forEach { turn ->
                        val maskedText = maskNickname(turn.text, nick)
                        if (turn.replyTo.isNotBlank()) {
                            add(JsonPrimitive("[回覆:${maskNickname(turn.replyTo, nick)}] $maskedText"))
                        } else {
                            add(JsonPrimitive(maskedText))
                        }
                    }
                }
            }
            putJsonArray("items") {
                items.forEach { item ->
                    add(
                        buildJsonObject {
                            put("id", item.id)
                            put("text", maskNickname(item.normalizedText, nick))
                            if (item.replyToText.isNotBlank()) {
                                put("reply_to", maskNickname(item.replyToText, nick))
                            }
                            if (item.toneCues.isNotEmpty()) {
                                put("tone_cues", JsonArray(item.toneCues.map { JsonPrimitive(it) }))
                            }
                        }
                    )
                }
            }
        }

        val effort = if (includeReasoningEffort) route.reasoningEffort else null
        val thinkingActive = effort != null && effort != "none"

        return buildJsonObject {
            put("model", route.model)
            put("stream", stream)
            putJsonArray("messages") {
                add(buildJsonObject {
                    put("role", "system")
                    put("content", buildSystemInstruction(glossary, settings))
                })
                add(buildJsonObject {
                    put("role", "user")
                    put("content", userPayload.toString())
                })
            }
            putJsonObject("response_format") { put("type", "json_object") }
            if (effort != null) {
                put("reasoning_effort", effort)
            } else if (route.model.contains("qwen", ignoreCase = true)) {
                put("enable_thinking", false)
            }
            if (!thinkingActive) {
                put("temperature", 0.2)
            }
        }
    }

    private fun extractStreamDelta(dataJson: String): String =
        runCatching {
            val root = json.parseToJsonElement(dataJson).jsonObject
            val choices = root["choices"]?.jsonArray ?: return ""
            if (choices.isEmpty()) return ""
            choices[0].jsonObject["delta"]?.jsonObject?.get("content")?.jsonPrimitive?.contentOrNull.orEmpty()
        }.getOrDefault("")

    private fun extractMessageContent(bodyStr: String): String {
        val root = json.parseToJsonElement(bodyStr).jsonObject
        val choices = root["choices"]?.jsonArray
        if (choices.isNullOrEmpty()) throw DeepSeekApiException("DeepSeek 回傳空的 choices")
        val msg = choices[0].jsonObject["message"]?.jsonObject
            ?: throw DeepSeekApiException("DeepSeek 回應缺少 message")
        return msg["content"]?.jsonPrimitive?.contentOrNull.orEmpty()
    }

    private fun extractErrorMessage(bodyStr: String): String =
        runCatching {
            json.parseToJsonElement(bodyStr).jsonObject["error"]
                ?.jsonObject?.get("message")?.jsonPrimitive?.contentOrNull.orEmpty()
        }.getOrDefault(bodyStr.take(180))

    private fun parseSingleObject(
        rawObj: String,
        reqById: Map<String, TranslationRequestItem>,
        route: RouteDecision,
        elapsedMs: Long,
        userNickname: String = "",
    ): TranslationResult? = runCatching {
        val obj = json.parseToJsonElement(rawObj).jsonObject
        toResult(obj, reqById, route, elapsedMs, userNickname)
    }.getOrNull()

    private fun toResult(
        obj: JsonObject,
        reqById: Map<String, TranslationRequestItem>,
        route: RouteDecision,
        elapsedMs: Long,
        userNickname: String = "",
    ): TranslationResult? {
        val id = obj["id"]?.jsonPrimitive?.contentOrNull ?: return null
        val req = reqById[id] ?: return null
        val rawTr = obj["translation"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        val tr = restoreNickname(rawTr, userNickname)
        if (tr.isEmpty()) return null
        val tone = obj["tone_note"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        val notes = obj["slang_notes"]?.let { el ->
            (el as? JsonArray)?.mapNotNull { n ->
                val no = n as? JsonObject ?: return@mapNotNull null
                val term = no["term"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                val meaning = no["meaning"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                if (term.isNotEmpty() && meaning.isNotEmpty()) SlangNote(term, meaning) else null
            }
        }.orEmpty()
        return TranslationResult(
            id = req.id,
            source = req.originalText,
            translation = tr,
            toneNote = tone,
            slangNotes = notes,
            replyToText = req.replyToText,
            routeTier = route.tier,
            modelUsed = route.model,
            latencyMs = elapsedMs,
            fromCache = false,
        )
    }

    internal fun parseTranslations(
        rawText: String,
        requested: List<TranslationRequestItem>,
        route: RouteDecision,
        elapsedMs: Long,
        userNickname: String = "",
    ): List<TranslationResult> {
        val cleaned = FENCE_RE.replace(rawText.trim(), "").trim()
        val root = json.parseToJsonElement(cleaned).jsonObject
        val arr = root["translations"]?.jsonArray ?: JsonArray(emptyList())
        val reqById = requested.associateBy { it.id }
        val byId = linkedMapOf<String, TranslationResult>()
        for (el in arr) {
            val obj = el as? JsonObject ?: continue
            val res = toResult(obj, reqById, route, elapsedMs, userNickname) ?: continue
            byId[res.id] = res
        }
        return requested.mapNotNull { byId[it.id] }
    }

    companion object {
        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
        private val FENCE_RE = Regex("^```(?:json)?\\s*|\\s*```$", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
        private val USER_TOKEN_RE = Regex("""\[\[\s*USER\s*\]\]""", RegexOption.IGNORE_CASE)
        private const val USER_TOKEN = "[[USER]]"

        /**
         * Masks the user's nickname (including emoji, tolerating missing U+FE0F variation selectors)
         * with `[[USER]]` so the LLM understands the 2nd-person addressee for natural grammar while
         * never translating or dropping emojis.
         */
        internal fun maskNickname(text: String, nickname: String): String {
            val nick = nickname.trim()
            if (nick.isEmpty() || text.isEmpty()) return text
            var out = text.replace(nick, USER_TOKEN)
            val strippedNick = nick.replace("\uFE0F", "")
            if (strippedNick.isNotEmpty() && strippedNick != nick) {
                out = out.replace(strippedNick, USER_TOKEN)
            }
            return out
        }

        /** Restores `[[USER]]` (and any variation-selector-stripped nickname) back to exact `nickname`. */
        internal fun restoreNickname(text: String, nickname: String): String {
            val nick = nickname.trim()
            if (nick.isEmpty() || text.isEmpty()) return text
            var out = USER_TOKEN_RE.replace(text, Regex.escapeReplacement(nick))
            val strippedNick = nick.replace("\uFE0F", "")
            if (strippedNick.isNotEmpty() && strippedNick != nick && !out.contains(nick) && out.contains(strippedNick)) {
                out = out.replace(strippedNick, nick)
            }
            return out
        }
    }
}

/**
 * Extracts completed top-level JSON objects inside the "translations": [...] array from a
 * streaming JSON response so each translated bubble can render immediately on arrival.
 */
internal class IncrementalTranslationsScanner {
    private val buf = StringBuilder()
    private var scanIdx = 0
    private var insideArray = false
    private var doneArray = false
    private var inString = false
    private var escaped = false
    private var braceDepth = 0
    private var objStart = -1

    fun fullText(): String = buf.toString()

    fun append(chunk: String): List<String> {
        buf.append(chunk)
        if (doneArray) return emptyList()
        if (!insideArray) {
            val keyIdx = buf.indexOf("\"translations\"")
            if (keyIdx < 0) return emptyList()
            val arrIdx = buf.indexOf("[", keyIdx + 14)
            if (arrIdx < 0) return emptyList()
            insideArray = true
            scanIdx = arrIdx + 1
        }

        val completed = mutableListOf<String>()
        while (scanIdx < buf.length) {
            val ch = buf[scanIdx]
            if (inString) {
                if (escaped) {
                    escaped = false
                } else if (ch == '\\') {
                    escaped = true
                } else if (ch == '"') {
                    inString = false
                }
            } else {
                when (ch) {
                    '"' -> inString = true
                    '{' -> {
                        if (braceDepth == 0) objStart = scanIdx
                        braceDepth++
                    }
                    '}' -> {
                        if (braceDepth > 0) {
                            braceDepth--
                            if (braceDepth == 0 && objStart >= 0) {
                                completed.add(buf.substring(objStart, scanIdx + 1))
                                objStart = -1
                            }
                        }
                    }
                    ']' -> {
                        if (braceDepth == 0) {
                            doneArray = true
                            break
                        }
                    }
                }
            }
            scanIdx++
        }
        return completed
    }
}
