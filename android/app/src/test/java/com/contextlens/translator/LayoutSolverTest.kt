package com.contextlens.translator

import com.contextlens.translator.data.BoxRect
import com.contextlens.translator.data.BubbleAlignment
import com.contextlens.translator.data.DetectedBubble
import com.contextlens.translator.data.TranslationResult
import com.contextlens.translator.layout.ApproxTextMeasurer
import com.contextlens.translator.layout.LayoutSolver
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LayoutSolverTest {

    private val measurer = ApproxTextMeasurer()

    private fun bubble(x: Int, y: Int, w: Int, h: Int, id: String = "b_01") = DetectedBubble(
        id = id,
        bbox = BoxRect(x, y, w, h),
        bgColor = 0xFFFFFFFF.toInt(),
        fgColor = 0xFF16161A.toInt(),
        cornerRadius = 28f,
        alignment = BubbleAlignment.LEFT,
        ocrText = "테스트",
    )

    @Test
    fun expandsHorizontallyWhenShortSlangGrows() {
        val roi = BoxRect(0, 200, 900, 1500)
        val b = bubble(120, 400, 110, 88)
        val placed = LayoutSolver.solve(
            inputs = listOf(LayoutSolver.LayoutInput("k1", b, TranslationResult("b_01", "점메추", "請推薦今天的午餐"), false)),
            chatRoi = roi,
            obstacles = emptyList(),
            measurer = measurer,
        )
        assertTrue(placed[0].expandedHorizontally)
        assertTrue(placed[0].drawRect.w > b.bbox.w)
        assertTrue(placed[0].drawRect.h == b.bbox.h)
        assertFalse(placed[0].truncated)
    }

    @Test
    fun neverOverlapsTightlyStackedBubbles() {
        val roi = BoxRect(0, 200, 900, 1500)
        val b1 = bubble(120, 300, 280, 86, "b_01")
        val b2 = bubble(120, 396, 220, 86, "b_02") // 10px gap
        val longTr = "這是一段非常長且遠超過原本單行氣泡容量的中文書面語示範翻譯，必須確保排版器絕對不會讓它蓋到下面那一則緊鄰的氣泡上面。"
        val placed = LayoutSolver.solve(
            inputs = listOf(
                LayoutSolver.LayoutInput("k1", b1, TranslationResult("b_01", "a", longTr), false),
                LayoutSolver.LayoutInput("k2", b2, TranslationResult("b_02", "b", "晚安"), false),
            ),
            chatRoi = roi,
            obstacles = emptyList(),
            measurer = measurer,
        )
        assertFalse(placed[0].drawRect.intersects(placed[1].drawRect))
        assertTrue(placed[0].truncated)
        assertTrue(placed[0].lines.last().endsWith("…"))
    }

    @Test
    fun avoidsLeadingClosingPunctuation() {
        val lines = LayoutSolver.wrapText("今天天氣真好，一起去吃飯吧！", 180f, 30f, measurer)
        assertTrue(lines.size >= 2)
        assertFalse(lines[1].startsWith("，"))
    }

    @Test
    fun quoteCardReservesHeaderAndCoversFullCard() {
        val roi = BoxRect(0, 200, 900, 1500)
        val q = DetectedBubble(
            id = "b_01",
            bbox = BoxRect(120, 400, 480, 160),
            replyDividerY = 472,
            bgColor = 0xFFD0D1D4.toInt(),
            fgColor = 0xFF2A2E36.toInt(),
            cornerRadius = 28f,
            alignment = BubbleAlignment.LEFT,
            ocrText = "오늘 머리 안 풀어서 그랬을까?",
            isQuoteCard = true,
            quoteHeaderText = "ARTIST的回覆",
        )
        val placed = LayoutSolver.solve(
            inputs = listOf(LayoutSolver.LayoutInput("q1", q, TranslationResult("b_01", q.ocrText, "今天是不是因為沒放頭髮？"), false)),
            chatRoi = roi,
            obstacles = emptyList(),
            measurer = measurer,
        )
        assertTrue(placed[0].isQuoteCard)
        assertTrue(placed[0].quoteHeaderHeightPx > 60f)
        assertTrue(placed[0].drawRect.top == q.bbox.top)
        assertTrue(placed[0].drawRect.bottom >= q.bbox.bottom)
        assertTrue(placed[0].textRect.top >= q.bbox.top + 68)
    }
}
