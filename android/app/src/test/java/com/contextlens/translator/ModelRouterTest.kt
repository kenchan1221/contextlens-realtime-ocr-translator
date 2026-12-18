package com.contextlens.translator

import com.contextlens.translator.data.MatchedTerm
import com.contextlens.translator.data.RouteTier
import com.contextlens.translator.data.RuntimeSettings
import com.contextlens.translator.data.TranslationRequestItem
import com.contextlens.translator.nlp.ModelRouter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelRouterTest {

    private val settings = RuntimeSettings(enableModelRouting = true)

    @Test
    fun routesSimpleShortMessageToLite() {
        val item = TranslationRequestItem("b_01", "오늘 날씨 좋다", "오늘 날씨 좋다")
        val decision = ModelRouter.route(listOf(item), settings)
        assertEquals(RouteTier.LITE, decision.tier)
        assertEquals("deepseek-flash", decision.model)
        assertEquals("none", decision.reasoningEffort)
    }

    @Test
    fun routesReplyToShortMessageToAtLeastStandard() {
        val item = TranslationRequestItem(
            id = "b_01",
            originalText = "응안돼",
            normalizedText = "응 안 돼",
            replyToText = "내일 밤샐래",
        )
        val decision = ModelRouter.route(listOf(item), settings)
        assertTrue(decision.tier == RouteTier.STANDARD || decision.tier == RouteTier.STRONG)
    }

    @Test
    fun routesLongIdiomAndSlangToStrong() {
        val longText = "요즘 내가 자주 가는 가게가 배달을 잘 안 열어서 고민인데, 사실 나 팔랑귀라서 친구가 파떡치랑 두쫀쿠랑 망빙 추천해주면 바로 흔들려"
        val item = TranslationRequestItem(
            id = "b_01",
            originalText = longText,
            normalizedText = longText,
            matchedTerms = listOf(
                MatchedTerm("파떡치", "蔥年糕烤雞"),
                MatchedTerm("두쫀쿠", "杜拜 Q 彈餅乾"),
                MatchedTerm("망빙", "芒果冰沙"),
            ),
        )
        val decision = ModelRouter.route(listOf(item), settings)
        assertEquals(RouteTier.STRONG, decision.tier)
        assertEquals("deepseek-flash", decision.model)
        assertEquals("none", decision.reasoningEffort)
    }

    @Test
    fun routesDialectOrSarcasmWithReplyToStrong() {
        val item = TranslationRequestItem(
            id = "b_01",
            originalText = "차 맞아요?",
            normalizedText = "차 맞아요?",
            replyToText = "따뜻한 차 드세요",
        )
        val decision = ModelRouter.route(listOf(item), settings)
        assertTrue(decision.tier == RouteTier.STANDARD || decision.tier == RouteTier.STRONG)
    }
}
