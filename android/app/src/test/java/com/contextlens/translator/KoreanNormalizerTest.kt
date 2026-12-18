package com.contextlens.translator

import com.contextlens.translator.data.RegexRule
import com.contextlens.translator.nlp.KoreanNormalizer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class KoreanNormalizerTest {

    private val rules = listOf(
        RegexRule("(?<![그이저])때지", "돼지", "可愛拼法", "aegyo"),
        RegexRule("이댜(?=[\\s!?.,~]|$)", "이다", "撒嬌語尾", "aegyo"),
        RegexRule("(?<![가-힣])마니(?=[\\s!?.,~]|$)", "많이", "連音拼寫", "casual"),
        RegexRule("(?<![가-힣])조아", "좋아", "可愛拼寫", "aegyo"),
        RegexRule("(?<![가-힣])응안돼(?=[\\s!?.,~]|$)", "응 안 돼", "連寫斷詞", "casual"),
        RegexRule("먹구시프다", "먹고 싶다", "撒嬌連寫", "aegyo"),
        RegexRule("(?<![가-힣])어케(?=[\\s!?.,~]|$)", "어떻게", "口語縮寫", "casual"),
    )

    @Test
    fun compressesElongatedLaughAndPreservesToneCue() {
        val norm = KoreanNormalizer(rules)
        val res = norm.normalize("ㅋㅋㅋㅋㅋㅋㅋㅋㅋㅋㅋㅋ 진짜 웃겨!!!!")
        assertEquals("ㅋㅋㅋ 진짜 웃겨!!", res.normalized)
        assertTrue(res.charsSaved >= 9)
        assertTrue("laugh_heavy" in res.toneCues)
        assertTrue("excited" in res.toneCues)
    }

    @Test
    fun normalizesAegyoWithoutBreakingUnrelatedWords() {
        val norm = KoreanNormalizer(rules)
        assertEquals("진짜 돼지", norm.normalize("진짜 때지").normalized)
        assertEquals("그때지", norm.normalize("그때지").normalized) // must NOT become 그돼지
        assertEquals("정답이다", norm.normalize("정답이댜").normalized)
        assertTrue("aegyo" in norm.normalize("정답이댜").toneCues)
        assertEquals("많이 좋아해", norm.normalize("마니 조아해").normalized)
        assertEquals("응 안 돼", norm.normalize("응안돼").normalized)
        assertEquals("먹고 싶다", norm.normalize("먹구시프다").normalized)
        assertEquals("어떻게 알아?", norm.normalize("어케 알아?").normalized)
    }

    @Test
    fun disabledNormalizationLeavesTextIntact() {
        val norm = KoreanNormalizer(rules)
        val res = norm.normalize("ㅋㅋㅋㅋㅋㅋㅋㅋ 마니 조아", enabled = false)
        assertEquals("ㅋㅋㅋㅋㅋㅋㅋㅋ 마니 조아", res.normalized)
        assertFalse("laugh_heavy" in res.toneCues)
    }
}
