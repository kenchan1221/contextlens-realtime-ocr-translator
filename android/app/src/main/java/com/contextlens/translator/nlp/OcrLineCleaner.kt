package com.contextlens.translator.nlp

/**
 * Pure-Kotlin OCR noise cleaner for chat bubbles.
 *
 * When a chat app's built-in translation (e.g. Chinese/English line below Korean) is enabled or
 * when a frame is captured mid-scroll with motion blur, Korean-only ML Kit OCR produces garbled
 * mixed-script tokens (e.g. `#난효A' Ff-스이`, `1R스홀콤m호화카A-`, `속곳T 화겠광핀~`, `1J1LULTI1회.`).
 *
 * This cleaner drops garbled lines and trailing garbled token runs while preserving legitimate
 * Korean + English/numeric chat text (`Ken 안녕하세요오!!!`, `10% 진행중이야`, `AAA 시상식`, `KCON`).
 */
object OcrLineCleaner {

    private val MULTI_SPACE_RE = Regex("\\s+")
    private val WEIRD_SYMBOL_CHARS = setOf('#', '{', '}', '|', '<', '>', '\\', '=', '^', '°', 'ã', '©', '®', '§')
    private val PUNCT_STRIP = charArrayOf('.', ',', '!', '?', '~', '(', ')', '[', ']', '"', '\'', ':', ';', '-', '…', '·', ' ')

    /**
     * Cleans a list of OCR lines belonging to one chat bubble (sorted top-to-bottom).
     * Drops lines classified as garbled noise and trims trailing garbled token runs on surviving lines.
     */
    fun cleanBubbleLines(lines: List<String>): String {
        if (lines.isEmpty()) return ""
        val kept = mutableListOf<String>()
        for (rawLine in lines) {
            val line = MULTI_SPACE_RE.replace(rawLine, " ").trim()
            if (line.isEmpty()) continue
            if (isGarbledLine(line)) continue
            val trimmed = stripTrailingGarbledTokens(line)
            if (trimmed.isNotEmpty() && !isGarbledLine(trimmed)) {
                kept.add(trimmed)
            }
        }
        return MULTI_SPACE_RE.replace(kept.joinToString(" "), " ").trim()
    }

    /** Convenience overload for a single already-joined OCR string. */
    fun cleanJoinedText(text: String): String {
        val norm = MULTI_SPACE_RE.replace(text, " ").trim()
        if (norm.isEmpty()) return ""
        if (isGarbledLine(norm)) return ""
        val trimmed = stripTrailingGarbledTokens(norm)
        return if (trimmed.isEmpty() || isGarbledLine(trimmed)) "" else trimmed
    }

    /**
     * Returns true if a single whitespace-delimited token looks like Korean-OCR gibberish
     * (misread Chinese characters or motion-blurred artifacts).
     */
    internal fun isGarbledToken(rawToken: String): Boolean {
        val token = rawToken.trim(*PUNCT_STRIP)
        if (token.isEmpty()) return false

        // Pure punctuation / emoticon / Hangul laughter
        if (token.all { it in 'ㅋ'..'ㅎ' || it in 'ㅠ'..'ㅜ' }) return false

        var hangulCount = 0
        var latinUpper = 0
        var latinLower = 0
        var digitCount = 0
        var weirdSymbols = 0
        var transitions = 0
        var prevKind = -1 // 0=hangul, 1=latin, 2=digit, 3=weird

        for (ch in token) {
            val kind = when {
                isHangul(ch) -> { hangulCount++; 0 }
                ch in 'A'..'Z' -> { latinUpper++; 1 }
                ch in 'a'..'z' -> { latinLower++; 1 }
                ch in '0'..'9' -> { digitCount++; 2 }
                ch in WEIRD_SYMBOL_CHARS -> { weirdSymbols++; 3 }
                else -> -1
            }
            if (kind >= 0) {
                if (prevKind >= 0 && kind != prevKind) transitions++
                prevKind = kind
            }
        }

        // Allow clean #hashtag (starts with #, rest purely Hangul/Latin/digits, no weird symbols inside)
        if (weirdSymbols == 1 && rawToken.startsWith('#') && transitions <= 1 && (hangulCount > 0 || latinUpper + latinLower > 0)) {
            return false
        }

        // 1. Any weird OCR artifact symbol (#, {, }, |, <, >, \, =, ^, °, ã) mixed into a token
        if (weirdSymbols >= 1) return true

        // 2. 2+ script transitions inside one token (e.g. `1R스홀콤m호화카A-`, `표로습ET때하T`, `1J1LULTI1회`, `조53쁨`)
        //    Legitimate Korean+number/English words have <= 1 transition (`3개로`, `2014년생`, `Ken가`, `10%`, `60-70`).
        if (transitions >= 2) return true

        // 3. Hangul glued directly to uppercase Latin (`속곳T`, `콤MixpietR`, `패T를단`, `사t맛`)
        //    Exception: real Latin word + Korean particle (starts with Latin >= 2 chars, ends with 1–2 Hangul chars, e.g. `Ken가`, `KCON가`, `Mixpie의`)
        val latinCount = latinUpper + latinLower
        if (hangulCount > 0 && latinCount > 0) {
            val startsLatin = token.firstOrNull()?.let { it in 'A'..'Z' || it in 'a'..'z' } == true
            val endsHangul = token.lastOrNull()?.let { isHangul(it) } == true
            val isCleanLoanwordWithParticle = startsLatin && endsHangul && transitions == 1 && latinCount >= 2 && hangulCount <= 2
            if (!isCleanLoanwordWithParticle) return true
        }

        // 4. Nonsensical mixed-case Latin inside one word (e.g. `tBEEE`, `khafã`, `MixpietR`, `uIll`, `ADTIcTR`)
        if (latinUpper > 0 && latinLower > 0 && hangulCount == 0) {
            // Normal TitleCase (`Ken`, `Mixpie`, `School`, `Food`) has uppercase ONLY at index 0
            val upperAfterFirst = token.drop(1).count { it in 'A'..'Z' }
            if (upperAfterFirst >= 1) return true
        }

        // 5. Stray single isolated uppercase letter that isn't "I" or "A" (e.g. `E`, `T`, `R`, `B` floating as OCR noise)
        if (token.length == 1 && latinUpper == 1 && token != "I" && token != "A") {
            return true
        }

        return false
    }

    internal fun isGarbledLine(line: String): Boolean {
        val tokens = line.split(' ').filter { it.isNotBlank() }
        if (tokens.isEmpty()) return true
        var garbledTokens = 0
        var meaningfulTokens = 0
        for (t in tokens) {
            if (t.all { it in PUNCT_STRIP }) continue
            meaningfulTokens++
            if (isGarbledToken(t)) garbledTokens++
        }
        if (meaningfulTokens == 0) return true
        // If >= 50% of meaningful tokens on the line are garbled, drop the entire line
        return garbledTokens * 2 >= meaningfulTokens
    }

    /**
     * Trims a garbled tail appended to an otherwise clean Korean line
     * (common when bubble's built-in translation wraps onto the right/bottom of the last Korean line).
     * Example: `"오늘은 비 오니까 전 부쳐먹자 ~ 속곳T 화겠광핀~"` -> `"오늘은 비 오니까 전 부쳐먹자 ~"`
     */
    internal fun stripTrailingGarbledTokens(line: String): String {
        val tokens = line.split(' ').filter { it.isNotBlank() }
        if (tokens.size < 2) return line

        // Find the earliest garbled token that starts a trailing noisy suffix
        var firstGarbleIdx = -1
        for (i in tokens.indices) {
            if (isGarbledToken(tokens[i])) {
                firstGarbleIdx = i
                break
            }
        }
        if (firstGarbleIdx < 0) return line

        // Check if the prefix before firstGarbleIdx is clean Korean and the suffix from firstGarbleIdx onward is mostly noise
        val prefix = tokens.subList(0, firstGarbleIdx)
        val suffix = tokens.subList(firstGarbleIdx, tokens.size)
        val prefixHangulChars = prefix.sumOf { t -> t.count { isHangul(it) } }
        if (prefixHangulChars < 2) return line

        val suffixGarbled = suffix.count { isGarbledToken(it) }
        val suffixMeaningful = suffix.count { t -> !t.all { it in PUNCT_STRIP } }
        // If the suffix is short (<= 5 tokens) or has >= 35% garbled tokens (e.g. `속곳T 화겠광핀~`, `1R스홀콤m호화카A-`, `E . k현니 ....`),
        // strip the entire trailing noise tail cleanly.
        if (suffixMeaningful > 0 && (suffix.size <= 5 || suffixGarbled * 100 >= suffixMeaningful * 35)) {
            val cleanedPrefix = prefix.joinToString(" ").trim()
            if (cleanedPrefix.isNotEmpty()) return cleanedPrefix
        }
        return line
    }

    private fun isHangul(ch: Char): Boolean =
        ch in '\uAC00'..'\uD7A3' || ch in '\u3131'..'\u3163'
}
