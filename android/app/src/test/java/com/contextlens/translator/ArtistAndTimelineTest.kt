package com.contextlens.translator

import com.contextlens.translator.nlp.ArtistNormalizer
import com.contextlens.translator.nlp.DedupeCandidate
import com.contextlens.translator.nlp.ExistingTimelineNode
import com.contextlens.translator.nlp.GlossaryEngine
import com.contextlens.translator.nlp.OcrLineCleaner
import com.contextlens.translator.nlp.ScreenTimelineNode
import com.contextlens.translator.nlp.TimelineOrderer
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
    fun morningShortSignOffAnchorsAfternoonMessagesOnSameDay() {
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
        assertEquals(1, plan.verifiedMatched.size)
        assertEquals(3, plan.verifiedInserted.size)
        assertTrue(plan.verifiedInserted.all { it.sentDate == "2026-12-20" && it.dateConfirmed })
        assertNull(plan.targetPendingBatchId)
        assertTrue(plan.pendingInserted.isEmpty())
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
        assertNull(plan.targetPendingBatchId)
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
    }
}
