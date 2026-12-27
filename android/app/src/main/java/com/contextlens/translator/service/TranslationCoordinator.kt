package com.contextlens.translator.service

import androidx.room.withTransaction
import com.contextlens.translator.data.ContextTurn
import com.contextlens.translator.data.DetectedBubble
import com.contextlens.translator.data.DiagnosticLog
import com.contextlens.translator.data.ReplyTranslationResult
import com.contextlens.translator.data.RouteDecision
import com.contextlens.translator.data.RouteTier
import com.contextlens.translator.data.RuntimeSettings
import com.contextlens.translator.data.SlangNote
import com.contextlens.translator.data.TranslationRequestItem
import com.contextlens.translator.data.TranslationResult
import com.contextlens.translator.data.db.AppDatabase
import com.contextlens.translator.data.db.MessageEntity
import com.contextlens.translator.data.db.RoomSummary
import com.contextlens.translator.data.db.SessionEntity
import com.contextlens.translator.data.db.TranslationCacheEntity
import com.contextlens.translator.net.DeepSeekClient
import com.contextlens.translator.nlp.ArtistNormalizer
import com.contextlens.translator.nlp.BubbleTracker
import com.contextlens.translator.nlp.DedupeCandidate
import com.contextlens.translator.nlp.ExistingTimelineNode
import com.contextlens.translator.nlp.GlossaryEngine
import com.contextlens.translator.nlp.KoreanNormalizer
import com.contextlens.translator.nlp.ModelRouter
import com.contextlens.translator.nlp.ScreenTimelineNode
import com.contextlens.translator.nlp.ScrollDirection
import com.contextlens.translator.nlp.TimelineOrderer
import com.contextlens.translator.nlp.TrackObservation
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

data class BurstIngestOutcome(
    val sessionId: Long,
    val artistName: String,
    val newlyAddedCount: Int,
    val pendingAddedCount: Int,
    val autoHealedCount: Int,
    val hitExistingVerifiedAnchor: Boolean,
)

data class BgTranslateOutcome(
    val translatedCount: Int,
    val cacheHits: Int,
    val apiCalls: Int,
)

data class BatchOutcome(
    val byBubbleId: Map<String, TranslationResult>,
    val cacheKeyByBubbleId: Map<String, String>,
    val cacheHits: Int,
    val apiCalled: Boolean,
    val route: RouteDecision?,
    val latencyMs: Long,
    val charsSaved: Int,
    val sessionId: Long = -1L,
    val artistName: String = "",
    val pendingAddedCount: Int = 0,
    val autoHealedCount: Int = 0,
)

/**
 * Coordinates the core NLP/engineering pipelines on device:
 *   1. Automatic artist/chatroom routing (isolated per-artist SQLite/Room sliding window).
 *   2. Strict-mode chronological timeline ordering (zero date guessing): messages enter the
 *      official timeline only when anchored by a date divider or verified message; otherwise
 *      they stay in a contiguous `pendingBatchId` and auto-heal when a divider is later scrolled,
 *      or can be 1-tap assigned a date in the chatroom's correction sheet.
 *   3. Hot-reloadable glossary matching + Korean normalization (preserving tone cues).
 *   4. Persistent SQLite hash cache (LRU eviction) + complexity-based Model Routing.
 *   5. Strictly text-only DeepSeek Structured Outputs (SSE streaming + reply-to-Korean helper).
 */
class TranslationCoordinator(
    private val db: AppDatabase,
    private val glossaryEngine: GlossaryEngine,
    private val llmClient: DeepSeekClient,
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val prettyJson = Json { ignoreUnknownKeys = true; prettyPrint = true; encodeDefaults = true }
    private val sessionMutex = Mutex()
    private val inFlightTranslations = ConcurrentHashMap<String, CompletableDeferred<TranslationResult?>>()
    private val persistMutex = Mutex()

    private data class LastFrame(val sessionId: Long, val savedAt: Long, val centers: Map<Long, Int>)

    private data class UpwardScrollBridge(
        val sessionId: Long,
        val ceilingDate: String,
        val batches: LinkedHashSet<Long>,
        val lastUpdateMs: Long,
    )

    @Volatile
    private var lastFrame: LastFrame? = null
    @Volatile
    private var upwardBridge: UpwardScrollBridge? = null
    private val bubbleTracker = BubbleTracker()

    private suspend fun <T> writeTimeline(block: suspend () -> T): T =
        persistMutex.withLock { db.withTransaction(block) }

    @Volatile
    var activeSessionId: Long = -1L
        private set

    @Volatile
    var activeArtistName: String = ""
        private set

    fun resetScrollAnchor() {
        lastFrame = null
        upwardBridge = null
        bubbleTracker.reset()
    }

    suspend fun ensureSession(glossaryId: String): Long = sessionMutex.withLock {
        if (activeSessionId > 0L) {
            db.sessionDao().findById(activeSessionId)?.let { return it.id }
        }
        val latest = db.sessionDao().latest()
        if (latest != null) {
            activeSessionId = latest.id
            activeArtistName = latest.effectiveName
            return latest.id
        }
        return getOrCreateUnclassifiedLocked(glossaryId).id
    }

    suspend fun resolveArtistSession(rawHeaderTitle: String, glossaryId: String): Pair<Long, String> =
        sessionMutex.withLock {
            val key = ArtistNormalizer.normalizeKey(rawHeaderTitle)
            val session = if (key.isEmpty()) {
                getOrCreateUnclassifiedLocked(glossaryId)
            } else {
                val exact = db.sessionDao().findByArtistKey(key)
                if (exact != null) {
                    exact
                } else {
                    val all = db.sessionDao().all()
                    val matched = all.firstOrNull { s ->
                        if (s.artistKey == SessionEntity.UNCLASSIFIED_KEY) return@firstOrNull false
                        if (ArtistNormalizer.isMatch(key, s.artistKey)) return@firstOrNull true
                        if (ArtistNormalizer.isMatch(key, ArtistNormalizer.normalizeKey(s.displayName))) return@firstOrNull true
                        if (ArtistNormalizer.isMatch(key, ArtistNormalizer.normalizeKey(s.title))) return@firstOrNull true
                        decodeAliases(s.aliasesJson).any { alias -> ArtistNormalizer.isMatch(key, alias) }
                    }
                    if (matched != null) {
                        matched
                    } else {
                        val display = ArtistNormalizer.cleanDisplayName(rawHeaderTitle).ifBlank { key }
                        val now = System.currentTimeMillis()
                        val entity = SessionEntity(
                            title = display,
                            artistKey = key,
                            displayName = display,
                            aliasesJson = "[]",
                            glossaryId = glossaryId,
                            createdAtMs = now,
                            updatedAtMs = now,
                        )
                        val insertedId = db.sessionDao().insert(entity)
                        if (insertedId > 0L) {
                            entity.copy(id = insertedId)
                        } else {
                            db.sessionDao().findByArtistKey(key) ?: getOrCreateUnclassifiedLocked(glossaryId)
                        }
                    }
                }
            }
            if (activeSessionId != session.id) {
                activeSessionId = session.id
                activeArtistName = session.effectiveName
            }
            session.id to session.effectiveName
        }

    private suspend fun getOrCreateUnclassifiedLocked(glossaryId: String): SessionEntity {
        db.sessionDao().findByArtistKey(SessionEntity.UNCLASSIFIED_KEY)?.let { return it }
        val now = System.currentTimeMillis()
        val entity = SessionEntity(
            title = SessionEntity.UNCLASSIFIED_NAME,
            artistKey = SessionEntity.UNCLASSIFIED_KEY,
            displayName = SessionEntity.UNCLASSIFIED_NAME,
            aliasesJson = "[]",
            glossaryId = glossaryId,
            createdAtMs = now,
            updatedAtMs = now,
        )
        val id = db.sessionDao().insert(entity)
        return if (id > 0L) {
            entity.copy(id = id)
        } else {
            db.sessionDao().findByArtistKey(SessionEntity.UNCLASSIFIED_KEY) ?: entity
        }
    }

    fun observeRoomSummaries(): Flow<List<RoomSummary>> = db.sessionDao().observeRoomSummaries()

    fun observeMessages(sessionId: Long, ascending: Boolean = true): Flow<List<MessageEntity>> =
        if (ascending) db.messageDao().observeSessionMessagesAsc(sessionId, 500)
        else db.messageDao().observeSessionMessagesDesc(sessionId, 500)

    fun observePendingMessages(sessionId: Long): Flow<List<MessageEntity>> =
        db.messageDao().observePendingMessages(sessionId)

    /**
     * Strictly resolves the active chatroom session for [rawArtistTitle] without ever falling back
     * to another chatroom's session. Protects against both user-renamed rooms (`displayName` /
     * `title` / `aliasesJson`) and idol Bubble nickname changes (via visible [sampleTexts] overlap).
     */
    suspend fun findSessionForChatroom(
        rawArtistTitle: String,
        sampleTexts: List<String> = emptyList(),
    ): SessionEntity? {
        val key = ArtistNormalizer.normalizeKey(rawArtistTitle)
        if (key.isNotBlank()) {
            db.sessionDao().findByArtistKey(key)?.let { return it }
            val all = db.sessionDao().all()
            val byName = all.firstOrNull { s ->
                if (s.artistKey == SessionEntity.UNCLASSIFIED_KEY) return@firstOrNull false
                if (ArtistNormalizer.isMatch(key, s.artistKey)) return@firstOrNull true
                if (ArtistNormalizer.isMatch(key, ArtistNormalizer.normalizeKey(s.displayName))) return@firstOrNull true
                if (ArtistNormalizer.isMatch(key, ArtistNormalizer.normalizeKey(s.title))) return@firstOrNull true
                decodeAliases(s.aliasesJson).any { alias -> ArtistNormalizer.isMatch(key, alias) }
            }
            if (byName != null) return byName
        }
        val cleanSamples = sampleTexts.map { it.trim() }.filter { it.length >= 2 }.distinct().take(12)
        if (cleanSamples.isNotEmpty()) {
            val matchedSid = db.messageDao().findSessionIdBySourceTexts(cleanSamples)
            if (matchedSid != null) {
                val s = db.sessionDao().findById(matchedSid)
                if (s != null && s.artistKey != SessionEntity.UNCLASSIFIED_KEY) return s
            }
        }
        return null
    }

    suspend fun countPendingForSession(sessionId: Long): Int =
        db.messageDao().allPendingAsc(sessionId).size

    /** Returns the number of uncalibrated (pending) messages strictly for the current chatroom. */
    suspend fun countPendingForArtist(
        rawArtistTitle: String,
        sampleTexts: List<String> = emptyList(),
    ): Int {
        val session = findSessionForChatroom(rawArtistTitle, sampleTexts) ?: return 0
        return db.messageDao().allPendingAsc(session.id).size
    }

    /** Manually confirms the date ("YYYY-MM-DD") of a pending batch and inserts it into the official timeline. */
    suspend fun assignPendingBatchDate(sessionId: Long, batchId: Long, targetDate: String): Int =
        assignPendingBatchesDate(sessionId, listOf(batchId), targetDate)

    /** Batch-confirms multiple pending batches to the same date in one tap, ordered by HH:mm & internal rank. */
    suspend fun assignPendingBatchesDate(sessionId: Long, batchIds: List<Long>, targetDate: String): Int =
        writeTimeline {
            var total = 0
            for (bid in batchIds.distinct()) {
                total += joinBatchLocked(sessionId, bid, targetDate)
            }
            if (total > 0) {
                db.sessionDao().touchTime(sessionId, System.currentTimeMillis())
            }
            total
        }

    suspend fun snapshotVerifiedIds(sessionId: Long): Set<Long> =
        db.messageDao().allVerifiedAsc(sessionId).map { it.id }.toHashSet()

    /**
     * Burst-capture ingest: records OCR'd bubbles straight into Room SQLite in chronological order
     * WITHOUT calling the LLM API (zero network wait). Cache hits populate their translation at 0ms;
     * uncached items store `translation = ""` for later async big-batch translation.
     */
    suspend fun ingestBurstScreen(
        bubbles: List<DetectedBubble>,
        settings: RuntimeSettings,
        rawArtistTitle: String = "",
        dateDividers: List<Pair<Int, String>> = emptyList(),
        baselineVerifiedIds: Set<Long> = emptySet(),
        frameTimeMs: Long = System.currentTimeMillis(),
        isAtChatBottom: Boolean = false,
    ): BurstIngestOutcome {
        if (bubbles.isEmpty() && dateDividers.isEmpty()) {
            return BurstIngestOutcome(-1L, "", 0, 0, 0, false)
        }
        // Skip standalone fan quote-card bubbles that are already attached as `replyToText` on
        // the following artist reply bubble, preventing duplicate `sent_time: null` rows in Room.
        val linkedQuoteTexts = bubbles.mapNotNull { it.replyToText.takeIf(String::isNotBlank) }.toHashSet()
        val dedupedQuoteBubbles = bubbles.filterNot { b -> b.isQuoteCard && b.ocrText in linkedQuoteTexts }

        val unclippedCount = dedupedQuoteBubbles.count { !it.clippedTop && !it.clippedBottom }
        val filteredBubbles = if (unclippedCount >= 2) {
            dedupedQuoteBubbles.filter { b ->
                val edgeClipped = (b.clippedTop || b.clippedBottom) && b.bbox.h < 320
                !edgeClipped
            }
        } else {
            dedupedQuoteBubbles
        }
        if (filteredBubbles.isEmpty() && dateDividers.isEmpty()) {
            return BurstIngestOutcome(-1L, "", 0, 0, 0, false)
        }

        val pack = glossaryEngine.currentPack()
        val normalizer = glossaryEngine.normalizer()
        val profileFp = glossaryEngine.fingerprint(settings)
        val (sessionId, artistName) = resolveArtistSession(rawArtistTitle, pack.id)
        val now = frameTimeMs

        val results = linkedMapOf<String, TranslationResult>()
        val normalizedMap = mutableMapOf<String, String>()
        val normalizedReplyMap = mutableMapOf<String, String>()
        var prevSource = ""

        for (b in filteredBubbles) {
            if (b.isMediaAnchor) {
                normalizedMap[b.id] = b.ocrText
                normalizedReplyMap[b.id] = ""
                results[b.id] = TranslationResult(
                    id = b.id,
                    source = b.ocrText,
                    translation = b.ocrText,
                    routeTier = RouteTier.LITE,
                    modelUsed = "media_anchor",
                    latencyMs = 0L,
                    fromCache = true,
                )
                continue
            }
            val normRes = normalizer.normalize(b.ocrText, enabled = settings.enableNormalization)
            val normReply = if (b.replyToText.isNotBlank()) {
                normalizer.normalize(b.replyToText, enabled = settings.enableNormalization).normalized
            } else {
                ""
            }
            normalizedMap[b.id] = normRes.normalized.ifBlank { b.ocrText }
            normalizedReplyMap[b.id] = normReply
            val keyHash = buildCacheKey(profileFp, normRes.normalized, normReply, prevSource)
            prevSource = normRes.normalized

            val cached = if (settings.enableHashCache) db.cacheDao().get(keyHash) else null
            if (cached != null) {
                db.cacheDao().recordHit(keyHash, now)
                results[b.id] = TranslationResult(
                    id = b.id,
                    source = b.ocrText,
                    translation = cached.translation,
                    toneNote = cached.toneNote,
                    slangNotes = decodeNotes(cached.slangNotesJson),
                    replyToText = b.replyToText.ifBlank { cached.replyToText },
                    routeTier = RouteTier.entries.firstOrNull { it.wireName == cached.routeTier } ?: RouteTier.STANDARD,
                    modelUsed = cached.modelUsed,
                    latencyMs = 0L,
                    fromCache = true,
                )
            } else {
                // Placeholder with blank translation; will be filled by async big-batch translator
                results[b.id] = TranslationResult(
                    id = b.id,
                    source = b.ocrText,
                    translation = "",
                    replyToText = b.replyToText,
                )
            }
        }

        val stats = persistScreenTimeline(
            sessionId = sessionId,
            bubbles = filteredBubbles,
            results = results,
            normalizedMap = normalizedMap,
            normalizedReplyMap = normalizedReplyMap,
            dateDividers = dateDividers,
            saveNow = now,
            glossaryId = pack.id,
            allowBlankTranslation = true,
            baselineVerifiedIds = baselineVerifiedIds,
            isAtChatBottom = isAtChatBottom,
        )
        return BurstIngestOutcome(
            sessionId = sessionId,
            artistName = artistName,
            newlyAddedCount = stats.verifiedInserted + stats.pendingInserted,
            pendingAddedCount = stats.pendingInserted,
            autoHealedCount = stats.healed,
            hitExistingVerifiedAnchor = stats.hitBaselineAnchor,
        )
    }

    /**
     * Async big-batch background translator (Producer-Consumer consumer side):
     * Translates all `translation = ""` rows for `sessionIds` in chunks of 18 messages per API call,
     * saving 60%+ repeated context tokens while populating both Room history and SQLite hash cache.
     */
    suspend fun translateUntranslatedForSessions(
        sessionIds: Collection<Long>,
        settings: RuntimeSettings,
        chunkSize: Int = 18,
        onProgress: (suspend (done: Int, total: Int, artistName: String) -> Unit)? = null,
    ): BgTranslateOutcome {
        if (sessionIds.isEmpty() || !settings.hasAnyApiKey) {
            return BgTranslateOutcome(0, 0, 0)
        }
        val pack = glossaryEngine.currentPack()
        val normalizer = glossaryEngine.normalizer()
        val profileFp = glossaryEngine.fingerprint(settings)

        val workBySession = linkedMapOf<Long, Pair<String, List<MessageEntity>>>()
        var grandTotal = 0
        for (sid in sessionIds.distinct()) {
            val rows = db.messageDao().untranslatedBySessionAsc(sid)
            if (rows.isEmpty()) continue
            val name = db.sessionDao().findById(sid)?.effectiveName.orEmpty().ifBlank { "對話" }
            workBySession[sid] = name to rows
            grandTotal += rows.size
        }
        if (grandTotal == 0) return BgTranslateOutcome(0, 0, 0)

        var done = 0
        var totalCacheHits = 0
        var totalApiCalls = 0

        for ((sid, pair) in workBySession) {
            val (artistName, rows) = pair
            val allOrdered = db.messageDao().allOrderedAsc(sid)
            val posById = allOrdered.withIndex().associate { it.value.id to it.index }
            onProgress?.invoke(done, grandTotal, artistName)

            val chunks = rows.chunked(chunkSize.coerceIn(5, 25))
            for (chunk in chunks) {
                val now = System.currentTimeMillis()
                val pendingReq = mutableListOf<Triple<MessageEntity, String, TranslationRequestItem>>()
                var prevSource = ""

                for (m in chunk) {
                    val norm = m.normalizedText.ifBlank { m.sourceText }
                    val cleanReply = m.replyToText.substringBefore("（").trim()
                    val normReply = if (cleanReply.isNotBlank()) {
                        normalizer.normalize(cleanReply, enabled = settings.enableNormalization).normalized
                    } else {
                        ""
                    }
                    val keyHash = buildCacheKey(profileFp, norm, normReply, prevSource)
                    prevSource = norm

                    val cached = if (settings.enableHashCache) db.cacheDao().get(keyHash) else null
                    if (cached != null) {
                        db.cacheDao().recordHit(keyHash, now)
                        db.messageDao().updateTranslation(
                            id = m.id,
                            translation = cached.translation,
                            toneNote = cached.toneNote,
                            slangNotesJson = cached.slangNotesJson,
                            routeTier = cached.routeTier,
                            modelUsed = cached.modelUsed,
                            latencyMs = 0L,
                            fromCache = true,
                        )
                        totalCacheHits++
                        done++
                        continue
                    }

                    val matched = glossaryEngine.matchTerms(m.sourceText, norm, cleanReply, normReply)
                    pendingReq.add(
                        Triple(
                            m,
                            keyHash,
                            TranslationRequestItem(
                                id = "m_${m.id}",
                                originalText = m.sourceText,
                                normalizedText = norm,
                                replyToText = normReply,
                                toneCues = emptySet(),
                                matchedTerms = matched,
                            ),
                        )
                    )
                }

                if (pendingReq.isEmpty()) {
                    onProgress?.invoke(done, grandTotal, artistName)
                    continue
                }

                // Use up to 12 chronologically preceding messages in this room as context
                val firstPos = posById[pendingReq.first().first.id] ?: 0
                val ctxStart = maxOf(0, firstPos - 12)
                val contextTurns = allOrdered.subList(ctxStart, firstPos).map {
                    ContextTurn(it.normalizedText.ifBlank { it.sourceText }, it.replyToText.substringBefore("（").trim())
                }

                val reqItems = pendingReq.map { it.third }
                val route = ModelRouter.route(reqItems, settings)
                val apiRes = llmClient.translateBatch(
                    items = reqItems,
                    contextWindow = contextTurns,
                    glossary = pack,
                    settings = settings,
                    route = route,
                    onPartial = null,
                )
                totalApiCalls++
                val byId = apiRes.associateBy { it.id }
                val saveNow = System.currentTimeMillis()

                for ((m, keyHash, req) in pendingReq) {
                    val tr = byId[req.id] ?: continue
                    val isUntranslatedEcho = tr.translation.trim() == req.originalText.trim() &&
                        tr.translation.any { it in '\uAC00'..'\uD7A3' } &&
                        tr.toneNote.contains("未完成")
                    if (isUntranslatedEcho) continue
                    val notesJson = json.encodeToString(tr.slangNotes)
                    db.messageDao().updateTranslation(
                        id = m.id,
                        translation = tr.translation,
                        toneNote = tr.toneNote,
                        slangNotesJson = notesJson,
                        routeTier = route.tier.wireName,
                        modelUsed = route.model,
                        latencyMs = tr.latencyMs,
                        fromCache = false,
                    )
                    val shouldCache = settings.enableHashCache &&
                        !(tr.translation.trim() == req.originalText.trim() && tr.translation.any { it in '\uAC00'..'\uD7A3' })
                    if (shouldCache) {
                        db.cacheDao().upsert(
                            TranslationCacheEntity(
                                keyHash = keyHash,
                                profileFingerprint = profileFp,
                                sourceText = req.originalText,
                                replyToText = req.replyToText,
                                translation = tr.translation,
                                toneNote = tr.toneNote,
                                slangNotesJson = notesJson,
                                routeTier = route.tier.wireName,
                                modelUsed = route.model,
                                hitCount = 0,
                                createdAtMs = saveNow,
                                lastUsedMs = saveNow,
                            )
                        )
                    }
                    done++
                }
                if (settings.enableHashCache) {
                    db.cacheDao().trimTo(MAX_CACHE_ENTRIES)
                }
                onProgress?.invoke(done, grandTotal, artistName)
            }
        }
        return BgTranslateOutcome(done, totalCacheHits, totalApiCalls)
    }

    suspend fun discardPendingBatch(sessionId: Long, batchId: Long) = persistMutex.withLock {
        db.messageDao().deletePendingBatch(sessionId, batchId)
    }

    /**
     * Exports a single artist room (verified timeline + pending batches) as pretty-printed JSON.
     * Returns `(fileName, jsonContent)`.
     */
    suspend fun exportRoomJson(sessionId: Long): Pair<String, String> {
        val session = db.sessionDao().findById(sessionId) ?: return "contextlens_empty.json" to "{}"
        val verified = db.messageDao().allVerifiedAsc(sessionId)
        val pending = db.messageDao().allPendingAsc(sessionId)
        val stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss"))
        val safeName = session.effectiveName
            .replace(Regex("[^\\p{L}\\p{N}_-]"), "_")
            .trim('_')
            .take(24)
            .ifEmpty { "room_${session.id}" }
        val fileName = "contextlens_${safeName}_$stamp.json"
        val obj = buildRoomJsonObject(session, verified, pending)
        return fileName to prettyJson.encodeToString(JsonObject.serializer(), obj)
    }

    /** Exports all non-empty artist rooms as one pretty-printed JSON bundle. Returns `(fileName, jsonContent)`. */
    suspend fun exportAllRoomsJson(): Pair<String, String> {
        val sessions = db.sessionDao().all()
        val stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss"))
        val fileName = "contextlens_all_$stamp.json"
        val roomObjs = mutableListOf<JsonObject>()
        for (s in sessions) {
            val v = db.messageDao().allVerifiedAsc(s.id)
            val p = db.messageDao().allPendingAsc(s.id)
            if (v.isEmpty() && p.isEmpty()) continue
            roomObjs.add(buildRoomJsonObject(s, v, p))
        }
        val bundle = buildJsonObject {
            put("schema_version", 1)
            put("exported_at", LocalDateTime.now().withNano(0).toString())
            put("room_count", roomObjs.size)
            putJsonArray("rooms") {
                roomObjs.forEach { add(it) }
            }
        }
        return fileName to prettyJson.encodeToString(JsonObject.serializer(), bundle)
    }

    private fun buildRoomJsonObject(
        session: SessionEntity,
        verified: List<MessageEntity>,
        pending: List<MessageEntity>,
    ): JsonObject {
        val pendingGroups = pending
            .filter { it.pendingBatchId != null }
            .groupBy { it.pendingBatchId!! }
            .entries
            .sortedBy { it.key }

        fun msgJson(idx: Int, m: MessageEntity): JsonObject {
            val notes = decodeNotes(m.slangNotesJson)
            return buildJsonObject {
                put("index", idx + 1)
                put("order_rank", m.orderRank)
                put("sent_date", m.sentDate)
                put("date_confirmed", m.dateConfirmed)
                put("sent_time", ArtistNormalizer.formatTimeMin(m.sentTimeMin).ifEmpty { null })
                if (m.replyToText.isNotBlank()) put("reply_to", m.replyToText)
                put("source_text", m.sourceText)
                put("translation", m.translation)
                if (m.toneNote.isNotBlank()) put("tone_note", m.toneNote)
                if (notes.isNotEmpty()) {
                    putJsonArray("slang_notes") {
                        notes.forEach { n ->
                            add(buildJsonObject {
                                put("term", n.term)
                                put("meaning", n.meaning)
                            })
                        }
                    }
                }
                put("route_tier", m.routeTier)
                put("from_cache", m.fromCache)
            }
        }

        return buildJsonObject {
            put("schema_version", 1)
            put("exported_at", LocalDateTime.now().withNano(0).toString())
            put("artist_name", session.effectiveName)
            put("artist_key", session.artistKey)
            putJsonArray("aliases") {
                decodeAliases(session.aliasesJson).forEach { add(JsonPrimitive(it)) }
            }
            put("verified_count", verified.size)
            put("pending_count", pending.size)
            put("pending_batch_count", pendingGroups.size)
            putJsonArray("verified_messages") {
                verified.forEachIndexed { idx, m -> add(msgJson(idx, m)) }
            }
            putJsonArray("pending_batches") {
                pendingGroups.forEach { (bid, list) ->
                    val t0 = ArtistNormalizer.formatTimeMin(list.firstNotNullOfOrNull { it.sentTimeMin })
                    val t1 = ArtistNormalizer.formatTimeMin(list.lastOrNull { it.sentTimeMin != null }?.sentTimeMin)
                    val span = when {
                        t0.isNotEmpty() && t1.isNotEmpty() && t0 != t1 -> "$t0-$t1"
                        t0.isNotEmpty() -> t0
                        else -> ""
                    }
                    add(buildJsonObject {
                        put("batch_id", bid)
                        put("count", list.size)
                        if (span.isNotEmpty()) put("time_span", span)
                        putJsonArray("messages") {
                            list.forEachIndexed { idx, m -> add(msgJson(idx, m)) }
                        }
                    })
                }
            }
        }
    }

    suspend fun renameRoom(sessionId: Long, newName: String) {
        val clean = newName.trim().take(40)
        if (clean.isEmpty()) return
        sessionMutex.withLock {
            db.sessionDao().rename(sessionId, clean)
            if (activeSessionId == sessionId) {
                activeArtistName = clean
            }
        }
    }

    suspend fun deleteRoom(sessionId: Long) {
        sessionMutex.withLock {
            persistMutex.withLock {
                db.withTransaction {
                    db.messageDao().deleteBySession(sessionId)
                    db.sessionDao().deleteById(sessionId)
                }
                if (activeSessionId == sessionId) {
                    activeSessionId = -1L
                    activeArtistName = ""
                }
                resetScrollAnchor()
            }
        }
    }

    suspend fun mergeRooms(sourceSessionId: Long, targetSessionId: Long) {
        if (sourceSessionId == targetSessionId) return
        sessionMutex.withLock {
            persistMutex.withLock {
                db.withTransaction {
                    val src = db.sessionDao().findById(sourceSessionId) ?: return@withTransaction
                    val dst = db.sessionDao().findById(targetSessionId) ?: return@withTransaction

                    // 1. Merge verified official messages
                    val srcVerified = db.messageDao().allVerifiedAsc(sourceSessionId)
                    val dstVerified = db.messageDao().allVerifiedAsc(targetSessionId)
                    val seen = hashSetOf<String>()
                    fun dedupeKey(m: MessageEntity): String = if (TimelineOrderer.informative(m.normalizedText)) {
                        "${m.sourceHash}|${m.sentDate.orEmpty()}|${m.sentTimeMin ?: -1}"
                    } else {
                        "row:${m.id}"
                    }
                    val combined = mutableListOf<MessageEntity>()
                    for (m in dstVerified) {
                        if (seen.add(dedupeKey(m))) combined.add(m) else db.messageDao().deleteById(m.id)
                    }
                    for (m in srcVerified) {
                        if (seen.add(dedupeKey(m))) combined.add(m) else db.messageDao().deleteById(m.id)
                    }
                    val zone = ZoneId.systemDefault()
                    combined.sortWith(
                        compareBy<MessageEntity>(
                            { m ->
                                val d = m.sentDate?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
                                val t = m.sentTimeMin
                                if (d != null && t != null && t in 0..1439) {
                                    LocalDateTime.of(d, LocalTime.of(t / 60, t % 60)).atZone(zone).toInstant().toEpochMilli()
                                } else if (d != null) {
                                    LocalDateTime.of(d, LocalTime.NOON).atZone(zone).toInstant().toEpochMilli()
                                } else {
                                    m.createdAtMs
                                }
                            },
                            { it.createdAtMs },
                            { it.orderRank },
                            { it.id },
                        )
                    )
                    combined.forEachIndexed { idx, m ->
                        val newRank = (idx + 1) * TimelineOrderer.RANK_STEP
                        if (m.sessionId != targetSessionId) {
                            db.messageDao().moveToSessionWithRank(m.id, targetSessionId, newRank)
                        } else if (m.orderRank != newRank) {
                            db.messageDao().updateRank(m.id, newRank)
                        }
                    }

                    // 2. Move pending batches without losing their grouping (avoid batchId collisions)
                    val srcPending = db.messageDao().allPendingAsc(sourceSessionId)
                    if (srcPending.isNotEmpty()) {
                        val dstBatchIds = db.messageDao().allPendingAsc(targetSessionId)
                            .mapNotNull { it.pendingBatchId }.toHashSet()
                        var nextId = maxOf(System.currentTimeMillis(), db.messageDao().maxPendingBatchId() + 1L)
                        val remap = hashMapOf<Long, Long>()
                        for (m in srcPending) {
                            val oldBid = m.pendingBatchId ?: continue
                            val newBid = remap.getOrPut(oldBid) {
                                if (oldBid !in dstBatchIds) oldBid else nextId++
                            }
                            db.messageDao().movePendingToSession(m.id, targetSessionId, newBid, m.orderRank)
                        }
                    }

                    val aliases = LinkedHashSet<String>()
                    aliases.addAll(decodeAliases(dst.aliasesJson))
                    aliases.addAll(decodeAliases(src.aliasesJson))
                    if (src.artistKey != SessionEntity.UNCLASSIFIED_KEY && src.artistKey != dst.artistKey && src.artistKey.isNotBlank()) {
                        aliases.add(src.artistKey)
                    }
                    aliases.remove(dst.artistKey)
                    val now = maxOf(System.currentTimeMillis(), src.updatedAtMs, dst.updatedAtMs)
                    db.sessionDao().updateAliases(targetSessionId, json.encodeToString(aliases.toList()), now)
                    db.sessionDao().deleteById(sourceSessionId)
                    if (activeSessionId == sourceSessionId || activeSessionId == targetSessionId) {
                        activeSessionId = targetSessionId
                        activeArtistName = dst.effectiveName
                    }
                }
                resetScrollAnchor()
            }
        }
    }

    suspend fun clearCache() {
        db.cacheDao().clearAll()
    }

    suspend fun clearHistory() {
        sessionMutex.withLock {
            persistMutex.withLock {
                db.withTransaction {
                    db.messageDao().clearAll()
                    db.sessionDao().clearAll()
                }
                activeSessionId = -1L
                activeArtistName = ""
                resetScrollAnchor()
            }
        }
    }

    suspend fun cacheCount(): Int = db.cacheDao().count()

    suspend fun translateUserReply(
        draft: String,
        settings: RuntimeSettings,
        extraContext: List<ContextTurn> = emptyList(),
    ): ReplyTranslationResult {
        val clean = draft.trim()
        if (clean.isEmpty()) return ReplyTranslationResult("", emptyList(), 0L)
        val pack = glossaryEngine.currentPack()
        val sessionId = ensureSession(pack.id)
        val recentDesc = db.messageDao().recentWindowDesc(sessionId, settings.contextWindowSize)
        val contextTurns = recentDesc.asReversed().map {
            ContextTurn(text = it.normalizedText.ifBlank { it.sourceText }, replyTo = it.replyToText)
        }.toMutableList()
        for (turn in extraContext) {
            if (turn.text.isNotBlank() && contextTurns.none { it.text == turn.text }) {
                contextTurns.add(turn)
            }
        }
        val trimmed = contextTurns.takeLast(settings.contextWindowSize)
        val contextJoined = trimmed.takeLast(6).joinToString("\n") { "${it.replyTo} ${it.text}" }
        val matched = (glossaryEngine.matchTermsReverse(clean) + glossaryEngine.matchTerms(clean, contextJoined))
            .distinctBy { it.term }
            .take(10)
        return llmClient.translateReplyToKorean(
            draft = clean,
            contextWindow = trimmed,
            matchedTerms = matched,
            glossary = pack,
            settings = settings,
        )
    }

    suspend fun translateBubbles(
        bubbles: List<DetectedBubble>,
        settings: RuntimeSettings,
        rawArtistTitle: String = "",
        dateDividers: List<Pair<Int, String>> = emptyList(),
        @Suppress("UNUSED_PARAMETER") scrollDir: ScrollDirection = ScrollDirection.NONE,
        isAtChatBottom: Boolean = false,
        onProgress: (suspend (Map<String, TranslationResult>, Map<String, String>) -> Unit)? = null,
    ): BatchOutcome {
        if (bubbles.isEmpty()) {
            return BatchOutcome(emptyMap(), emptyMap(), 0, false, null, 0L, 0)
        }

        val pack = glossaryEngine.currentPack()
        val normalizer = glossaryEngine.normalizer()
        val profileFp = glossaryEngine.fingerprint(settings)
        val (sessionId, artistName) = resolveArtistSession(rawArtistTitle, pack.id)
        val now = System.currentTimeMillis()

        val results = linkedMapOf<String, TranslationResult>()
        val cacheKeys = linkedMapOf<String, String>()
        val pending = mutableListOf<Pair<String, TranslationRequestItem>>()
        val pendingDedupe = linkedMapOf<String, MutableList<String>>()
        val awaitingInFlight = linkedMapOf<String, Pair<CompletableDeferred<TranslationResult?>, MutableList<String>>>()
        var cacheHits = 0
        var charsSaved = 0
        var prevSource = ""

        val normalizedMap = mutableMapOf<String, String>()
        val normalizedReplyMap = mutableMapOf<String, String>()

        for (b in bubbles) {
            if (b.isMediaAnchor) {
                normalizedMap[b.id] = b.ocrText
                normalizedReplyMap[b.id] = ""
                results[b.id] = TranslationResult(
                    id = b.id,
                    source = b.ocrText,
                    translation = b.ocrText,
                    routeTier = RouteTier.LITE,
                    modelUsed = "media_anchor",
                    latencyMs = 0L,
                    fromCache = true,
                )
                continue
            }
            val normRes = normalizer.normalize(b.ocrText, enabled = settings.enableNormalization)
            val normReply = if (b.replyToText.isNotBlank()) {
                normalizer.normalize(b.replyToText, enabled = settings.enableNormalization).normalized
            } else {
                ""
            }
            charsSaved += maxOf(0, normRes.charsSaved)
            normalizedMap[b.id] = normRes.normalized.ifBlank { b.ocrText }
            normalizedReplyMap[b.id] = normReply

            val keyHash = buildCacheKey(profileFp, normRes.normalized, normReply, prevSource)
            cacheKeys[b.id] = keyHash
            prevSource = normRes.normalized

            if (settings.enableHashCache) {
                val cached = db.cacheDao().get(keyHash)
                if (cached != null) {
                    db.cacheDao().recordHit(keyHash, now)
                    cacheHits++
                    results[b.id] = TranslationResult(
                        id = b.id,
                        source = b.ocrText,
                        translation = cached.translation,
                        toneNote = cached.toneNote,
                        slangNotes = decodeNotes(cached.slangNotesJson),
                        replyToText = b.replyToText.ifBlank { cached.replyToText },
                        routeTier = RouteTier.entries.firstOrNull { it.wireName == cached.routeTier } ?: RouteTier.STANDARD,
                        modelUsed = cached.modelUsed,
                        latencyMs = 0L,
                        fromCache = true,
                    )
                    continue
                }
            }

            // Coalesce with any already in-flight scroll-prefetch translation for this exact keyHash
            val existingFlight = inFlightTranslations[keyHash]
            if (existingFlight != null) {
                awaitingInFlight.getOrPut(keyHash) { existingFlight to mutableListOf() }.second.add(b.id)
                continue
            }

            val group = pendingDedupe[keyHash]
            if (group != null) {
                group.add(b.id)
                continue
            }
            pendingDedupe[keyHash] = mutableListOf(b.id)

            val matched = glossaryEngine.matchTerms(b.ocrText, normRes.normalized, b.replyToText, normReply)
            pending.add(
                keyHash to TranslationRequestItem(
                    id = b.id,
                    originalText = b.ocrText,
                    normalizedText = normRes.normalized.ifBlank { b.ocrText },
                    replyToText = normReply,
                    toneCues = normRes.toneCues,
                    matchedTerms = matched,
                )
            )
        }

        if (pending.isEmpty() && awaitingInFlight.isEmpty()) {
            val stats = persistScreenTimeline(
                sessionId, bubbles, results, normalizedMap, normalizedReplyMap, dateDividers, now, pack.id,
                isAtChatBottom = isAtChatBottom,
            )
            return BatchOutcome(
                results, cacheKeys, cacheHits, false, null, 0L, charsSaved,
                sessionId, artistName, stats.pendingInserted, stats.healed,
            )
        }

        if (results.isNotEmpty() && onProgress != null) {
            onProgress(results.toMap(), cacheKeys.toMap())
        }

        // Claim in-flight slots for our new pending items so concurrent calls coalesce cleanly
        val ownedFlights = linkedMapOf<String, CompletableDeferred<TranslationResult?>>()
        val activePending = mutableListOf<Pair<String, TranslationRequestItem>>()
        for (pair in pending) {
            val (keyHash, _) = pair
            val def = CompletableDeferred<TranslationResult?>()
            val raced = inFlightTranslations.putIfAbsent(keyHash, def)
            if (raced != null) {
                awaitingInFlight.getOrPut(keyHash) { raced to mutableListOf() }
                    .second.addAll(pendingDedupe[keyHash].orEmpty())
            } else {
                ownedFlights[keyHash] = def
                activePending.add(pair)
            }
        }

        var route: RouteDecision? = null
        var latency = 0L
        var apiCalled = false
        var persistedStats = PersistStats(0, 0, 0, false)
        var didPersist = false

        try {
            if (activePending.isNotEmpty()) {
                // Sliding window uses ONLY verified official messages of this artist + currently visible cached turns
                val excludeSet = activePending.map { it.second.normalizedText }.toSet()
                val recentDesc = db.messageDao().recentWindowDesc(sessionId, settings.contextWindowSize)
                val contextTurns = recentDesc.asReversed()
                    .filter { it.normalizedText !in excludeSet && !isMediaAnchorLabel(it.normalizedText) }
                    .map { ContextTurn(text = it.normalizedText, replyTo = it.replyToText) }
                    .toMutableList()
                for (b in bubbles) {
                    if (b.isMediaAnchor) continue
                    val nt = normalizedMap[b.id].orEmpty()
                    if (nt.isNotBlank() && nt !in excludeSet && !isMediaAnchorLabel(nt) && contextTurns.none { it.text == nt }) {
                        contextTurns.add(ContextTurn(nt, b.replyToText))
                    }
                }
                val trimmedContext = contextTurns.takeLast(settings.contextWindowSize)

                val reqItems = activePending.map { it.second }
                val reqIdToKey = activePending.associate { (k, req) -> req.id to k }
                val chosenRoute = ModelRouter.route(reqItems, settings)
                route = chosenRoute
                apiCalled = true
                val apiResults = llmClient.translateBatch(
                    items = reqItems,
                    contextWindow = trimmedContext,
                    glossary = pack,
                    settings = settings,
                    route = chosenRoute,
                    onPartial = if (onProgress != null) {
                        { tr ->
                            val k = reqIdToKey[tr.id]
                            val ids = if (k != null) pendingDedupe[k].orEmpty() else listOf(tr.id)
                            synchronized(results) {
                                for (bid in ids) results[bid] = tr.copy(id = bid)
                            }
                            onProgress(synchronized(results) { results.toMap() }, cacheKeys.toMap())
                        }
                    } else {
                        null
                    },
                )
                val apiById = apiResults.associateBy { it.id }
                latency = apiResults.firstOrNull()?.latencyMs ?: 0L

                val saveNow = System.currentTimeMillis()
                withContext(NonCancellable) {
                    for ((keyHash, req) in activePending) {
                        val tr = apiById[req.id]
                        ownedFlights.remove(keyHash)?.complete(tr)
                        inFlightTranslations.remove(keyHash)
                        if (tr == null) continue
                        if (settings.enableHashCache) {
                            db.cacheDao().upsert(
                                TranslationCacheEntity(
                                    keyHash = keyHash,
                                    profileFingerprint = profileFp,
                                    sourceText = req.originalText,
                                    replyToText = req.replyToText,
                                    translation = tr.translation,
                                    toneNote = tr.toneNote,
                                    slangNotesJson = json.encodeToString(tr.slangNotes),
                                    routeTier = chosenRoute.tier.wireName,
                                    modelUsed = chosenRoute.model,
                                    hitCount = 0,
                                    createdAtMs = saveNow,
                                    lastUsedMs = saveNow,
                                )
                            )
                        }
                        synchronized(results) {
                            for (bid in pendingDedupe[keyHash].orEmpty()) {
                                results[bid] = tr.copy(id = bid)
                            }
                        }
                    }
                    if (settings.enableHashCache) {
                        db.cacheDao().trimTo(MAX_CACHE_ENTRIES)
                    }
                }
            }

            // Collect any translations that were already in-flight from background scroll prefetch
            for ((_, pair) in awaitingInFlight) {
                val (deferred, bubbleIds) = pair
                val tr = runCatching { deferred.await() }.getOrNull() ?: continue
                synchronized(results) {
                    for (bid in bubbleIds) {
                        results[bid] = tr.copy(id = bid, fromCache = true)
                    }
                }
                cacheHits += bubbleIds.size
                onProgress?.invoke(synchronized(results) { results.toMap() }, cacheKeys.toMap())
            }
        } finally {
            for ((keyHash, def) in ownedFlights) {
                if (!def.isCompleted) def.complete(null)
                inFlightTranslations.remove(keyHash, def)
            }
            // Guarantee that any translations already rendered on screen (including partial SSE
            // streams right before the user switches back to ContextLens) are persisted to Room!
            val snapshotResults = synchronized(results) { results.toMap() }
            if (snapshotResults.isNotEmpty()) {
                withContext(NonCancellable) {
                    val saveNow = System.currentTimeMillis()
                    persistedStats = persistScreenTimeline(
                        sessionId, bubbles, snapshotResults, normalizedMap, normalizedReplyMap, dateDividers, saveNow, pack.id,
                        isAtChatBottom = isAtChatBottom,
                    )
                    didPersist = true
                }
            }
        }

        val stats = if (didPersist) persistedStats else persistScreenTimeline(
            sessionId, bubbles, results, normalizedMap, normalizedReplyMap, dateDividers, System.currentTimeMillis(), pack.id,
            isAtChatBottom = isAtChatBottom,
        )

        return BatchOutcome(
            byBubbleId = results,
            cacheKeyByBubbleId = cacheKeys,
            cacheHits = cacheHits,
            apiCalled = apiCalled,
            route = route,
            latencyMs = latency,
            charsSaved = charsSaved,
            sessionId = sessionId,
            artistName = artistName,
            pendingAddedCount = stats.pendingInserted,
            autoHealedCount = stats.healed,
        )
    }

    /**
     * Background scroll-time prefetch for normal A1 mode:
     * 1. Always ingests visible bubbles & date dividers into the Room timeline (~3ms) so scrolling
     *    never misses date boundaries.
     * 2. When `allowTranslate` is true (slow reading scroll), pre-translates uncached, non-in-flight
     *    bubbles into the SQLite cache in parallel so stopping after 200ms renders instantaneously.
     */
    suspend fun prefetchScreen(
        bubbles: List<DetectedBubble>,
        settings: RuntimeSettings,
        rawArtistTitle: String = "",
        dateDividers: List<Pair<Int, String>> = emptyList(),
        allowTranslate: Boolean = true,
        isAtChatBottom: Boolean = false,
    ): Int {
        if (bubbles.isEmpty() && dateDividers.isEmpty()) return 0

        // Step 1: Always record timeline & date dividers cheaply (zero network wait)
        ingestBurstScreen(
            bubbles = bubbles,
            settings = settings,
            rawArtistTitle = rawArtistTitle,
            dateDividers = dateDividers,
            isAtChatBottom = isAtChatBottom,
        )

        if (!allowTranslate || !settings.hasAnyApiKey || bubbles.isEmpty()) return 0

        val pack = glossaryEngine.currentPack()
        val normalizer = glossaryEngine.normalizer()
        val profileFp = glossaryEngine.fingerprint(settings)
        val (sessionId, _) = resolveArtistSession(rawArtistTitle, pack.id)

        val toTranslate = mutableListOf<Pair<String, TranslationRequestItem>>()
        val claimedFlights = linkedMapOf<String, CompletableDeferred<TranslationResult?>>()
        var prevSource = ""

        for (b in bubbles) {
            if (b.isMediaAnchor) continue
            val normRes = normalizer.normalize(b.ocrText, enabled = settings.enableNormalization)
            val normReply = if (b.replyToText.isNotBlank()) {
                normalizer.normalize(b.replyToText, enabled = settings.enableNormalization).normalized
            } else {
                ""
            }
            val keyHash = buildCacheKey(profileFp, normRes.normalized, normReply, prevSource)
            prevSource = normRes.normalized

            if (keyHash in claimedFlights) continue
            if (settings.enableHashCache && db.cacheDao().get(keyHash) != null) continue

            val def = CompletableDeferred<TranslationResult?>()
            if (inFlightTranslations.putIfAbsent(keyHash, def) != null) continue
            claimedFlights[keyHash] = def

            val matched = glossaryEngine.matchTerms(b.ocrText, normRes.normalized, b.replyToText, normReply)
            toTranslate.add(
                keyHash to TranslationRequestItem(
                    id = b.id,
                    originalText = b.ocrText,
                    normalizedText = normRes.normalized.ifBlank { b.ocrText },
                    replyToText = normReply,
                    toneCues = normRes.toneCues,
                    matchedTerms = matched,
                )
            )
        }

        if (toTranslate.isEmpty()) return 0

        var translatedCount = 0
        try {
            val excludeSet = toTranslate.map { it.second.normalizedText }.toSet()
            val recentDesc = db.messageDao().recentWindowDesc(sessionId, settings.contextWindowSize)
            val contextTurns = recentDesc.asReversed()
                .filter { it.normalizedText !in excludeSet && !isMediaAnchorLabel(it.normalizedText) }
                .map { ContextTurn(text = it.normalizedText, replyTo = it.replyToText) }
                .takeLast(settings.contextWindowSize)

            val reqItems = toTranslate.map { it.second }
            val route = ModelRouter.route(reqItems, settings)
            val apiResults = llmClient.translateBatch(
                items = reqItems,
                contextWindow = contextTurns,
                glossary = pack,
                settings = settings,
                route = route,
            )
            val apiById = apiResults.associateBy { it.id }
            val saveNow = System.currentTimeMillis()

            for ((keyHash, req) in toTranslate) {
                val tr = apiById[req.id]
                if (tr != null && settings.enableHashCache) {
                    db.cacheDao().upsert(
                        TranslationCacheEntity(
                            keyHash = keyHash,
                            profileFingerprint = profileFp,
                            sourceText = req.originalText,
                            replyToText = req.replyToText,
                            translation = tr.translation,
                            toneNote = tr.toneNote,
                            slangNotesJson = json.encodeToString(tr.slangNotes),
                            routeTier = route.tier.wireName,
                            modelUsed = route.model,
                            hitCount = 0,
                            createdAtMs = saveNow,
                            lastUsedMs = saveNow,
                        )
                    )
                    translatedCount++
                }
                claimedFlights.remove(keyHash)?.complete(tr)
                inFlightTranslations.remove(keyHash)
            }
            if (translatedCount > 0 && settings.enableHashCache) {
                db.cacheDao().trimTo(MAX_CACHE_ENTRIES)
            }
            if (translatedCount > 0) {
                DiagnosticLog.log("PREFETCH", "sid=$sessionId pre-translated=$translatedCount model=${route.model}")
            }
        } catch (e: Exception) {
            DiagnosticLog.log("PREFETCH", "err=${e.message?.take(120)}")
        } finally {
            for ((keyHash, def) in claimedFlights) {
                if (!def.isCompleted) def.complete(null)
                inFlightTranslations.remove(keyHash, def)
            }
        }
        return translatedCount
    }

    private data class PersistStats(
        val verifiedInserted: Int,
        val pendingInserted: Int,
        val healed: Int,
        val hitBaselineAnchor: Boolean,
    )

    private fun isMediaAnchorLabel(text: String): Boolean =
        text == "[貼圖]" || text == "[圖片/媒體]" || text == "[語音訊息]"

    private suspend fun persistScreenTimeline(
        sessionId: Long,
        bubbles: List<DetectedBubble>,
        results: Map<String, TranslationResult>,
        normalizedMap: Map<String, String>,
        normalizedReplyMap: Map<String, String>,
        dateDividers: List<Pair<Int, String>>,
        saveNow: Long,
        glossaryId: String,
        allowBlankTranslation: Boolean = false,
        baselineVerifiedIds: Set<Long> = emptySet(),
        isAtChatBottom: Boolean = false,
    ): PersistStats = writeTimeline {
        val quoteTransByReplyId = hashMapOf<String, String>()
        val pairedQuoteIds = hashSetOf<String>()
        for (i in 0 until bubbles.size - 1) {
            val cur = bubbles[i]
            val next = bubbles[i + 1]
            if (cur.isQuoteCard && !next.isQuoteCard && next.replyToText == cur.ocrText) {
                pairedQuoteIds.add(cur.id)
                results[cur.id]?.translation?.takeIf { it.isNotBlank() }?.let {
                    quoteTransByReplyId[next.id] = it
                }
            }
        }

        val visible = bubbles.filter { b ->
            val tr = results[b.id]
            b.id !in pairedQuoteIds && tr != null && (allowBlankTranslation || tr.translation.isNotBlank())
        }
        if (visible.isEmpty()) {
            if (dateDividers.isNotEmpty()) {
                val bridgeHealed = applyUpwardScrollBridgeLocked(
                    sessionId = sessionId,
                    dateDividers = dateDividers,
                    estimatedDy = null,
                    trackedCount = 0,
                    pendingBatches = emptyList(),
                    movedBatchIds = emptySet(),
                    alreadyPromoted = hashSetOf(),
                    saveNow = saveNow,
                )
                if (bridgeHealed > 0) db.sessionDao().touch(sessionId, saveNow, glossaryId)
                return@writeTimeline PersistStats(0, 0, bridgeHealed, false)
            }
            return@writeTimeline PersistStats(0, 0, 0, false)
        }

        val verified = db.messageDao().allVerifiedAsc(sessionId).map { it.toTimelineNode() }
        val pendingAll = db.messageDao().allPendingAsc(sessionId)
        val pendingByBatch = pendingAll
            .filter { it.pendingBatchId != null }
            .groupBy { it.pendingBatchId!! }
            .mapValues { (_, list) -> list.map { it.toTimelineNode() } }

        val observations = visible.mapIndexed { idx, b ->
            val norm = normalizedMap[b.id].orEmpty().ifBlank { b.ocrText }
            val normReply = normalizedReplyMap[b.id].orEmpty()
            TrackObservation(
                screenIndex = idx,
                centerY = (b.bbox.top + b.bbox.bottom) / 2,
                height = b.bbox.h,
                sourceText = b.ocrText,
                normalizedText = norm,
                replyToText = normReply,
                sentTimeMin = b.sentTimeMin,
                clipped = b.clippedTop || b.clippedBottom,
                isQuoteCard = b.isQuoteCard,
            )
        }
        val trackRes = bubbleTracker.trackFrame(sessionId, saveNow, observations)

        val screenNodes = visible.mapIndexed { idx, b ->
            val cons = trackRes.consensus[idx]
            val norm = cons.normalizedText.ifBlank { normalizedMap[b.id].orEmpty().ifBlank { b.ocrText } }
            val normReply = cons.replyToText.ifBlank { normalizedReplyMap[b.id].orEmpty() }
            ScreenTimelineNode(
                index = idx,
                sourceHash = GlossaryEngine.sha1Hex("$norm|$normReply").take(16),
                normalizedText = norm,
                replyToText = normReply,
                centerY = (b.bbox.top + b.bbox.bottom) / 2,
                sentTimeMin = b.sentTimeMin,
            )
        }

        val nextBatchId = maxOf(saveNow, db.messageDao().maxPendingBatchId() + 1L)
        val previous = lastFrame?.takeIf { it.sessionId == sessionId && saveNow - it.savedAt in 0..3_000L }
        var plan = TimelineOrderer.planStrict(
            verified = verified,
            pendingByBatch = pendingByBatch,
            screen = screenNodes,
            dateDividers = dateDividers,
            nextNewBatchId = nextBatchId,
            previousCenters = previous?.centers.orEmpty(),
            trackedLinks = trackRes.linkedRowIds,
        )
        if (plan.verifiedMatched.isEmpty() && plan.verifiedInserted.isEmpty() && plan.pendingBatches.isNotEmpty()) {
            val nowDt = java.time.LocalDateTime.now()
            val todayIso = nowDt.toLocalDate().toString()
            val nowMin = nowDt.hour * 60 + nowDt.minute
            val inferredToday = TimelineOrderer.inferTodayLiveBottomDate(
                verified = verified,
                screen = screenNodes,
                dateDividers = dateDividers,
                isAtChatBottom = isAtChatBottom,
                todayIso = todayIso,
                nowTimeMin = nowMin,
            )
            if (inferredToday != null) {
                plan = TimelineOrderer.planStrict(
                    verified = verified,
                    pendingByBatch = pendingByBatch,
                    screen = screenNodes,
                    dateDividers = listOf((Int.MIN_VALUE / 2) to inferredToday),
                    nextNewBatchId = nextBatchId,
                    previousCenters = previous?.centers.orEmpty(),
                    trackedLinks = trackRes.linkedRowIds,
                )
                DiagnosticLog.log("TIMELINE", "sid=$sessionId today-live-bottom anchor -> $inferredToday (now=${ArtistNormalizer.formatTimeMin(nowMin)})")
            }
        }
        DiagnosticLog.log(
            "TIMELINE",
            "sid=$sessionId ver=${verified.size} pendBatches=${pendingByBatch.size} divs=$dateDividers " +
                "dy=${trackRes.estimatedDy} tracked=${trackRes.linkedRowIds.size} upg=${trackRes.upgrades.size} " +
                "screen=${screenNodes.map { "(y=${it.centerY},t=${ArtistNormalizer.formatTimeMin(it.sentTimeMin)},'${it.normalizedText.take(12)}')" }} " +
                "-> vMatch=${plan.verifiedMatched.size} vIns=${plan.verifiedInserted.map { "${it.screenIndex}@${it.sentDate}" }} " +
                "promo=${plan.batchesToPromote.map { "${it.batchId}->${it.resolvedDate}" }} " +
                "pBatch=${plan.pendingBatches.map { it.batchId }} pIns=${plan.pendingInserted.size}"
        )

        val screenIds = LongArray(screenNodes.size)
        suspend fun insertPlacement(
            screenIdx: Int,
            orderRank: Double,
            sentDate: String?,
            dateConfirmed: Boolean,
            sentTimeMin: Int?,
            batchId: Long?,
            beforeDate: String? = null,
        ) {
            val b = visible[screenIdx]
            val sn = screenNodes[screenIdx]
            val cons = trackRes.consensus[screenIdx]
            val tr = results.getValue(b.id)
            val quoteZh = quoteTransByReplyId[b.id]
            val storedReply = when {
                sn.replyToText.isBlank() -> ""
                !quoteZh.isNullOrBlank() -> "${b.replyToText.ifBlank { sn.replyToText }}（$quoteZh）"
                else -> b.replyToText.ifBlank { sn.replyToText }
            }
            val parentId = if (batchId == null && sn.replyToText.length >= 3) {
                val snippet = sn.replyToText.take(24).replace("%", "").replace("_", "")
                db.messageDao().findParentBySnippet(sessionId, snippet)?.id
            } else {
                null
            }
            screenIds[screenIdx] = db.messageDao().insert(
                MessageEntity(
                    sessionId = sessionId,
                    sourceHash = sn.sourceHash,
                    sourceText = cons.sourceText.ifBlank { b.ocrText },
                    normalizedText = sn.normalizedText,
                    replyToText = storedReply,
                    replyToMessageId = parentId,
                    translation = tr.translation,
                    toneNote = tr.toneNote,
                    slangNotesJson = json.encodeToString(tr.slangNotes),
                    routeTier = tr.routeTier.wireName,
                    modelUsed = tr.modelUsed,
                    latencyMs = tr.latencyMs,
                    fromCache = tr.fromCache,
                    orderRank = orderRank,
                    sentDate = sentDate,
                    dateConfirmed = dateConfirmed,
                    sentTimeMin = sentTimeMin,
                    pendingBatchId = batchId,
                    createdAtMs = saveNow,
                    pendingBeforeDate = beforeDate,
                )
            )
        }

        for (row in pendingAll) {
            val newBatchId = plan.pendingMoves[row.id] ?: continue
            db.messageDao().movePendingBatch(row.id, newBatchId, row.orderRank)
        }

        // Apply placements first to resolve the screen indices used by automatic joins.
        for (m in plan.verifiedMatched) {
            screenIds[m.screenIndex] = m.existingId
            if (m.metadataChanged) {
                db.messageDao().updateTimestamp(m.existingId, m.updatedSentDate, m.updatedDateConfirmed, m.updatedSentTimeMin)
            }
        }
        for (ins in plan.verifiedInserted) {
            insertPlacement(ins.screenIndex, ins.orderRank, ins.sentDate, ins.dateConfirmed, ins.sentTimeMin, null)
        }
        if (plan.verifiedNeedsRenumber) {
            renumberVerifiedLocked(sessionId)
        }

        var healedTotal = 0
        for (promo in plan.batchesToPromote) {
            healedTotal += joinBatchLocked(
                sessionId, promo.batchId, promo.resolvedDate, linkedIds = promo.linkedIds(screenIds),
            )
        }

        for (batch in plan.pendingBatches) {
            val targetBid = batch.batchId
            for (m in batch.matched) {
                screenIds[m.screenIndex] = m.existingId
                if (m.metadataChanged) {
                    db.messageDao().updateTimestamp(m.existingId, null, false, m.updatedSentTimeMin)
                }
            }
            for (ins in batch.inserted) {
                insertPlacement(ins.screenIndex, ins.orderRank, null, false, ins.sentTimeMin, targetBid, batch.beforeDate)
            }
            for (source in batch.mergeFrom) {
                joinBatchLocked(sessionId, source.batchId, null, targetBid, source.linkedIds(screenIds))
            }
            batch.beforeDate?.let { db.messageDao().constrainPendingBatch(sessionId, targetBid, it) }
            if (batch.needsRenumber && batch.mergeFrom.isEmpty()) {
                val batchRows = db.messageDao().pendingByBatchAsc(sessionId, targetBid)
                batchRows.forEachIndexed { idx, row ->
                    db.messageDao().updateRank(row.id, (idx + 1) * TimelineOrderer.RANK_STEP)
                }
            }
        }

        val alreadyPromoted = plan.batchesToPromote.map { it.batchId }.toHashSet()
        healedTotal += applyUpwardScrollBridgeLocked(
            sessionId = sessionId,
            dateDividers = dateDividers,
            estimatedDy = trackRes.estimatedDy,
            trackedCount = trackRes.linkedRowIds.size,
            pendingBatches = plan.pendingBatches,
            movedBatchIds = plan.pendingMoves.values.toSet(),
            alreadyPromoted = alreadyPromoted,
            saveNow = saveNow,
        )

        // Apply multi-frame OCR consensus upgrades to already-persisted rows
        for (upg in trackRes.upgrades) {
            val newHash = GlossaryEngine.sha1Hex("${upg.normalizedText}|${upg.replyToText}").take(16)
            db.messageDao().updateOcrConsensus(upg.dbRowId, newHash, upg.sourceText, upg.normalizedText)
        }

        // The alignment is one-to-one. A second text/window cleanup here would delete
        // co-visible repeats and re-sort an observed screen using unreliable OCR clocks.
        if (plan.verifiedInserted.isNotEmpty() || plan.pendingInserted.isNotEmpty() || healedTotal > 0) {
            db.sessionDao().touch(sessionId, saveNow, glossaryId)
        }
        val hitBaseline = baselineVerifiedIds.isNotEmpty() &&
            plan.verifiedMatched.any { it.existingId in baselineVerifiedIds }
        lastFrame = LastFrame(sessionId, saveNow, screenNodes.associate { screenIds[it.index] to it.centerY })
        bubbleTracker.bindRowIds(
            trackIds = trackRes.trackIds,
            rowIds = screenIds,
            persistedSources = trackRes.consensus.map { it.sourceText },
            persistedNormalized = screenNodes.map { it.normalizedText },
        )
        PersistStats(plan.verifiedInserted.size, plan.pendingInserted.size, healedTotal, hitBaseline)
    }

    /** Public 1-tap cleanup: deletes duplicate messages AND re-sorts verified messages chronologically. */
    suspend fun deduplicateSession(sessionId: Long): Int = persistMutex.withLock {
        val removed = deduplicateSessionLocked(sessionId)
        val reordered = sortVerifiedChronologicallyLocked(sessionId)
        if (removed > 0 || reordered) {
            db.sessionDao().touchTime(sessionId, System.currentTimeMillis())
        }
        removed
    }

    /** Reassigns all verified messages under a misread OCR date (e.g. 2025-02-09) to the corrected date and re-sorts. */
    suspend fun reassignVerifiedDate(sessionId: Long, oldDate: String, newDate: String): Int = persistMutex.withLock {
        if (oldDate == newDate) return@withLock 0
        val updated = db.messageDao().reassignVerifiedDate(sessionId, oldDate, newDate)
        if (updated > 0) {
            deduplicateSessionLocked(sessionId)
            db.sessionDao().touchTime(sessionId, System.currentTimeMillis())
        }
        updated
    }

    private suspend fun deduplicateSessionLocked(sessionId: Long): Int {
        var removed = 0
        val verified = db.messageDao().allVerifiedAsc(sessionId)
        val verifiedDups = TimelineOrderer.findDuplicateMessageIds(verified.map { it.toDedupeCandidate() })
        if (verifiedDups.isNotEmpty()) {
            verifiedDups.chunked(200).forEach { db.messageDao().deleteByIds(it) }
            removed += verifiedDups.size
        }
        val pending = db.messageDao().allPendingAsc(sessionId)
        val byBatch = pending.filter { it.pendingBatchId != null }.groupBy { it.pendingBatchId!! }
        for ((_, rows) in byBatch) {
            val dups = TimelineOrderer.findDuplicateMessageIds(rows.map { it.toDedupeCandidate() })
            if (dups.isNotEmpty()) {
                dups.chunked(200).forEach { db.messageDao().deleteByIds(it) }
                removed += dups.size
            }
        }
        sortVerifiedChronologicallyLocked(sessionId)
        return removed
    }

    private suspend fun sortVerifiedChronologicallyLocked(sessionId: Long): Boolean {
        val verified = db.messageDao().allVerifiedAsc(sessionId)
        if (verified.size < 2) return false
        val currentIds = verified.map { it.id }
        val sortedIds = TimelineOrderer.sortVerifiedChronologically(verified.map { it.toTimelineNode() })
        if (sortedIds == currentIds) return false
        sortedIds.forEachIndexed { idx, id ->
            db.messageDao().updateRank(id, (idx + 1) * TimelineOrderer.RANK_STEP)
        }
        return true
    }

    private suspend fun applyUpwardScrollBridgeLocked(
        sessionId: Long,
        dateDividers: List<Pair<Int, String>>,
        estimatedDy: Int?,
        trackedCount: Int,
        pendingBatches: List<com.contextlens.translator.nlp.PendingBatchPlan>,
        movedBatchIds: Set<Long>,
        alreadyPromoted: MutableSet<Long>,
        saveNow: Long,
    ): Int {
        var healed = 0
        var bridge = upwardBridge?.takeIf {
            it.sessionId == sessionId && saveNow - it.lastUpdateMs in 0..25_000L
        }
        // Only reset on a multi-bubble sustained downward scroll (> 360px), never a 1-bubble short-text false match.
        if (estimatedDy != null && estimatedDy < -360 && trackedCount >= 2) {
            bridge = null
        }
        val sortedDivs = dateDividers.sortedBy { it.first }
        if (sortedDivs.isNotEmpty()) {
            val topDivDate = sortedDivs.first().second
            val aboveBatches = linkedSetOf<Long>()
            for (bPlan in pendingBatches) {
                if (bPlan.beforeDate == topDivDate || bPlan.beforeDate == null) {
                    aboveBatches.add(bPlan.batchId)
                }
            }
            if (bridge != null) {
                val ceilingDt = runCatching { LocalDate.parse(bridge.ceilingDate) }.getOrNull()
                // Allow adjacent days (gapDays == 1) unconditionally and multi-day artist gaps
                // (gapDays in 2..14, e.g. artist did not message on 12/17 between 12/16 and 12/18)
                // provided the continuous upward bridge chain passes monotonic timestamp consistency
                // (no midnight wrap-around).
                val lowerMatch = sortedDivs.firstOrNull { (_, ds) ->
                    val dLower = runCatching { LocalDate.parse(ds) }.getOrNull()
                    if (dLower == null || ceilingDt == null || !dLower.isBefore(ceilingDt)) return@firstOrNull false
                    val gapDays = java.time.temporal.ChronoUnit.DAYS.between(dLower, ceilingDt)
                    gapDays in 1L..14L
                }
                if (lowerMatch != null) {
                    val targetDate = lowerMatch.second
                    val dLower = LocalDate.parse(targetDate)
                    val gapDays = java.time.temporal.ChronoUnit.DAYS.between(dLower, ceilingDt!!)
                    val candidateBatches = bridge.batches.reversed()
                        .filter { it !in alreadyPromoted && it !in aboveBatches }
                        .mapNotNull { bid ->
                            val rows = db.messageDao().pendingByBatchAsc(sessionId, bid)
                            if (rows.isEmpty()) null else bid to rows
                        }
                    val targetEarliestMin = if (gapDays > 1L) {
                        db.messageDao().allVerifiedAsc(sessionId)
                            .filter { it.sentDate == targetDate }
                            .mapNotNull { it.sentTimeMin }
                            .minOrNull()
                    } else {
                        null
                    }
                    val chainFirstMin = candidateBatches
                        .asSequence()
                        .flatMap { (_, rows) -> rows.asSequence() }
                        .mapNotNull { it.sentTimeMin }
                        .firstOrNull()
                    val fitsAfterTargetStart = gapDays == 1L ||
                        targetEarliestMin == null ||
                        chainFirstMin == null ||
                        chainFirstMin >= targetEarliestMin - 15
                    val ok = candidateBatches.isNotEmpty() &&
                        fitsAfterTargetStart &&
                        isBridgeChainConsistent(candidateBatches, targetDate, isAdjacentDay = (gapDays == 1L))
                    if (ok) {
                        val promotedIds = mutableListOf<Long>()
                        for ((bid, _) in candidateBatches) {
                            healed += joinBatchLocked(sessionId, bid, targetDate)
                            alreadyPromoted.add(bid)
                            promotedIds.add(bid)
                        }
                        DiagnosticLog.log(
                            "BRIDGE_PROMO",
                            "sid=$sessionId ${bridge.ceilingDate}->$targetDate (gap=$gapDays) batches=$promotedIds healed=$healed",
                        )
                    }
                    bridge = null
                } else if (sortedDivs.any { it.second != bridge.ceilingDate }) {
                    bridge = null
                }
            }

            // SQLite durable adjacent-day fallback:
            // Even if the in-memory bridge was interrupted or a batch split via pendingMoves,
            // any recently created pending batch in this room strictly bounded by `dLower + 1 day`
            // has zero calendar days between `dLower` and `dLower + 1` and safely belongs to `dLower`.
            val remainingPending = db.messageDao().allPendingAsc(sessionId)
                .filter { it.pendingBatchId != null }
                .groupBy { it.pendingBatchId!! }
            if (remainingPending.isNotEmpty()) {
                for ((_, ds) in sortedDivs) {
                    val dLower = runCatching { LocalDate.parse(ds) }.getOrNull() ?: continue
                    val nextDay = dLower.plusDays(1).toString()
                    val dbMatches = remainingPending.entries
                        .filter { (bid, rows) ->
                            bid !in alreadyPromoted &&
                                bid !in aboveBatches &&
                                rows.isNotEmpty() &&
                                rows.all { it.pendingBeforeDate == nextDay } &&
                                rows.maxOf { it.createdAtMs }.let { saveNow - it in 0..60_000L }
                        }
                        .sortedByDescending { it.key }
                    if (dbMatches.isNotEmpty()) {
                        val promotedIds = mutableListOf<Long>()
                        for ((bid, _) in dbMatches) {
                            healed += joinBatchLocked(sessionId, bid, ds)
                            alreadyPromoted.add(bid)
                            promotedIds.add(bid)
                        }
                        DiagnosticLog.log(
                            "BRIDGE_DB_PROMO",
                            "sid=$sessionId $nextDay->$ds batches=$promotedIds healed=$healed",
                        )
                    }
                }

                // Newest-date tail promotion: when the user starts at the bottom of a chatroom
                // (no date divider visible yet) and scrolls UP until hitting the newest day's
                // date divider D (e.g. 2026-12-24), earlier unconstrained pending batches from
                // the same scroll session belong to D if their timestamps are monotonically
                // consistent with D (no midnight wrap-around) and no verified date newer than D exists.
                val newestDivDate = sortedDivs.maxOf { it.second }
                val verifiedNow = db.messageDao().allVerifiedAsc(sessionId)
                val maxVerifiedDate: String? = verifiedNow
                    .mapNotNull { it.sentDate?.takeIf(String::isNotBlank) }
                    .maxOrNull()
                if (maxVerifiedDate == null || newestDivDate >= maxVerifiedDate) {
                    val minTimeOnNewest = verifiedNow
                        .filter { it.sentDate == newestDivDate }
                        .mapNotNull { it.sentTimeMin }
                        .minOrNull()
                    val tailCandidates = remainingPending.entries
                        .filter { (bid, rows) ->
                            bid !in alreadyPromoted &&
                                bid !in aboveBatches &&
                                rows.isNotEmpty() &&
                                rows.all { it.pendingBeforeDate == null } &&
                                rows.maxOf { it.createdAtMs }.let { saveNow - it in 0..45_000L }
                        }
                        // Scrolling UP captures newest messages first (smaller batchId) and earlier
                        // messages later (larger batchId), so chronological order is descending batchId.
                        .sortedByDescending { it.key }
                        .map { it.key to it.value }

                    if (tailCandidates.isNotEmpty()) {
                        val firstTailTime = tailCandidates
                            .asSequence()
                            .flatMap { (_, rows) -> rows.asSequence() }
                            .mapNotNull { it.sentTimeMin }
                            .firstOrNull()
                        val afterEarliestOnDay = minTimeOnNewest == null || firstTailTime == null || firstTailTime >= minTimeOnNewest - 15
                        if (afterEarliestOnDay && isBridgeChainConsistent(tailCandidates, newestDivDate, isAdjacentDay = false)) {
                            val promotedIds = mutableListOf<Long>()
                            for ((bid, _) in tailCandidates) {
                                healed += joinBatchLocked(sessionId, bid, newestDivDate)
                                alreadyPromoted.add(bid)
                                promotedIds.add(bid)
                            }
                            DiagnosticLog.log(
                                "TAIL_PROMO",
                                "sid=$sessionId ->$newestDivDate batches=$promotedIds healed=$healed",
                            )
                        }
                    }
                }
            }

            if (bridge != null && bridge.ceilingDate == topDivDate) {
                bridge.batches.addAll(aboveBatches)
                bridge = bridge.copy(lastUpdateMs = saveNow)
            } else {
                bridge = UpwardScrollBridge(sessionId, topDivDate, aboveBatches, saveNow)
            }
        } else if (bridge != null) {
            val allTouched = pendingBatches.map { it.batchId } + movedBatchIds
            for (bid in allTouched) {
                if (bid !in alreadyPromoted) {
                    bridge.batches.add(bid)
                    db.messageDao().constrainPendingBatch(sessionId, bid, bridge.ceilingDate)
                }
            }
            bridge = bridge.copy(lastUpdateMs = saveNow)
        }
        upwardBridge = bridge
        return healed
    }

    private fun isBridgeChainConsistent(
        orderedBatches: List<Pair<Long, List<MessageEntity>>>,
        targetDate: String,
        isAdjacentDay: Boolean,
    ): Boolean {
        val times = mutableListOf<Int>()
        for ((_, rows) in orderedBatches) {
            for (row in rows) {
                val bound = row.pendingBeforeDate
                if (bound != null && bound <= targetDate) return false
                row.sentTimeMin?.let { times.add(it) }
            }
        }
        // Adjacent calendar days (D-1 -> D) have zero days in between; an OCR clock typo cannot mean a missed day.
        if (isAdjacentDay) return true
        // For 2-3 day gaps, reject only a sustained midnight wrap (ignoring isolated 1-bubble OCR glitches).
        for (i in 1 until times.size) {
            val prev = times[i - 1]
            val cur = times[i]
            if (prev - cur > 360) {
                val returnsLater = ((i + 1) until times.size).any { k -> times[k] >= prev - 15 }
                if (!returnsLater) return false
            }
        }
        return true
    }

    private fun MessageEntity.toDedupeCandidate(): DedupeCandidate = DedupeCandidate(
        id = id,
        sourceHash = sourceHash,
        sourceText = sourceText,
        normalizedText = normalizedText,
        replyToText = replyToText,
        translation = translation,
        sentDate = sentDate,
        dateConfirmed = dateConfirmed,
        sentTimeMin = sentTimeMin,
        createdAtMs = createdAtMs,
    )

    private suspend fun joinBatchLocked(
        sessionId: Long,
        batchId: Long,
        targetDate: String?,
        targetBatchId: Long? = null,
        linkedIds: Map<Long, Long>? = null,
    ): Int {
        require((targetDate == null) != (targetBatchId == null))
        val batch = db.messageDao().pendingByBatchAsc(sessionId, batchId)
        if (batch.isEmpty()) return 0
        val destination = if (targetBatchId == null) db.messageDao().allVerifiedAsc(sessionId)
        else db.messageDao().pendingByBatchAsc(sessionId, targetBatchId)
        val promo = TimelineOrderer.planBatchPromotion(
            verified = destination.map { it.toTimelineNode() },
            batch = batch.map { it.toTimelineNode() },
            targetDate = targetDate,
            linkedIds = linkedIds,
        )
        for (dupId in promo.duplicateBatchIds) {
            db.messageDao().deleteById(dupId)
        }
        val batchIdSet = batch.map { it.id }.toHashSet() - promo.duplicateBatchIds.toSet()
        promo.orderedIds.forEachIndexed { idx, id ->
            val rank = (idx + 1) * TimelineOrderer.RANK_STEP
            when {
                id !in batchIdSet -> db.messageDao().updateRank(id, rank)
                targetBatchId != null -> db.messageDao().movePendingBatch(id, targetBatchId, rank)
                else -> db.messageDao().promoteToVerified(id, requireNotNull(targetDate), rank)
            }
        }
        return batchIdSet.size
    }

    private suspend fun renumberVerifiedLocked(sessionId: Long) {
        val all = db.messageDao().allVerifiedAsc(sessionId)
        all.forEachIndexed { idx, m ->
            db.messageDao().updateRank(m.id, (idx + 1) * TimelineOrderer.RANK_STEP)
        }
    }

    private fun MessageEntity.toTimelineNode() = ExistingTimelineNode(
        id = id,
        sourceHash = sourceHash,
        normalizedText = normalizedText,
        replyToText = replyToText,
        orderRank = orderRank,
        sentDate = sentDate,
        dateConfirmed = dateConfirmed,
        sentTimeMin = sentTimeMin,
        pendingBeforeDate = pendingBeforeDate,
    )

    private fun decodeNotes(raw: String): List<SlangNote> =
        runCatching { json.decodeFromString<List<SlangNote>>(raw) }.getOrDefault(emptyList())

    private fun decodeAliases(raw: String): List<String> =
        runCatching { json.decodeFromString<List<String>>(raw) }.getOrDefault(emptyList())

    companion object {
        private const val MAX_CACHE_ENTRIES = 1500

        fun buildCacheKey(
            profileFp: String,
            normalizedSource: String,
            normalizedReplyTo: String,
            prevSource: String,
        ): String {
            val s = KoreanNormalizer.collapseWhitespace(normalizedSource)
            val r = KoreanNormalizer.collapseWhitespace(normalizedReplyTo).take(60)
            val p = if (r.isEmpty() && s.length <= 4 && prevSource.isNotBlank()) {
                KoreanNormalizer.collapseWhitespace(prevSource).takeLast(24)
            } else {
                ""
            }
            return GlossaryEngine.sha1Hex("$profileFp|$s|$r|$p")
        }
    }
}
