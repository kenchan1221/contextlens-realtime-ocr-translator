package com.contextlens.translator.nlp

import java.time.LocalDate
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

enum class ScrollDirection { NONE, OLDER, NEWER }

data class ExistingTimelineNode(
    val id: Long,
    val sourceHash: String,
    val normalizedText: String,
    val replyToText: String,
    val orderRank: Double,
    val sentDate: String?,
    val dateConfirmed: Boolean,
    val sentTimeMin: Int?,
    val pendingBeforeDate: String? = null,
)

data class ScreenTimelineNode(
    val index: Int,
    val sourceHash: String,
    val normalizedText: String,
    val replyToText: String,
    val centerY: Int,
    val sentTimeMin: Int?,
)

data class MatchedNodeUpdate(
    val screenIndex: Int,
    val existingId: Long,
    val updatedSentDate: String?,
    val updatedDateConfirmed: Boolean,
    val updatedSentTimeMin: Int?,
    val metadataChanged: Boolean,
)

data class NewNodePlacement(
    val screenIndex: Int,
    val orderRank: Double,
    val sentDate: String?,
    val dateConfirmed: Boolean,
    val sentTimeMin: Int?,
)

data class PendingBatchJoin(
    val batchId: Long,
    val screenIndexById: Map<Long, Int>,
    val resolvedDate: String? = null,
) {
    fun linkedIds(screenIds: LongArray): Map<Long, Long> = screenIndexById.mapValues { (_, si) -> screenIds[si] }
}

data class DedupeCandidate(
    val id: Long,
    val sourceHash: String,
    val sourceText: String,
    val normalizedText: String,
    val replyToText: String,
    val translation: String,
    val sentDate: String?,
    val dateConfirmed: Boolean,
    val sentTimeMin: Int?,
    val createdAtMs: Long? = null,
)

data class PendingBatchPlan(
    val batchId: Long,
    val beforeDate: String?,
    val matched: List<MatchedNodeUpdate>,
    val inserted: List<NewNodePlacement>,
    val needsRenumber: Boolean,
    val mergeFrom: List<PendingBatchJoin>,
)

data class StrictTimelinePlan(
    val verifiedMatched: List<MatchedNodeUpdate>,
    val verifiedInserted: List<NewNodePlacement>,
    val verifiedNeedsRenumber: Boolean,
    val batchesToPromote: List<PendingBatchJoin>,
    val pendingBatches: List<PendingBatchPlan>,
    /** Existing row ID -> new batch ID. Apply splits before promoting or joining any batch. */
    val pendingMoves: Map<Long, Long>,
) {
    val targetPendingBatchId: Long? get() = pendingBatches.singleOrNull()?.batchId
    val pendingBeforeDate: String? get() = pendingBatches.singleOrNull()?.beforeDate
    val pendingMatched get() = pendingBatches.flatMap { it.matched }
    val pendingInserted get() = pendingBatches.flatMap { it.inserted }
}

/**
 * Pure-Kotlin strict-mode chronological timeline planner (zero date guessing).
 *
 * A screen message enters the official verified timeline ONLY if:
 *   1. It sits below a detected on-screen date divider pill (confirmed exact date), OR
 *   2. It connects via monotonic DP anchor stitching to an already-verified official message
 *      without crossing a date divider or an unmarked >= 60 min day-boundary timestamp wrap.
 *
 * A divider dates the run below it and strictly bounds the one above it. A run with no
 * reliable date remains pending, including through later page joins and app restarts.
 */
object TimelineOrderer {

    const val RANK_STEP = 1000.0
    private const val MIN_GAP = 1e-4

    /**
     * Mathematically safe "today live-bottom" anchor inference:
     * When the chatroom is at its live bottom (`isAtChatBottom == true`), no date divider is on
     * screen, the latest already-verified message in this chatroom is ALREADY dated `todayIso`
     * (confirmed) with a known `sentTimeMin`, and all on-screen timestamps are monotonically
     * non-decreasing within `[latestVerified.sentTimeMin .. nowTimeMin + 2]`, those messages can
     * ONLY belong to `todayIso` — even if tall stickers/photos pushed the previous message off-screen.
     */
    fun inferTodayLiveBottomDate(
        verified: List<ExistingTimelineNode>,
        screen: List<ScreenTimelineNode>,
        dateDividers: List<Pair<Int, String>>,
        isAtChatBottom: Boolean,
        todayIso: String,
        nowTimeMin: Int,
    ): String? {
        if (!isAtChatBottom || dateDividers.isNotEmpty() || screen.isEmpty()) return null
        val latest = verified.lastOrNull() ?: return null
        if (latest.sentDate != todayIso || !latest.dateConfirmed) return null
        val floorMin = latest.sentTimeMin ?: return null
        val screenTimes = screen.mapNotNull { it.sentTimeMin }
        if (screenTimes.isEmpty()) return null
        if (screenTimes.first() < floorMin) return null
        if (screenTimes.last() > nowTimeMin + 2) return null
        for (i in 1 until screenTimes.size) {
            if (screenTimes[i] < screenTimes[i - 1]) return null
        }
        return todayIso
    }

    private data class Overlap(
        val batchId: Long,
        val nodes: List<ExistingTimelineNode>,
        val anchors: List<Pair<Int, Int>>,
        val reliable: Boolean,
    ) {
        val beforeDate = nodes.mapNotNull { it.pendingBeforeDate }.minOrNull()

        fun join(day: String? = null) =
            PendingBatchJoin(batchId, anchors.associate { (si, ei) -> nodes[ei].id to si }, day)
    }

    fun planStrict(
        verified: List<ExistingTimelineNode>,
        pendingByBatch: Map<Long, List<ExistingTimelineNode>>,
        screen: List<ScreenTimelineNode>,
        dateDividers: List<Pair<Int, String>>, // (centerY, "YYYY-MM-DD")
        nextNewBatchId: Long,
        previousCenters: Map<Long, Int> = emptyMap(),
        trackedLinks: Map<Int, Long> = emptyMap(),
    ): StrictTimelinePlan {
        val dividers = dateDividers.sortedBy { it.first }.mapNotNull { (y, d) ->
            runCatching { LocalDate.parse(d) }.getOrNull()?.let { y to it }
        }
        val sDate = arrayOfNulls<LocalDate>(screen.size)
        val sConfirmed = BooleanArray(screen.size)
        val sTime = IntArray(screen.size) { screen[it].sentTimeMin?.takeIf { t -> t in 0..1439 } ?: -1 }
        // A missing clock must not hide a wrap. Borrow only a unique, informative match
        // for this boundary check; never copy its time onto an unmatched new message.
        val missing = screen.filter { it.sentTimeMin == null && informative(it.normalizedText) }
            .mapTo(hashSetOf()) { it.sourceHash }
        val history = verified.asSequence() + pendingByBatch.values.asSequence().flatten()
        val known = history.filter { it.sourceHash in missing }.groupBy { it.sourceHash }
        val baseMotion = trackFrame(previousCenters, history, screen)
        val motion = if (trackedLinks.isEmpty()) {
            baseMotion
        } else {
            FrameMotion(
                previousIds = baseMotion.previousIds + trackedLinks.values,
                links = baseMotion.links + trackedLinks,
            )
        }
        val boundaryTimes = IntArray(screen.size) { i ->
            screen[i].sentTimeMin ?: known[screen[i].sourceHash]?.singleOrNull()?.sentTimeMin ?: -1
        }
        val runs = mutableListOf<IntRange>()
        val runAt = IntArray(screen.size)
        val upperBounds = mutableListOf<String?>()
        val byDivider = screen.indices.groupBy { i -> dividers.indexOfLast { it.first < screen[i].centerY } }
        for ((divider, indices) in byDivider) {
            val parts = splitAtMidnight(indices.first()..indices.last()) { boundaryTimes[it] }
            for ((part, range) in parts.withIndex()) {
                val day = dividers.getOrNull(divider)?.second?.takeIf { part == 0 }
                for (i in range) {
                    runAt[i] = runs.size
                    sDate[i] = day
                    sConfirmed[i] = day != null
                }
                runs.add(range)
                upperBounds.add(dividers.getOrNull(divider + 1)?.second?.toString())
            }
        }

        var nextId = nextNewBatchId
        val moves = mutableMapOf<Long, Long>()
        val overlaps = List(runs.size) { mutableListOf<Overlap>() }
        for ((batchId, nodes) in pendingByBatch) {
            val anchors = findBestAnchors(nodes, screen, sDate, sConfirmed, pending = true, motion = motion)
            if (anchors.isEmpty()) continue

            // A divider missed on an earlier frame may now cut through an existing batch.
            // Rows not seen between the two bounding anchors must not follow either promotion.
            val cuts = sortedSetOf(0, nodes.size)
            splitAtMidnight(nodes.indices) { nodes[it].sentTimeMin ?: -1 }.forEach { cuts.add(it.first) }
            val (firstScreen, firstStored) = anchors.first()
            val anyReliableAnchor = anchors.any { (si, ei) ->
                isDateAnchor(screen[si], nodes[ei]) || motion.links[si] == nodes[ei].id
            } || anchors.count { (si, ei) ->
                screen[si].sourceHash == nodes[ei].sourceHash &&
                    screen[si].sentTimeMin != null &&
                    screen[si].sentTimeMin == nodes[ei].sentTimeMin &&
                    letterCount(screen[si].normalizedText) >= 2
            } >= 2
            if (sConfirmed[firstScreen] && anyReliableAnchor) {
                cuts.add(firstStored)
            }
            for ((left, right) in anchors.zipWithNext()) {
                if (runAt[left.first] != runAt[right.first]) {
                    cuts.add(left.second + 1)
                    cuts.add(right.second)
                }
            }
            for ((start, end) in cuts.zipWithNext()) {
                val id = if (start == 0) batchId else nextId++
                val part = nodes.subList(start, end)
                if (id != batchId) for (node in part) moves[node.id] = id
                val matches = anchors.filter { it.second in start until end }.map { (si, ei) -> si to ei - start }
                if (matches.isEmpty()) continue
                // Frame-to-frame motion tracking (`motion.links`) or >=2 distinct timed exact bubbles
                // proves physical continuity with the pending batch even when every bubble in the
                // overlap happens to be a short (<5 char) phrase like "안농" / "뭐행" / "비 시러".
                val trackedOverlap = matches.any { (si, ei) -> motion.links[si] == part[ei].id }
                val multiTimedExact = matches.count { (si, ei) ->
                    screen[si].sourceHash == part[ei].sourceHash &&
                        screen[si].sentTimeMin != null &&
                        screen[si].sentTimeMin == part[ei].sentTimeMin &&
                        letterCount(screen[si].normalizedText) >= 2
                } >= 2
                val reliable = matches.any { (si, ei) -> isDateAnchor(screen[si], part[ei]) } ||
                    trackedOverlap ||
                    multiTimedExact
                overlaps[runAt[matches.first().first]].add(Overlap(id, part, matches, reliable))
            }
        }

        val verifiedAnchors = mutableListOf<Pair<Int, Int>>()
        val promotions = mutableListOf<PendingBatchJoin>()
        val pending = mutableListOf<PendingBatchPlan>()
        for ((ri, range) in runs.withIndex()) {
            val touched = overlaps[ri].sortedByDescending { it.anchors.size }
            val reliable = touched.filter { it.reliable }
            // Weak overlap can align an undated page, but cannot bridge batches or decide a date.
            val joined = reliable.ifEmpty { touched.take(1) }
            val limit = (joined.mapNotNull { it.beforeDate } + listOfNotNull(upperBounds[ri])).minOrNull()
            val explicit = sDate[range.first]
            val anchors = findBestAnchors(
                verified, screen, sDate, sConfirmed, range = range, beforeDate = limit, motion = motion,
            )
            val anchoredDay = anchors.firstOrNull()?.let { (_, ei) -> verified[ei].sentDate }
            val date = explicit ?: anchoredDay?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
            val official = anchors.filter { (_, ei) -> date != null && verified[ei].sentDate == date.toString() }
            for (overlap in joined) {
                if (date != null && !overlap.reliable) continue
                for ((si, ei) in overlap.anchors) {
                    overlap.nodes[ei].sentTimeMin?.let { sTime[si] = it }
                }
            }
            for ((si, ei) in official) verified[ei].sentTimeMin?.let { sTime[si] = it }
            val target = joined.firstOrNull { date == null || it.reliable }
            if (official.isNotEmpty()) {
                reconcileClocks(range, screen, sTime, verified, official)
            } else {
                reconcileClocks(range, screen, sTime, target?.nodes.orEmpty(), target?.anchors.orEmpty())
            }
            if (date != null) {
                for (i in range) {
                    sDate[i] = date
                    sConfirmed[i] = true
                }
                verifiedAnchors += official
                for (overlap in reliable) {
                    val bound = overlap.beforeDate
                    if (bound == null || date.toString() < bound) {
                        promotions.add(overlap.join(date.toString()))
                    }
                }
                continue
            }

            val (matched, inserted, renumber) = placeIntoSequence(
                target?.nodes.orEmpty(), range.toList(), target?.anchors.orEmpty(),
                sDate, sConfirmed, sTime, useDateSlotWhenUnanchored = false,
            )
            pending.add(
                PendingBatchPlan(
                    target?.batchId ?: nextId++, limit, matched, inserted, renumber,
                    joined.drop(1).map { it.join() },
                )
            )
        }

        val (vMatched, vInserted, vRenumber) = placeIntoSequence(
            existing = verified,
            subsetIndices = screen.indices.filter { sConfirmed[it] },
            anchors = verifiedAnchors,
            sDate = sDate,
            sConfirmed = sConfirmed,
            sTime = sTime,
            useDateSlotWhenUnanchored = true,
        )

        return StrictTimelinePlan(vMatched, vInserted, vRenumber, promotions, pending, moves)
    }

    private fun splitAtMidnight(range: IntRange, minutes: (Int) -> Int): List<IntRange> {
        val runs = mutableListOf<IntRange>()
        var start = range.first
        var prev = -1
        for (i in range) {
            val curMin = minutes(i)
            if (curMin < 0) continue
            if (prev >= 0) {
                val prevMin = minutes(prev)
                val sameHourOnes = (prevMin / 60) % 10 == (curMin / 60) % 10
                val closeMinute = abs(prevMin % 60 - curMin % 60) <= 5
                val ocrHourTypo = sameHourOnes && closeMinute &&
                    (abs(prevMin - curMin) in 595..605 || abs(prevMin - curMin) in 1195..1205)
                // An isolated single-bubble OCR clock glitch returns to >= prevMin - 15 on a later bubble
                val returnsLater = !ocrHourTypo && isLikelyMidnightWrap(prevMin, curMin) &&
                    ((i + 1)..range.last).any { k ->
                        val km = minutes(k)
                        km >= 0 && km >= prevMin - 15
                    }
                if (ocrHourTypo || returnsLater) {
                    continue
                }
                if (isLikelyMidnightWrap(prevMin, curMin)) {
                    runs.add(start..prev)
                    if (i > prev + 1) runs.add(prev + 1 until i)
                    start = i
                }
            }
            prev = i
        }
        runs.add(start..range.last)
        return runs
    }

    private fun reconcileClocks(
        range: IntRange,
        screen: List<ScreenTimelineNode>,
        times: IntArray,
        stored: List<ExistingTimelineNode>,
        anchors: List<Pair<Int, Int>>,
    ) {
        fun neighbour(from: Int, step: Int): Int {
            var next = from + step
            while (next in stored.indices && stored[next].sentDate == stored[from].sentDate) {
                stored[next].sentTimeMin?.let { return it }
                next += step
            }
            return -1
        }

        // Include one known clock beyond each edge. Otherwise a rejected timestamp
        // can reappear as soon as one of its neighbours scrolls off screen.
        val window = IntArray(range.last - range.first + 3) { -1 }
        for (i in range) window[i - range.first + 1] = times[i]
        if (anchors.isNotEmpty()) {
            window[0] = neighbour(anchors.first().second, -1)
            window[window.lastIndex] = neighbour(anchors.last().second, 1)
        }
        val disputed = conflictingClocks(window)
        if (disputed.isEmpty()) return
        for (i in disputed) {
            if (i == 0 || i == window.lastIndex) continue
            val fresh = screen[range.first + i - 1].sentTimeMin
            window[i] = fresh?.takeIf { it in 0..1439 && it != window[i] } ?: -1
        }
        for (i in conflictingClocks(window)) window[i] = -1
        for (i in range) times[i] = window[i - range.first + 1]
    }

    /** Screen order wins. Reject the reading whose removal restores the tighter ordered interval. */
    private fun conflictingClocks(times: IntArray): Set<Int> {
        val seen = times.indices.filter { times[it] >= 0 }
        val conflicts = mutableSetOf<Int>()
        for (i in 1 until seen.size) {
            val a = seen[i - 1]
            val b = seen[i]
            if (times[a] <= times[b]) continue
            val left = seen.getOrNull(i - 2)?.let { times[b] - times[it] }?.takeIf { it >= 0 } ?: Int.MAX_VALUE
            val right = seen.getOrNull(i + 1)?.let { times[it] - times[a] }?.takeIf { it >= 0 } ?: Int.MAX_VALUE
            if (left <= right) conflicts.add(a)
            if (right <= left) conflicts.add(b)
        }
        return conflicts
    }

    /**
     * Computes exact contiguous insertion index inside `verified` (0..verified.size) when promoting
     * a batch with an explicit confirmed `targetDate` ("YYYY-MM-DD").
     * Uses robust median time + effective neighbor time across null gaps so bursts are never split.
     */
    fun findDateInsertionIndex(
        verified: List<ExistingTimelineNode>,
        targetDate: String,
        batchTimes: List<Int?>,
    ): Int {
        val td = runCatching { LocalDate.parse(targetDate) }.getOrNull() ?: return verified.size
        val batchMedMin = robustMedianTime(batchTimes)
        val effTimes = computeEffectiveTimes(verified)

        for (i in verified.indices) {
            val e = verified[i]
            val ed = e.sentDate?.let { runCatching { LocalDate.parse(it) }.getOrNull() } ?: continue
            if (ed.isAfter(td)) return i
            val et = effTimes[i]
            if (ed.isEqual(td) && batchMedMin != null && et != null && et > batchMedMin) {
                return i
            }
        }
        return verified.size
    }

    /**
     * Enforces strict chronological order `(sentDate ASC, clusterMedianTime ASC)` across all verified
     * messages while preserving exact bubble-to-bubble screen order within each contiguous burst.
     *
     * Splits verified messages into contiguous same-date bursts (breaking a burst when timestamps
     * jump backwards by >= 30 min without being a 1-digit OCR misread, or jump forwards by >= 60 min),
     * computes each burst's robust median timestamp, and stable-sorts bursts chronologically.
     */
    fun sortVerifiedChronologically(verified: List<ExistingTimelineNode>): List<Long> {
        if (verified.size < 2) return verified.map { it.id }

        data class Burst(
            val date: LocalDate?,
            val medianTime: Int?,
            val originalOrder: Int,
            val nodes: MutableList<ExistingTimelineNode>,
        )

        val bursts = mutableListOf<Burst>()
        var curNodes = mutableListOf<ExistingTimelineNode>()
        var curDate: LocalDate? = null
        var lastGoodTime: Int? = null

        fun flushBurst() {
            if (curNodes.isEmpty()) return
            bursts.add(
                Burst(
                    date = curDate,
                    medianTime = robustMedianTime(curNodes.map { it.sentTimeMin }),
                    originalOrder = bursts.size,
                    nodes = curNodes,
                )
            )
            curNodes = mutableListOf()
            lastGoodTime = null
        }

        for (idx in verified.indices) {
            val m = verified[idx]
            val md = m.sentDate?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
            if (curNodes.isEmpty()) {
                curDate = md
                curNodes.add(m)
                if (m.sentTimeMin != null) lastGoodTime = m.sentTimeMin
                continue
            }
            val dateChanged = md != curDate
            val mt = m.sentTimeMin
            val prevT = lastGoodTime
            var timeBreak = false
            if (!dateChanged && mt != null && prevT != null) {
                val isOcrHourTypo = isLikelyOcrHourDigitTypo(prevT, mt)
                if (!isOcrHourTypo) {
                    if (prevT - mt >= 30) {
                        // Timestamps went backwards (e.g. 21:58 -> 02:13) -> separate burst!
                        timeBreak = true
                    } else if (mt - prevT >= 60) {
                        // Distinct later time-of-day burst (e.g. 09:00 -> 14:30)
                        timeBreak = true
                    }
                }
            }
            if (dateChanged || timeBreak) {
                flushBurst()
                curDate = md
            }
            curNodes.add(m)
            if (mt != null && (lastGoodTime == null || !isLikelyOcrHourDigitTypo(lastGoodTime!!, mt))) {
                lastGoodTime = mt
            }
        }
        flushBurst()

        if (bursts.size <= 1) return verified.map { it.id }

        bursts.sortWith(
            compareBy<Burst>(
                { it.date ?: LocalDate.MAX },
                { it.medianTime ?: Int.MAX_VALUE },
                { it.originalOrder },
            )
        )
        return bursts.flatMap { b -> b.nodes.map { it.id } }
    }

    internal fun robustMedianTime(times: List<Int?>): Int? {
        val valid = times.filterNotNull().sorted()
        if (valid.isEmpty()) return null
        return valid[valid.size / 2]
    }

    private fun computeEffectiveTimes(nodes: List<ExistingTimelineNode>): Array<Int?> {
        val eff = Array<Int?>(nodes.size) { nodes[it].sentTimeMin }
        // Forward fill across null timestamps within the same date
        for (i in 1 until nodes.size) {
            if (eff[i] == null && nodes[i].sentDate == nodes[i - 1].sentDate) {
                eff[i] = eff[i - 1]
            }
        }
        // Backward fill leading nulls within the same date (e.g. [null, 09:00] -> [09:00, 09:00])
        for (i in nodes.size - 2 downTo 0) {
            if (eff[i] == null && nodes[i].sentDate == nodes[i + 1].sentDate) {
                eff[i] = eff[i + 1]
            }
        }
        return eff
    }

    /** True if two timestamps differ by exactly ±10 hours with nearly identical minutes (e.g. OCR `14:29` -> `04:29`). */
    private fun isLikelyOcrHourDigitTypo(t1: Int, t2: Int): Boolean {
        val diff = abs(t1 - t2)
        return diff in 598..602 || diff in 1198..1202
    }

    data class BatchPromotionResult(
        val duplicateBatchIds: List<Long>,
        val orderedIds: List<Long>,
    )

    /**
     * For automatic joins, retain the one-to-one IDs observed on the bridging frame.
     * Only manual assignment lacks that frame and needs a fresh search by date.
     */
    fun planBatchPromotion(
        verified: List<ExistingTimelineNode>,
        batch: List<ExistingTimelineNode>,
        targetDate: String?,
        linkedIds: Map<Long, Long>? = null,
    ): BatchPromotionResult {
        if (batch.isEmpty()) return BatchPromotionResult(emptyList(), verified.map { it.id })
        val anchors = if (linkedIds != null) {
            val position = verified.withIndex().associate { it.value.id to it.index }
            val pairs = batch.mapIndexedNotNull { bi, m -> linkedIds[m.id]?.let { bi to position.getValue(it) } }
            require(pairs.isNotEmpty() && pairs.size == linkedIds.size && pairs.zipWithNext().all { (a, b) -> a.second < b.second })
            require(pairs.all { (_, ei) -> verified[ei].sentDate == targetDate })
            require(targetDate == null || batch.all { it.pendingBeforeDate == null || targetDate < it.pendingBeforeDate })
            pairs
        } else {
            val td = LocalDate.parse(requireNotNull(targetDate))
            val batchAsScreen = batch.mapIndexed { idx, m ->
                ScreenTimelineNode(idx, m.sourceHash, m.normalizedText, m.replyToText, idx * 100, m.sentTimeMin)
            }
            findBestAnchors(verified, batchAsScreen, Array(batch.size) { td }, BooleanArray(batch.size) { true })
        }

        val dupIds = mutableListOf<Long>()
        val result = verified.map { it.id }.toMutableList()
        if (anchors.isNotEmpty()) {
            // Track current index of each verified node in `result`
            val idToPos = { id: Long -> result.indexOf(id) }
            val matchedBatch = anchors.map { it.first }.toHashSet()
            for ((bi, _) in anchors) dupIds.add(batch[bi].id)

            // Leading run before first anchor
            val firstA = anchors.first()
            if (firstA.first > 0) {
                val pos = idToPos(verified[firstA.second].id).coerceAtLeast(0)
                val toAdd = (0 until firstA.first).map { batch[it].id }
                result.addAll(pos, toAdd)
            }
            // Internal runs between consecutive anchors
            for (ai in 0 until anchors.size - 1) {
                val aL = anchors[ai]; val aR = anchors[ai + 1]
                if (aR.first - aL.first > 1) {
                    val pos = (idToPos(verified[aL.second].id) + 1).coerceIn(0, result.size)
                    val toAdd = ((aL.first + 1) until aR.first).map { batch[it].id }
                    result.addAll(pos, toAdd)
                }
            }
            // Trailing run after last anchor
            val lastA = anchors.last()
            if (lastA.first < batch.lastIndex) {
                val pos = (idToPos(verified[lastA.second].id) + 1).coerceIn(0, result.size)
                val toAdd = ((lastA.first + 1) until batch.size).filter { it !in matchedBatch }.map { batch[it].id }
                result.addAll(pos, toAdd)
            }
        } else {
            // Same text and minute are not a message ID. Without overlap, preserve every occurrence.
            val idx = findDateInsertionIndex(verified, requireNotNull(targetDate), batch.map { it.sentTimeMin })
            result.addAll(idx, batch.map { it.id })
        }
        return BatchPromotionResult(dupIds, result)
    }

    private fun placeIntoSequence(
        existing: List<ExistingTimelineNode>,
        subsetIndices: List<Int>,
        anchors: List<Pair<Int, Int>>,
        sDate: Array<LocalDate?>,
        sConfirmed: BooleanArray,
        sTime: IntArray,
        useDateSlotWhenUnanchored: Boolean,
    ): Triple<List<MatchedNodeUpdate>, List<NewNodePlacement>, Boolean> {
        if (subsetIndices.isEmpty()) return Triple(emptyList(), emptyList(), false)
        val subsetSet = subsetIndices.toHashSet()
        val subAnchors = anchors.filter { it.first in subsetSet }.sortedBy { it.first }
        val anchorByScreen = subAnchors.associateBy { it.first }
        val posInSubset = subsetIndices.withIndex().associate { it.value to it.index }

        val rankByScreen = hashMapOf<Int, Double>()
        var needsRenumber = false

        fun placeRun(run: List<Int>, leftRank: Double?, rightRank: Double?) {
            val k = run.size
            if (k == 0) return
            when {
                leftRank == null && rightRank == null ->
                    for (j in 0 until k) rankByScreen[run[j]] = (j + 1) * RANK_STEP
                leftRank == null && rightRank != null ->
                    for (j in 0 until k) rankByScreen[run[j]] = rightRank - (k - j) * RANK_STEP
                leftRank != null && rightRank == null ->
                    for (j in 0 until k) rankByScreen[run[j]] = leftRank + (j + 1) * RANK_STEP
                leftRank != null && rightRank != null -> {
                    val step = (rightRank - leftRank) / (k + 1)
                    if (step < MIN_GAP) needsRenumber = true
                    for (j in 0 until k) rankByScreen[run[j]] = leftRank + step * (j + 1)
                }
            }
        }

        val insertedVirtual by lazy { existing.map { it.orderRank to it }.toMutableList() }
        fun placeByDateSlot(indices: List<Int>) {
            var cur = 0
            while (cur < indices.size) {
                val d = sDate[indices[cur]]
                var end = cur + 1
                while (end < indices.size && sDate[indices[end]] == d) end++
                val group = indices.subList(cur, end)
                val insertIdx = if (d != null) {
                    findDateInsertionIndex(
                        insertedVirtual.map { it.second },
                        d.toString(),
                        group.map { sTime[it].takeIf { t -> t >= 0 } },
                    )
                } else {
                    insertedVirtual.size
                }
                val leftRank = insertedVirtual.getOrNull(insertIdx - 1)?.first
                val rightRank = insertedVirtual.getOrNull(insertIdx)?.first
                placeRun(group, leftRank, rightRank)
                val lastPlaced = rankByScreen[group.last()] ?: 0.0
                insertedVirtual.add(
                    insertIdx,
                    lastPlaced to ExistingTimelineNode(-1L, "", "", "", lastPlaced, d?.toString(), true, group.mapNotNull { sTime[it].takeIf { t -> t >= 0 } }.lastOrNull()),
                )
                cur = end
            }
        }

        if (subAnchors.isNotEmpty()) {
            val firstPos = posInSubset[subAnchors.first().first]!!
            if (firstPos > 0) {
                val run = subsetIndices.subList(0, firstPos)
                val anchorDate = existing[subAnchors.first().second].sentDate
                val (crossDate, sameDate) = if (useDateSlotWhenUnanchored && anchorDate != null) {
                    run.partition { si -> sDate[si]?.toString()?.let { it != anchorDate } == true }
                } else {
                    emptyList<Int>() to run
                }
                if (crossDate.isNotEmpty()) placeByDateSlot(crossDate)
                if (sameDate.isNotEmpty()) {
                    val prevEx = existing.getOrNull(subAnchors.first().second - 1)
                    placeRun(sameDate, prevEx?.orderRank, existing[subAnchors.first().second].orderRank)
                }
            }
            for (ai in 0 until subAnchors.size - 1) {
                val aL = subAnchors[ai]
                val aR = subAnchors[ai + 1]
                val pL = posInSubset[aL.first]!!
                val pR = posInSubset[aR.first]!!
                if (pR - pL > 1) {
                    val run = subsetIndices.subList(pL + 1, pR)
                    val leftDate = existing[aL.second].sentDate
                    val rightDate = existing[aR.second].sentDate
                    if (useDateSlotWhenUnanchored && leftDate != null && rightDate != null && leftDate != rightDate) {
                        placeByDateSlot(run)
                    } else {
                        val leftRank = existing[aL.second].orderRank
                        val rightRank = if (aR.second == aL.second + 1) existing[aR.second].orderRank
                        else existing[aL.second + 1].orderRank
                        placeRun(run, leftRank, rightRank)
                    }
                }
            }
            val lastPos = posInSubset[subAnchors.last().first]!!
            if (lastPos < subsetIndices.lastIndex) {
                val run = subsetIndices.subList(lastPos + 1, subsetIndices.size)
                val anchorDate = existing[subAnchors.last().second].sentDate
                val (crossDate, sameDate) = if (useDateSlotWhenUnanchored && anchorDate != null) {
                    run.partition { si -> sDate[si]?.toString()?.let { it != anchorDate } == true }
                } else {
                    emptyList<Int>() to run
                }
                if (sameDate.isNotEmpty()) {
                    val nextEx = existing.getOrNull(subAnchors.last().second + 1)
                    placeRun(sameDate, existing[subAnchors.last().second].orderRank, nextEx?.orderRank)
                }
                if (crossDate.isNotEmpty()) placeByDateSlot(crossDate)
            }
        } else if (existing.isEmpty() || !useDateSlotWhenUnanchored) {
            val tail = existing.lastOrNull()?.orderRank
            placeRun(subsetIndices, tail, null)
        } else {
            // Every unanchored verified subset carries an exact divider-confirmed date; group by date if >1 divider on screen
            placeByDateSlot(subsetIndices)
        }

        val matched = subAnchors.map { (si, ei) ->
            val ex = existing[ei]
            val newDate = sDate[si]?.toString()
            val newConf = sConfirmed[si]
            val keepDate: String?
            val keepConf: Boolean
            if (newDate != null && (ex.sentDate == null || (newConf && !ex.dateConfirmed))) {
                keepDate = newDate; keepConf = newConf
            } else {
                keepDate = ex.sentDate; keepConf = ex.dateConfirmed
            }
            val keepTime = sTime[si].takeIf { it >= 0 }
            val changed = keepDate != ex.sentDate || keepConf != ex.dateConfirmed || keepTime != ex.sentTimeMin
            MatchedNodeUpdate(si, ex.id, keepDate, keepConf, keepTime, changed)
        }

        val inserted = subsetIndices.filter { it !in anchorByScreen }.map { si ->
            NewNodePlacement(
                screenIndex = si,
                orderRank = rankByScreen[si] ?: RANK_STEP,
                sentDate = sDate[si]?.toString(),
                dateConfirmed = sConfirmed[si],
                sentTimeMin = sTime[si].takeIf { it >= 0 },
            )
        }
        return Triple(matched, inserted, needsRenumber)
    }

    private data class FrameMotion(val previousIds: Set<Long>, val links: Map<Int, Long>)

    /** Find one common vertical displacement, not the nearest occurrence of each string. */
    private fun trackFrame(
        centers: Map<Long, Int>,
        history: Sequence<ExistingTimelineNode>,
        screen: List<ScreenTimelineNode>,
    ): FrameMotion {
        val none = FrameMotion(centers.keys, emptyMap())
        if (centers.isEmpty() || screen.isEmpty()) return none
        val previous = history.filter { it.id in centers }.toList()
        val gap = screen.zipWithNext { a, b -> b.centerY - a.centerY }.minOrNull() ?: 0
        val tolerance = (gap / 6).coerceIn(4, 22)
        data class Hit(val si: Int, val id: Long, val dy: Int, val exact: Boolean)
        val hits = mutableListOf<Hit>()
        for ((si, s) in screen.withIndex()) {
            val core = hangulCore(s.normalizedText)
            val sBi = bigrams(core)
            for (e in previous) {
                if (!compatibleReply(s, e)) continue
                val other = hangulCore(e.normalizedText)
                val exact = s.sourceHash == e.sourceHash || (core.isNotEmpty() && core == other)
                val near = !exact && (
                    (min(core.length, other.length) >= 2 && ArtistNormalizer.levenshteinAtMostOne(core, other)) ||
                        (min(core.length, other.length) >= 5 && fuzzyCoreSimilarity(core, sBi, other, bigrams(other)) >= 0.72)
                    )
                if (!exact && !near) continue
                hits.add(Hit(si, e.id, s.centerY - centers.getValue(e.id), exact))
            }
        }
        val votes = hits.filter { it.exact }
        val shifts = votes.map { it.dy }.distinct().associateWith { dy -> votes.count { abs(it.dy - dy) <= tolerance } }
        val best = shifts.maxByOrNull { it.value } ?: return none
        if (best.value == 1) {
            val edge = votes.singleOrNull() ?: return none
            val bubble = screen[edge.si]
            val stationary = centers.size == 1 && screen.size == 1 && abs(edge.dy) <= tolerance
            val crossedEdge = if (edge.dy > 0) {
                centers[edge.id] == centers.values.minOrNull() && edge.si >= screen.lastIndex - 1
            } else {
                centers[edge.id] == centers.values.maxOrNull() && edge.si <= 1
            }
            // A unique short phrase can maintain an edge-to-edge pending overlap, not date it.
            if (!stationary && (!crossedEdge || letterCount(bubble.normalizedText) < 3)) return none
            val oldTime = previous.first { it.id == edge.id }.sentTimeMin
            if (oldTime != null && bubble.sentTimeMin != null && oldTime != bubble.sentTimeMin) return none
            return FrameMotion(centers.keys, mapOf(edge.si to edge.id))
        }
        if (shifts.any { (dy, n) -> n == best.value && abs(dy - best.key) > tolerance }) return none
        val aligned = hits.filter {
            // Clipping moves the centre at the top/bottom, but cannot justify a looser text match.
            val edge = it.exact && (it.si == 0 || it.si == screen.lastIndex)
            abs(it.dy - best.key) <= if (edge) 2 * tolerance else tolerance
        }
        if (aligned.distinctBy { it.si }.size != aligned.size || aligned.distinctBy { it.id }.size != aligned.size) return none
        return FrameMotion(centers.keys, aligned.associate { it.si to it.id })
    }

    private fun compatibleReply(s: ScreenTimelineNode, e: ExistingTimelineNode): Boolean =
        s.sourceHash == e.sourceHash || s.replyToText.isBlank() || e.replyToText.isBlank() ||
            s.replyToText == e.replyToText.substringBefore("（").trim()

    private fun findBestAnchors(
        existing: List<ExistingTimelineNode>,
        screen: List<ScreenTimelineNode>,
        sDate: Array<LocalDate?>,
        sConfirmed: BooleanArray,
        pending: Boolean = false,
        range: IntRange = screen.indices,
        beforeDate: String? = null,
        motion: FrameMotion = FrameMotion(emptySet(), emptyMap()),
    ): List<Pair<Int, Int>> {
        if (existing.isEmpty() || screen.isEmpty()) return emptyList()
        val existingCores = Array(existing.size) { hangulCore(existing[it].normalizedText) }
        val existingBigrams = Array(existing.size) { bigrams(existingCores[it]) }

        data class Cand(val si: Int, val ei: Int, val baseScore: Double)
        fun compatibleDate(si: Int, e: ExistingTimelineNode): Boolean {
            if (beforeDate != null && e.sentDate != null && e.sentDate >= beforeDate) return false
            val day = sDate[si]?.toString()
            if (day != null && e.pendingBeforeDate != null && day >= e.pendingBeforeDate) return false
            return !sConfirmed[si] || !e.dateConfirmed || day == null || e.sentDate == null || day == e.sentDate
        }
        val linkedExistingIds = if (motion.links.isEmpty()) emptySet() else motion.links.values.toHashSet()
        val cands = mutableListOf<Cand>()
        for (si in range) {
            val s = screen[si]
            val core = hangulCore(s.normalizedText)
            val bi = bigrams(core)
            val short = !informative(s.normalizedText) && !informative(s.replyToText)
            for ((ei, e) in existing.withIndex()) {
                if (!compatibleDate(si, e) || !compatibleReply(s, e)) continue
                val tracked = motion.links[si] == e.id
                if (!tracked && motion.links.isNotEmpty()) {
                    if (si in motion.links || e.id in linkedExistingIds) continue
                    // Only block an unclaimed previous-frame row if this is an untimed short reaction
                    // (e.g. a newly scrolled-in "ㅋㅋㅋ" must not steal an off-screen "ㅋㅋㅋ").
                    // Informative or timed bubbles that missed tracker tolerance due to slight Y-jitter
                    // must still match their own existing row instead of duplicating!
                    if (e.id in motion.previousIds && short && (s.sentTimeMin == null || s.sentTimeMin != e.sentTimeMin)) continue
                }
                val exact = s.sourceHash == e.sourceHash
                val st = s.sentTimeMin
                val et = e.sentTimeMin
                if (!tracked && st != null && et != null && st != et) {
                    if (short || (abs(st - et) > 30 && !isLikelyOcrHourDigitTypo(st, et))) continue
                }
                var score = when {
                    tracked -> 12.0
                    exact -> if (short) 1.5 else 3.0
                    core.length >= 5 && existingCores[ei].length >= 5 ->
                        2.6 * fuzzyCoreSimilarity(core, bi, existingCores[ei], existingBigrams[ei])
                    else -> 0.0
                }
                if (score == 0.0) continue
                if (st != null && st == et) score += 3.5
                if (s.replyToText.isNotEmpty() && s.replyToText == e.replyToText) score += 2.0
                cands.add(Cand(si, ei, score))
            }
        }
        if (cands.isEmpty()) return emptyList()

        // An arbitrary DP tie-break between days must never become a date decision.
        // Only a distinctive observation that points to one confirmed day gets a vote.
        if (!pending && sDate[range.first] == null) {
            val day = cands.filter { c ->
                existing[c.ei].dateConfirmed && isDateAnchor(screen[c.si], existing[c.ei])
            }.groupBy { it.si }.values.mapNotNull { choices ->
                choices.mapNotNull { existing[it.ei].sentDate }.distinct().singleOrNull()
            }.distinct().singleOrNull() ?: return emptyList()
            cands.removeAll { !existing[it.ei].dateConfirmed || existing[it.ei].sentDate != day }
        }

        val dp = DoubleArray(cands.size)
        val parent = IntArray(cands.size) { -1 }
        var bestIdx = 0
        for (i in cands.indices) {
            dp[i] = cands[i].baseScore
            for (j in 0 until i) {
                if (cands[j].si < cands[i].si && cands[j].ei < cands[i].ei) {
                    val ds = cands[i].si - cands[j].si
                    val de = cands[i].ei - cands[j].ei
                    val maxDe = if (pending) ds * 2 + 4 else ds + 2
                    if (de > maxDe && !(cands[j].si in motion.links && cands[i].si in motion.links)) continue
                    val bonus = when {
                        ds == 1 && de == 1 -> 6.0
                        ds == de && ds <= 3 -> 3.0
                        de <= 4 -> 1.0
                        else -> 0.0
                    }
                    val v = dp[j] + cands[i].baseScore + bonus
                    if (v > dp[i]) {
                        dp[i] = v
                        parent[i] = j
                    }
                }
            }
            if (dp[i] > dp[bestIdx]) bestIdx = i
        }

        val chain = mutableListOf<Pair<Int, Int>>()
        var cur = bestIdx
        while (cur >= 0) {
            chain.add(cands[cur].si to cands[cur].ei)
            cur = parent[cur]
        }
        chain.reverse()

        // A high alignment score is not date evidence: even consecutive reactions can recur on another day.
        // However, when the date is ALREADY confirmed by an on-screen divider (`!pending && sConfirmed`),
        // matching real-word short bubbles (letterCount >= 2) with exact text + timestamp on that same
        // confirmed day is deduplication, not a date decision.
        if (chain.none { (si, ei) -> isDateAnchor(screen[si], existing[ei]) }) {
            val tracked = chain.any { (si, ei) -> motion.links[si] == existing[ei].id }
            val confirmedSameDayExact = !pending && sConfirmed[chain.first().first] && chain.any { (si, ei) ->
                screen[si].sourceHash == existing[ei].sourceHash &&
                    screen[si].sentTimeMin != null &&
                    screen[si].sentTimeMin == existing[ei].sentTimeMin &&
                    letterCount(screen[si].normalizedText) >= 2
            }
            if (!pending && !((tracked || confirmedSameDayExact) && sConfirmed[chain.first().first])) return emptyList()
            if (pending && !tracked) return emptyList()
        }
        return chain
    }

    private fun letterCount(text: String): Int =
        text.count { it.isLetter() && it !in '\u3130'..'\u318F' && it !in '\u1100'..'\u11FF' }

    internal fun informative(text: String): Boolean = letterCount(text) >= 5

    private fun isDateAnchor(s: ScreenTimelineNode, e: ExistingTimelineNode): Boolean {
        if (s.sourceHash == e.sourceHash) return informative(s.normalizedText) || informative(s.replyToText)
        if (!informative(s.normalizedText) || !informative(e.normalizedText)) return false
        val core = hangulCore(s.normalizedText)
        val eCore = hangulCore(e.normalizedText)
        if (core.length >= 5 && core == eCore) return true
        return min(core.length, eCore.length) >= 6 &&
            fuzzyCoreSimilarity(core, bigrams(core), eCore, bigrams(eCore)) >= 0.84
    }

    /**
     * Returns true only for a genuine unmarked late-night -> next-day wrap (e.g. 23:55 -> 00:05 or 23:59 -> 14:00),
     * preventing daytime 1-digit OCR timestamp misreads (e.g. 14:28 -> 04:29 or 11:16 -> 01:16) from severing same-day inheritance.
     */
    private fun isLikelyMidnightWrap(upperTimeMin: Int, lowerTimeMin: Int): Boolean =
        upperTimeMin >= 20 * 60 && lowerTimeMin <= 18 * 60 && (upperTimeMin - lowerTimeMin) >= 60

    /** Extracts a punctuation/space/noise-free Korean+digit core for fuzzy OCR anchor matching. */
    internal fun hangulCore(text: String): String {
        if (text.isEmpty()) return ""
        val sb = StringBuilder(text.length)
        var lastCh = '\u0000'
        var run = 0
        for (ch in text) {
            val keep = ch in '\uAC00'..'\uD7A3' || ch in '\u3131'..'\u3163' || ch in '0'..'9'
            if (!keep) continue
            // Collapse long laughter/crying runs (`ㅋㅋㅋㅋㅋㅋㅋ` -> `ㅋㅋㅋ`) so length jitter doesn't break matching
            if (ch == lastCh && (ch == 'ㅋ' || ch == 'ㅎ' || ch == 'ㅠ' || ch == 'ㅜ')) {
                run++
                if (run > 3) continue
            } else {
                lastCh = ch
                run = 1
            }
            sb.append(ch)
        }
        return sb.toString()
    }

    private fun bigrams(s: String): Map<String, Int> {
        if (s.length < 2) return emptyMap()
        val m = hashMapOf<String, Int>()
        for (i in 0 until s.length - 1) {
            val bg = s.substring(i, i + 2)
            m[bg] = (m[bg] ?: 0) + 1
        }
        return m
    }

    private fun fuzzyCoreSimilarity(
        a: String,
        aBi: Map<String, Int>,
        b: String,
        bBi: Map<String, Int>,
    ): Double {
        if (a == b) return 1.0
        val minLen = min(a.length, b.length)
        val maxLen = max(a.length, b.length)
        if (minLen < 5 || maxLen > minLen * 1.75) return 0.0
        if (aBi.isEmpty() || bBi.isEmpty()) return 0.0

        var common = 0
        var totalA = 0
        for ((k, va) in aBi) {
            totalA += va
            val vb = bBi[k]
            if (vb != null) common += min(va, vb)
        }
        var totalB = 0
        for (vb in bBi.values) totalB += vb
        val dice = (2.0 * common) / (totalA + totalB)
        if (dice >= 0.72) return dice

        // Containment check for residual OCR tail noise (e.g. one frame had 2–3 extra chars at the end)
        val minTotal = min(totalA, totalB)
        if (minLen >= 6 && minTotal > 0) {
            val containment = common.toDouble() / minTotal
            if (containment >= 0.85 && maxLen <= minLen * 1.65) {
                return containment * 0.9
            }
        }
        return 0.0
    }

    /**
     * Identifies redundant/identical duplicate message IDs within a chronologically ordered list
     * (verified chatroom history or a single pending batch). Keeps the highest-quality copy
     * (translated > has timestamp > has reply context > cleaner OCR text) while preserving
     * short reactions, different replies, and messages captured together.
     */
    fun findDuplicateMessageIds(
        nodes: List<DedupeCandidate>,
        windowSize: Int = 24,
    ): List<Long> {
        if (nodes.size < 2) return emptyList()

        data class Prepared(
            val node: DedupeCandidate,
            val core: String,
            val bi: Map<String, Int>,
            val quality: Int,
        )

        fun qualityOf(n: DedupeCandidate): Int {
            var q = 0
            if (n.translation.isNotBlank()) q += 100
            if (n.sentTimeMin != null) q += 20
            if (n.replyToText.isNotBlank()) q += 15
            if (n.dateConfirmed) q += 10
            return q
        }

        val kept = mutableListOf<Prepared>()
        val toDelete = mutableListOf<Long>()

        for (n in nodes) {
            val core = hangulCore(n.normalizedText.ifBlank { n.sourceText })
            val prep = Prepared(n, core, bigrams(core), qualityOf(n))
            val isInformative = informative(n.normalizedText)

            var dupIdx = -1
            val effectiveWindow = if (isInformative) windowSize else min(windowSize, 16)
            val start = max(0, kept.size - effectiveWindow)
            for (k in kept.size - 1 downTo start) {
                val prev = kept[k]
                if (prev.node.sentDate != n.sentDate) continue
                // Never merge two bubbles captured in the exact same frame (legitimate repeated messages)
                if (n.createdAtMs != null && n.createdAtMs == prev.node.createdAtMs) continue
                if (n.replyToText.substringBefore("（") != prev.node.replyToText.substringBefore("（")) continue
                val t1 = prev.node.sentTimeMin
                val t2 = n.sentTimeMin
                if (t1 != null && t2 != null && t1 != t2) continue

                val exactHash = prev.node.sourceHash.isNotEmpty() && prev.node.sourceHash == n.sourceHash
                val exactCore = core.length >= 2 && core == prev.core
                if (!isInformative || !informative(prev.node.normalizedText)) {
                    // Never dedupe pure jamo / 1-letter reactions ("ㅋㅋㅋ", "ㅎㅎ", "ㅠㅠ", "오").
                    // For short real words (2..4 Hangul syllables, e.g. "안농", "웅웅", "잘자"),
                    // only collapse cross-frame duplicates (both timestamps known & different frames)
                    // with exact text/hash and compatible sentTimeMin.
                    val hasRealWord = letterCount(n.normalizedText) >= 2 && letterCount(prev.node.normalizedText) >= 2
                    val distinctFrames = n.createdAtMs != null && prev.node.createdAtMs != null && n.createdAtMs != prev.node.createdAtMs
                    if (hasRealWord && distinctFrames && (exactHash || exactCore) && (t1 != null || t2 != null)) {
                        dupIdx = k
                        break
                    }
                    continue
                }

                val fuzzyCore = !exactHash && !exactCore && core.length >= 6 && prev.core.length >= 6 &&
                    fuzzyCoreSimilarity(core, prep.bi, prev.core, prev.bi) >= 0.82

                if (exactHash || exactCore || fuzzyCore) {
                    dupIdx = k
                    break
                }
            }

            if (dupIdx < 0) {
                kept.add(prep)
            } else {
                val existing = kept[dupIdx]
                val curBetter = when {
                    prep.quality != existing.quality -> prep.quality > existing.quality
                    // Same quality: prefer cleaner (shorter) OCR text when cores match
                    prep.node.sourceText.length != existing.node.sourceText.length ->
                        prep.node.sourceText.length < existing.node.sourceText.length
                    else -> false
                }
                if (curBetter) {
                    toDelete.add(existing.node.id)
                    kept[dupIdx] = prep
                } else {
                    toDelete.add(prep.node.id)
                }
            }
        }
        return toDelete
    }
}
