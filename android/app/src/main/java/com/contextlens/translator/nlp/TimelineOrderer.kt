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

data class PendingBatchPromotion(
    val batchId: Long,
    val resolvedDate: String,
    val mergedIntoVerified: Boolean = true,
)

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
)

data class StrictTimelinePlan(
    /** Verified screen nodes matched to existing official messages (may enrich missing date/time). */
    val verifiedMatched: List<MatchedNodeUpdate>,
    /** New screen nodes verified by a date divider or verified anchor (go to official chatroom). */
    val verifiedInserted: List<NewNodePlacement>,
    val verifiedNeedsRenumber: Boolean,
    /** Existing pending batches that just touched a verified screen node/divider -> auto-heal into official! */
    val batchesToPromote: List<PendingBatchPromotion>,
    /** Unverified screen nodes stitched into an existing or newly created pending batch (null if none). */
    val targetPendingBatchId: Long?,
    /** If two pending batches were bridged by this screen, merge these secondary batch IDs into targetPendingBatchId. */
    val pendingBatchesToMerge: List<Long>,
    val pendingMatched: List<MatchedNodeUpdate>,
    val pendingInserted: List<NewNodePlacement>,
    val pendingNeedsRenumber: Boolean,
)

/**
 * Pure-Kotlin strict-mode chronological timeline planner (zero date guessing).
 *
 * A screen message enters the official verified timeline ONLY if:
 *   1. It sits below a detected on-screen date divider pill (confirmed exact date), OR
 *   2. It connects via monotonic DP anchor stitching to an already-verified official message
 *      without crossing a date divider or an unmarked >= 60 min day-boundary timestamp wrap.
 *
 * Otherwise, it stays isolated inside a contiguous `pendingBatchId` (never polluting the official
 * timeline). As the user keeps scrolling, overlapping pending pages stitch into the same batch;
 * the moment any page in that batch hits a date divider or verified anchor, the entire batch is
 * flagged in `batchesToPromote` for automatic promotion (auto-heal) into the official chatroom.
 */
object TimelineOrderer {

    const val RANK_STEP = 1000.0
    private const val MIN_GAP = 1e-4

    fun planStrict(
        verified: List<ExistingTimelineNode>,
        pendingByBatch: Map<Long, List<ExistingTimelineNode>>,
        screen: List<ScreenTimelineNode>,
        dateDividers: List<Pair<Int, String>>, // (centerY, "YYYY-MM-DD")
        nextNewBatchId: Long,
    ): StrictTimelinePlan {
        if (screen.isEmpty()) {
            return StrictTimelinePlan(emptyList(), emptyList(), false, emptyList(), null, emptyList(), emptyList(), emptyList(), false)
        }

        val sortedDividers = dateDividers.sortedBy { it.first }
        val dividerDates = sortedDividers.mapNotNull { (y, d) ->
            runCatching { LocalDate.parse(d) }.getOrNull()?.let { y to it }
        }

        val isVerified = BooleanArray(screen.size)
        val sDate = arrayOfNulls<LocalDate>(screen.size)
        val sConfirmed = BooleanArray(screen.size)
        val sTime = IntArray(screen.size) { screen[it].sentTimeMin ?: -1 }

        fun hasDividerBetween(iA: Int, iB: Int): Boolean {
            val yLo = min(screen[iA].centerY, screen[iB].centerY)
            val yHi = max(screen[iA].centerY, screen[iB].centerY)
            return dividerDates.any { (dy, _) -> dy in yLo..yHi }
        }

        // 1. Apply exact confirmed dates from on-screen date dividers (strictly below each divider)
        for (i in screen.indices) {
            val cy = screen[i].centerY
            var active: LocalDate? = null
            for ((dy, d) in dividerDates) {
                if (dy < cy) active = d else break
            }
            if (active != null) {
                isVerified[i] = true
                sDate[i] = active
                sConfirmed[i] = true
            }
        }

        // 2. Match screen nodes against already-verified official history (strict monotonic DP)
        val verifiedAnchors = findBestAnchors(verified, screen, sDate, sConfirmed)
        for ((si, ei) in verifiedAnchors) {
            val ex = verified[ei]
            isVerified[si] = true
            val exDate = ex.sentDate?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
            if (sDate[si] == null && exDate != null) {
                sDate[si] = exDate
                sConfirmed[si] = ex.dateConfirmed
            } else if (sDate[si] != null && !sConfirmed[si] && exDate != null && ex.dateConfirmed) {
                sDate[si] = exDate
                sConfirmed[si] = true
            }
            if (sTime[si] < 0 && ex.sentTimeMin != null) {
                sTime[si] = ex.sentTimeMin
            }
        }

        // 3. Propagate verified status & date along contiguous same-day neighbors
        //    (NEVER cross a date divider or an unmarked late-night -> next-day wrap, even across null-timestamp bubbles!)
        var lastFwdTime = sTime[0]
        for (i in 1 until screen.size) {
            if (isVerified[i]) {
                if (sTime[i] >= 0) lastFwdTime = sTime[i]
                continue
            }
            if (!isVerified[i - 1]) {
                if (sTime[i] >= 0) lastFwdTime = sTime[i]
                continue
            }
            if (hasDividerBetween(i - 1, i)) {
                lastFwdTime = sTime[i]
                continue
            }
            val pt = if (sTime[i - 1] >= 0) sTime[i - 1] else lastFwdTime
            val ct = sTime[i]
            if (pt >= 0 && ct >= 0 && isLikelyMidnightWrap(pt, ct)) continue
            isVerified[i] = true
            sDate[i] = sDate[i - 1]
            sConfirmed[i] = sConfirmed[i - 1]
            if (ct >= 0) lastFwdTime = ct
        }
        var lastBwdTime = sTime[screen.lastIndex]
        for (i in screen.size - 2 downTo 0) {
            if (isVerified[i]) {
                if (sTime[i] >= 0) lastBwdTime = sTime[i]
                continue
            }
            if (!isVerified[i + 1]) {
                if (sTime[i] >= 0) lastBwdTime = sTime[i]
                continue
            }
            if (hasDividerBetween(i, i + 1)) {
                lastBwdTime = sTime[i]
                continue
            }
            val nt = if (sTime[i + 1] >= 0) sTime[i + 1] else lastBwdTime
            val ct = sTime[i]
            if (nt >= 0 && ct >= 0 && isLikelyMidnightWrap(ct, nt)) continue
            isVerified[i] = true
            sDate[i] = sDate[i + 1]
            sConfirmed[i] = sConfirmed[i + 1]
            if (ct >= 0) lastBwdTime = ct
        }

        // 4. Check overlap with every existing pending batch for auto-heal or seamless stitching
        val batchesToPromote = mutableListOf<PendingBatchPromotion>()
        val pendingAnchorMap = linkedMapOf<Long, List<Pair<Int, Int>>>()
        val unverifiedTouchedBatches = linkedSetOf<Long>()
        val promotedBatchIds = hashSetOf<Long>()

        for ((batchId, batchNodes) in pendingByBatch) {
            if (batchNodes.isEmpty()) continue
            val anchors = findBestAnchors(batchNodes, screen, sDate, sConfirmed, allowShortSingleIfSmall = true)
            if (anchors.isEmpty()) continue
            pendingAnchorMap[batchId] = anchors
            val verifiedHit = anchors.firstOrNull { (si, _) -> isVerified[si] && sDate[si] != null }
            if (verifiedHit != null) {
                val healedDate = sDate[verifiedHit.first]!!
                batchesToPromote.add(PendingBatchPromotion(batchId, healedDate.toString()))
                promotedBatchIds.add(batchId)
                // Any unverified screen node overlapping this same promoted batch (same side of divider) also heals
                for ((si, _) in anchors) {
                    if (!isVerified[si] && !hasDividerBetween(si, verifiedHit.first)) {
                        isVerified[si] = true
                        sDate[si] = healedDate
                        sConfirmed[si] = true
                    }
                }
            } else {
                unverifiedTouchedBatches.add(batchId)
            }
        }

        // Re-propagate once in case an auto-healed node unlocked an adjacent unverified node on the same side of a divider
        if (promotedBatchIds.isNotEmpty()) {
            for (i in 1 until screen.size) {
                if (isVerified[i] || !isVerified[i - 1] || hasDividerBetween(i - 1, i)) continue
                if (sTime[i - 1] >= 0 && sTime[i] >= 0 && isLikelyMidnightWrap(sTime[i - 1], sTime[i])) continue
                isVerified[i] = true; sDate[i] = sDate[i - 1]; sConfirmed[i] = true
            }
            for (i in screen.size - 2 downTo 0) {
                if (isVerified[i] || !isVerified[i + 1] || hasDividerBetween(i, i + 1)) continue
                if (sTime[i] >= 0 && sTime[i + 1] >= 0 && isLikelyMidnightWrap(sTime[i], sTime[i + 1])) continue
                isVerified[i] = true; sDate[i] = sDate[i + 1]; sConfirmed[i] = true
            }
        }

        // 5. Place verified screen indices into `verified` using anchor stitching or exact divider-date slot
        val verifiedIndices = screen.indices.filter { isVerified[it] }
        val (vMatched, vInserted, vRenumber) = placeIntoSequence(
            existing = verified,
            subsetIndices = verifiedIndices,
            anchors = verifiedAnchors,
            sDate = sDate,
            sConfirmed = sConfirmed,
            sTime = sTime,
            useDateSlotWhenUnanchored = true,
        )

        // 6. Place unverified screen indices into an existing pending batch (stitching) or a new batch
        val unverifiedIndices = screen.indices.filter { !isVerified[it] }
        if (unverifiedIndices.isEmpty()) {
            return StrictTimelinePlan(
                verifiedMatched = vMatched,
                verifiedInserted = vInserted,
                verifiedNeedsRenumber = vRenumber,
                batchesToPromote = batchesToPromote,
                targetPendingBatchId = null,
                pendingBatchesToMerge = emptyList(),
                pendingMatched = emptyList(),
                pendingInserted = emptyList(),
                pendingNeedsRenumber = false,
            )
        }

        val activeTouched = unverifiedTouchedBatches.filter { it !in promotedBatchIds }
        val targetBatchId: Long
        val batchesToMerge: List<Long>
        val targetNodes: List<ExistingTimelineNode>
        val targetAnchors: List<Pair<Int, Int>>

        if (activeTouched.isNotEmpty()) {
            // Keep the batch with the most anchor matches as primary; merge any others bridged by this screen
            val sortedTouched = activeTouched.sortedByDescending { pendingAnchorMap[it]?.size ?: 0 }
            targetBatchId = sortedTouched.first()
            batchesToMerge = sortedTouched.drop(1)
            targetNodes = pendingByBatch[targetBatchId].orEmpty()
            targetAnchors = pendingAnchorMap[targetBatchId].orEmpty().filter { !isVerified[it.first] }
        } else {
            targetBatchId = nextNewBatchId
            batchesToMerge = emptyList()
            targetNodes = emptyList()
            targetAnchors = emptyList()
        }

        val (pMatched, pInserted, pRenumber) = placeIntoSequence(
            existing = targetNodes,
            subsetIndices = unverifiedIndices,
            anchors = targetAnchors,
            sDate = arrayOfNulls(screen.size), // pending nodes never hold guessed dates
            sConfirmed = BooleanArray(screen.size),
            sTime = sTime,
            useDateSlotWhenUnanchored = false,
        )

        return StrictTimelinePlan(
            verifiedMatched = vMatched,
            verifiedInserted = vInserted,
            verifiedNeedsRenumber = vRenumber,
            batchesToPromote = batchesToPromote,
            targetPendingBatchId = targetBatchId,
            pendingBatchesToMerge = batchesToMerge,
            pendingMatched = pMatched,
            pendingInserted = pInserted,
            pendingNeedsRenumber = pRenumber,
        )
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
     * Merges a contiguous pending `batch` (ascending) into `verified` (ascending) with explicit
     * `targetDate`. Prefers anchor-stitching when the batch overlaps already-verified messages
     * (preserving exact bubble-level neighbor order even with null/identical timestamps during
     * auto-heal), falling back to `findDateInsertionIndex` for manual date assignment.
     */
    fun planBatchPromotion(
        verified: List<ExistingTimelineNode>,
        batch: List<ExistingTimelineNode>,
        targetDate: String,
    ): BatchPromotionResult {
        if (batch.isEmpty()) return BatchPromotionResult(emptyList(), verified.map { it.id })
        val td = runCatching { LocalDate.parse(targetDate) }.getOrNull()
        val batchAsScreen = batch.mapIndexed { idx, m ->
            ScreenTimelineNode(idx, m.sourceHash, m.normalizedText, m.replyToText, idx * 100, m.sentTimeMin)
        }
        val bDates = Array(batch.size) { td }
        val bConf = BooleanArray(batch.size) { td != null }
        val anchors = findBestAnchors(verified, batchAsScreen, bDates, bConf, allowShortSingleIfSmall = false)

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
            // Manual assignment or non-overlapping: insert contiguously at exact (targetDate, timeMin) slot
            val existingSameDateKeys = verified
                .filter { it.sentDate == targetDate }
                .map { "${it.sourceHash}|${it.sentTimeMin ?: -1}" }
                .toHashSet()
            val toInsert = mutableListOf<ExistingTimelineNode>()
            for (m in batch) {
                val k = "${m.sourceHash}|${m.sentTimeMin ?: -1}"
                if (k in existingSameDateKeys && m.sentTimeMin != null) {
                    dupIds.add(m.id)
                } else {
                    toInsert.add(m)
                }
            }
            val idx = findDateInsertionIndex(verified, targetDate, toInsert.map { it.sentTimeMin })
            result.addAll(idx.coerceIn(0, result.size), toInsert.map { it.id })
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

        if (subAnchors.isNotEmpty()) {
            val firstPos = posInSubset[subAnchors.first().first]!!
            if (firstPos > 0) {
                val run = subsetIndices.subList(0, firstPos)
                val prevEx = existing.getOrNull(subAnchors.first().second - 1)
                placeRun(run, prevEx?.orderRank, existing[subAnchors.first().second].orderRank)
            }
            for (ai in 0 until subAnchors.size - 1) {
                val aL = subAnchors[ai]
                val aR = subAnchors[ai + 1]
                val pL = posInSubset[aL.first]!!
                val pR = posInSubset[aR.first]!!
                if (pR - pL > 1) {
                    val run = subsetIndices.subList(pL + 1, pR)
                    val leftRank = existing[aL.second].orderRank
                    val rightRank = if (aR.second == aL.second + 1) existing[aR.second].orderRank
                    else existing[aL.second + 1].orderRank
                    placeRun(run, leftRank, rightRank)
                }
            }
            val lastPos = posInSubset[subAnchors.last().first]!!
            if (lastPos < subsetIndices.lastIndex) {
                val run = subsetIndices.subList(lastPos + 1, subsetIndices.size)
                val nextEx = existing.getOrNull(subAnchors.last().second + 1)
                placeRun(run, existing[subAnchors.last().second].orderRank, nextEx?.orderRank)
            }
        } else if (existing.isEmpty() || !useDateSlotWhenUnanchored) {
            val tail = existing.lastOrNull()?.orderRank
            placeRun(subsetIndices, tail, null)
        } else {
            // Every unanchored verified subset carries an exact divider-confirmed date; group by date if >1 divider on screen
            var cur = 0
            val insertedVirtual = existing.map { it.orderRank to it }.toMutableList()
            while (cur < subsetIndices.size) {
                val d = sDate[subsetIndices[cur]]
                var end = cur + 1
                while (end < subsetIndices.size && sDate[subsetIndices[end]] == d) end++
                val group = subsetIndices.subList(cur, end)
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
                // Track virtual placement so a second date group on the same screen orders strictly after the first
                val lastPlaced = rankByScreen[group.last()] ?: 0.0
                insertedVirtual.add(
                    insertIdx,
                    lastPlaced to ExistingTimelineNode(-1L, "", "", "", lastPlaced, d?.toString(), true, group.mapNotNull { sTime[it].takeIf { t -> t >= 0 } }.lastOrNull()),
                )
                cur = end
            }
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
            val keepTime = ex.sentTimeMin ?: sTime[si].takeIf { it >= 0 }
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

    internal fun findBestAnchors(
        existing: List<ExistingTimelineNode>,
        screen: List<ScreenTimelineNode>,
        sDate: Array<LocalDate?>,
        sConfirmed: BooleanArray,
        allowShortSingleIfSmall: Boolean = false,
    ): List<Pair<Int, Int>> {
        if (existing.isEmpty() || screen.isEmpty()) return emptyList()
        val byHash = hashMapOf<String, MutableList<Int>>()
        val existingCores = Array(existing.size) { hangulCore(existing[it].normalizedText) }
        val existingBigrams = Array(existing.size) { bigrams(existingCores[it]) }
        for (ei in existing.indices) {
            byHash.getOrPut(existing[ei].sourceHash) { mutableListOf() }.add(ei)
        }

        data class Cand(val si: Int, val ei: Int, val baseScore: Double)
        val cands = mutableListOf<Cand>()
        for (si in screen.indices) {
            val s = screen[si]
            val exactMatches = byHash[s.sourceHash]
            val isShort = s.normalizedText.length < 6 && s.replyToText.isEmpty()

            if (exactMatches != null) {
                for (ei in exactMatches) {
                    val e = existing[ei]
                    val eDate = e.sentDate?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
                    if (sConfirmed[si] && e.dateConfirmed && sDate[si] != null && eDate != null && sDate[si] != eDate) {
                        continue
                    }
                    val st = s.sentTimeMin
                    val et = e.sentTimeMin
                    if (st != null && et != null) {
                        if (isShort && st != et) continue
                        if (abs(st - et) > 30 && !isLikelyOcrHourDigitTypo(st, et)) continue
                    }
                    var score = if (isShort) 1.5 else 3.0
                    if (st != null && et != null) {
                        if (st == et) score += 3.5
                        else if (abs(st - et) <= 1) score += 0.5
                        else score -= 1.0
                    }
                    if (sDate[si] != null && eDate != null && sDate[si] == eDate) score += 1.5
                    if (s.replyToText.isNotEmpty() && s.replyToText == e.replyToText) score += 2.0
                    score += 0.001 * ei / max(1, existing.size)
                    if (score > 0.0) cands.add(Cand(si, ei, score))
                }
            } else {
                // Tier 2: Fuzzy Hangul-core match to tolerate 1–2 char OCR jitter (`.` vs `,`, `..` vs `...`, spacing, or noise tail)
                val sCore = hangulCore(s.normalizedText)
                if (sCore.length >= 5) {
                    val sBi = bigrams(sCore)
                    for (ei in existing.indices) {
                        val eCore = existingCores[ei]
                        if (eCore.length < 5) continue
                        val sim = fuzzyCoreSimilarity(sCore, sBi, eCore, existingBigrams[ei])
                        if (sim < 0.72) continue
                        val e = existing[ei]
                        val eDate = e.sentDate?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
                        if (sConfirmed[si] && e.dateConfirmed && sDate[si] != null && eDate != null && sDate[si] != eDate) {
                            continue
                        }
                        val st = s.sentTimeMin
                        val et = e.sentTimeMin
                        if (st != null && et != null && abs(st - et) > 30 && !isLikelyOcrHourDigitTypo(st, et)) {
                            continue
                        }
                        var score = 2.6 * sim
                        if (st != null && et != null) {
                            if (st == et) score += 3.5
                            else if (abs(st - et) <= 1) score += 0.5
                            else score -= 1.0
                        }
                        if (sDate[si] != null && eDate != null && sDate[si] == eDate) score += 1.5
                        if (s.replyToText.isNotEmpty() && e.replyToText.isNotEmpty()) {
                            val rSim = fuzzyCoreSimilarity(
                                hangulCore(s.replyToText),
                                bigrams(hangulCore(s.replyToText)),
                                hangulCore(e.replyToText),
                                bigrams(hangulCore(e.replyToText)),
                            )
                            if (rSim >= 0.72) score += 1.8 * rSim
                        }
                        score += 0.001 * ei / max(1, existing.size)
                        if (score > 0.0) cands.add(Cand(si, ei, score))
                    }
                }
            }
        }
        if (cands.isEmpty()) return emptyList()

        cands.sortWith(compareBy({ it.si }, { it.ei }))
        val dp = DoubleArray(cands.size)
        val parent = IntArray(cands.size) { -1 }
        var bestIdx = 0
        for (i in cands.indices) {
            dp[i] = cands[i].baseScore
            for (j in 0 until i) {
                if (cands[j].si < cands[i].si && cands[j].ei < cands[i].ei) {
                    val ds = cands[i].si - cands[j].si
                    val de = cands[i].ei - cands[j].ei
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

        // Guard against an isolated single repetitive short word (e.g. "웅") anchoring onto an unrelated old day,
        // while still allowing a short sign-off at the live tail of verified history (e.g. morning "ㅂㅂ" -> afternoon msgs).
        if (chain.size == 1 && (!allowShortSingleIfSmall || existing.size > 12)) {
            val (si, ei) = chain[0]
            val s = screen[si]
            val e = existing[ei]
            val isShort = s.normalizedText.length < 6 && s.replyToText.isEmpty()
            val timeMatches = s.sentTimeMin != null && s.sentTimeMin == e.sentTimeMin
            val isLiveTail = ei >= existing.size - 3 && si <= 2 && si < screen.lastIndex
            if (isShort && !timeMatches && !isLiveTail) return emptyList()
        }
        return chain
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
     * legitimate repeated messages sent on different days or > 2 minutes apart.
     */
    fun findDuplicateMessageIds(
        nodes: List<DedupeCandidate>,
        windowSize: Int = 5,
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

            var dupIdx = -1
            val start = max(0, kept.size - windowSize)
            for (k in kept.size - 1 downTo start) {
                val prev = kept[k]
                if (prev.node.sentDate != n.sentDate) continue
                val t1 = prev.node.sentTimeMin
                val t2 = n.sentTimeMin
                if (t1 != null && t2 != null && abs(t1 - t2) > 2) continue

                val exactHash = prev.node.sourceHash.isNotEmpty() && prev.node.sourceHash == n.sourceHash
                val exactCore = core.length >= 2 && core == prev.core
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
