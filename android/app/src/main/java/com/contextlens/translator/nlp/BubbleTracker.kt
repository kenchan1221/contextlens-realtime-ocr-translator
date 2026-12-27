package com.contextlens.translator.nlp

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

data class TrackObservation(
    val screenIndex: Int,
    val centerY: Int,
    val height: Int,
    val sourceText: String,
    val normalizedText: String,
    val replyToText: String,
    val sentTimeMin: Int?,
    val clipped: Boolean,
    val isQuoteCard: Boolean,
)

data class ConsensusText(
    val trackId: Long,
    val sourceText: String,
    val normalizedText: String,
    val replyToText: String,
)

data class ConsensusUpgrade(
    val dbRowId: Long,
    val sourceText: String,
    val normalizedText: String,
    val replyToText: String,
)

data class TrackFrameResult(
    val trackIds: LongArray,
    val linkedRowIds: Map<Int, Long>,
    val consensus: List<ConsensusText>,
    val upgrades: List<ConsensusUpgrade>,
    val estimatedDy: Int?,
)

/**
 * Pure-Kotlin visual object tracker + multi-frame OCR consensus layer.
 *
 * Separates "is this the same physical bubble across consecutive frames?" from
 * "what date does this message belong to?" (which stays strictly inside TimelineOrderer).
 *
 * Invariants:
 *  - Strict 1-to-1 matching per frame: two separate bubbles on the same screen NEVER share a trackId.
 *  - Multi-frame consensus prefers unclipped frames and higher vote counts, eliminating 1–2 char
 *    OCR flicker duplicates and allowing already-persisted DB rows to upgrade to cleaner text.
 */
class BubbleTracker(
    private val maxFrameGapMs: Long = 3_000L,
    private val maxActiveTracks: Int = 64,
) {
    private data class VariantStats(
        var totalVotes: Int = 0,
        var unclippedVotes: Int = 0,
        var bestSource: String = "",
        var bestSourceUnclipped: Boolean = false,
        var bestReply: String = "",
    )

    private class TrackState(
        val trackId: Long,
        var dbRowId: Long? = null,
        var persistedNormalized: String = "",
        var persistedSource: String = "",
        var lastCenterY: Int,
        var lastHeight: Int,
        var lastClipped: Boolean,
        val isQuoteCard: Boolean,
        var lastTimeMin: Int?,
        var lastSeenMs: Long,
        val variants: LinkedHashMap<String, VariantStats> = linkedMapOf(),
        var bestNormalized: String,
        var bestSource: String,
        var bestReply: String,
    )

    private val lock = Any()
    private var currentSessionId: Long = -1L
    private var lastFrameMs: Long = 0L
    private var nextTrackId: Long = 1L
    private val tracks = mutableListOf<TrackState>()

    fun reset() = synchronized(lock) {
        currentSessionId = -1L
        lastFrameMs = 0L
        tracks.clear()
    }

    fun trackFrame(
        sessionId: Long,
        nowMs: Long,
        observations: List<TrackObservation>,
    ): TrackFrameResult = synchronized(lock) {
        if (observations.isEmpty()) {
            return@synchronized TrackFrameResult(LongArray(0), emptyMap(), emptyList(), emptyList(), null)
        }
        if (sessionId != currentSessionId || nowMs - lastFrameMs !in 0..maxFrameGapMs) {
            tracks.clear()
            currentSessionId = sessionId
        }
        lastFrameMs = nowMs

        val active = tracks.filter { nowMs - it.lastSeenMs in 0..maxFrameGapMs }
        val (matchedByObs, bestDy) = matchObservations(active, observations)

        val trackIds = LongArray(observations.size)
        val linkedRowIds = linkedMapOf<Int, Long>()
        val consensus = ArrayList<ConsensusText>(observations.size)
        val upgrades = mutableListOf<ConsensusUpgrade>()

        for ((idx, obs) in observations.withIndex()) {
            val matched = matchedByObs[idx]
            val track = if (matched != null) {
                matched.lastCenterY = obs.centerY
                matched.lastHeight = obs.height
                matched.lastClipped = obs.clipped
                matched.lastSeenMs = nowMs
                if (obs.sentTimeMin != null && matched.lastTimeMin == null) {
                    matched.lastTimeMin = obs.sentTimeMin
                }
                recordVote(matched, obs)
                recomputeConsensus(matched)
                val rowId = matched.dbRowId
                if (rowId != null) {
                    linkedRowIds[obs.screenIndex] = rowId
                    if (matched.persistedNormalized.isNotEmpty() &&
                        (matched.bestNormalized != matched.persistedNormalized ||
                            (!obs.clipped && matched.bestSource != matched.persistedSource))
                    ) {
                        upgrades.add(
                            ConsensusUpgrade(
                                dbRowId = rowId,
                                sourceText = matched.bestSource,
                                normalizedText = matched.bestNormalized,
                                replyToText = matched.bestReply,
                            )
                        )
                        matched.persistedNormalized = matched.bestNormalized
                        matched.persistedSource = matched.bestSource
                    }
                }
                matched
            } else {
                val created = TrackState(
                    trackId = nextTrackId++,
                    lastCenterY = obs.centerY,
                    lastHeight = obs.height,
                    lastClipped = obs.clipped,
                    isQuoteCard = obs.isQuoteCard,
                    lastTimeMin = obs.sentTimeMin,
                    lastSeenMs = nowMs,
                    bestNormalized = obs.normalizedText,
                    bestSource = obs.sourceText,
                    bestReply = obs.replyToText,
                )
                recordVote(created, obs)
                tracks.add(created)
                created
            }
            trackIds[idx] = track.trackId
            consensus.add(
                ConsensusText(
                    trackId = track.trackId,
                    sourceText = track.bestSource,
                    normalizedText = track.bestNormalized,
                    replyToText = track.bestReply,
                )
            )
        }

        // Prune stale tracks to bound memory
        if (tracks.size > maxActiveTracks) {
            tracks.sortByDescending { it.lastSeenMs }
            while (tracks.size > maxActiveTracks) {
                tracks.removeAt(tracks.lastIndex)
            }
        }

        TrackFrameResult(
            trackIds = trackIds,
            linkedRowIds = linkedRowIds,
            consensus = consensus,
            upgrades = upgrades,
            estimatedDy = bestDy,
        )
    }

    /** Binds persisted Room row IDs back onto the corresponding trackIds after commit. */
    fun bindRowIds(
        trackIds: LongArray,
        rowIds: LongArray,
        persistedSources: List<String>,
        persistedNormalized: List<String>,
    ) = synchronized(lock) {
        if (trackIds.isEmpty()) return@synchronized
        val byTrackId = tracks.associateBy { it.trackId }
        val count = min(trackIds.size, rowIds.size)
        for (i in 0 until count) {
            val rid = rowIds[i]
            if (rid <= 0L) continue
            val t = byTrackId[trackIds[i]] ?: continue
            t.dbRowId = rid
            if (i < persistedSources.size) t.persistedSource = persistedSources[i]
            if (i < persistedNormalized.size) t.persistedNormalized = persistedNormalized[i]
        }
    }

    private fun recordVote(track: TrackState, obs: TrackObservation) {
        val key = obs.normalizedText.ifBlank { obs.sourceText }
        val st = track.variants.getOrPut(key) { VariantStats() }
        st.totalVotes++
        if (!obs.clipped) st.unclippedVotes++
        if (st.bestSource.isEmpty() ||
            (!obs.clipped && !st.bestSourceUnclipped) ||
            (!obs.clipped == st.bestSourceUnclipped && obs.sourceText.length > st.bestSource.length)
        ) {
            st.bestSource = obs.sourceText
            st.bestSourceUnclipped = !obs.clipped
        }
        if (obs.replyToText.length > st.bestReply.length) {
            st.bestReply = obs.replyToText
        }
    }

    private fun recomputeConsensus(track: TrackState) {
        var bestKey = track.bestNormalized
        var bestScore = Int.MIN_VALUE
        var bestStats: VariantStats? = null
        for ((norm, st) in track.variants) {
            val letters = norm.count { it.isLetter() }
            val score = st.unclippedVotes * 100 + st.totalVotes * 15 + min(letters, 48)
            if (score > bestScore) {
                bestScore = score
                bestKey = norm
                bestStats = st
            }
        }
        if (bestStats != null) {
            track.bestNormalized = bestKey
            track.bestSource = bestStats.bestSource.ifBlank { bestKey }
            if (bestStats.bestReply.isNotBlank()) {
                track.bestReply = bestStats.bestReply
            }
        }
    }

    private data class CandidateHit(
        val obsIdx: Int,
        val track: TrackState,
        val dy: Int,
        val exact: Boolean,
        val similarity: Double,
    )

    private fun matchObservations(
        active: List<TrackState>,
        observations: List<TrackObservation>,
    ): Pair<Map<Int, TrackState>, Int?> {
        if (active.isEmpty() || observations.isEmpty()) return emptyMap<Int, TrackState>() to null

        val minGap = observations.zipWithNext { a, b -> b.centerY - a.centerY }
            .filter { it > 0 }
            .minOrNull() ?: 120
        val tolerance = (minGap / 6).coerceIn(6, 26)

        val hits = mutableListOf<CandidateHit>()
        for ((oi, obs) in observations.withIndex()) {
            val obsCore = TimelineOrderer.hangulCore(obs.normalizedText)
            val obsBi = bigramsOf(obsCore)
            for (tr in active) {
                if (obs.isQuoteCard != tr.isQuoteCard) continue
                if (!repliesCompatible(obs.replyToText, tr.bestReply)) continue
                val trCore = TimelineOrderer.hangulCore(tr.bestNormalized)
                val exact = obs.normalizedText == tr.bestNormalized || (obsCore.isNotEmpty() && obsCore == trCore)
                val sim = when {
                    exact -> 1.0
                    min(obsCore.length, trCore.length) >= 2 &&
                        ArtistNormalizer.levenshteinAtMostOne(obsCore, trCore) -> 0.90
                    min(obsCore.length, trCore.length) >= 5 -> {
                        val f = fuzzySim(obsCore, obsBi, trCore, bigramsOf(trCore))
                        if (f >= 0.62) f else 0.0
                    }
                    else -> 0.0
                }
                if (sim <= 0.0) continue
                // Reject obvious clock contradiction on short non-informative bubbles
                if (!TimelineOrderer.informative(obs.normalizedText) &&
                    obs.sentTimeMin != null && tr.lastTimeMin != null &&
                    obs.sentTimeMin != tr.lastTimeMin
                ) {
                    continue
                }
                hits.add(CandidateHit(oi, tr, obs.centerY - tr.lastCenterY, exact, sim))
            }
        }
        if (hits.isEmpty()) return emptyMap<Int, TrackState>() to null

        // Estimate consensus vertical scroll displacement `dy`
        val strongVotes = hits.filter { it.exact || (it.similarity >= 0.78 && TimelineOrderer.informative(observations[it.obsIdx].normalizedText)) }
        val votePool = if (strongVotes.isNotEmpty()) strongVotes else hits
        val shiftCounts = votePool.map { it.dy }.distinct().associateWith { dy ->
            votePool.count { abs(it.dy - dy) <= tolerance }
        }
        val bestShift = shiftCounts.maxByOrNull { it.value } ?: return emptyMap<Int, TrackState>() to null
        val bestDy = bestShift.key

        if (bestShift.value == 1) {
            val single = votePool.singleOrNull() ?: return emptyMap<Int, TrackState>() to null
            val obs = observations[single.obsIdx]
            val stationary = active.size == 1 && observations.size == 1 && abs(single.dy) <= tolerance
            val minActiveY = active.minOf { it.lastCenterY }
            val maxActiveY = active.maxOf { it.lastCenterY }
            val crossedEdge = if (single.dy > 0) {
                single.track.lastCenterY == minActiveY && single.obsIdx >= observations.lastIndex - 1
            } else {
                single.track.lastCenterY == maxActiveY && single.obsIdx <= 1
            }
            val letters = obs.normalizedText.count { it.isLetter() && it !in '\u3130'..'\u318F' }
            if (!stationary && (!crossedEdge || letters < 3)) return emptyMap<Int, TrackState>() to null
            if (single.track.lastTimeMin != null && obs.sentTimeMin != null &&
                single.track.lastTimeMin != obs.sentTimeMin
            ) {
                return emptyMap<Int, TrackState>() to null
            }
            return mapOf(single.obsIdx to single.track) to bestDy
        }

        // Reject ambiguous tie between two distant shifts
        if (shiftCounts.any { (dy, n) -> n == bestShift.value && abs(dy - bestDy) > tolerance }) {
            return emptyMap<Int, TrackState>() to null
        }

        // Greedy 1-to-1 assignment ranked by (exact, similarity, dy closeness)
        val eligible = hits.filter { h ->
            val obs = observations[h.obsIdx]
            val edgeClipped = obs.clipped || h.track.lastClipped || h.obsIdx == 0 || h.obsIdx == observations.lastIndex
            val allowedTol = if (edgeClipped) (tolerance * 2.4f).toInt() else tolerance
            abs(h.dy - bestDy) <= allowedTol
        }.sortedWith(
            compareByDescending<CandidateHit> { it.exact }
                .thenByDescending { it.similarity }
                .thenBy { abs(it.dy - bestDy) }
        )

        val assigned = linkedMapOf<Int, TrackState>()
        val usedTracks = hashSetOf<Long>()
        for (h in eligible) {
            if (h.obsIdx in assigned || h.track.trackId in usedTracks) continue
            assigned[h.obsIdx] = h.track
            usedTracks.add(h.track.trackId)
        }
        return assigned to bestDy
    }

    private fun repliesCompatible(a: String, b: String): Boolean {
        val ca = a.substringBefore("（").trim()
        val cb = b.substringBefore("（").trim()
        if (ca.isBlank() || cb.isBlank()) return true
        if (ca == cb) return true
        val coreA = TimelineOrderer.hangulCore(ca)
        val coreB = TimelineOrderer.hangulCore(cb)
        if (coreA.isNotEmpty() && coreA == coreB) return true
        return min(coreA.length, coreB.length) >= 5 && fuzzySim(coreA, bigramsOf(coreA), coreB, bigramsOf(coreB)) >= 0.72
    }

    private fun bigramsOf(s: String): Map<String, Int> {
        if (s.length < 2) return emptyMap()
        val m = hashMapOf<String, Int>()
        for (i in 0 until s.length - 1) {
            val bg = s.substring(i, i + 2)
            m[bg] = (m[bg] ?: 0) + 1
        }
        return m
    }

    private fun fuzzySim(a: String, aBi: Map<String, Int>, b: String, bBi: Map<String, Int>): Double {
        if (a == b) return 1.0
        val minLen = min(a.length, b.length)
        val maxLen = max(a.length, b.length)
        if (minLen < 5 || maxLen > minLen * 1.75) return 0.0
        if (aBi.isEmpty() || bBi.isEmpty()) return 0.0
        var common = 0
        var totalA = 0
        for ((k, va) in aBi) {
            totalA += va
            bBi[k]?.let { vb -> common += min(va, vb) }
        }
        val totalB = bBi.values.sum()
        val dice = (2.0 * common) / (totalA + totalB)
        if (dice >= 0.62) return dice
        val minTotal = min(totalA, totalB)
        if (minLen >= 6 && minTotal > 0) {
            val containment = common.toDouble() / minTotal
            if (containment >= 0.85 && maxLen <= minLen * 1.65) return containment * 0.9
        }
        return 0.0
    }
}
