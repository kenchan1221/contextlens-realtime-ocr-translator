package com.contextlens.translator

import com.contextlens.translator.data.RuntimeSettings
import com.contextlens.translator.nlp.GlossaryEngine
import com.contextlens.translator.service.TranslationCoordinator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GlossaryEngineTest {

    @Test
    fun parsesJsonSkipsInvalidRegexAndMatchesTerms() {
        val engine = GlossaryEngine()
        val raw = """
            {
              "schema_version": 1,
              "id": "demo",
              "name": "Demo Pack",
              "version": "1.0.0",
              "terms": {
                "두쫀쿠": "杜拜 Q 彈餅乾",
                "파떡치": "蔥年糕烤雞",
                "망빙": "芒果冰沙",
                "텅": "空空如也"
              },
              "regex_rules": [
                {"pattern": "[invalid(", "replacement": "x"},
                {"pattern": "망빙먹구시프다", "replacement": "망빙 먹고 싶다"}
              ]
            }
        """.trimIndent()

        val pack = engine.parseAndActivate(raw, persist = false)
        assertEquals(1, pack.regexRules.size)
        val hits = engine.matchTerms("오늘 파떡치랑 망빙 먹고 싶어")
        assertEquals(setOf("파떡치", "망빙"), hits.map { it.term }.toSet())
        assertTrue(engine.matchTerms("텅").any { it.term == "텅" })
    }

    @Test
    fun fingerprintChangesWhenTermOrNicknameChanges() {
        val engine = GlossaryEngine()
        engine.upsertTerm("두쫀쿠", "杜拜 Q 彈餅乾")
        val fp1 = engine.fingerprint(RuntimeSettings(userNickname = "小明"))
        val fp2 = engine.fingerprint(RuntimeSettings(userNickname = "小華"))
        assertNotEquals(fp1, fp2)

        engine.upsertTerm("망빙", "芒果冰沙")
        val fp3 = engine.fingerprint(RuntimeSettings(userNickname = "小明"))
        assertNotEquals(fp1, fp3)
    }

    @Test
    fun cacheKeyDisambiguatesReplyToAndShortMessages() {
        val k1 = TranslationCoordinator.buildCacheKey("fp", "맞아요", "커피 좋아요?", "")
        val k2 = TranslationCoordinator.buildCacheKey("fp", "맞아요", "내일 쉬어요?", "")
        assertNotEquals(k1, k2)

        val s1 = TranslationCoordinator.buildCacheKey("fp", "들킴", "", "몰래 먹었지?")
        val s2 = TranslationCoordinator.buildCacheKey("fp", "들킴", "", "운동 안 갔지?")
        assertNotEquals(s1, s2)
    }

    @Test
    fun mergeBundledUpgradeAddsNewTermsWhilePreservingUserCustomizations() {
        val engine = GlossaryEngine()
        val saved = com.contextlens.translator.data.GlossaryPack(
            id = "korean_casual_v1",
            version = "1.0.0",
            terms = mapOf(
                "두쫀쿠" to "使用者自訂義",
                "커스텀" to "自訂詞",
            ),
        )
        val bundled = com.contextlens.translator.data.GlossaryPack(
            id = "korean_casual_v1",
            version = "1.1.0",
            terms = mapOf(
                "두쫀쿠" to "預設義",
                "사첵" to "Soundcheck（演唱會彩排／試音，사운드체크 縮寫）",
                "돼파" to "豬豬派對／大吃特吃派對（돼지파티 縮寫）",
            ),
        )

        val merged = engine.mergeBundledUpgrade(saved, bundled)
        assertEquals("1.1.0", merged.version)
        assertEquals("使用者自訂義", merged.terms["두쫀쿠"])
        assertEquals("自訂詞", merged.terms["커스텀"])
        assertEquals("Soundcheck（演唱會彩排／試音，사운드체크 縮寫）", merged.terms["사첵"])
        assertEquals("豬豬派對／大吃特吃派對（돼지파티 縮寫）", merged.terms["돼파"])
    }
}
