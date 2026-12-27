package com.contextlens.translator.layout

import com.contextlens.translator.data.BoxRect
import com.contextlens.translator.data.BubbleAlignment
import com.contextlens.translator.data.DetectedBubble
import com.contextlens.translator.data.PlacedBubble
import com.contextlens.translator.data.RouteTier
import com.contextlens.translator.data.TranslationResult
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

interface TextMeasurer {
    fun measureWidth(text: String, fontSizePx: Float): Float
}

/** Deterministic JVM-safe measurer for unit tests. */
class ApproxTextMeasurer : TextMeasurer {
    override fun measureWidth(text: String, fontSizePx: Float): Float {
        var total = 0f
        for (ch in text) {
            total += when {
                ch.isWhitespace() -> 0.30f
                ch.code in 0x1100..0xFFFF && !isNarrowLatin(ch) -> 1.00f
                else -> 0.56f
            }
        }
        return total * fontSizePx
    }

    private fun isNarrowLatin(ch: Char): Boolean = ch in '\u2000'..'\u206F'
}

/**
 * 4-level anti-overlap CJK layout solver:
 *   1. Fit inside original bubble body rect at base font.
 *   2. Expand opaque pill horizontally into adjacent empty space (fixed height).
 *   3. Gently shrink font down to minFontRatio (fixed height).
 *   4. Expand vertically only into collision-free slack (preserving sender-header gap),
 *      otherwise truncate cleanly with '…'.
 */
object LayoutSolver {

    private val NO_LINE_START = setOf('，', '。', '！', '？', '、', '；', '：', '）', '」', '』', '】', '》', '〉', '…', ',', '.', '!', '?', ';', ':', ')', ']', '}', '%', '~')
    private val NO_LINE_END = setOf('（', '「', '『', '【', '《', '〈', '(', '[', '{')

    data class LayoutInput(
        val key: String,
        val bubble: DetectedBubble,
        val translation: TranslationResult?,
        val isLoading: Boolean,
    )

    fun solve(
        inputs: List<LayoutInput>,
        chatRoi: BoxRect,
        obstacles: List<BoxRect>,
        measurer: TextMeasurer,
        minFontRatio: Float = 0.78f,
        maxBubbleWidthRatio: Float = 0.74f,
        minVerticalGapPx: Int = 6,
        highlightText: String = "",
    ): List<PlacedBubble> {
        if (inputs.isEmpty()) return emptyList()
        val bubbles = inputs.map { it.bubble }
        val baseFont = estimateBaseFontPx(bubbles, chatRoi.w)
        val placed = mutableListOf<PlacedBubble>()
        val placedRects = mutableListOf<BoxRect>()

        for (i in inputs.indices) {
            val item = inputs[i]
            val bubble = item.bubble
            val bubbleBaseFont = if (bubble.isQuoteCard) max(18f, baseFont * 0.90f) else baseFont
            val minFont = max(16f, bubbleBaseFont * minFontRatio.coerceIn(0.65f, 1.0f))
            val orig = bubble.bodyRect
            val headerH = if (bubble.isQuoteCard && bubble.quoteRect != null) {
                (bubble.bodyRect.top - bubble.bbox.top).coerceAtLeast(0)
            } else {
                0
            }
            val (px0, py0) = padding(bubbleBaseFont, chatRoi.w)
            val tr = item.translation

            if (tr == null || item.isLoading) {
                placed.add(
                    PlacedBubble(
                        key = item.key,
                        source = bubble.ocrText,
                        replyToText = bubble.replyToText,
                        translation = "",
                        toneNote = "",
                        slangNotes = emptyList(),
                        origRect = orig,
                        drawRect = orig,
                        textRect = BoxRect((orig.x + px0).roundToInt(), (orig.y + py0).roundToInt(), max(4, (orig.w - 2 * px0).roundToInt()), max(4, (orig.h - 2 * py0).roundToInt())),
                        bgColor = bubble.bgColor,
                        fgColor = bubble.fgColor,
                        cornerRadius = bubble.cornerRadius,
                        fontSizePx = baseFont,
                        lines = emptyList(),
                        lineHeightPx = baseFont * 1.24f,
                        isLoading = item.isLoading,
                        clippedTop = bubble.clippedTop && bubble.quoteRect == null,
                        clippedBottom = bubble.clippedBottom,
                        hasReplyQuoteAbove = bubble.quoteRect != null,
                        isRightAligned = bubble.alignment == BubbleAlignment.RIGHT,
                    )
                )
                placedRects.add(orig)
                continue
            }

            val text = tr.translation.trim()
            val (spanL, spanR) = maxHorizontalSpan(bubble, chatRoi, obstacles, bubbles, maxBubbleWidthRatio)
            val maxW = max(orig.w, spanR - spanL)
            val later = bubbles.subList(i + 1, bubbles.size)

            data class Fit(val font: Float, val w: Int, val lines: List<String>, val lh: Float)
            fun tryFit(fontPx: Float, targetW: Int, targetH: Int): Fit? {
                val (px, py) = padding(fontPx, chatRoi.w)
                val innerW = max(fontPx * 1.1f, targetW - 2 * px)
                val emojiRes = emojiReserve(bubble, fontPx)
                val lines = wrapText(text, innerW, fontPx, measurer, emojiRes, highlightText)
                val lh = fontPx * 1.24f
                val contentH = (lines.size - 1) * lh + fontPx * 1.12f
                if (contentH + 2 * py <= targetH + 1f) {
                    var widest = lines.maxOf { measurer.measureWidth(it, fontPx) }
                    if (emojiRes > 0f) widest = max(widest, measurer.measureWidth(lines.last(), fontPx) + emojiRes)
                    val tightW = max(orig.w, min(targetW, ceil(widest + 2 * px + 3f).toInt()))
                    return Fit(fontPx, tightW, lines, lh)
                }
                return null
            }

            // Prefer keeping the exact 1:1 original bubble size:
            // 1. Fit at base font inside orig.w
            // 2. Gently shrink font down to 84% inside orig.w (preserving 1:1 bubble width)
            // 3. Only if still too wide, expand horizontally up to maxW (respecting timestamp obstacles)
            // 4. Finally shrink down to minFontRatio if needed
            var chosen: Fit? = tryFit(bubbleBaseFont, orig.w, orig.h)?.copy(w = orig.w)
            if (chosen == null) {
                var s = 0.94f
                val shrinkFirstFloor = max(minFontRatio, 0.84f)
                while (s >= shrinkFirstFloor - 1e-4f) {
                    val f = max(minFont, bubbleBaseFont * s)
                    chosen = tryFit(f, orig.w, orig.h)?.copy(w = orig.w)
                    if (chosen != null) break
                    s -= 0.04f
                }
            }
            if (chosen == null && maxW > orig.w) {
                chosen = tryFit(bubbleBaseFont, maxW, orig.h)
            }
            if (chosen == null) {
                var s = 0.94f
                while (s >= minFontRatio - 1e-4f) {
                    val f = max(minFont, bubbleBaseFont * s)
                    chosen = tryFit(f, orig.w, orig.h)?.copy(w = orig.w)
                        ?: if (maxW > orig.w) tryFit(f, maxW, orig.h) else null
                    if (chosen != null) break
                    s -= 0.04f
                }
            }

            val finalFont: Float
            val drawW: Int
            var drawH: Int
            val finalLines: List<String>
            val finalLh: Float
            var truncated = false

            if (chosen != null) {
                finalFont = chosen.font
                drawW = chosen.w
                drawH = orig.h
                finalLines = chosen.lines
                finalLh = chosen.lh
            } else {
                finalFont = minFont
                drawW = maxW
                val (px, py) = padding(finalFont, chatRoi.w)
                val innerW = max(finalFont * 1.1f, drawW - 2 * px)
                val wrapped = wrapText(text, innerW, finalFont, measurer, emojiReserve(bubble, finalFont), highlightText)
                finalLh = finalFont * 1.24f
                val neededH = ceil((wrapped.size - 1) * finalLh + finalFont * 1.12f + 2 * py).toInt()
                val safeBot = safeBottomBound(bubble, spanL, spanR, chatRoi, obstacles, later, minVerticalGapPx)
                val maxH = max(orig.h, safeBot - orig.top)
                if (neededH <= maxH) {
                    drawH = max(orig.h, neededH)
                    finalLines = wrapped
                } else {
                    drawH = maxH
                    val avail = max(finalFont, drawH - 2 * py)
                    val maxLines = max(1, floor((avail - finalFont * 1.12f) / finalLh).toInt() + 1)
                    val (kept, wasTrunc) = truncateLines(wrapped, maxLines, innerW, finalFont, measurer)
                    finalLines = kept
                    truncated = wasTrunc
                }
            }

            val cardTop = if (headerH > 0) bubble.bbox.top else orig.top
            val cardH = max(orig.h, drawH) + headerH
            val cardW = max(bubble.bbox.w, max(orig.w, drawW))
            var drawRect = if (bubble.alignment == BubbleAlignment.RIGHT) {
                BoxRect(bubble.bbox.right - cardW, cardTop, cardW, cardH)
            } else {
                BoxRect(bubble.bbox.left, cardTop, cardW, cardH)
            }

            for (pr in placedRects) {
                if (drawRect.intersects(pr)) {
                    val newTop = max(drawRect.top, pr.bottom + minVerticalGapPx)
                    if (newTop < drawRect.bottom - 14) {
                        drawRect = BoxRect.fromLtrb(drawRect.left, newTop, drawRect.right, drawRect.bottom)
                    }
                }
            }

            val (px, py) = padding(finalFont, chatRoi.w)
            val bodyTop = drawRect.top + headerH
            val bodyH = max(8, drawRect.h - headerH)
            placed.add(
                PlacedBubble(
                    key = item.key,
                    source = tr.source.ifBlank { bubble.ocrText },
                    replyToText = tr.replyToText.ifBlank { bubble.replyToText },
                    translation = text,
                    toneNote = tr.toneNote,
                    slangNotes = tr.slangNotes,
                    origRect = orig,
                    drawRect = drawRect,
                    textRect = BoxRect(
                        (drawRect.left + px).roundToInt(),
                        (bodyTop + py * 0.5f).roundToInt(),
                        max(4, (drawRect.w - 2 * px).roundToInt()),
                        max(4, (bodyH - py).roundToInt()),
                    ),
                    bgColor = bubble.bgColor,
                    fgColor = bubble.fgColor,
                    cornerRadius = bubble.cornerRadius,
                    fontSizePx = finalFont,
                    lines = finalLines,
                    lineHeightPx = finalLh,
                    truncated = truncated,
                    hasNotes = tr.toneNote.isNotBlank() || tr.slangNotes.isNotEmpty() || bubble.replyToText.isNotBlank(),
                    isLoading = false,
                    expandedHorizontally = drawRect.w > bubble.bbox.w + 2,
                    clippedTop = bubble.clippedTop && (bubble.isQuoteCard || bubble.quoteRect == null),
                    clippedBottom = bubble.clippedBottom,
                    hasReplyQuoteAbove = !bubble.isQuoteCard && bubble.quoteRect != null,
                    isQuoteCard = bubble.isQuoteCard,
                    quoteHeaderText = if (headerH > 0) bubble.quoteHeaderText else "",
                    quoteHeaderHeightPx = headerH.toFloat(),
                    isRightAligned = bubble.alignment == BubbleAlignment.RIGHT,
                    routeTier = tr.routeTier,
                    fromCache = tr.fromCache,
                    emojiPixels = bubble.emojiPixels,
                    emojiSizes = bubble.emojiSizes,
                    highlightText = highlightText.trim(),
                )
            )
            placedRects.add(drawRect)
        }
        return placed
    }

    fun wrapText(
        text: String,
        maxWidthPx: Float,
        fontSizePx: Float,
        measurer: TextMeasurer,
        trailingReservePx: Float = 0f,
        indivisibleToken: String = "",
    ): List<String> {
        if (text.isEmpty()) return listOf("")
        val maxW = max(fontSizePx * 1.1f, maxWidthPx)
        val tokens = tokenize(text.trim(), indivisibleToken.trim())
        val lines = mutableListOf<String>()
        var cur = ""

        for (tok in tokens) {
            if (tok == "\n") {
                lines.add(cur.trimEnd()); cur = ""; continue
            }
            if (cur.isEmpty() && tok.all { it.isWhitespace() }) continue
            val cand = cur + tok
            if (measurer.measureWidth(cand, fontSizePx) <= maxW) {
                cur = cand; continue
            }
            if (cur.isEmpty()) {
                var part = ""
                for (ch in tok) {
                    if (part.isNotEmpty() && measurer.measureWidth(part + ch, fontSizePx) > maxW) {
                        lines.add(part); part = ch.toString()
                    } else part += ch
                }
                cur = part
                continue
            }
            if (tok.length == 1 && tok[0] in NO_LINE_START) {
                if (cur.length >= 2 && cur.last() !in NO_LINE_END) {
                    lines.add(cur.dropLast(1).trimEnd())
                    cur = cur.last() + tok
                    continue
                }
                if (measurer.measureWidth(cand, fontSizePx) <= maxW * 1.18f) {
                    lines.add(cand); cur = ""; continue
                }
            }
            if (cur.length >= 2 && cur.last() in NO_LINE_END) {
                lines.add(cur.dropLast(1).trimEnd())
                cur = cur.last() + tok
                continue
            }
            lines.add(cur.trimEnd())
            cur = if (tok.all { it.isWhitespace() }) "" else tok
        }
        if (cur.isNotEmpty() || lines.isEmpty()) lines.add(cur.trimEnd())

        if (trailingReservePx > 0f && lines.isNotEmpty()) {
            if (measurer.measureWidth(lines.last(), fontSizePx) + trailingReservePx > maxW) {
                lines.add("")
            }
        }
        return lines
    }

    private fun truncateLines(
        lines: List<String>,
        maxLines: Int,
        maxW: Float,
        fontPx: Float,
        measurer: TextMeasurer,
    ): Pair<List<String>, Boolean> {
        val cap = max(1, maxLines)
        if (lines.size <= cap) return lines to false
        val kept = lines.take(cap).toMutableList()
        var last = (kept.last() + lines.getOrElse(cap) { "" }).trim()
        val ell = "…"
        while (last.isNotEmpty() && measurer.measureWidth(last + ell, fontPx) > maxW) {
            last = last.dropLast(1).trimEnd()
        }
        kept[kept.lastIndex] = if (last.isNotEmpty()) last + ell else ell
        return kept to true
    }

    private fun tokenize(text: String, indivisibleToken: String = ""): List<String> {
        val out = mutableListOf<String>()
        val buf = StringBuilder()
        fun flush() { if (buf.isNotEmpty()) { out.add(buf.toString()); buf.setLength(0) } }
        var i = 0
        while (i < text.length) {
            if (indivisibleToken.isNotEmpty() && text.startsWith(indivisibleToken, i)) {
                flush()
                out.add(indivisibleToken)
                i += indivisibleToken.length
                continue
            }
            val ch = text[i]
            when {
                ch == '\n' -> { flush(); out.add("\n") }
                ch.code < 128 && (ch.isLetterOrDigit() || ch == '\'' || ch == '-' || ch == '_') -> buf.append(ch)
                else -> { flush(); out.add(ch.toString()) }
            }
            i++
        }
        flush()
        return out
    }

    fun estimateBaseFontPx(bubbles: List<DetectedBubble>, displayW: Int): Float {
        val singles = bubbles
            .filter { !it.isQuoteCard && !it.clippedTop && !it.clippedBottom && it.quoteRect == null && it.bbox.h <= max(36, (displayW * 0.125f).toInt()) }
            .map { it.bbox.h }
            .sorted()
        // Use lower-quartile of true 1-line bubbles so tall 2-line bubbles never inflate the font
        // when their translation collapses to 1 line, matching Bubble's compact native typography.
        val base = if (singles.isNotEmpty()) singles[singles.size / 4] * 0.34f else displayW * 0.034f
        return base.coerceIn(displayW * 0.026f, displayW * 0.038f).coerceAtLeast(18f)
    }

    private fun padding(fontPx: Float, displayW: Int): Pair<Float, Float> {
        val px = (displayW * 0.019f).coerceIn(8f, 22f)
        val py = (fontPx * 0.22f).coerceIn(4f, 16f)
        return px to py
    }

    private fun emojiReserve(bubble: DetectedBubble, fontPx: Float): Float {
        val n = min(3, bubble.emojiSizes.size)
        if (n <= 0) return 0f
        return fontPx * 0.25f + n * (fontPx * 1.04f + 4f)
    }

    private fun maxHorizontalSpan(
        bubble: DetectedBubble,
        roi: BoxRect,
        obstacles: List<BoxRect>,
        all: List<DetectedBubble>,
        maxRatio: Float,
    ): Pair<Int, Int> {
        val r = bubble.bodyRect
        val margin = max(12, (roi.w * 0.035f).toInt())
        val capW = max(r.w, (roi.w * maxRatio).toInt())
        if (bubble.alignment == BubbleAlignment.LEFT) {
            var maxR = min(roi.right - margin, r.left + capW)
            obstacles.forEach { o -> if (o.bottom > r.top && o.top < r.bottom && o.left >= r.right) maxR = min(maxR, o.left - 8) }
            all.forEach { ob ->
                if (ob !== bubble) {
                    val or = ob.bbox
                    if (or.bottom > r.top && or.top < r.bottom && or.left >= r.right) maxR = min(maxR, or.left - 8)
                }
            }
            return r.left to max(r.right, maxR)
        }
        var minL = max(roi.left + margin, r.right - capW)
        obstacles.forEach { o -> if (o.bottom > r.top && o.top < r.bottom && o.right <= r.left) minL = max(minL, o.right + 8) }
        return min(r.left, minL) to r.right
    }

    private fun safeBottomBound(
        bubble: DetectedBubble,
        spanL: Int,
        spanR: Int,
        roi: BoxRect,
        obstacles: List<BoxRect>,
        later: List<DetectedBubble>,
        minGap: Int,
    ): Int {
        val r = bubble.bodyRect
        if (bubble.clippedBottom) return r.bottom
        var limit = roi.bottom - 4
        val headerThresh = (roi.w * 0.075f).toInt()
        val headerGuard = (roi.w * 0.048f).toInt()
        for (ob in later) {
            val or = ob.bbox
            if (or.top < r.bottom - 2 || or.right <= spanL || or.left >= spanR) continue
            val gap = or.top - r.bottom
            val guard = if (ob.alignment == BubbleAlignment.LEFT && gap >= headerThresh) max(minGap, headerGuard) else minGap
            limit = min(limit, or.top - guard)
        }
        for (o in obstacles) {
            if (o.top < r.bottom - 2 || o.right <= spanL || o.left >= spanR) continue
            limit = min(limit, o.top - minGap)
        }
        return max(r.bottom, limit)
    }
}
