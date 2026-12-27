package com.contextlens.translator

import com.contextlens.translator.nlp.ArtistNormalizer
import com.contextlens.translator.nlp.BubbleTracker
import com.contextlens.translator.nlp.DedupeCandidate
import com.contextlens.translator.nlp.ExistingTimelineNode
import com.contextlens.translator.nlp.GlossaryEngine
import com.contextlens.translator.nlp.OcrLineCleaner
import com.contextlens.translator.nlp.ScreenTimelineNode
import com.contextlens.translator.nlp.TimelineOrderer
import com.contextlens.translator.nlp.TrackObservation
import com.contextlens.translator.vision.KoreanOcrEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ArtistAndTimelineTest {

    private fun hash(text: String, reply: String = ""): String =
        GlossaryEngine.sha1Hex("$text|$reply").take(16)

    private fun ex(
        id: Long,
        text: String,
        rank: Double,
        date: String? = null,
        confirmed: Boolean = date != null,
        timeMin: Int? = null,
    ) = ExistingTimelineNode(id, hash(text), text, "", rank, date, confirmed, timeMin)

    private fun sc(
        idx: Int,
        text: String,
        cy: Int,
        timeMin: Int? = null,
    ) = ScreenTimelineNode(idx, hash(text), text, "", cy, timeMin)

    @Test
    fun normalizesArtistKeyIgnoringKaomojiAndRejectsNoise() {
        assertEquals("하늘이", ArtistNormalizer.normalizeKey("하늘이 ᵔ•Θ•ᵔ"))
        assertEquals("하늘이", ArtistNormalizer.normalizeKey("하늘이 ^•O•^"))
        assertEquals("하늘이", ArtistNormalizer.normalizeKey("하늘이 ^•0•^"))
        assertEquals("하늘이", ArtistNormalizer.normalizeKey("하늘이^o^"))
        assertEquals("하늘이", ArtistNormalizer.normalizeKey("하늘이 T_T"))
        assertEquals("민서", ArtistNormalizer.normalizeKey("민서"))
        assertEquals("haneul", ArtistNormalizer.normalizeKey("  HANEUL ♡  "))
        assertEquals("abc", ArtistNormalizer.normalizeKey("A.B.C"))
        assertEquals("", ArtistNormalizer.normalizeKey("bubble + 4"))
        assertEquals("", ArtistNormalizer.normalizeKey("08:24"))
        assertEquals("", ArtistNormalizer.normalizeKey("   "))
        assertFalse(ArtistNormalizer.isMatch("김민지", "김민주"))
        assertTrue(ArtistNormalizer.isMatch("haneul", "haneu1"))
    }

    @Test
    fun parsesTimestampsAndDateDividers() {
        assertEquals(21 * 60 + 47, KoreanOcrEngine.parseTimestampMinutes("21:47"))
        assertEquals(2 * 60 + 5, KoreanOcrEngine.parseTimestampMinutes("02:05"))
        assertEquals(17 * 60 + 30, KoreanOcrEngine.parseTimestampMinutes("오후 5:30"))
        assertEquals(0 * 60 + 15, KoreanOcrEngine.parseTimestampMinutes("12:15 AM"))
        assertNull(KoreanOcrEngine.parseTimestampMinutes("hello world"))
        assertNull(KoreanOcrEngine.parseTimestampMinutes("25:09"))
        assertNull(KoreanOcrEngine.parseTimestampMinutes("103:21"))
        assertNull(KoreanOcrEngine.parseTimestampMinutes("18:32 AM"))

        val fixedToday = java.time.LocalDate.of(2026, 12, 19)
        assertEquals("2026-12-18", KoreanOcrEngine.parseDateDivider("2026年12月18日 星期五", fixedToday))
        assertEquals("2026-12-19", KoreanOcrEngine.parseDateDivider("2026년 12월 19일 토요일", fixedToday))
        assertEquals("2026-01-05", KoreanOcrEngine.parseDateDivider("2026. 1. 5.", fixedToday))
        assertEquals("2026-12-18", KoreanOcrEngine.parseDateDivider("Dec 18, 2026", fixedToday))
        assertEquals("2026-12-18", KoreanOcrEngine.parseDateDivider("12月18日", fixedToday))
        assertEquals("2026-12-19", KoreanOcrEngine.parseDateDivider("今天", fixedToday))
        assertEquals("2026-12-18", KoreanOcrEngine.parseDateDivider("昨天", fixedToday))
        assertEquals("2026-12-19", KoreanOcrEngine.parseDateDivider("Today", fixedToday))
        assertNull(KoreanOcrEngine.parseDateDivider("bubble + 4", fixedToday))
    }

    @Test
    fun strictModeRoutesUnanchoredNoDividerJumpToPendingWithoutGuessing() {
        // DB has day7 and day9 verified
        val verified = listOf(
            ex(1, "day7 오후 메시지", 1000.0, "2026-12-17", timeMin = 15 * 60),
            ex(2, "day9 오후 메시지", 2000.0, "2026-12-19", timeMin = 15 * 60),
        )
        // User jumps blindly past day7 into day6 with NO date divider and NO anchor overlap
        val screen = listOf(
            sc(0, "알 수 없는 날 첫 번째", 250, 20 * 60),
            sc(1, "알 수 없는 날 두 번째", 420, 20 * 60 + 2),
        )
        val plan = TimelineOrderer.planStrict(verified, emptyMap(), screen, emptyList(), nextNewBatchId = 101L)
        // Must NOT pollute verified timeline!
        assertTrue(plan.verifiedInserted.isEmpty())
        assertEquals(101L, plan.targetPendingBatchId)
        assertEquals(2, plan.pendingInserted.size)
        assertNull(plan.pendingInserted[0].sentDate)
        assertTrue(plan.pendingInserted[0].orderRank < plan.pendingInserted[1].orderRank)
    }

    @Test
    fun overlappingPendingPagesStitchAndAutoHealWhenDateDividerAppears() {
        val verified = listOf(
            ex(1, "day7 오후 메시지", 1000.0, "2026-12-17", timeMin = 15 * 60),
            ex(2, "day9 오후 메시지", 2000.0, "2026-12-19", timeMin = 15 * 60),
        )
        // Batch 101 holds previously scanned [C, D] (no date yet)
        val batch101 = listOf(
            ex(10, "day8 세 번째 문장", 1000.0, date = null, confirmed = false, timeMin = 20 * 60),
            ex(11, "day8 네 번째 문장", 2000.0, date = null, confirmed = false, timeMin = 20 * 60),
        )
        // Page 2 scrolls up, overlaps C, still no divider -> stitches B into batch 101
        val page2 = listOf(
            sc(0, "day8 두 번째 문장", 220, 20 * 60),
            sc(1, "day8 세 번째 문장", 380, 20 * 60),
        )
        val p2 = TimelineOrderer.planStrict(verified, mapOf(101L to batch101), page2, emptyList(), nextNewBatchId = 102L)
        assertTrue(p2.verifiedInserted.isEmpty())
        assertEquals(101L, p2.targetPendingBatchId)
        assertEquals(1, p2.pendingInserted.size)
        assertTrue(p2.pendingInserted[0].orderRank < 1000.0)

        // Page 3 scrolls up, sees 2026-12-18 divider above A and overlaps B -> auto-heals entire batch 101!
        val updated101 = listOf(ex(9, "day8 두 번째 문장", 0.0, null, false, 20 * 60)) + batch101
        val page3 = listOf(
            sc(0, "day8 첫 번째 문장", 320, 20 * 60),
            sc(1, "day8 두 번째 문장", 480, 20 * 60),
        )
        val p3 = TimelineOrderer.planStrict(
            verified = verified,
            pendingByBatch = mapOf(101L to updated101),
            screen = page3,
            dateDividers = listOf(180 to "2026-12-18"),
            nextNewBatchId = 103L,
        )
        assertEquals(2, p3.verifiedInserted.size)
        assertEquals("2026-12-18", p3.verifiedInserted[0].sentDate)
        assertEquals(1, p3.batchesToPromote.size)
        assertEquals(101L, p3.batchesToPromote[0].batchId)
        assertEquals("2026-12-18", p3.batchesToPromote[0].resolvedDate)
        assertNull(p3.targetPendingBatchId)

        // Simulate promoting batch 101 after A(id=20), B(id=21) were inserted between day7(1) and day9(2)
        val verifiedAfter = listOf(
            ex(1, "day7 오후 메시지", 1000.0, "2026-12-17", timeMin = 15 * 60),
            ex(20, "day8 첫 번째 문장", 1333.0, "2026-12-18", timeMin = 20 * 60),
            ex(21, "day8 두 번째 문장", 1666.0, "2026-12-18", timeMin = 20 * 60),
            ex(2, "day9 오후 메시지", 2000.0, "2026-12-19", timeMin = 15 * 60),
        )
        val promo = TimelineOrderer.planBatchPromotion(verifiedAfter, updated101, "2026-12-18")
        assertEquals(listOf(9L), promo.duplicateBatchIds)
        assertEquals(listOf(1L, 20L, 21L, 10L, 11L, 2L), promo.orderedIds)
    }

    @Test
    fun dividerSplitsScreenStrictlyBelowVerifiedAndAbovePending() {
        val screen = listOf(
            sc(0, "전날 밤늦은 메시지", 180, 23 * 60 + 55),
            sc(1, "오늘 첫 번째 인사", 480, 9 * 60 + 10),
        )
        val plan = TimelineOrderer.planStrict(
            verified = emptyList(),
            pendingByBatch = emptyMap(),
            screen = screen,
            dateDividers = listOf(320 to "2026-12-19"),
            nextNewBatchId = 55L,
        )
        assertEquals(1, plan.verifiedInserted.size)
        assertEquals(1, plan.verifiedInserted[0].screenIndex)
        assertEquals("2026-12-19", plan.verifiedInserted[0].sentDate)
        // Above divider stays pending (never guessed as 12-18 since artist might have skipped 12-18)
        assertEquals(55L, plan.targetPendingBatchId)
        assertEquals(1, plan.pendingInserted.size)
        assertEquals(0, plan.pendingInserted[0].screenIndex)
    }

    @Test
    fun repeatedReactionsOnAnOlderPageCannotConfirmTheDateOrPromoteItsBatch() {
        val boundary = listOf(
            sc(0, "마지막 버스를 탔어요", 180, 1438),
            sc(1, "오늘 첫 출발입니다", 420, 2),
            sc(2, "ㅋㅋㅋ", 570, 21),
            sc(3, "다음 정류장입니다", 720, 22),
            sc(4, "ㅋㅋㅋ", 870, 23),
        )
        val first = TimelineOrderer.planStrict(
            emptyList(), emptyMap(), boundary, listOf(300 to "2026-05-10"), 1L,
        )
        val verified = first.verifiedInserted.map { p ->
            ex(p.screenIndex.toLong(), boundary[p.screenIndex].normalizedText, p.orderRank, p.sentDate, true, p.sentTimeMin)
        }
        val pending = first.pendingInserted.map { p ->
            ex(10L, boundary[p.screenIndex].normalizedText, p.orderRank, timeMin = p.sentTimeMin)
        }
        val older = listOf(
            sc(0, "창문을 열었어요", 240),
            sc(1, "ㅋㅋㅋ", 390, 21),
            sc(2, "와!", 690, 370),
            sc(3, "ㅋㅋㅋ", 840),
            sc(4, "마지막 버스를 탔어요", 1140, 1438),
        )
        val next = TimelineOrderer.planStrict(verified, mapOf(1L to pending), older, emptyList(), 2L)
        assertEquals(0, next.verifiedMatched.size)
        assertTrue(next.verifiedInserted.isEmpty())
        assertTrue(next.batchesToPromote.isEmpty())
        assertEquals(1L, next.targetPendingBatchId)
        assertEquals(listOf(0, 1, 2, 3), next.pendingInserted.map { it.screenIndex })
    }

    @Test
    fun dividerRulesOutEvenAnExactMatchUntilAnEarlierDateIsSeen() {
        val recurring = "이동을 시작합니다"
        val verified = listOf(ex(1, recurring, 1000.0, "2026-05-10", timeMin = 450))
        val first = TimelineOrderer.planStrict(
            verified, emptyMap(), listOf(sc(0, recurring, 200, 450), sc(1, "새로운 여정이에요", 550)),
            listOf(340 to "2026-05-10"), 10L,
        )
        assertEquals(listOf(0), first.pendingInserted.map { it.screenIndex })
        assertEquals(listOf(1), first.verifiedInserted.map { it.screenIndex })
        assertEquals("2026-05-10", first.pendingBeforeDate)
        val pending = listOf(
            ex(2, recurring, first.pendingInserted.single().orderRank, timeMin = 450)
                .copy(pendingBeforeDate = first.pendingBeforeDate)
        )
        val page = listOf(sc(0, "출발을 준비해요", 180), sc(1, recurring, 450, 450))
        val next = TimelineOrderer.planStrict(verified, mapOf(10L to pending), page, emptyList(), 11L)
        assertTrue(next.verifiedInserted.isEmpty())
        assertTrue(next.batchesToPromote.isEmpty())
        assertEquals(10L, next.targetPendingBatchId)
        assertEquals("2026-05-10", next.pendingBeforeDate)

        val dated = TimelineOrderer.planStrict(verified, mapOf(10L to pending), page, listOf(80 to "2026-05-07"), 12L)
        assertEquals("2026-05-07", dated.batchesToPromote.single().resolvedDate)
    }

    @Test
    fun repeatedDailyAnnouncementRequiresAnUnambiguousNeighbour() {
        val recurring = "점심시간이 되었습니다"
        val verified = listOf(
            ex(1, recurring, 1000.0, "2026-03-02"),
            ex(2, "오늘 메뉴는 감자예요", 2000.0, "2026-03-05"),
            ex(3, recurring, 3000.0, "2026-03-05"),
        )
        val page = listOf(sc(0, recurring, 300), sc(1, "맛있게 먹어요", 450))
        val ambiguous = TimelineOrderer.planStrict(verified, emptyMap(), page, emptyList(), 10L)
        assertTrue(ambiguous.verifiedInserted.isEmpty())
        assertEquals(2, ambiguous.pendingInserted.size)
        val distinct = listOf(sc(0, "오늘 메뉴는 감자예요", 150)) + page.map { it.copy(index = it.index + 1) }
        val dated = TimelineOrderer.planStrict(verified, emptyMap(), distinct, emptyList(), 11L)
        assertEquals("2026-03-05", dated.verifiedInserted.single().sentDate)
        assertEquals(listOf(2L, 3L), dated.verifiedMatched.map { it.existingId })
    }

    @Test
    fun aLateDividerSplitsAnUndatedScanBeforeOnlyTheLowerPartIsPromoted() {
        val page = listOf(
            sc(0, "저녁 운동을 마쳤어요", 220),
            sc(1, "아침 운동을 시작해요", 580),
            sc(2, "같이 달려 볼까요", 740, 500),
        )
        val blind = TimelineOrderer.planStrict(emptyList(), emptyMap(), page, emptyList(), 71L)
        val stored = blind.pendingInserted.map { p ->
            ex(30L + p.screenIndex, page[p.screenIndex].normalizedText, p.orderRank, timeMin = p.sentTimeMin)
        }
        val seen = TimelineOrderer.planStrict(
            emptyList(), mapOf(71L to stored), page.take(2), listOf(400 to "2026-04-02"), 72L,
        )
        assertEquals(listOf(30L), seen.pendingMatched.map { it.existingId })
        assertEquals("2026-04-02", seen.pendingBeforeDate)
        assertEquals(listOf(1), seen.verifiedInserted.map { it.screenIndex })
        assertEquals("2026-04-02", seen.batchesToPromote.single().resolvedDate)
        assertFalse(seen.targetPendingBatchId == seen.batchesToPromote.single().batchId)
        assertEquals(mapOf(31L to 72L, 32L to 72L), seen.pendingMoves)
    }

    @Test
    fun unseenPrefixOfABatchIsNotPulledBelowANewDivider() {
        val batch = listOf(
            ex(1, "어느 날인지 몰라요", 1000.0),
            ex(2, "도서관에 도착했어", 2000.0, timeMin = 2),
            ex(3, "여기서 기다릴게", 3000.0),
        )
        val screen = listOf(sc(0, "집에서 나왔어요", 400, 2), sc(1, "도서관에 도착했어", 550, 2))
        val plan = TimelineOrderer.planStrict(emptyList(), mapOf(20L to batch), screen, listOf(300 to "2026-04-03"), 21L)
        val promo = plan.batchesToPromote.single()
        val promoted = batch.filter { (plan.pendingMoves[it.id] ?: 20L) == promo.batchId }
        assertEquals(listOf(2L, 3L), promoted.map { it.id })
    }

    @Test
    fun scrollingUpWithVerifiedAnchorDoesNotCrossUnmarkedMidnightWrap() {
        val verified = listOf(
            ex(1, "오늘 오후 다섯 시", 1000.0, "2026-12-19", timeMin = 17 * 60),
        )
        val screen = listOf(
            sc(0, "어제 자정 직전 인사", 200, 23 * 60 + 59), // >= 60 min jump above 17:00
            sc(1, "오늘 오후 두 시", 360, 14 * 60),
            sc(2, "오늘 오후 다섯 시", 520, 17 * 60),
        )
        val plan = TimelineOrderer.planStrict(verified, emptyMap(), screen, emptyList(), nextNewBatchId = 77L)
        // 14:00 attaches to verified 17:00 strictly before it
        assertEquals(1, plan.verifiedInserted.size)
        assertEquals(1, plan.verifiedInserted[0].screenIndex)
        assertTrue(plan.verifiedInserted[0].orderRank < 1000.0)
        // 23:59 does NOT get stamped as 2026-12-19 or guessed as 12-18; routed safely to pending
        assertEquals(77L, plan.targetPendingBatchId)
        assertEquals(1, plan.pendingInserted.size)
        assertEquals(0, plan.pendingInserted[0].screenIndex)
    }

    @Test
    fun missingSideClockDoesNotHideAWrapOrBindUntimedBubblesToEitherDay() {
        val verified = listOf(ex(1, "아침이 밝았어요", 1000.0, "2026-03-09", timeMin = 4))
        val screen = listOf(
            sc(0, "불을 끄고 잘게요", 150, 1438),
            sc(1, "좋은 꿈 꿔요", 300),
            sc(2, "아침이 밝았어요", 560),
        )
        val plan = TimelineOrderer.planStrict(verified, emptyMap(), screen, emptyList(), 90L)
        assertTrue(plan.verifiedInserted.isEmpty())
        assertEquals(listOf(1L), plan.verifiedMatched.map { it.existingId })
        assertEquals(listOf(listOf(0), listOf(1)), plan.pendingBatches.map { b -> b.inserted.map { it.screenIndex } })
        assertEquals(2, plan.pendingBatches.map { it.batchId }.distinct().size)
    }

    @Test
    fun manualPromotionInsertsDay6BeforeDay7() {
        val verified = listOf(
            ex(1, "day7 메시지", 1000.0, "2026-12-17", timeMin = 15 * 60),
            ex(2, "day9 메시지", 2000.0, "2026-12-19", timeMin = 15 * 60),
        )
        val batch = listOf(
            ex(30, "day6 첫 문장", 1000.0, null, false, 20 * 60),
            ex(31, "day6 둘째 문장", 2000.0, null, false, 20 * 60 + 1),
        )
        val promo = TimelineOrderer.planBatchPromotion(verified, batch, "2026-12-16")
        assertTrue(promo.duplicateBatchIds.isEmpty())
        assertEquals(listOf(30L, 31L, 1L, 2L), promo.orderedIds)
    }

    @Test
    fun multiBatchSameDayPromotionOrdersMorningEveningAndLateNightByTime() {
        // Simulate promoting 3 separate batches from the same day (12-18) in arbitrary selection order
        val lateNight = listOf(ex(103, "밤 늦게 한 마디", 1000.0, null, false, 23 * 60 + 30))
        val morning = listOf(ex(101, "아침 인사예요", 1000.0, null, false, 9 * 60 + 15))
        val evening = listOf(ex(102, "저녁 먹었어요", 1000.0, null, false, 19 * 60 + 10))

        // Start with lateNight promoted first
        val p1 = TimelineOrderer.planBatchPromotion(emptyList(), lateNight, "2026-12-18")
        assertEquals(listOf(103L), p1.orderedIds)

        val v1 = listOf(ex(103, "밤 늦게 한 마디", 1000.0, "2026-12-18", true, 23 * 60 + 30))
        val p2 = TimelineOrderer.planBatchPromotion(v1, morning, "2026-12-18")
        assertEquals(listOf(101L, 103L), p2.orderedIds)

        val v2 = listOf(
            ex(101, "아침 인사예요", 1000.0, "2026-12-18", true, 9 * 60 + 15),
            ex(103, "밤 늦게 한 마디", 2000.0, "2026-12-18", true, 23 * 60 + 30),
        )
        val p3 = TimelineOrderer.planBatchPromotion(v2, evening, "2026-12-18")
        assertEquals(listOf(101L, 102L, 103L), p3.orderedIds)
    }

    @Test
    fun ocrLineCleanerStripsBuiltInTranslationGarbleAndDropsPureNoise() {
        assertEquals(
            "저두 없어서 혼자 갑니다",
            OcrLineCleaner.cleanBubbleLines(listOf("저두 없어서 혼자 갑니다", "#난효A' Ff-스이")),
        )
        assertEquals(
            "오늘은 비 오니까 전 부쳐먹자 ~",
            OcrLineCleaner.cleanBubbleLines(listOf("오늘은 비 오니까 전 부쳐먹자 ~ 속곳T 화겠광핀~")),
        )
        assertEquals(
            "완전!!! 친구나 가족끼리 와서 떠들면서 하시는 분들 많앙 ! ! !",
            OcrLineCleaner.cleanBubbleLines(listOf("완전!!! 친구나 가족끼리 와서 떠들면서 하시는 분들 많앙 ! ! ! 1R스홀콤m호화카A-")),
        )
        assertEquals("", OcrLineCleaner.cleanBubbleLines(listOf("1J1LULTI1회.")))
        assertEquals("", OcrLineCleaner.cleanBubbleLines(listOf(". -ㅜ-ㅋ<l21\"CI3")))
        assertEquals("", OcrLineCleaner.cleanBubbleLines(listOf("AL ㅜL uIll ㅋnlL")))
        assertEquals("", OcrLineCleaner.cleanBubbleLines(listOf("표로습ET때하T 이")))
    }

    @Test
    fun ocrLineCleanerPreservesCleanKoreanEnglishAndNumbers() {
        assertEquals(
            "Ken 안녕하세요오!!! 앞으로 좋은 추억 만들어요",
            OcrLineCleaner.cleanBubbleLines(listOf("Ken 안녕하세요오!!! 앞으로 좋은 추억 만들어요")),
        )
        assertEquals(
            "10% 진행중이야",
            OcrLineCleaner.cleanBubbleLines(listOf("10% 진행중이야")),
        )
        assertEquals(
            "3개로 나눠져있드랑",
            OcrLineCleaner.cleanBubbleLines(listOf("3개로 나눠져있드랑")),
        )
        assertEquals(
            "AAA 시상식 때 진짜 멋있었어",
            OcrLineCleaner.cleanBubbleLines(listOf("AAA 시상식 때 진짜 멋있었어")),
        )
    }

    @Test
    fun standaloneJamoPassTheSameFiltersAsOrdinaryKoreanBubbles() {
        fun accepted(raw: String): Boolean {
            val body = OcrLineCleaner.cleanBubbleLines(listOf(raw))
            return !KoreanOcrEngine.isVoiceNoteText(body) && KoreanOcrEngine.isTranslatable(body)
        }
        assertTrue(accepted("ㅠㅠ"))
        assertTrue(accepted("ㅜ ㅜ"))
        assertTrue(accepted("ㅋㅋㅋ"))
        assertTrue(accepted("고마워"))
        assertFalse(accepted("0:04"))
        assertFalse(accepted("TT"))
        assertFalse(accepted("..."))
    }

    @Test
    fun fuzzyHangulAnchorStitchesPendingFramesDespiteOcrJitter() {
        // Frame 1 created pending batch 500 with slightly noisy punctuation
        val pending500 = listOf(
            ex(10, "하다가 쫌 지루해서 얘 시작해쏘. ㅋㅋㅋ ㅋ", 1000.0, null, false, 23 * 60 + 50),
            ex(11, "같이 하는 중이야", 2000.0, null, false, 23 * 60 + 51),
        )
        // Frame 2 (0.5s later while scrolling) has minor OCR jitter (comma instead of period, spacing diff) + 1 new message
        val frame2 = listOf(
            sc(0, "하다가 쫌 지루해서 얘 시작해쏘, ㅋㅋㅋㅋ", 200, 23 * 60 + 50),
            sc(1, "같이하는 중이야", 360, 23 * 60 + 51),
            sc(2, "뭐를 더 먼저 완성할 거 같아?", 520, 23 * 60 + 52),
        )
        val plan = TimelineOrderer.planStrict(
            verified = emptyList(),
            pendingByBatch = mapOf(500L to pending500),
            screen = frame2,
            dateDividers = emptyList(),
            nextNewBatchId = 999L,
        )
        // Must stitch into existing batch 500 (NOT spawn new batch 999) and only insert the 1 truly new message!
        assertEquals(500L, plan.targetPendingBatchId)
        assertEquals(2, plan.pendingMatched.size)
        assertEquals(1, plan.pendingInserted.size)
        assertEquals(2, plan.pendingInserted[0].screenIndex)
    }

    @Test
    fun movingPageKeepsOneJitteredBubbleAndAllSeparateReactions() {
        val original = listOf(
            sc(0, "오늘과일바구니야", 260),
            sc(1, "점심은 같이 먹자", 420),
            sc(2, "언제 출발할까요", 580),
            sc(3, "ㅋㅋㅋ", 730),
            sc(4, "ㅋㅋㅋ", 880),
        )
        val first = TimelineOrderer.planStrict(emptyList(), emptyMap(), original, emptyList(), 5L)
        val stored = first.pendingInserted.map { p ->
            ex(10L + p.screenIndex, original[p.screenIndex].normalizedText, p.orderRank)
        }
        val jitter = "오늘과일파구니야"
        val moved = listOf(
            sc(0, jitter, 316).copy(sourceHash = hash(jitter, "무슨 과일이에요"), replyToText = "무슨 과일이에요"),
            sc(1, "점심은 같이 먹자", 477),
            sc(2, "언제 출발할까요", 636),
            sc(3, "ㅋㅋㅋ", 785),
            sc(4, "ㅋㅋㅋ", 936),
            sc(5, "ㅋㅋㅋ", 1085),
        )
        val centers = stored.zip(original).associate { (row, bubble) -> row.id to bubble.centerY }
        val second = TimelineOrderer.planStrict(emptyList(), mapOf(5L to stored), moved, emptyList(), 6L, centers)
        assertEquals(stored.map { it.id }, second.pendingMatched.map { it.existingId })
        assertEquals(listOf(5), second.pendingInserted.map { it.screenIndex })
    }

    @Test
    fun partialEdgeBubbleCanShiftLessThanItsUnclippedNeighbours() {
        val pending = listOf(
            ex(1, "꽃시장에 가는 길", 1000.0),
            ex(2, "선물을 고르는 중", 2000.0),
            ex(3, "오늘은 장미로 할게요", 3000.0),
        )
        val moved = listOf(sc(0, "꽃시장에 가는 길", 930), sc(1, "선물을 고르는 중", 1090), sc(2, "오늘은 장미로 할게요", 1220))
        val plan = TimelineOrderer.planStrict(
            emptyList(), mapOf(8L to pending), moved, emptyList(), 9L,
            previousCenters = mapOf(1L to 820, 2L to 980, 3L to 1140),
        )
        assertEquals(listOf(1L, 2L, 3L), plan.pendingMatched.map { it.existingId })
        assertTrue(plan.pendingInserted.isEmpty())
    }

    @Test
    fun oneRecentEdgeMatchCanContinueAPendingRunButNotOnLaughterAlone() {
        fun scroll(previous: String, current: String) = TimelineOrderer.planStrict(
            emptyList(),
            mapOf(10L to listOf(
                ex(1, previous, 1000.0).copy(pendingBeforeDate = "2026-05-08"),
                ex(2, "이제 집에 갑니다", 2000.0).copy(pendingBeforeDate = "2026-05-08"),
            )),
            listOf(sc(0, "기차가 도착했어", 500), sc(1, current, 850)), emptyList(), 11L,
            previousCenters = mapOf(1L to 550, 2L to 900),
        )
        val jump = scroll("ㅋㅋㅋ", "ㅋㅋㅋ")
        assertEquals(11L, jump.targetPendingBatchId)
        assertEquals(2, jump.pendingInserted.size)
        val continued = scroll("기다려!", "기다려")
        assertEquals(10L, continued.targetPendingBatchId)
        assertEquals("2026-05-08", continued.pendingBeforeDate)
        assertEquals(listOf(1L), continued.pendingMatched.map { it.existingId })
        assertTrue(continued.verifiedInserted.isEmpty())
    }

    @Test
    fun promotionReusesTheFrameAlignmentIncludingTiedAndMissingClocks() {
        val day = "2026-04-12"
        val batch = listOf(
            ex(1, "주말나들이갈거야", 1000.0, timeMin = 2),
            ex(2, "한강에서 만나요", 2000.0, timeMin = 2),
            ex(3, "ㅋㅋㅋ", 3000.0),
            ex(4, "돗자리 챙겨 올게", 4000.0, timeMin = 4),
        )
        val scanned = listOf(
            sc(0, "비가 그쳤어요", 210, 2),
            sc(1, "주말나둘이갈거야", 360),
            sc(2, "한강에서 만나요", 510, 2),
            sc(3, "ㅋㅋㅋ", 660),
        )
        val plan = TimelineOrderer.planStrict(
            emptyList(), mapOf(51L to batch), scanned, listOf(100 to day), 52L,
            previousCenters = mapOf(1L to 180, 2L to 330, 3L to 480, 4L to 630),
        )
        val inserted = plan.verifiedInserted.map { p ->
            ex(10L + p.screenIndex, scanned[p.screenIndex].normalizedText, p.orderRank, day, true, p.sentTimeMin)
        }
        val join = plan.batchesToPromote.single()
        val merged = TimelineOrderer.planBatchPromotion(
            inserted, batch, join.resolvedDate, join.linkedIds(inserted.map { it.id }.toLongArray()),
        )
        assertEquals(listOf(10L, 11L, 12L, 13L, 4L), merged.orderedIds)
        assertEquals(listOf(1L, 2L, 3L), merged.duplicateBatchIds)
        assertEquals(2, inserted[1].sentTimeMin)
    }

    @Test
    fun aShortSignOffAtTheLiveTailNeedsCorroborationBeforeDatingTheNextPage() {
        // 15 morning verified messages on 2026-12-20 ending with short sign-off "ㅂㅂ"
        val verified = (1..14).map { idx ->
            ex(idx.toLong(), "아침 메시지 번호 $idx", idx * 1000.0, "2026-12-20", true, 9 * 60 + idx)
        } + ex(15L, "ㅂㅂ", 15_000.0, "2026-12-20", true, 9 * 60 + 20)

        // Afternoon screen: top shows only morning's short "ㅂㅂ" (without OCR timestamp), below are 3 new afternoon messages
        val afternoonScreen = listOf(
            sc(0, "ㅂㅂ", 180, null),
            sc(1, "오후에 다시 왔어!", 320, 15 * 60 + 10),
            sc(2, "점심 맛있게 먹었어?", 460, 15 * 60 + 11),
            sc(3, "난 방금 연습 끝남", 600, 15 * 60 + 12),
        )
        val plan = TimelineOrderer.planStrict(verified, emptyMap(), afternoonScreen, emptyList(), nextNewBatchId = 888L)
        assertTrue(plan.verifiedMatched.isEmpty())
        assertTrue(plan.verifiedInserted.isEmpty())
        assertEquals(4, plan.pendingInserted.size)

        val overlap = listOf(sc(0, "아침 메시지 번호 14", 40, 9 * 60 + 14)) +
            afternoonScreen.map { it.copy(index = it.index + 1) }
        val confirmed = TimelineOrderer.planStrict(verified, emptyMap(), overlap, emptyList(), 889L)
        assertEquals(listOf(14L, 15L), confirmed.verifiedMatched.map { it.existingId })
        assertEquals(3, confirmed.verifiedInserted.size)
        assertTrue(confirmed.verifiedInserted.all { it.sentDate == "2026-12-20" && it.dateConfirmed })
        assertNull(confirmed.targetPendingBatchId)
    }

    @Test
    fun daytimeOcrTimestampMisreadDoesNotBreakSameDayInheritance() {
        val verified = listOf(
            ex(1L, "보컬실에 있었는데", 1000.0, "2026-12-20", true, 14 * 60 + 28),
        )
        // Middle message has 1-digit OCR timestamp misread ("04:29" instead of "14:29")
        val screen = listOf(
            sc(0, "보컬실에 있었는데", 200, 14 * 60 + 28),
            sc(1, "갑자기 부르셔서 같이했어", 360, 4 * 60 + 29),
            sc(2, "등만 나왔다", 520, 14 * 60 + 30),
        )
        val plan = TimelineOrderer.planStrict(verified, emptyMap(), screen, emptyList(), nextNewBatchId = 777L)
        assertEquals(2, plan.verifiedInserted.size)
        assertTrue(plan.verifiedInserted.all { it.sentDate == "2026-12-20" && it.dateConfirmed })
        assertNull(plan.verifiedInserted.first().sentTimeMin)
        assertNull(plan.targetPendingBatchId)
    }

    @Test
    fun laterClocksCanDisproveAStaleReactionClockWithoutReorderingBubbles() {
        val day = "2026-05-02"
        val stored = listOf(
            ex(1, "곧 도착할 거예요", 1000.0, day),
            ex(2, "ㅋㅋㅋ", 2000.0, day, timeMin = 21),
            ex(3, "다음에 또 만나요", 3000.0, day, timeMin = 370),
        )
        val page = listOf(
            sc(0, "곧 도착할 거예요", 260, 369),
            sc(1, "ㅋㅋㅋ", 410),
            sc(2, "다음에 또 만나요", 560, 370),
        )
        val plan = TimelineOrderer.planStrict(stored, emptyMap(), page, emptyList(), 31L)
        assertEquals(listOf(1L, 2L, 3L), plan.verifiedMatched.map { it.existingId })
        assertEquals(listOf(369, null, 370), plan.verifiedMatched.map { it.updatedSentTimeMin })
        assertTrue(plan.verifiedMatched[1].metadataChanged)

        val corrected = page.toMutableList().also { it[1] = it[1].copy(sentTimeMin = 369) }
        val fresh = TimelineOrderer.planStrict(
            stored, emptyMap(), corrected, emptyList(), 32L, mapOf(1L to 180, 2L to 330, 3L to 480),
        )
        assertEquals(listOf(369, 369, 370), fresh.verifiedMatched.map { it.updatedSentTimeMin })
        assertTrue(fresh.verifiedInserted.isEmpty())
    }

    @Test
    fun offscreenClockStillBoundsANewReadingAtThePageEdge() {
        val pending = listOf(
            ex(1, "여기 모여 주세요", 1000.0, timeMin = 26),
            ex(2, "ㅎㅎ", 2000.0),
            ex(3, "같이 걸어갈까요", 3000.0),
            ex(4, "잠깐만 기다려요", 4000.0, timeMin = 33),
        )
        val edge = listOf(sc(0, "여기 모여 주세요", 410), sc(1, "ㅎㅎ", 560, 419))
        val plan = TimelineOrderer.planStrict(emptyList(), mapOf(91L to pending), edge, emptyList(), 92L)
        assertEquals(listOf(26, null), plan.pendingMatched.map { it.updatedSentTimeMin })
        assertTrue(plan.pendingInserted.isEmpty())
    }

    @Test
    fun duplicateDetectorDeletesIdenticalAndFuzzyJitterWhileKeepingBestCopy() {
        val nodes = listOf(
            // Untranslated first copy vs translated second copy -> must delete id=1 and keep id=2
            DedupeCandidate(1L, "h1", "잠이나잘래...", "잠이나잘래...", "", "", "2026-12-20", true, null),
            DedupeCandidate(2L, "h2", "잠이나잘래..", "잠이나잘래..", "", "我要去睡覺了…", "2026-12-20", true, 15),
            // Fuzzy OCR-jitter duplicate -> must delete id=4 (untranslated) and keep id=3 (translated)
            DedupeCandidate(3L, "h3", "하다가 쫌 지루해서 얘 시작해쏘. ㅋㅋㅋ ㅋ", "하다가 쫌 지루해서 얘 시작해쏘. ㅋㅋㅋ ㅋ", "", "做一做有點無聊就開始這個了哈哈", "2026-12-20", true, 20),
            DedupeCandidate(4L, "h4", "하다가 쫌 지루해서 얘 시작해쏘, ㅋㅋㅋㅋ", "하다가 쫌 지루해서 얘 시작해쏘, ㅋㅋㅋㅋ", "", "", "2026-12-20", true, null),
        )
        val dups = TimelineOrderer.findDuplicateMessageIds(nodes)
        assertEquals(listOf(1L, 4L), dups)
    }

    @Test
    fun duplicateDetectorPreservesLegitimateRepeatsAcrossDaysOrHours() {
        val nodes = listOf(
            DedupeCandidate(10L, "h10", "안농", "안농", "", "哈囉", "2026-12-19", true, 9 * 60),
            DedupeCandidate(11L, "h10", "안농", "안농", "", "哈囉", "2026-12-20", true, 9 * 60),
            DedupeCandidate(12L, "h10", "안농", "안농", "", "哈囉", "2026-12-20", true, 21 * 60),
        )
        val dups = TimelineOrderer.findDuplicateMessageIds(nodes)
        assertTrue(dups.isEmpty())
    }

    @Test
    fun sameMinuteReactionsSurviveCleanupAndManualDateAssignment() {
        val day = "2026-01-03"
        val laughs = DedupeCandidate(1L, hash("ㅋㅋㅋ"), "ㅋㅋㅋ", "ㅋㅋㅋ", "", "", day, true, 15)
        val rows = listOf(laughs, laughs.copy(id = 2), laughs.copy(id = 3, sentTimeMin = null))
        assertTrue(TimelineOrderer.findDuplicateMessageIds(rows).isEmpty())
        val existing = listOf(ex(1, "ㅋㅋㅋ", 1000.0, day, timeMin = 15))
        val batch = listOf(ex(2, "ㅋㅋㅋ", 1000.0, timeMin = 15), ex(3, "ㅋㅋㅋ", 2000.0))
        val manual = TimelineOrderer.planBatchPromotion(existing, batch, day)
        assertEquals(listOf(1L, 2L, 3L), manual.orderedIds)
        assertTrue(manual.duplicateBatchIds.isEmpty())
    }

    @Test
    fun sortVerifiedChronologicallyFixesOutOfOrderBurstsAndPreservesNullGaps() {
        val messy = listOf(
            // Late night burst placed first by mistake
            ex(1L, "밤 인사", 1000.0, "2026-12-16", true, 21 * 60 + 58),
            // 02:13 burst with trailing null-timestamp bubble
            ex(2L, "새벽 첫 마디", 2000.0, "2026-12-16", true, 2 * 60 + 13),
            ex(3L, "새벽 둘째 마디", 3000.0, "2026-12-16", true, null),
            // 14:28 burst containing a 1-digit OCR typo (04:29 instead of 14:29) -> must stay together at 14:28!
            ex(4L, "오후 첫 마디", 4000.0, "2026-12-16", true, 14 * 60 + 28),
            ex(5L, "오후 둘째 마디", 5000.0, "2026-12-16", true, 4 * 60 + 29),
            ex(6L, "오후 셋째 마디", 6000.0, "2026-12-16", true, 14 * 60 + 30),
            // Out-of-order later dates
            ex(7L, "18일 메시지", 7000.0, "2026-12-18", true, 10 * 60),
            ex(8L, "17일 메시지", 8000.0, "2026-12-17", true, 23 * 60),
        )
        val sorted = TimelineOrderer.sortVerifiedChronologically(messy)
        assertEquals(listOf(2L, 3L, 4L, 5L, 6L, 1L, 8L, 7L), sorted)
    }

    @Test
    fun findDateInsertionIndexDoesNotSplitBurstWithLeadingNullTimestamps() {
        val verified = listOf(
            ex(1L, "아홉시 첫 문장", 1000.0, "2026-12-20", true, null),
            ex(2L, "아홉시 둘째 문장", 2000.0, "2026-12-20", true, 9 * 60),
        )
        val idx = TimelineOrderer.findDateInsertionIndex(verified, "2026-12-20", listOf(8 * 60))
        assertEquals(0, idx)
    }

    @Test
    fun parseDateDividerRejectsMismatchedDayOfWeekAndFutureDates() {
        val today = java.time.LocalDate.of(2026, 12, 20)
        // 2026-12-19 is Saturday; OCR misread as 2025-02-09 (which is Sunday!) -> must reject
        assertNull(KoreanOcrEngine.parseDateDivider("2025年02月09日 星期六", today))
        // 1-digit year OCR typo (2025 instead of 2026) with matching Saturday checksum -> auto-repairs to 2026-12-19!
        assertEquals("2026-12-19", KoreanOcrEngine.parseDateDivider("2025年12月19日 星期六", today))
        // Future date -> rejected
        assertNull(KoreanOcrEngine.parseDateDivider("2027年01月05日", today))
        // Valid matching date
        assertEquals("2026-12-19", KoreanOcrEngine.parseDateDivider("2026년 12월 19일 토요일", today))
        // Stale past-year OCR misread without weekday checksum -> must reject (prevents 2020-02-22 / 2020-02-05)
        assertNull(KoreanOcrEngine.parseDateDivider("2020年02月22日", today))
        // Truncated CJK day missing `日` or washed-out 2nd digit leaving space (`2026年12月2 日` from `20日`) -> must reject
        assertNull(KoreanOcrEngine.parseDateDivider("2026年12月1", today))
        assertNull(KoreanOcrEngine.parseDateDivider("2026年12月2 日", today))
        // Garbled weekday char after `星期` or OCR-garbled `皇期`/`期`/`星其` -> must reject and wait for clean frame
        assertNull(KoreanOcrEngine.parseDateDivider("2026年12月19日星期太", today))
        assertNull(KoreanOcrEngine.parseDateDivider("2026年12月2日皇期E", today))
        assertNull(KoreanOcrEngine.parseDateDivider("2026年12月2日期", today))
        assertNull(KoreanOcrEngine.parseDateDivider("2026年12月22日星", today))
        assertNull(KoreanOcrEngine.parseDateDivider("2026年12月16日星其", today))
        assertNull(KoreanOcrEngine.parseDateDivider("2026年12月22日星期:", today))
        // Clean dates without weekday or with valid weekday must still pass
        assertEquals("2026-12-18", KoreanOcrEngine.parseDateDivider("2026年12月18日", today))
        assertEquals("2026-12-22", KoreanOcrEngine.parseDateDivider("2026年12月22日星期二,", java.time.LocalDate.of(2026, 12, 22)))
    }

    @Test
    fun bubbleTrackerResolvesOcrFlickerViaConsensusWithoutMergingSameScreenRepeats() {
        val tracker = BubbleTracker()
        val f1Obs = listOf(
            TrackObservation(0, centerY = 300, height = 80, sourceText = "ㅋㅋㅋ 너무 재미있어...", normalizedText = "ㅋㅋㅋ 너무 재미있어...", replyToText = "", sentTimeMin = 2, clipped = true, isQuoteCard = false),
            TrackObservation(1, centerY = 450, height = 70, sourceText = "ㅋㅋㅋ", normalizedText = "ㅋㅋㅋ", replyToText = "", sentTimeMin = 2, clipped = false, isQuoteCard = false),
            TrackObservation(2, centerY = 600, height = 70, sourceText = "ㅋㅋㅋ", normalizedText = "ㅋㅋㅋ", replyToText = "", sentTimeMin = 2, clipped = false, isQuoteCard = false),
        )
        val r1 = tracker.trackFrame(1L, 1_000L, f1Obs)
        assertEquals(3, r1.trackIds.distinct().size)
        tracker.bindRowIds(
            r1.trackIds,
            longArrayOf(101L, 102L, 103L),
            r1.consensus.map { it.sourceText },
            r1.consensus.map { it.normalizedText },
        )

        // Frame 2 scrolls down by +140px; bubble 0 is now unclipped with 2-char OCR variant ("넘" vs "너무")
        val f2Obs = listOf(
            TrackObservation(0, centerY = 440, height = 96, sourceText = "ㅋㅋㅋ 넘 재미있어...", normalizedText = "ㅋㅋㅋ 넘 재미있어...", replyToText = "", sentTimeMin = 2, clipped = false, isQuoteCard = false),
            TrackObservation(1, centerY = 590, height = 70, sourceText = "ㅋㅋㅋ", normalizedText = "ㅋㅋㅋ", replyToText = "", sentTimeMin = 2, clipped = false, isQuoteCard = false),
            TrackObservation(2, centerY = 740, height = 70, sourceText = "ㅋㅋㅋ", normalizedText = "ㅋㅋㅋ", replyToText = "", sentTimeMin = 2, clipped = false, isQuoteCard = false),
        )
        val r2 = tracker.trackFrame(1L, 1_110L, f2Obs)
        assertEquals(mapOf(0 to 101L, 1 to 102L, 2 to 103L), r2.linkedRowIds)
        // Unclipped consensus overrides clipped frame 1 text and emits an in-place DB upgrade
        assertEquals("ㅋㅋㅋ 넘 재미있어...", r2.consensus[0].sourceText)
        assertEquals(1, r2.upgrades.size)
        assertEquals(101L, r2.upgrades[0].dbRowId)
        assertEquals("ㅋㅋㅋ 넘 재미있어...", r2.upgrades[0].sourceText)
    }

    @Test
    fun ocrHourDigitTypoInEveningDoesNotSplitPendingBatchAtMidnight() {
        // 21:21 -> 11:24 (1-digit OCR typo for 21:24) -> 21:24 -> 21:29 must remain ONE contiguous run
        val screen = listOf(
            sc(0, "오늘 저녁 메뉴 추천해줘", 260, 21 * 60 + 21),
            sc(1, "따뜻한 국물이 먹고싶어", 420, 11 * 60 + 24),
            sc(2, "집 근처 식당 가볼까", 580, 21 * 60 + 24),
            sc(3, "같이 산책하고 돌아오자", 740, 21 * 60 + 29),
        )
        val plan = TimelineOrderer.planStrict(emptyList(), emptyMap(), screen, emptyList(), nextNewBatchId = 500L)
        assertEquals(1, plan.pendingBatches.size)
        assertEquals(4, plan.pendingBatches.single().inserted.size)
    }

    @Test
    fun fuzzyCoreMatchOnLongSentenceStillPromotesPendingBatchWhenDividerAppears() {
        val batch = listOf(
            ex(1L, "따뜻한 커피가 제일 좋아", 1000.0, timeMin = 6 * 60 + 50),
            ex(2L, "아침에 일찍 일어나야해", 2000.0, timeMin = 6 * 60 + 59),
        )
        // Next frame hits date divider with 1-char OCR variant
        val screen = listOf(
            sc(0, "따뜻한 커피가 제임 좋아", 340, 6 * 60 + 50),
            sc(1, "아침에 일찍 일어나야해", 500, 6 * 60 + 59),
        )
        val plan = TimelineOrderer.planStrict(
            verified = emptyList(),
            pendingByBatch = mapOf(77L to batch),
            screen = screen,
            dateDividers = listOf(180 to "2026-12-20"),
            nextNewBatchId = 78L,
            trackedLinks = mapOf(0 to 1L, 1 to 2L),
        )
        assertEquals(1, plan.batchesToPromote.size)
        assertEquals("2026-12-20", plan.batchesToPromote.single().resolvedDate)
        assertTrue(plan.pendingBatches.isEmpty())
    }

    @Test
    fun duplicateDetectorCollapsesShortCrossFrameDuplicatesButPreservesSameFrameRepeats() {
        val nodes = listOf(
            // Two identical short messages captured in the SAME frame (createdAtMs = 1000L) -> keep BOTH
            DedupeCandidate(1L, "h1", "웅웅", "웅웅", "", "", "2026-12-20", true, 22 * 60 + 10, createdAtMs = 1000L),
            DedupeCandidate(2L, "h1", "웅웅", "웅웅", "", "", "2026-12-20", true, 22 * 60 + 10, createdAtMs = 1000L),
            // Duplicate of a short message from a DIFFERENT frame (one with null time, one with time) -> drop id=3
            DedupeCandidate(3L, "h2", "안농", "안농", "", "", "2026-12-20", true, null, createdAtMs = 2000L),
            DedupeCandidate(4L, "h2", "안농", "안농", "", "哈囉", "2026-12-20", true, 22 * 60 + 37, createdAtMs = 3000L),
        )
        val dups = TimelineOrderer.findDuplicateMessageIds(nodes)
        assertEquals(listOf(3L), dups)
    }

    @Test
    fun todayLiveBottomRuleOnlyAnchorsWhenAlreadyVerifiedTodayAndAtBottom() {
        val today = "2026-12-26"
        val yesterday = "2026-12-25"
        val verifiedToday = listOf(
            ex(1L, "새벽 인사", 1000.0, today, true, 1 * 60),
        )
        val verifiedYesterday = listOf(
            ex(1L, "어제 마지막 인사", 1000.0, yesterday, true, 23 * 60 + 30),
        )
        val screen = listOf(
            sc(0, "아침에 일어났어", 400, 10 * 60 + 50),
            sc(1, "밥 먹었어?", 560, 10 * 60 + 51),
        )
        // 1. Live bottom + already verified today 01:00 + screen 10:50..10:51 <= now 11:05 -> anchored to today!
        assertEquals(
            today,
            TimelineOrderer.inferTodayLiveBottomDate(verifiedToday, screen, emptyList(), isAtChatBottom = true, todayIso = today, nowTimeMin = 11 * 60 + 5),
        )
        // 2. Scrolled up (not at bottom) -> MUST return null
        assertNull(
            TimelineOrderer.inferTodayLiveBottomDate(verifiedToday, screen, emptyList(), isAtChatBottom = false, todayIso = today, nowTimeMin = 11 * 60 + 5),
        )
        // 3. Latest verified is yesterday (no today divider seen yet) -> MUST return null
        assertNull(
            TimelineOrderer.inferTodayLiveBottomDate(verifiedYesterday, screen, emptyList(), isAtChatBottom = true, todayIso = today, nowTimeMin = 11 * 60 + 5),
        )
        // 4. Screen timestamp after current clock (e.g. 10:51 when now is 09:00) -> MUST return null
        assertNull(
            TimelineOrderer.inferTodayLiveBottomDate(verifiedToday, screen, emptyList(), isAtChatBottom = true, todayIso = today, nowTimeMin = 9 * 60),
        )
    }

    @Test
    fun shortTrackedMessagesPromotePendingBatchWhenDateDividerAppears() {
        // Real bug from 2026-12-26 log: pending batch starts with short (<5 letter) phrases
        // "뭐행", "비 시러", "비그치면" followed by longer messages. When scrolling up reveals the
        // 2026-12-16 date divider right above them with tracked frame links, the entire pending
        // batch must promote instead of being orphaned!
        val batch = listOf(
            ex(1L, "뭐행", 1000.0, timeMin = 22 * 60 + 37),
            ex(2L, "비 시러", 2000.0, timeMin = 22 * 60 + 38),
            ex(3L, "비그치면", 3000.0, timeMin = 22 * 60 + 39),
            ex(4L, "추우니까 따뜻하게 입고 다녀", 4000.0, timeMin = 22 * 60 + 52),
        )
        val screen = listOf(
            sc(0, "안농", 1190, 22 * 60 + 37),
            sc(1, "뭐행", 1508, 22 * 60 + 37),
            sc(2, "비 시러", 1814, 22 * 60 + 38),
            sc(3, "비그치면", 2036, null),
        )
        val plan = TimelineOrderer.planStrict(
            verified = emptyList(),
            pendingByBatch = mapOf(99L to batch),
            screen = screen,
            dateDividers = listOf(995 to "2026-12-16"),
            nextNewBatchId = 100L,
            trackedLinks = mapOf(1 to 1L, 2 to 2L, 3 to 3L),
        )
        assertEquals(1, plan.batchesToPromote.size)
        assertEquals(99L, plan.batchesToPromote.single().batchId)
        assertEquals("2026-12-16", plan.batchesToPromote.single().resolvedDate)
        assertTrue(plan.pendingBatches.isEmpty())
    }

    @Test
    fun crossDateLeadingUnanchoredMessageDoesNotWedgeInsideNewerDay() {
        val verified = listOf(
            ex(1L, "아침 인사 먼저 했어", 1000.0, "2026-12-20", true, 8 * 60),
            ex(2L, "오늘 점심 뭐 먹을까", 2000.0, "2026-12-20", true, 9 * 60),
        )
        // Screen has a 12-19 divider + unanchored 12-19 message above a 12-20 divider + anchored 12-20 09:00 message
        val screen = listOf(
            sc(0, "어제 밤 마지막 인사야", 200, 23 * 60 + 50),
            sc(1, "오늘 점심 뭐 먹을까", 500, 9 * 60),
        )
        val plan = TimelineOrderer.planStrict(
            verified = verified,
            pendingByBatch = emptyMap(),
            screen = screen,
            dateDividers = listOf(100 to "2026-12-19", 350 to "2026-12-20"),
            nextNewBatchId = 200L,
        )
        val ins = plan.verifiedInserted.single()
        assertEquals("2026-12-19", ins.sentDate)
        // Must be placed BEFORE 12-20 08:00 (orderRank < 1000.0), NOT wedged between 1000.0 and 2000.0!
        assertTrue("Expected 12-19 message rank < 1000.0, got ${ins.orderRank}", ins.orderRank < 1000.0)
    }

    @Test
    fun untrackedShortBubblesBelowConfirmedDateDividerMatchExistingInsteadOfDuplicating() {
        val verified = listOf(
            ex(1L, "안농", 1000.0, "2026-12-16", true, 22 * 60 + 37),
            ex(2L, "뭐행", 2000.0, "2026-12-16", true, 22 * 60 + 37),
            ex(3L, "비 시러", 3000.0, "2026-12-16", true, 22 * 60 + 38),
            ex(4L, "비그치면", 4000.0, "2026-12-16", true, 22 * 60 + 39),
        )
        val screen = listOf(
            sc(0, "안농", 753, 22 * 60 + 37),
            sc(1, "뭐행", 819, 22 * 60 + 37),
            sc(2, "비 시러", 885, 22 * 60 + 38),
            sc(3, "비그치면", 932, 22 * 60 + 39),
        )
        val plan = TimelineOrderer.planStrict(
            verified = verified,
            pendingByBatch = emptyMap(),
            screen = screen,
            dateDividers = listOf(480 to "2026-12-16"),
            nextNewBatchId = 300L,
        )
        assertEquals(listOf(1L, 2L, 3L, 4L), plan.verifiedMatched.map { it.existingId })
        assertTrue("Expected zero duplicate verified inserts, got ${plan.verifiedInserted}", plan.verifiedInserted.isEmpty())
    }

    @Test
    fun partialMotionTrackingDoesNotBlockUnlinkedBubbleFromMatchingItsOwnPreviousRow() {
        val verified = listOf(
            ex(10L, "자자", 1000.0, "2026-12-27", true, 10 * 60 + 12),
            ex(11L, "오늘은", 2000.0, "2026-12-27", true, 10 * 60 + 12),
            ex(12L, "아주아주", 3000.0, "2026-12-27", true, 10 * 60 + 12),
            ex(13L, "멋진 밴드선생님들과", 4000.0, "2026-12-27", true, 10 * 60 + 12),
            ex(14L, "멋진 무대를", 5000.0, "2026-12-27", true, 10 * 60 + 12),
            ex(15L, "해보도록하겠습니다", 6000.0, "2026-12-27", true, 10 * 60 + 12),
            ex(16L, "홧팅!", 7000.0, "2026-12-27", true, 10 * 60 + 12),
        )
        val screen = listOf(
            sc(0, "자자", 468, 10 * 60 + 12),
            sc(1, "오늘은", 690, 10 * 60 + 12),
            sc(2, "아주아주", 912, 10 * 60 + 12),
            sc(3, "멋진 밴드선생님들과", 1134, 10 * 60 + 12),
            sc(4, "멋진 무대를", 1356, 10 * 60 + 12),
            sc(5, "해보도록하겠습니다", 1578, 10 * 60 + 12),
            sc(6, "홧팅!", 1800, 10 * 60 + 12),
        )
        val previousCenters = mapOf(
            10L to 629, 11L to 851, 12L to 1073, 13L to 1295, 14L to 1517, 15L to 1680, 16L to 1902,
        )
        // Simulate bubble 5 missing tracker tolerance (only 0,1,2,3,4,6 linked)
        val trackedLinks = mapOf(0 to 10L, 1 to 11L, 2 to 12L, 3 to 13L, 4 to 14L, 6 to 16L)
        val plan = TimelineOrderer.planStrict(
            verified = verified,
            pendingByBatch = emptyMap(),
            screen = screen,
            dateDividers = emptyList(),
            nextNewBatchId = 301L,
            previousCenters = previousCenters,
            trackedLinks = trackedLinks,
        )
        assertEquals(listOf(10L, 11L, 12L, 13L, 14L, 15L, 16L), plan.verifiedMatched.map { it.existingId })
        assertTrue("Expected zero duplicate verified inserts, got ${plan.verifiedInserted}", plan.verifiedInserted.isEmpty())
    }
}
