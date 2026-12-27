package com.contextlens.translator.nlp

import android.content.Context
import com.contextlens.translator.data.GlossaryPack
import com.contextlens.translator.data.MatchedTerm
import com.contextlens.translator.data.RuntimeSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * Hot-reloadable JSON glossary manager supporting bundled assets, local JSON import,
 * inline term edits, and optional HTTPS community-pack fetch.
 */
class GlossaryEngine(
    private val storageDir: File? = null,
    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .build(),
) {
    private val json = Json {
        ignoreUnknownKeys = true
        prettyPrint = true
        encodeDefaults = true
    }

    @Volatile
    private var activePack: GlossaryPack = GlossaryPack()

    @Volatile
    private var cachedNormalizer: KoreanNormalizer = KoreanNormalizer()

    @Volatile
    private var sortedTerms: List<Pair<String, String>> = emptyList()

    fun currentPack(): GlossaryPack = activePack

    fun normalizer(): KoreanNormalizer = cachedNormalizer

    fun setPack(pack: GlossaryPack, persist: Boolean = false) {
        activePack = pack
        cachedNormalizer = KoreanNormalizer(pack.regexRules)
        // Longest-first matching avoids short terms shadowing compound phrases
        sortedTerms = pack.terms.entries
            .filter { it.key.isNotBlank() && it.value.isNotBlank() }
            .sortedByDescending { it.key.length }
            .map { it.key to it.value }
        if (persist && storageDir != null) {
            storageDir.mkdirs()
            val safeId = pack.id.replace(Regex("[^a-zA-Z0-9_-]"), "_").ifEmpty { "custom" }
            File(storageDir, "$safeId.json").writeText(json.encodeToString(pack), Charsets.UTF_8)
        }
    }

    fun loadInitial(context: Context, activeId: String) {
        val assetText = runCatching {
            context.assets.open("glossaries/korean_casual_v1.json").bufferedReader(Charsets.UTF_8).use {
                it.readText()
            }
        }.getOrNull()
        val bundledPack = assetText?.let {
            runCatching { json.decodeFromString<GlossaryPack>(it) }.getOrNull()
        }

        val dir = storageDir
        if (dir != null) {
            val savedFile = File(dir, "$activeId.json")
            if (savedFile.isFile) {
                val savedPack = runCatching {
                    json.decodeFromString<GlossaryPack>(savedFile.readText(Charsets.UTF_8))
                }.getOrNull()
                if (savedPack != null) {
                    val effective = if (
                        bundledPack != null &&
                        savedPack.id == bundledPack.id &&
                        savedPack.version != bundledPack.version
                    ) {
                        mergeBundledUpgrade(savedPack, bundledPack)
                    } else {
                        savedPack
                    }
                    setPack(effective, persist = effective !== savedPack)
                    return
                }
            }
        }
        if (assetText != null) {
            runCatching { parseAndActivate(assetText, persist = false) }
        }
    }

    internal fun mergeBundledUpgrade(saved: GlossaryPack, bundled: GlossaryPack): GlossaryPack {
        val mergedTerms = LinkedHashMap<String, String>(bundled.terms.size + saved.terms.size)
        mergedTerms.putAll(bundled.terms)
        // User's custom or edited entries take precedence over bundled defaults
        mergedTerms.putAll(saved.terms)

        val existingPatterns = saved.regexRules.mapTo(HashSet()) { it.pattern }
        val mergedRules = saved.regexRules + bundled.regexRules.filter { it.pattern !in existingPatterns }

        return saved.copy(
            version = bundled.version,
            terms = mergedTerms,
            regexRules = mergedRules.filter { r -> runCatching { Regex(r.pattern) }.isSuccess },
        )
    }

    fun listSavedPacks(): List<GlossaryPack> {
        val dir = storageDir ?: return listOf(activePack)
        if (!dir.isDirectory) return listOf(activePack)
        val packs = dir.listFiles { f -> f.extension.equals("json", ignoreCase = true) }
            .orEmpty()
            .mapNotNull { file ->
                runCatching { json.decodeFromString<GlossaryPack>(file.readText(Charsets.UTF_8)) }.getOrNull()
            }
            .associateBy { it.id }
            .toMutableMap()
        packs.putIfAbsent(activePack.id, activePack)
        return packs.values.sortedBy { it.name }
    }

    fun parseAndActivate(rawJson: String, persist: Boolean = true): GlossaryPack {
        val pack = json.decodeFromString<GlossaryPack>(rawJson)
        require(pack.schemaVersion == 1) { "不支援的詞彙庫版本：${pack.schemaVersion}" }
        // Validate regex rules safely (invalid regexes are rejected cleanly)
        val validRules = pack.regexRules.filter { rule ->
            runCatching { Regex(rule.pattern) }.isSuccess
        }
        val sanitized = pack.copy(regexRules = validRules)
        setPack(sanitized, persist = persist)
        return sanitized
    }

    suspend fun fetchFromHttpsUrl(url: String): GlossaryPack = withContext(Dispatchers.IO) {
        val trimmed = url.trim()
        require(trimmed.startsWith("https://", ignoreCase = true)) {
            "為確保安全，熱更新詞彙庫僅支援 https:// 網址。"
        }
        val req = Request.Builder().url(trimmed).get().build()
        httpClient.newCall(req).execute().use { resp ->
            require(resp.isSuccessful) { "下載失敗（HTTP ${resp.code}）" }
            val body = resp.body?.string() ?: error("回應內容為空")
            require(body.length <= MAX_GLOSSARY_BYTES) { "詞彙庫檔案過大（上限 512KB）" }
            parseAndActivate(body, persist = true)
        }
    }

    fun upsertTerm(term: String, meaning: String): GlossaryPack {
        val k = term.trim()
        val v = meaning.trim()
        require(k.isNotEmpty() && v.isNotEmpty()) { "詞彙與解釋不可為空" }
        val updated = activePack.copy(terms = activePack.terms + (k to v))
        setPack(updated, persist = true)
        return updated
    }

    fun removeTerm(term: String): GlossaryPack {
        val updated = activePack.copy(terms = activePack.terms - term)
        setPack(updated, persist = true)
        return updated
    }

    fun matchTerms(vararg texts: String, maxMatches: Int = 10): List<MatchedTerm> {
        val combined = texts.joinToString("\n")
        if (combined.isBlank()) return emptyList()
        val hits = mutableListOf<MatchedTerm>()
        val seen = hashSetOf<String>()
        for ((term, meaning) in sortedTerms) {
            if (term.length == 1 && term !in SINGLE_CHAR_WHITELIST) continue
            if (term in combined && seen.add(term)) {
                hits.add(MatchedTerm(term, meaning))
                if (hits.size >= maxMatches) break
            }
        }
        return hits
    }

    /** Matches either Korean keys or target-language meanings (for Chinese/English -> Korean reply drafts). */
    fun matchTermsReverse(vararg texts: String, maxMatches: Int = 8): List<MatchedTerm> {
        val combined = texts.joinToString("\n").lowercase()
        if (combined.isBlank()) return emptyList()
        val hits = mutableListOf<MatchedTerm>()
        val seen = hashSetOf<String>()
        for ((term, meaning) in sortedTerms) {
            if (term.length == 1 && term !in SINGLE_CHAR_WHITELIST) continue
            val mHead = meaning.substringBefore("（").substringBefore("(").trim().lowercase()
            val matched = term.lowercase() in combined || (mHead.length >= 2 && mHead in combined)
            if (matched && seen.add(term)) {
                hits.add(MatchedTerm(term, meaning))
                if (hits.size >= maxMatches) break
            }
        }
        return hits
    }

    fun fingerprint(settings: RuntimeSettings): String {
        val p = activePack
        val canonical = buildString {
            append(settings.targetLanguage).append('|')
            append(settings.userNickname).append('|')
            append(settings.fandomName.ifBlank { p.fandomName }).append('|')
            append(settings.enableNormalization).append('|')
            append(p.id).append('|').append(p.version).append('|')
            append(p.styleInstructions).append('|')
            p.entityNicknames.toSortedMap().forEach { (k, v) -> append(k).append('=').append(v).append(';') }
            append('|')
            p.terms.toSortedMap().forEach { (k, v) -> append(k).append('=').append(v).append(';') }
            append('|')
            p.regexRules.forEach { r -> append(r.pattern).append('>').append(r.replacement).append(';') }
        }
        return sha1Hex(canonical).take(14)
    }

    fun exportActiveJson(): String = json.encodeToString(activePack)

    companion object {
        private const val MAX_GLOSSARY_BYTES = 512 * 1024
        private val SINGLE_CHAR_WHITELIST = setOf("텅", "붐")

        fun sha1Hex(input: String): String {
            val digest = MessageDigest.getInstance("SHA-1").digest(input.toByteArray(Charsets.UTF_8))
            return digest.joinToString("") { "%02x".format(it) }
        }
    }
}
