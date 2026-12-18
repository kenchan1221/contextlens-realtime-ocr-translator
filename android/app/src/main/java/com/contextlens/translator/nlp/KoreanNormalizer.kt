package com.contextlens.translator.nlp

import com.contextlens.translator.data.NormalizedText
import com.contextlens.translator.data.RegexRule

/**
 * Normalizes casual Korean orthography (aegyo endings, common liaison typos, elongated jamo/punct)
 * before sending text to the LLM. Preserves detected tone cues so nuance is not lost when
 * saving tokens and improving translation accuracy.
 */
class KoreanNormalizer(rules: List<RegexRule> = emptyList()) {

    private data class CompiledRule(
        val regex: Regex,
        val replacement: String,
        val note: String,
        val toneCue: String,
    )

    private val compiled: List<CompiledRule> = rules.mapNotNull { rule ->
        runCatching {
            CompiledRule(
                regex = Regex(rule.pattern),
                replacement = rule.replacement,
                note = rule.note,
                toneCue = rule.toneCue,
            )
        }.getOrNull()
    }

    fun normalize(raw: String, enabled: Boolean = true): NormalizedText {
        val cleaned = ZERO_WIDTH_RE.replace(raw, "").trim()
        if (!enabled || cleaned.isEmpty()) {
            return NormalizedText(
                original = raw,
                normalized = cleaned,
                appliedNotes = emptyList(),
                toneCues = emptySet(),
            )
        }

        val tones = linkedSetOf<String>()
        val notes = mutableListOf<String>()
        var text = MULTI_SPACE_RE.replace(cleaned, " ")

        // 1. Compress elongated laughter/crying jamo (e.g. ㅋㅋㅋㅋㅋㅋㅋㅋㅋㅋ -> ㅋㅋㅋ)
        if (LONG_LAUGH_RE.containsMatchIn(text)) {
            val maxRun = LONG_LAUGH_RE.findAll(text).maxOf { it.value.length }
            if (maxRun >= 6) tones.add("laugh_heavy")
            text = LONG_LAUGH_RE.replace(text, "ㅋㅋㅋ")
            notes.add("壓縮連打笑聲 ㅋ")
        }
        if (LONG_HEH_RE.containsMatchIn(text)) {
            text = LONG_HEH_RE.replace(text, "ㅎㅎㅎ")
            notes.add("壓縮連打笑聲 ㅎ")
        }
        if (LONG_CRY_RE.containsMatchIn(text)) {
            tones.add("crying_cute")
            text = LONG_CRY_RE.replace(text) { it.value.first().toString().repeat(3) }
            notes.add("壓縮連打 ㅠ/ㅜ")
        }
        // Compress repeated exclamation / question / tilde beyond 2 (3 for dots -> …)
        if (LONG_BANG_RE.containsMatchIn(text)) {
            tones.add("excited")
            text = LONG_BANG_RE.replace(text, "!!")
        }
        if (LONG_Q_RE.containsMatchIn(text)) {
            tones.add("surprised_question")
            text = LONG_Q_RE.replace(text, "??")
        }
        if (LONG_TILDE_RE.containsMatchIn(text)) {
            text = LONG_TILDE_RE.replace(text, "~")
        }
        if (DOTS_RE.containsMatchIn(text)) {
            text = DOTS_RE.replace(text, "…")
        }

        // 2. Apply hot-reloadable domain regex rules (aegyo endings, liaison spelling, etc.)
        for (rule in compiled) {
            val next = runCatching { rule.regex.replace(text, rule.replacement) }.getOrDefault(text)
            if (next != text) {
                text = next
                if (rule.note.isNotBlank() && rule.note !in notes) {
                    notes.add(rule.note)
                }
                if (rule.toneCue.isNotBlank()) {
                    tones.add(rule.toneCue)
                }
            }
        }

        text = MULTI_SPACE_RE.replace(text, " ").trim()
        return NormalizedText(
            original = raw,
            normalized = text,
            appliedNotes = notes,
            toneCues = tones,
        )
    }

    companion object {
        private val ZERO_WIDTH_RE = Regex("[\u200B-\u200D\uFEFF]")
        private val MULTI_SPACE_RE = Regex("\\s+")
        private val LONG_LAUGH_RE = Regex("ㅋ{4,}")
        private val LONG_HEH_RE = Regex("ㅎ{4,}")
        private val LONG_CRY_RE = Regex("[ㅠㅜ]{4,}")
        private val LONG_BANG_RE = Regex("!{3,}")
        private val LONG_Q_RE = Regex("\\?{3,}")
        private val LONG_TILDE_RE = Regex("~{2,}")
        private val DOTS_RE = Regex("\\.{3,}")

        fun collapseWhitespace(text: String): String =
            MULTI_SPACE_RE.replace(ZERO_WIDTH_RE.replace(text, ""), " ").trim()
    }
}
