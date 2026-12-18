package com.contextlens.translator

import com.contextlens.translator.data.ContextTurn
import com.contextlens.translator.data.GlossaryPack
import com.contextlens.translator.data.MatchedTerm
import com.contextlens.translator.data.RouteDecision
import com.contextlens.translator.data.RouteTier
import com.contextlens.translator.data.RuntimeSettings
import com.contextlens.translator.data.TranslationRequestItem
import com.contextlens.translator.net.DeepSeekClient
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DeepSeekClientTest {

    @Test
    fun sendsBearerTextOnlyJsonAndFallsBackWithoutReasoningEffort() = runTest {
        val server = MockWebServer()
        server.enqueue(
            MockResponse()
                .setResponseCode(400)
                .setBody("""{"error":{"message":"reasoning_effort is not supported"}}""")
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(
                    """
                    {
                      "choices": [{
                        "message": {
                          "role": "assistant",
                          "content": "{\"translations\":[{\"id\":\"b_01\",\"translation\":\"嗯，不行\",\"tone_note\":\"堅決\",\"slang_notes\":[]}]}"
                        }
                      }],
                      "usage": {"prompt_tokens": 120, "completion_tokens": 24}
                    }
                    """.trimIndent()
                )
        )
        server.start()
        try {
            val client = DeepSeekClient(overrideBaseUrl = server.url("/").toString())
            val req = TranslationRequestItem(
                id = "b_01",
                originalText = "응안돼",
                normalizedText = "응 안 돼",
                replyToText = "내일 밤샐래",
                toneCues = setOf("casual"),
                matchedTerms = listOf(MatchedTerm("망빙", "芒果冰沙")),
            )
            val route = RouteDecision(RouteTier.STRONG, "deepseek-flash", "low", listOf("test"))
            val settings = RuntimeSettings(apiKey = "DS_SECRET_KEY", userNickname = "小明")

            val res = client.translateBatch(
                items = listOf(req),
                contextWindow = listOf(ContextTurn("오늘 뭐 먹지?")),
                glossary = GlossaryPack(terms = mapOf("망빙" to "芒果冰沙")),
                settings = settings,
                route = route,
            )

            assertEquals(1, res.size)
            assertEquals("嗯，不行", res[0].translation)
            assertEquals("堅決", res[0].toneNote)
            assertEquals("deepseek-flash", res[0].modelUsed)

            val first = server.takeRequest()
            assertEquals("/chat/completions", first.path)
            assertEquals("Bearer DS_SECRET_KEY", first.getHeader("Authorization"))
            val body1 = first.body.readUtf8()
            assertTrue(body1.contains("\"model\":\"deepseek-flash\""))
            assertTrue(body1.contains("\"reasoning_effort\":\"low\""))
            assertTrue(body1.contains("\"json_object\""))
            assertTrue(body1.contains("reply_to"))
            assertTrue(body1.contains("小明"))
            assertFalse(body1.contains("\"temperature\"")) // omitted when thinking is active
            assertFalse(body1.contains("image_url"))
            assertFalse(body1.contains("inlineData"))

            val second = server.takeRequest()
            val body2 = second.body.readUtf8()
            assertFalse(body2.contains("reasoning_effort"))
            assertTrue(body2.contains("\"temperature\"")) // included once non-thinking
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun streamsSseIncrementallyAndKeepsSystemPromptStatic() = runTest {
        val sseBody = listOf(
            """data: {"choices":[{"delta":{"content":"{\"translations\":["}}]}""",
            """data: {"choices":[{"delta":{"content":"{\"id\":\"b_01\",\"translation\":\"你好\"}"}}]}""",
            """data: {"choices":[{"delta":{"content":",{\"id\":\"b_02\",\"translation\":\"晚安\",\"tone_note\":\"親切\"}"}}]}""",
            """data: {"choices":[{"delta":{"content":"]}"}}]}""",
            "data: [DONE]",
            "",
        ).joinToString("\n") + "\n"

        val server = MockWebServer()
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/event-stream")
                .setBody(sseBody)
        )
        server.start()
        try {
            val client = DeepSeekClient(overrideBaseUrl = server.url("/").toString())
            val glossary = GlossaryPack(terms = mapOf("망빙" to "芒果冰沙", "파떡치" to "蔥年糕烤雞"))
            val settings = RuntimeSettings(apiKey = "K")
            val route = RouteDecision(RouteTier.LITE, "deepseek-flash", "none", listOf("simple"))

            // Verify system prompt stays identical when matched glossary terms differ (KV prefix cache)
            val p1 = client.buildPayload(
                listOf(TranslationRequestItem("b_01", "망빙", "망빙", matchedTerms = listOf(MatchedTerm("망빙", "芒果冰沙")))),
                emptyList(), glossary, settings, route, includeReasoningEffort = true, stream = true,
            )
            val p2 = client.buildPayload(
                listOf(TranslationRequestItem("b_01", "파떡치", "파떡치", matchedTerms = listOf(MatchedTerm("파떡치", "蔥年糕烤雞")))),
                emptyList(), glossary, settings, route, includeReasoningEffort = true, stream = true,
            )
            assertEquals(
                p1["messages"].toString().substringBefore("{\"role\":\"user\""),
                p2["messages"].toString().substringBefore("{\"role\":\"user\""),
            )
            assertTrue(p1.toString().contains("\\\"glossary\\\""))

            val partials = mutableListOf<String>()
            val items = listOf(
                TranslationRequestItem("b_01", "안녕", "안녕"),
                TranslationRequestItem("b_02", "잘자", "잘자"),
            )
            val finalRes = client.translateBatch(items, emptyList(), glossary, settings, route) { tr ->
                partials.add("${tr.id}:${tr.translation}")
            }
            assertEquals(listOf("b_01:你好", "b_02:晚安"), partials)
            assertEquals(2, finalRes.size)
            assertEquals("親切", finalRes[1].toneNote)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun translatesReplyDraftToKoreanWithContextAndStaticSystemPrompt() = runTest {
        val server = MockWebServer()
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(
                    """
                    {
                      "choices": [{
                        "message": {
                          "role": "assistant",
                          "content": "{\"suggestions\":[{\"label\":\"禮貌敬語\",\"korean\":\"저도 망빙 진짜 좋아해요!\",\"note\":\"自然熱情的敬語回覆\"},{\"label\":\"親切半語\",\"korean\":\"나도 망빙 완전 좋아해!\",\"note\":\"輕鬆親近的口語回覆\"}]}"
                        }
                      }]
                    }
                    """.trimIndent()
                )
        )
        server.start()
        try {
            val client = DeepSeekClient(overrideBaseUrl = server.url("/").toString())
            val glossary = GlossaryPack(terms = mapOf("망빙" to "芒果冰沙", "점메추" to "午餐菜單推薦"))
            val settings = RuntimeSettings(apiKey = "REPLY_KEY", userNickname = "小明")

            // Static system prompt across different matched glossary terms (KV prefix cache)
            val p1 = client.buildReplyPayload(
                "我也超愛芒果冰", emptyList(), listOf(MatchedTerm("망빙", "芒果冰沙")),
                glossary, settings, "deepseek-flash", includeReasoningEffort = true,
            )
            val p2 = client.buildReplyPayload(
                "推薦午餐", emptyList(), listOf(MatchedTerm("점메추", "午餐菜單推薦")),
                glossary, settings, "deepseek-flash", includeReasoningEffort = true,
            )
            assertEquals(
                p1["messages"].toString().substringBefore("{\"role\":\"user\""),
                p2["messages"].toString().substringBefore("{\"role\":\"user\""),
            )

            val res = client.translateReplyToKorean(
                draft = "我也超愛芒果冰！",
                contextWindow = listOf(ContextTurn("오늘 망빙 먹고 싶다")),
                matchedTerms = listOf(MatchedTerm("망빙", "芒果冰沙")),
                glossary = glossary,
                settings = settings,
            )

            assertEquals("我也超愛芒果冰！", res.draft)
            assertEquals(2, res.suggestions.size)
            assertEquals("禮貌敬語", res.suggestions[0].label)
            assertEquals("저도 망빙 진짜 좋아해요!", res.suggestions[0].korean)
            assertEquals("親切半語", res.suggestions[1].label)
            assertEquals("나도 망빙 완전 좋아해!", res.suggestions[1].korean)

            val req = server.takeRequest()
            assertEquals("Bearer REPLY_KEY", req.getHeader("Authorization"))
            val body = req.body.readUtf8()
            assertTrue(body.contains("\"model\":\"deepseek-flash\""))
            assertTrue(body.contains("\"reasoning_effort\":\"none\""))
            assertTrue(body.contains("오늘 망빙 먹고 싶다"))
            assertTrue(body.contains("我也超愛芒果冰！"))
            assertTrue(body.contains("망빙"))
            assertFalse(body.contains("image_url"))
            assertFalse(body.contains("inlineData"))
        } finally {
            server.shutdown()
        }
    }
}
