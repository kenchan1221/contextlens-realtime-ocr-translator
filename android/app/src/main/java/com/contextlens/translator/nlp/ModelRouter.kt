package com.contextlens.translator.nlp

import com.contextlens.translator.data.RouteDecision
import com.contextlens.translator.data.RouteTier
import com.contextlens.translator.data.RuntimeSettings
import com.contextlens.translator.data.TranslationRequestItem

/**
 * Complexity-based model router balancing latency, cost, and semantic accuracy:
 *   - LITE: short, unambiguous messages without reply-to chains or cultural idioms.
 *   - STANDARD: normal chat, reply-to links, glossary slang, or medium bursts.
 *   - STRONG: long paragraphs, dense colloquial/unspaced runs, dialect, idioms, or sarcasm cues.
 */
object ModelRouter {

    private val DIALECT_CUES = Regex("(카더라|뭐라카노|맞제|그라제|억수로|단디|와 이라노|알았데이|묵어라|하능교|아이가)")
    private val IDIOM_CUES = Regex("(팔랑귀|긴가민가|땅굴|귀가 얇|입이 짧|손이 [크커]|식은 죽|배보다 배꼽|눈에 밟|그림의 떡|발이 넓|김칫국|속을? 버[릴리]|양심 ?없|눈 떠봐야)")
    private val SARCASM_OR_ELLIPSIS = Regex("(\\.{2,}|…)\\s*\\?|맞아요\\?|\\?!|!\\?")
    private val BENEFACTIVE_OR_CONTEXT_CUES = Regex("(줬어|줘서|줬는데|줬대|주더라|해줬|와줬|사줬|보내줬|불러줬|알려줬|하니까|더니|한텐|한테는|안되세)")
    private val AMBIGUOUS_SHORT = setOf(
        "마자", "마자요", "맞아", "맞아요", "응", "응 안 돼", "응안돼", "그건 돼", "그건됨",
        "들킴", "아니", "아니야", "몰라", "글쎄", "별로", "진짜", "진짜?", "나도", "싫어", "아직", "괜찮아", "그니까",
    )

    fun route(
        items: List<TranslationRequestItem>,
        settings: RuntimeSettings,
    ): RouteDecision {
        if (!settings.enableModelRouting) {
            return RouteDecision(
                tier = RouteTier.STANDARD,
                model = settings.standardModel,
                reasoningEffort = "none",
                reasons = listOf("routing_disabled"),
            )
        }
        if (items.isEmpty()) {
            return RouteDecision(RouteTier.LITE, settings.liteModel, "none", listOf("empty"))
        }

        val reasons = mutableListOf<String>()
        var score = 0

        val totalChars = items.sumOf { it.normalizedText.length }
        val maxChars = items.maxOf { it.normalizedText.length }
        val hasReply = items.any { it.replyToText.isNotBlank() }
        val totalGlossaryHits = items.sumOf { it.matchedTerms.size }

        if (maxChars >= 55 || totalChars >= 140) {
            score += 3
            reasons.add("long_text($maxChars/$totalChars)")
        } else if (maxChars >= 22 || totalChars >= 55) {
            score += 1
            reasons.add("medium_text($maxChars/$totalChars)")
        }

        if (items.size >= 10) {
            score += 2
            reasons.add("large_burst(${items.size})")
        } else if (items.size >= 4) {
            score += 2
            reasons.add("multi_turn_story(${items.size})")
        }

        if (hasReply) {
            score += 2
            reasons.add("reply_to_chain")
        }

        if (items.any { it.normalizedText.trim() in AMBIGUOUS_SHORT }) {
            score += if (hasReply) 1 else 2
            reasons.add("ambiguous_short")
        }

        if (totalGlossaryHits >= 3) {
            score += 3
            reasons.add("dense_slang($totalGlossaryHits)")
        } else if (totalGlossaryHits >= 1) {
            score += 2
            reasons.add("slang_hit($totalGlossaryHits)")
        }

        val joined = items.joinToString(" ") { it.originalText + " " + it.normalizedText }
        if (IDIOM_CUES.containsMatchIn(joined)) {
            score += 3
            reasons.add("idiom_cue")
        }
        if (DIALECT_CUES.containsMatchIn(joined)) {
            score += 3
            reasons.add("dialect_cue")
        }
        if (SARCASM_OR_ELLIPSIS.containsMatchIn(joined)) {
            score += 2
            reasons.add("rhetorical_or_sarcasm")
        }
        if (BENEFACTIVE_OR_CONTEXT_CUES.containsMatchIn(joined)) {
            score += 2
            reasons.add("benefactive_or_context_dep")
        }

        // Long unspaced Hangul run (e.g. '나내일종강파티가술엄청마실꼬야')
        val maxUnspaced = items.maxOf { item ->
            item.normalizedText.split(' ', '\n').maxOfOrNull { it.length } ?: 0
        }
        if (maxUnspaced >= 15) {
            score += 2
            reasons.add("unspaced_run($maxUnspaced)")
        }

        val tier = when {
            score >= 5 -> RouteTier.STRONG
            score >= 2 -> RouteTier.STANDARD
            else -> RouteTier.LITE
        }
        if (reasons.isEmpty()) reasons.add("simple_short")

        return when (tier) {
            RouteTier.LITE -> RouteDecision(
                tier = RouteTier.LITE,
                model = settings.liteModel,
                reasoningEffort = "none",
                reasons = reasons,
            )
            RouteTier.STANDARD -> RouteDecision(
                tier = RouteTier.STANDARD,
                model = settings.standardModel,
                reasoningEffort = "none",
                reasons = reasons,
            )
            RouteTier.STRONG -> RouteDecision(
                tier = RouteTier.STRONG,
                model = settings.strongModel,
                reasoningEffort = settings.strongReasoningEffort.ifBlank { "none" },
                reasons = reasons,
            )
        }
    }
}
