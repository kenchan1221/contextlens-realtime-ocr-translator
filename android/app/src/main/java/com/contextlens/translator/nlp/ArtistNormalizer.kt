package com.contextlens.translator.nlp

import kotlin.math.abs
import kotlin.math.min

/**
 * Normalizes OCR'd chatroom header titles into stable artist routing keys so kaomoji or symbol
 * OCR jitter (e.g. `하늘이 ᵔ•Θ•ᵔ` vs `하늘이 ^•O•^`) never splits one artist into duplicate rooms.
 */
object ArtistNormalizer {

    private val KEEP_CHAR_RE = Regex("[\uAC00-\uD7A3\u3130-\u318F\u4E00-\u9FFF\u3040-\u30FFa-zA-Z0-9]")
    private val KAOMOJI_RUN_RE = Regex("[\\p{S}\\p{Lm}^~_•·・ᵔᵕ˃˂><()（）\\[\\]]+[a-zA-Z0-9]{1,2}[\\p{S}\\p{Lm}^~_•·・ᵔᵕ˃˂><()（）\\[\\]]+")
    private val MULTI_SPACE_RE = Regex("\\s+")
    private val LEADING_NOISE_RE = Regex("^[<〈‹←\\s|｜]+")
    private val TRAILING_NOISE_RE = Regex("[⋮︙…Q🔍\\s|｜]+$")
    private val ONLY_TIME_OR_NUM_RE = Regex("^[\\d:.,/+\\-\\s]+$")
    private val SUBTITLE_NOISE_RE = Regex("^(?:bubble|artist|dear\\s*u|home|chats?|friends?|more|settings?|채팅|친구|더보기|聊天|好友|設定|設置|contextlens)(?:\\s*\\+?\\s*\\d*)?$", RegexOption.IGNORE_CASE)

    fun cleanDisplayName(raw: String): String {
        val collapsed = MULTI_SPACE_RE.replace(raw.replace('\n', ' ').trim(), " ")
        return collapsed
            .let { LEADING_NOISE_RE.replace(it, "") }
            .let { TRAILING_NOISE_RE.replace(it, "") }
            .trim()
            .take(40)
    }

    /** Returns an empty string if the raw title looks like UI noise / status bar / non-chat screen. */
    fun normalizeKey(raw: String): String {
        val cleaned = cleanDisplayName(raw)
        if (cleaned.isEmpty()) return ""
        if (ONLY_TIME_OR_NUM_RE.matches(cleaned)) return ""
        if (SUBTITLE_NOISE_RE.matches(cleaned)) return ""

        // Drop inline symbol-bracketed kaomoji eyes (e.g. `^•O•^`, `^•0•^`, `^o^`, `>w<`)
        // and symbol-heavy whitespace tokens without CJK/Hangul/Kana (e.g. `T_T`, `:D`, `o_o`).
        val stripped = KAOMOJI_RUN_RE.replace(cleaned, " ")
        val keptTokens = stripped.split(' ').filter { tok ->
            if (tok.isEmpty()) return@filter false
            var cjk = 0; var ascii = 0; var sym = 0
            for (ch in tok) {
                when {
                    ch in '\uAC00'..'\uD7A3' || ch in '\u3130'..'\u318F' || ch in '\u4E00'..'\u9FFF' || ch in '\u3040'..'\u30FF' -> cjk++
                    ch.isLetterOrDigit() && ch.code < 128 -> ascii++
                    else -> sym++
                }
            }
            if (cjk > 0) return@filter true
            if (ascii == 0) return@filter false
            // Drop kaomoji like `^•O•^`, `^o^`, `=3`, `:D`, `T_T` where symbols accompany <= 2 ASCII chars
            !(sym >= 1 && ascii <= 2) && !(sym >= ascii)
        }

        val sb = StringBuilder(stripped.length)
        for (tok in keptTokens) {
            for (ch in tok) {
                if (KEEP_CHAR_RE.matches(ch.toString())) {
                    sb.append(ch.lowercaseChar())
                }
            }
        }
        val key = sb.toString()
        if (key.isEmpty()) return ""
        if (ONLY_TIME_OR_NUM_RE.matches(key)) return ""
        if (SUBTITLE_NOISE_RE.matches(key)) return ""
        // Reject lone Latin digit/letter noise (allow single Hangul/CJK nicknames like "진")
        if (key.length == 1 && key[0].code < 0x3000) return ""
        return key
    }

    /**
     * Exact match first; fuzzy match (Levenshtein <= 1) only when both keys are >= 4 chars so
     * distinct 2–3 character Korean names (e.g. 지우/규진, 김민지/김민주) are never falsely merged.
     */
    fun isMatch(keyA: String, keyB: String): Boolean {
        if (keyA.isEmpty() || keyB.isEmpty()) return false
        if (keyA == keyB) return true
        val minLen = min(keyA.length, keyB.length)
        if (minLen < 4) return false
        return levenshteinAtMostOne(keyA, keyB)
    }

    internal fun levenshteinAtMostOne(a: String, b: String): Boolean {
        if (abs(a.length - b.length) > 1) return false
        var i = 0
        var j = 0
        var edits = 0
        while (i < a.length && j < b.length) {
            if (a[i] == b[j]) {
                i++; j++
            } else {
                edits++
                if (edits > 1) return false
                when {
                    a.length > b.length -> i++
                    b.length > a.length -> j++
                    else -> { i++; j++ }
                }
            }
        }
        if (i < a.length || j < b.length) edits++
        return edits <= 1
    }

    /** Formats 0..1439 minutes as "HH:mm". */
    fun formatTimeMin(min: Int?): String {
        if (min == null || min !in 0..1439) return ""
        return "%02d:%02d".format(min / 60, min % 60)
    }
}
