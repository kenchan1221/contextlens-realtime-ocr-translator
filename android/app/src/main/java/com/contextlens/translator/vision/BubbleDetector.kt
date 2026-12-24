package com.contextlens.translator.vision

import android.graphics.Bitmap
import android.graphics.Color
import com.contextlens.translator.data.BoxRect
import com.contextlens.translator.data.BubbleAlignment
import com.contextlens.translator.data.DetectedBubble
import com.contextlens.translator.data.DetectionResult
import com.contextlens.translator.nlp.GlossaryEngine
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

data class KeyboardState(
    val isOpen: Boolean,
    val keyboardTopY: Int = -1,
    val inputBarRect: BoxRect? = null,
)

/**
 * Pure-Kotlin chat bubble detector (zero OpenCV binary bloat).
 * Downscales captured frames to 360px wide for fast BFS connected-component segmentation,
 * detects dynamic chat ROI, separates upper reply-to quotes via thin horizontal divider lines,
 * filters out stickers/photos/right-aligned/date pills, and extracts RAM-only emoji patches.
 */
object BubbleDetector {

    private const val WORK_WIDTH = 360
    private const val KB_WORK_WIDTH = 180

    /**
     * Fast (<3ms at 180px width) visual detector for an open soft keyboard (light or dark,
     * bordered or borderless) and the chat input bar resting immediately above it.
     * Accepts an optional OS WindowInsets hint (`hintKeyboardTopY` in bitmap pixels) so custom
     * photo-themed keyboards still localize the input bar accurately when insets are reported.
     */
    fun detectKeyboard(bitmap: Bitmap, hintKeyboardTopY: Int? = null): KeyboardState {
        val origW = bitmap.width
        val origH = bitmap.height
        if (origW < 100 || origH < 150) return KeyboardState(false)

        val scale = if (origW > KB_WORK_WIDTH) KB_WORK_WIDTH.toFloat() / origW else 1f
        val sw = max(60, (origW * scale).roundToInt())
        val sh = max(100, (origH * scale).roundToInt())
        val small = if (sw != origW || sh != origH) {
            Bitmap.createScaledBitmap(bitmap, sw, sh, true)
        } else {
            bitmap
        }
        val pixels = IntArray(sw * sh)
        small.getPixels(pixels, 0, sw, 0, 0, sw, sh)
        if (small !== bitmap) small.recycle()

        if (isBlank(pixels)) return KeyboardState(false)

        val n = sw * sh
        val lum = IntArray(n)
        val chroma = IntArray(n)
        val bright = BooleanArray(n)
        val lightNeu = BooleanArray(n)
        val neutral = BooleanArray(n)
        for (i in 0 until n) {
            val c = pixels[i]
            val r = (c shr 16) and 0xFF
            val g = (c shr 8) and 0xFF
            val b = c and 0xFF
            val mx = max(r, max(g, b))
            val mn = min(r, min(g, b))
            val ch = mx - mn
            chroma[i] = ch
            lum[i] = (r * 77 + g * 150 + b * 29) shr 8
            if (mx >= 242 && ch <= 16) bright[i] = true
            if (mx >= 170 && ch <= 24) lightNeu[i] = true
            if (ch <= 26) neutral[i] = true
        }

        val edgeW = max(2, (sw * 0.03f).toInt())
        val brightFrac = FloatArray(sh)
        val isBarPadRow = BooleanArray(sh)
        val isBarBodyRow = BooleanArray(sh)
        val neuFrac = FloatArray(sh)
        val invW = 1f / sw
        val invEdge = 1f / edgeW

        for (y in 0 until sh) {
            val off = y * sw
            var bc = 0; var lnc = 0; var nc = 0
            var lb = 0; var rb = 0
            for (x in 0 until sw) {
                val idx = off + x
                if (bright[idx]) {
                    bc++
                    if (x < edgeW) lb++
                    if (x >= sw - edgeW) rb++
                }
                if (lightNeu[idx]) lnc++
                if (neutral[idx]) nc++
            }
            val bf = bc * invW
            val lnf = lnc * invW
            val nf = nc * invW
            val lbf = lb * invEdge
            val rbf = rb * invEdge
            brightFrac[y] = bf
            neuFrac[y] = nf
            val bothEdges = lbf >= 0.65f && rbf >= 0.65f
            val oneEdge = lbf >= 0.85f || rbf >= 0.85f
            val padRow = bf >= 0.78f && oneEdge
            isBarPadRow[y] = padRow
            isBarBodyRow[y] = padRow ||
                (bothEdges && nf >= 0.76f && lnf >= 0.25f) ||
                (oneEdge && bf >= 0.55f && nf >= 0.72f)
        }

        fun makeInputRect(startS: Int, endS: Int): BoxRect {
            val top = (startS / scale).roundToInt().coerceIn(0, origH - 1)
            val bot = (endS / scale).roundToInt().coerceIn(top + 1, origH)
            val left = (origW * 0.045f).roundToInt().coerceIn(0, origW - 2)
            // Exclude right-side emoji & send icons (~23% of width)
            val right = (origW * 0.77f).roundToInt().coerceIn(left + 2, origW)
            return BoxRect.fromLtrb(left, top, right, bot)
        }

        /** If a bright bar merged with a pure-white keyboard toolbar, split at a crisp 1px horizontal divider. */
        fun trimMergedToolbar(bar: BoxRect): BoxRect {
            if (bar.h <= (origH * 0.11f).roundToInt()) return bar
            val yStart = bar.top + (origH * 0.042f).roundToInt()
            val yEnd = bar.bottom - (origH * 0.025f).roundToInt()
            if (yEnd <= yStart) return bar
            val stepX = max(1, origW / 60)
            var bestY = -1
            var bestScore = 0
            val cols = (origW / stepX)
            for (y in yStart until yEnd) {
                var hits = 0
                var x = stepX / 2
                while (x < origW) {
                    val c0 = bitmap.getPixel(x, y - 1)
                    val c1 = bitmap.getPixel(x, y)
                    val l0 = (((c0 shr 16) and 0xFF) * 77 + ((c0 shr 8) and 0xFF) * 150 + (c0 and 0xFF) * 29) shr 8
                    val l1 = (((c1 shr 16) and 0xFF) * 77 + ((c1 shr 8) and 0xFF) * 150 + (c1 and 0xFF) * 29) shr 8
                    if (abs(l1 - l0) >= 8) hits++
                    x += stepX
                }
                if (hits > bestScore) { bestScore = hits; bestY = y }
            }
            return if (bestY > 0 && bestScore >= (cols * 0.72f).toInt()) {
                BoxRect.fromLtrb(bar.left, bar.top, bar.right, bestY)
            } else {
                bar
            }
        }

        fun findBrightBarIn(yLo: Int, yHi: Int): BoxRect? {
            var y = min(sh - 1, yHi)
            val hardTop = max((sh * 0.25f).toInt(), yLo - (sh * 0.18f).toInt())
            val minBh = max(4, (sh * 0.028f).toInt())
            val maxBh = (sh * 0.18f).toInt()
            while (y >= yLo) {
                if (isBarPadRow[y]) {
                    val end = y + 1
                    while (y >= hardTop && isBarBodyRow[y]) y--
                    val start = y + 1
                    val bh = end - start
                    if (bh in minBh..maxBh) {
                        var hasTopPad = false
                        for (ty in start until min(end, start + 3)) {
                            if (isBarPadRow[ty]) { hasTopPad = true; break }
                        }
                        val above0 = max(0, start - 5)
                        var aboveSum = 0f
                        for (ay in above0 until start) aboveSum += brightFrac[ay]
                        val aboveBf = if (start > above0) aboveSum / (start - above0) else 1f
                        if (hasTopPad && aboveBf < 0.72f) {
                            return trimMergedToolbar(makeInputRect(start, end))
                        }
                    }
                } else {
                    y--
                }
            }
            return null
        }

        fun histogramPercentile(hist: IntArray, total: Int, p: Float): Int {
            val target = (total * p).toInt().coerceIn(0, max(0, total - 1))
            var acc = 0
            for (i in hist.indices) {
                acc += hist[i]
                if (acc > target) return i
            }
            return 255
        }

        fun scoreKeyboardCore(y0: Int, y1: Int): Float {
            val hKb = y1 - y0
            if (hKb < (sh * 0.18f).toInt()) return 0f
            val x0 = max(2, (sw * 0.04f).toInt())
            val x1 = min(sw - 2, (sw * 0.96f).toInt())
            val iw = x1 - x0
            if (iw < 24) return 0f

            val hist = IntArray(256)
            val leftEdgeHist = IntArray(256)
            val rightEdgeHist = IntArray(256)
            var lowC = 0
            var total = 0
            var leftSum = 0L
            var rightSum = 0L
            val midX = x0 + iw / 2
            var leftCnt = 0
            var rightCnt = 0

            val rowDx = FloatArray(hKb)
            val rowMed = IntArray(hKb)
            val rowBuf = IntArray(iw)
            val qHits = IntArray(4)
            val qw = max(1, (iw - 1) / 4)
            var hBorders = 0
            var inBorder = false
            val dyThresh = ((iw * 0.42f)).toInt()

            for (ri in 0 until hKb) {
                val y = y0 + ri
                val off = y * sw
                for (ex in 0 until edgeW) {
                    leftEdgeHist[lum[off + ex]]++
                    rightEdgeHist[lum[off + sw - 1 - ex]]++
                }
                var dxHits = 0
                var dyHits = 0
                val prevOff = (y - 1) * sw
                for (xi in 0 until iw) {
                    val x = x0 + xi
                    val idx = off + x
                    val l = lum[idx]
                    hist[l]++
                    rowBuf[xi] = l
                    if (chroma[idx] <= 28) lowC++
                    total++
                    if (x < midX) { leftSum += l; leftCnt++ } else { rightSum += l; rightCnt++ }
                    if (xi > 0) {
                        if (abs(l - lum[idx - 1]) >= 10) {
                            dxHits++
                            val qi = min(3, (xi - 1) / qw)
                            qHits[qi]++
                        }
                    }
                    if (ri > 0 && abs(l - lum[prevOff + x]) >= 8) {
                        dyHits++
                    }
                }
                rowDx[ri] = dxHits.toFloat() / max(1, iw - 1)
                rowBuf.sort()
                rowMed[ri] = rowBuf[iw / 2]
                if (ri > 0) {
                    if (dyHits >= dyThresh) {
                        if (!inBorder) { hBorders++; inBorder = true }
                    } else {
                        inBorder = false
                    }
                }
            }

            val lowChroma = lowC.toFloat() / max(1, total)
            if (lowChroma < 0.84f) return 0f
            val p10 = histogramPercentile(hist, total, 0.10f)
            val p90 = histogramPercentile(hist, total, 0.90f)
            val span = p90 - p10
            if (span > 130) return 0f

            val lrDiff = abs(leftSum.toFloat() / max(1, leftCnt) - rightSum.toFloat() / max(1, rightCnt))
            if (lrDiff > 24f) return 0f

            val edgeTotal = hKb * edgeW
            val lmMed = histogramPercentile(leftEdgeHist, edgeTotal, 0.50f)
            val rmMed = histogramPercentile(rightEdgeHist, edgeTotal, 0.50f)
            if (abs(lmMed - rmMed) > 22) return 0f

            var dxSum = 0f
            for (v in rowDx) dxSum += v
            val meanDx = dxSum / hKb
            if (span < 5 && meanDx < 0.02f) return 0f

            val third = max(1, hKb / 3)
            var t1 = 0f; var t2 = 0f; var t3 = 0f
            for (i in 0 until third) t1 += rowDx[i]
            for (i in third until min(hKb, third * 2)) t2 += rowDx[i]
            for (i in min(hKb, third * 2) until hKb) t3 += rowDx[i]
            t1 /= third
            t2 /= max(1, min(hKb, third * 2) - third)
            t3 /= max(1, hKb - min(hKb, third * 2))
            if (min(t1, t2) < 0.025f) return 0f

            var qMin = Int.MAX_VALUE; var qMax = 0
            for (q in qHits) { if (q < qMin) qMin = q; if (q > qMax) qMax = q }
            val edgeBal = qMin.toFloat() / max(1, qMax)
            if (edgeBal < 0.28f) return 0f

            var osc = 0
            var lastDir = 0
            for (i in 1 until hKb) {
                val d = rowMed[i] - rowMed[i - 1]
                if (d >= 5) {
                    if (lastDir == -1) osc++
                    lastDir = 1
                } else if (d <= -5) {
                    if (lastDir == 1) osc++
                    lastDir = -1
                }
            }

            val dxSorted = rowDx.copyOf().apply { sort() }
            val dxMed = dxSorted[hKb / 2]
            val hiT = max(0.04f, dxMed * 1.15f)
            val loT = max(0.02f, dxMed * 0.75f)
            var dxOsc = 0
            var above = false
            for (v in rowDx) {
                if (v > hiT && !above) { dxOsc++; above = true }
                else if (v < loT) { above = false }
            }

            var sc = 0f
            if (hBorders >= 3 || osc >= 3) sc += 0.65f
            else if (dxOsc >= 3) sc += 0.50f
            if (meanDx >= 0.055f && min(t1, min(t2, t3)) >= 0.025f) sc += 0.35f
            if (lowChroma >= 0.90f) sc += 0.20f
            if (lrDiff <= 12f && edgeBal >= 0.45f) sc += 0.25f
            return sc
        }

        val kbBot = (sh * 0.91f).toInt()

        // 0. If OS WindowInsets reported an active IME height, corroborate it visually so a stale
        //    non-focusable overlay inset (common on Android 15 / One UI 7 after closing IME) never deadlocks!
        if (hintKeyboardTopY != null && hintKeyboardTopY in (origH * 0.35f).toInt()..(origH * 0.82f).toInt()) {
            val ky = (hintKeyboardTopY * scale).roundToInt().coerceIn((sh * 0.35f).toInt(), kbBot - 1)
            val hintSc = scoreKeyboardCore(ky, kbBot)
            val bar = findBrightBarIn(max((sh * 0.28f).toInt(), ky - 4), min((sh * 0.82f).toInt(), ky + 4))
            if (hintSc >= 0.50f) {
                if (bar != null) return KeyboardState(true, bar.bottom, bar)
                val barH = (origH * 0.062f).roundToInt()
                val fallback = BoxRect.fromLtrb(
                    (origW * 0.045f).roundToInt(),
                    max(0, hintKeyboardTopY - barH),
                    (origW * 0.77f).roundToInt(),
                    hintKeyboardTopY,
                )
                return KeyboardState(true, hintKeyboardTopY, fallback)
            }
        }

        var bestSc = 0f
        var bestAnchor = -1
        for (frac in floatArrayOf(0.68f, 0.64f, 0.60f, 0.56f, 0.52f)) {
            val y0 = (sh * frac).toInt()
            val sc = scoreKeyboardCore(y0, kbBot)
            if (sc > bestSc) {
                bestSc = sc
                bestAnchor = y0
            }
        }

        if (bestSc >= 1.15f && bestAnchor > 0) {
            val brightBar = findBrightBarIn((sh * 0.36f).toInt(), min((sh * 0.76f).toInt(), bestAnchor + (sh * 0.04f).toInt()))
            if (brightBar != null) return KeyboardState(true, brightBar.bottom, brightBar)

            // Walk upward along matching dark/neutral keyboard side gutters to locate keyboard top
            val gHist = IntArray(256)
            var gTot = 0
            for (y in bestAnchor until kbBot) {
                val off = y * sw
                for (ex in 0 until edgeW) { gHist[lum[off + ex]]++; gTot++ }
            }
            val gutterMed = histogramPercentile(gHist, gTot, 0.50f)
            var ky = bestAnchor
            val minKy = (sh * 0.42f).toInt()
            while (ky > minKy) {
                val py = ky - 1
                if (neuFrac[py] < 0.75f) break
                val off = py * sw
                var ls = 0; var rs = 0
                for (ex in 0 until edgeW) { ls += lum[off + ex]; rs += lum[off + sw - 1 - ex] }
                if (abs(ls / edgeW - gutterMed) > 22 && abs(rs / edgeW - gutterMed) > 22) break
                ky--
            }
            val barAbove = findBrightBarIn(max((sh * 0.30f).toInt(), ky - 4), min((sh * 0.76f).toInt(), ky + 4))
            if (barAbove != null) return KeyboardState(true, barAbove.bottom, barAbove)

            val kbOrig = (ky / scale).roundToInt()
            val barH = (origH * 0.062f).roundToInt()
            val fallback = BoxRect.fromLtrb(
                (origW * 0.045f).roundToInt(),
                max(0, kbOrig - barH),
                (origW * 0.77f).roundToInt(),
                kbOrig,
            )
            return KeyboardState(true, kbOrig, fallback)
        }

        val shiftedBar = findBrightBarIn((sh * 0.42f).toInt(), (sh * 0.74f).toInt())
        if (shiftedBar != null && bestSc >= 0.70f) {
            return KeyboardState(true, shiftedBar.bottom, shiftedBar)
        }
        return KeyboardState(false)
    }

    fun detect(
        bitmap: Bitmap,
        preserveEmojis: Boolean = true,
        translateUserMessages: Boolean = false,
    ): DetectionResult {
        val origW = bitmap.width
        val origH = bitmap.height
        if (origW < 100 || origH < 100) {
            return DetectionResult(BoxRect(0, 0, origW, origH), emptyList(), emptyList(), isBlank = true)
        }

        val scale = if (origW > WORK_WIDTH) WORK_WIDTH.toFloat() / origW else 1f
        val sw = max(80, (origW * scale).roundToInt())
        val sh = max(80, (origH * scale).roundToInt())
        val small = if (sw != origW || sh != origH) {
            Bitmap.createScaledBitmap(bitmap, sw, sh, true)
        } else {
            bitmap
        }

        val pixels = IntArray(sw * sh)
        small.getPixels(pixels, 0, sw, 0, 0, sw, sh)
        if (small !== bitmap) small.recycle()

        // Blank / FLAG_SECURE protection check
        if (isBlank(pixels)) {
            return DetectionResult(BoxRect(0, 0, origW, origH), emptyList(), emptyList(), isBlank = true)
        }

        val roiSmall = detectChatRoi(pixels, sw, sh)
        val roiOrig = BoxRect.fromLtrb(
            (roiSmall.left / scale).roundToInt().coerceIn(0, origW),
            (roiSmall.top / scale).roundToInt().coerceIn(0, origH),
            (roiSmall.right / scale).roundToInt().coerceIn(0, origW),
            (roiSmall.bottom / scale).roundToInt().coerceIn(0, origH),
        )

        val chatH = roiSmall.h
        if (chatH < 60) {
            return DetectionResult(roiOrig, emptyList(), emptyList())
        }

        val refLineH = max(18, (sw * 0.102f).roundToInt())
        val valHist = IntArray(256)
        val satSum = LongArray(1)
        var chatCount = 0
        for (y in roiSmall.top until roiSmall.bottom) {
            val rowOff = y * sw
            for (x in 0 until sw) {
                val c = pixels[rowOff + x]
                val r = (c shr 16) and 0xFF
                val g = (c shr 8) and 0xFF
                val b = c and 0xFF
                val mx = max(r, max(g, b))
                val mn = min(r, min(g, b))
                valHist[mx]++
                if (mx > 0) satSum[0] += ((mx - mn) * 255) / mx
                chatCount++
            }
        }
        val medianVal = histogramMedian(valHist, chatCount)
        val meanSat = if (chatCount > 0) satSum[0].toFloat() / chatCount else 0f

        val acceptedSmall = mutableListOf<BoxRect>()
        val bubbles = mutableListOf<DetectedBubble>()
        val obstacles = mutableListOf<BoxRect>()
        val dateDividers = mutableListOf<BoxRect>()

        // Pass 1: Bright white solid main bubbles (works on dark/photo/colored wallpapers)
        val lightMask = BooleanArray(sw * chatH)
        for (y in 0 until chatH) {
            val srcOff = (roiSmall.top + y) * sw
            val dstOff = y * sw
            for (x in 0 until sw) {
                val c = pixels[srcOff + x]
                val r = (c shr 16) and 0xFF
                val g = (c shr 8) and 0xFF
                val b = c and 0xFF
                val mx = max(r, max(g, b))
                val mn = min(r, min(g, b))
                val sat = if (mx > 0) ((mx - mn) * 255) / mx else 0
                lightMask[dstOff + x] = mx > 230 && sat < 45
            }
        }
        extractCandidates(
            mask = lightMask,
            pixels = pixels,
            sw = sw,
            roiTop = roiSmall.top,
            chatH = chatH,
            refLineH = refLineH,
            stepThreshold = 18,
            maxMad = 11.0f,
            minInkDiff = 32,
            isQuoteCandidate = false,
            origBitmap = bitmap,
            scale = scale,
            preserveEmojis = preserveEmojis,
            translateUserMessages = translateUserMessages,
            acceptedSmall = acceptedSmall,
            bubblesOut = bubbles,
            obstaclesOut = obstacles,
            dateDividersOut = dateDividers,
        )

        // Pass 1b: Light-gray translucent reply-quote cards (e.g. 'ARTIST的回覆', V ~ 198..216)
        val quoteMask = BooleanArray(sw * chatH)
        for (y in 0 until chatH) {
            val srcOff = (roiSmall.top + y) * sw
            val dstOff = y * sw
            for (x in 0 until sw) {
                val c = pixels[srcOff + x]
                val r = (c shr 16) and 0xFF
                val g = (c shr 8) and 0xFF
                val b = c and 0xFF
                val mx = max(r, max(g, b))
                val mn = min(r, min(g, b))
                val sat = if (mx > 0) ((mx - mn) * 255) / mx else 0
                quoteMask[dstOff + x] = mx in 160..234 && sat < 44
            }
        }
        extractCandidates(
            mask = quoteMask,
            pixels = pixels,
            sw = sw,
            roiTop = roiSmall.top,
            chatH = chatH,
            refLineH = refLineH,
            stepThreshold = 18,
            maxMad = 18.0f,
            minInkDiff = 22,
            isQuoteCandidate = true,
            origBitmap = bitmap,
            scale = scale,
            preserveEmojis = preserveEmojis,
            translateUserMessages = translateUserMessages,
            acceptedSmall = acceptedSmall,
            bubblesOut = bubbles,
            obstaclesOut = obstacles,
            dateDividersOut = dateDividers,
        )

        // Pass 2: Dark-gray solid bubbles (dark mode on near-black background)
        if (medianVal < 95) {
            val darkMask = BooleanArray(sw * chatH)
            for (y in 0 until chatH) {
                val srcOff = (roiSmall.top + y) * sw
                val dstOff = y * sw
                for (x in 0 until sw) {
                    val c = pixels[srcOff + x]
                    val r = (c shr 16) and 0xFF
                    val g = (c shr 8) and 0xFF
                    val b = c and 0xFF
                    val mx = max(r, max(g, b))
                    val mn = min(r, min(g, b))
                    val sat = if (mx > 0) ((mx - mn) * 255) / mx else 0
                    darkMask[dstOff + x] = mx in 28..92 && sat < 32
                }
            }
            extractCandidates(
                mask = darkMask,
                pixels = pixels,
                sw = sw,
                roiTop = roiSmall.top,
                chatH = chatH,
                refLineH = refLineH,
                stepThreshold = 16,
                maxMad = 7.5f,
                minInkDiff = 30,
                isQuoteCandidate = false,
                origBitmap = bitmap,
                scale = scale,
                preserveEmojis = preserveEmojis,
                translateUserMessages = translateUserMessages,
                acceptedSmall = acceptedSmall,
                bubblesOut = bubbles,
                obstaclesOut = obstacles,
                dateDividersOut = dateDividers,
            )
        }

        // Pass 3: Subtle light-gray/tinted bubbles on pure-white background
        if (medianVal > 235 && meanSat < 25f) {
            val subtleMask = BooleanArray(sw * chatH)
            for (y in 0 until chatH) {
                val srcOff = (roiSmall.top + y) * sw
                val dstOff = y * sw
                for (x in 0 until sw) {
                    val c = pixels[srcOff + x]
                    val r = (c shr 16) and 0xFF
                    val g = (c shr 8) and 0xFF
                    val b = c and 0xFF
                    val dist = max(abs(r - medianVal), max(abs(g - medianVal), abs(b - medianVal)))
                    subtleMask[dstOff + x] = dist in 10..95
                }
            }
            extractCandidates(
                mask = subtleMask,
                pixels = pixels,
                sw = sw,
                roiTop = roiSmall.top,
                chatH = chatH,
                refLineH = refLineH,
                stepThreshold = 11,
                maxMad = 9.0f,
                minInkDiff = 24,
                isQuoteCandidate = false,
                origBitmap = bitmap,
                scale = scale,
                preserveEmojis = preserveEmojis,
                translateUserMessages = translateUserMessages,
                acceptedSmall = acceptedSmall,
                bubblesOut = bubbles,
                obstaclesOut = obstacles,
                dateDividersOut = dateDividers,
            )
        }

        bubbles.sortWith(compareBy({ it.bbox.top }, { it.bbox.left }))
        val indexed = bubbles.mapIndexed { idx, b -> b.copy(id = "b_%02d".format(idx + 1)) }
        // Detect centered date dividers (both translucent pills AND bare centered white/gray text between bubbles)
        detectCenteredDateDividers(pixels, sw, roiSmall, scale, origW, origH, acceptedSmall, dateDividers)
        dateDividers.sortBy { it.top }
        return DetectionResult(
            chatRoi = roiOrig,
            bubbles = indexed,
            obstacles = obstacles,
            dateDividerRects = dateDividers,
        )
    }

    /**
     * Locates the centered chatroom title bar above `chatRoi.top` (works with or without a status
     * bar and in both light and dark themes) and returns `(titleRect, visualHash, isDarkHeader)`.
     */
    fun detectHeaderTitleRect(bitmap: Bitmap, chatRoiTop: Int): Triple<BoxRect, String, Boolean>? {
        val w = bitmap.width
        val h = bitmap.height
        if (w < 120 || h < 200 || chatRoiTop < (h * 0.055f).toInt()) return null
        val hdrH = min(h, chatRoiTop)
        val x0 = (w * 0.17f).roundToInt()
        val x1 = (w * 0.79f).roundToInt()
        if (x1 - x0 < 40) return null

        val statusSafeTop = if (hdrH >= (h * 0.12f).toInt()) (h * 0.028f).roundToInt() else 0
        val sampleH = hdrH - statusSafeTop
        if (sampleH < 18) return null

        val px = IntArray(w * hdrH)
        bitmap.getPixels(px, 0, w, 0, 0, w, hdrH)

        // Estimate header background luminance (median in center strip)
        val hist = IntArray(256)
        var cnt = 0
        for (y in statusSafeTop until hdrH step 2) {
            val off = y * w
            for (x in x0 until x1 step 3) {
                val c = px[off + x]
                val l = (((c shr 16) and 0xFF) * 77 + ((c shr 8) and 0xFF) * 150 + (c and 0xFF) * 29) shr 8
                hist[l]++; cnt++
            }
        }
        val bgLum = histogramMedian(hist, cnt)
        val isDark = bgLum < 100
        val minDiff = 48

        data class Band(val top: Int, val bot: Int, val leftInk: Float, val rightInk: Float)
        val bands = mutableListOf<Band>()
        var inBand = false
        var bs = 0
        val spanW = (x1 - x0).toFloat()
        for (y in statusSafeTop until hdrH) {
            val off = y * w
            var hits = 0
            for (x in x0 until x1) {
                val c = px[off + x]
                val l = (((c shr 16) and 0xFF) * 77 + ((c shr 8) and 0xFF) * 150 + (c and 0xFF) * 29) shr 8
                val isInk = if (isDark) l - bgLum >= minDiff else bgLum - l >= minDiff
                if (isInk) hits++
            }
            val frac = hits / spanW
            if (frac >= 0.008f && !inBand) {
                inBand = true; bs = y
            } else if ((frac < 0.004f || y == hdrH - 1) && inBand) {
                val be = if (frac < 0.004f) y else y + 1
                if (be - bs >= max(8, (h * 0.011f).toInt())) {
                    var lHits = 0; var rHits = 0
                    val lx0 = (w * 0.02f).toInt(); val lx1 = (w * 0.14f).toInt()
                    val rx0 = (w * 0.78f).toInt(); val rx1 = (w * 0.97f).toInt()
                    for (yy in bs until be) {
                        val rowOff = yy * w
                        for (x in lx0 until lx1) {
                            val c = px[rowOff + x]
                            val l = (((c shr 16) and 0xFF) * 77 + ((c shr 8) and 0xFF) * 150 + (c and 0xFF) * 29) shr 8
                            if (if (isDark) l - bgLum >= minDiff else bgLum - l >= minDiff) lHits++
                        }
                        for (x in rx0 until rx1) {
                            val c = px[rowOff + x]
                            val l = (((c shr 16) and 0xFF) * 77 + ((c shr 8) and 0xFF) * 150 + (c and 0xFF) * 29) shr 8
                            if (if (isDark) l - bgLum >= minDiff else bgLum - l >= minDiff) rHits++
                        }
                    }
                    val bh = be - bs
                    bands.add(Band(bs, be, lHits.toFloat() / max(1, bh * (lx1 - lx0)), rHits.toFloat() / max(1, bh * (rx1 - rx0))))
                }
                inBand = false
            }
        }
        if (bands.isEmpty()) return null

        // Prefer the title band flanked by the '<' back arrow (leftInk >= 0.006); ignore lower subtitle ('bubble + N')
        val navBands = bands.filter { it.leftInk >= 0.006f && it.leftInk <= 0.14f }
        val chosen = (navBands.ifEmpty { bands })
            .maxByOrNull { (it.bot - it.top) + if (it.rightInk >= 0.008f) 6 else 0 }
            ?: return null

        val padY = max(6, (h * 0.011f).roundToInt())
        val top = max(0, chosen.top - padY)
        val bot = min(hdrH, chosen.bot + padY)
        val rect = BoxRect.fromLtrb(x0, top, x1, bot)
        val hash = computeVisualHash(px, w, rect.left, rect.top, rect.w, rect.h)
        return Triple(rect, hash, isDark)
    }

    /**
     * Scans bubble-free horizontal gaps inside `chatRoi` for centered date dividers — works for
     * translucent dark/light pills AND bare centered white/gray text on dark or photo wallpapers
     * (does not require symmetric left/right wallpaper brightness).
     */
    private fun detectCenteredDateDividers(
        pixels: IntArray,
        sw: Int,
        roiSmall: BoxRect,
        scale: Float,
        origW: Int,
        origH: Int,
        acceptedSmall: List<BoxRect>, // coordinates relative to roiSmall.top
        out: MutableList<BoxRect>,
    ) {
        val chatH = roiSmall.h
        if (chatH < 40) return
        // Mark rows occupied by detected chat bubbles (with tiny 2px margin)
        val occupied = BooleanArray(chatH)
        for (b in acceptedSmall) {
            val y0 = max(0, b.top - 2)
            val y1 = min(chatH, b.bottom + 2)
            for (y in y0 until y1) occupied[y] = true
        }

        val cX0 = (sw * 0.22f).toInt()
        val cX1 = (sw * 0.78f).toInt()
        val cW = max(1, cX1 - cX0)
        val lX0 = (sw * 0.03f).toInt()
        val lX1 = (sw * 0.14f).toInt()
        val rX0 = (sw * 0.86f).toInt()
        val rX1 = (sw * 0.97f).toInt()
        val flankW = max(1, (lX1 - lX0) + (rX1 - rX0))

        // Per-row horizontal high-contrast edge density (split into left/right center halves so
        // left-aligned 'ARTIST <name>' tags on textured wallpapers are rejected before OCR).
        val centerEdge = FloatArray(chatH)
        val leftCenterEdge = FloatArray(chatH)
        val rightCenterEdge = FloatArray(chatH)
        val flankEdge = FloatArray(chatH)
        val midX = sw / 2
        val leftCW = max(1, midX - cX0)
        val rightCW = max(1, cX1 - midX)
        for (ry in 0 until chatH) {
            if (occupied[ry]) continue
            val off = (roiSmall.top + ry) * sw
            var lHits = 0
            var rHits = 0
            var prevL = 0
            for (x in cX0 until cX1) {
                val c = pixels[off + x]
                val l = (((c shr 16) and 0xFF) * 77 + ((c shr 8) and 0xFF) * 150 + (c and 0xFF) * 29) shr 8
                if (x > cX0 && abs(l - prevL) >= 16) {
                    if (x < midX) lHits++ else rHits++
                }
                prevL = l
            }
            var fHits = 0
            for (x in lX0 until lX1) {
                val c = pixels[off + x]
                val l = (((c shr 16) and 0xFF) * 77 + ((c shr 8) and 0xFF) * 150 + (c and 0xFF) * 29) shr 8
                if (x > lX0 && abs(l - prevL) >= 24) fHits++
                prevL = l
            }
            for (x in rX0 until rX1) {
                val c = pixels[off + x]
                val l = (((c shr 16) and 0xFF) * 77 + ((c shr 8) and 0xFF) * 150 + (c and 0xFF) * 29) shr 8
                if (x > rX0 && abs(l - prevL) >= 24) fHits++
                prevL = l
            }
            leftCenterEdge[ry] = lHits.toFloat() / leftCW
            rightCenterEdge[ry] = rHits.toFloat() / rightCW
            centerEdge[ry] = (lHits + rHits).toFloat() / cW
            flankEdge[ry] = fHits.toFloat() / flankW
        }

        // Subtract local wallpaper edge baseline (6..15px above/below each row) so textured photo
        // wallpapers (e.g. portraits/umbrellas with 0.04..0.10 edge density) never merge into a
        // >maxH run that swallows the crisp 8..16px date divider text peak.
        val excessEdge = FloatArray(chatH)
        val excessLeft = FloatArray(chatH)
        val excessRight = FloatArray(chatH)
        for (ry in 0 until chatH) {
            if (occupied[ry]) continue
            var bgC = 0f
            var bgL = 0f
            var bgR = 0f
            var bgCnt = 0
            for (by in max(0, ry - 15) until max(0, ry - 6)) {
                if (!occupied[by]) {
                    bgC += centerEdge[by]
                    bgL += leftCenterEdge[by]
                    bgR += rightCenterEdge[by]
                    bgCnt++
                }
            }
            for (by in min(chatH, ry + 7) until min(chatH, ry + 16)) {
                if (!occupied[by]) {
                    bgC += centerEdge[by]
                    bgL += leftCenterEdge[by]
                    bgR += rightCenterEdge[by]
                    bgCnt++
                }
            }
            val baseC = if (bgCnt > 0) bgC / bgCnt else 0f
            val baseL = if (bgCnt > 0) bgL / bgCnt else 0f
            val baseR = if (bgCnt > 0) bgR / bgCnt else 0f
            excessEdge[ry] = (centerEdge[ry] - baseC).coerceAtLeast(0f)
            excessLeft[ry] = (leftCenterEdge[ry] - baseL).coerceAtLeast(0f)
            excessRight[ry] = (rightCenterEdge[ry] - baseR).coerceAtLeast(0f)
        }

        val minH = max(5, (sw * 0.016f).toInt())
        val maxH = (sw * 0.088f).toInt()
        var ry = 2
        while (ry < chatH - minH) {
            if (!occupied[ry] && excessEdge[ry] >= 0.042f) {
                val start = ry
                var peakExcess = 0f
                var peakCenter = 0f
                var peakLeftEx = 0f
                var peakRightEx = 0f
                var flankSum = 0f
                while (ry < chatH && !occupied[ry] && excessEdge[ry] >= 0.022f && (ry - start) <= maxH) {
                    if (excessEdge[ry] > peakExcess) peakExcess = excessEdge[ry]
                    if (centerEdge[ry] > peakCenter) peakCenter = centerEdge[ry]
                    if (excessLeft[ry] > peakLeftEx) peakLeftEx = excessLeft[ry]
                    if (excessRight[ry] > peakRightEx) peakRightEx = excessRight[ry]
                    flankSum += flankEdge[ry]
                    ry++
                }
                val bh = ry - start
                val avgFlank = flankSum / max(1, bh)
                val cleanFlankPass = avgFlank <= 0.045f
                val texturedWallpaperPass = peakExcess >= 0.055f
                if (bh in minH..maxH && peakCenter >= 0.055f && peakExcess >= 0.042f &&
                    peakLeftEx >= 0.022f && peakRightEx >= 0.022f &&
                    (cleanFlankPass || texturedWallpaperPass)
                ) {
                    // Verify the text is roughly centered (not a left-aligned 'ARTIST name' header)
                    val midOff = (roiSmall.top + start + bh / 2) * sw
                    var leftHalfHits = 0
                    var rightHalfHits = 0
                    var pL = 0
                    for (x in cX0 until cX1) {
                        val c = pixels[midOff + x]
                        val l = (((c shr 16) and 0xFF) * 77 + ((c shr 8) and 0xFF) * 150 + (c and 0xFF) * 29) shr 8
                        if (x > cX0 && abs(l - pL) >= 16) {
                            if (x < midX) leftHalfHits++ else rightHalfHits++
                        }
                        pL = l
                    }
                    if (leftHalfHits >= 2 && rightHalfHits >= 2) {
                        val padY = max(4, (sw * 0.016f).toInt())
                        val rect = BoxRect.fromLtrb(
                            ((sw * 0.10f) / scale).roundToInt().coerceIn(0, origW - 1),
                            ((roiSmall.top + max(0, start - padY)) / scale).roundToInt().coerceIn(0, origH - 1),
                            ((sw * 0.90f) / scale).roundToInt().coerceIn(1, origW),
                            ((roiSmall.top + min(chatH, ry + padY)) / scale).roundToInt().coerceIn(1, origH),
                        )
                        if (out.none { abs((it.top + it.bottom) - (rect.top + rect.bottom)) < max(16, rect.h) }) {
                            out.add(rect)
                        }
                    }
                }
            } else {
                ry++
            }
        }
    }

    private fun extractCandidates(
        mask: BooleanArray,
        pixels: IntArray,
        sw: Int,
        roiTop: Int,
        chatH: Int,
        refLineH: Int,
        stepThreshold: Int,
        maxMad: Float,
        minInkDiff: Int,
        isQuoteCandidate: Boolean,
        origBitmap: Bitmap,
        scale: Float,
        preserveEmojis: Boolean,
        translateUserMessages: Boolean,
        acceptedSmall: MutableList<BoxRect>,
        bubblesOut: MutableList<DetectedBubble>,
        obstaclesOut: MutableList<BoxRect>,
        dateDividersOut: MutableList<BoxRect>,
    ) {
        val visited = BooleanArray(sw * chatH)
        val queue = IntArray(sw * chatH)
        val minW = max(26, (sw * 0.085f).roundToInt())
        val maxW = (sw * 0.84f).roundToInt()
        val minH = max(18, (sw * 0.055f).roundToInt())
        val minHClipped = max(13, (sw * 0.036f).roundToInt())
        val maxH = (chatH * 0.82f).roundToInt()
        val origW = origBitmap.width
        val origH = origBitmap.height

        for (sy in 0 until chatH) {
            val rowOff = sy * sw
            for (sx in 0 until sw) {
                val start = rowOff + sx
                if (!mask[start] || visited[start]) continue

                var head = 0
                var tail = 0
                queue[tail++] = start
                visited[start] = true

                var minX = sx
                var maxX = sx
                var minY = sy
                var maxY = sy
                var count = 0

                while (head < tail) {
                    val cur = queue[head++]
                    val cx = cur % sw
                    val cy = cur / sw
                    count++
                    if (cx < minX) minX = cx
                    if (cx > maxX) maxX = cx
                    if (cy < minY) minY = cy
                    if (cy > maxY) maxY = cy

                    if (cx + 1 < sw && mask[cur + 1] && !visited[cur + 1]) {
                        visited[cur + 1] = true; queue[tail++] = cur + 1
                    }
                    if (cx - 1 >= 0 && mask[cur - 1] && !visited[cur - 1]) {
                        visited[cur - 1] = true; queue[tail++] = cur - 1
                    }
                    if (cy + 1 < chatH && mask[cur + sw] && !visited[cur + sw]) {
                        visited[cur + sw] = true; queue[tail++] = cur + sw
                    }
                    if (cy - 1 >= 0 && mask[cur - sw] && !visited[cur - sw]) {
                        visited[cur - sw] = true; queue[tail++] = cur - sw
                    }
                }

                val bw = maxX - minX + 1
                val bh = maxY - minY + 1
                if (bw !in minW..maxW || bh > maxH) continue
                val clippedTop = minY <= 2
                val clippedBottom = maxY >= chatH - 3
                if (bh < if (clippedTop || clippedBottom) minHClipped else minH) continue

                val rectSmall = BoxRect(minX, minY, bw, bh)
                val rectOrig = BoxRect.fromLtrb(
                    (minX / scale).roundToInt().coerceIn(0, origW),
                    ((roiTop + minY) / scale).roundToInt().coerceIn(0, origH),
                    ((maxX + 1) / scale).roundToInt().coerceIn(0, origW),
                    ((roiTop + maxY + 1) / scale).roundToInt().coerceIn(0, origH),
                )

                // Rounded-rect perimeter continuity check (rejects irregular stickers)
                val perimRatio = perimeterMaskRatio(mask, sw, minX, minY, bw, bh, clippedTop, clippedBottom)
                if (perimRatio < 0.78f || count < (bw * bh * 0.25f)) {
                    if (bw >= sw * 0.14f && bh >= sw * 0.10f) obstaclesOut.add(rectOrig)
                    continue
                }

                if (acceptedSmall.any { iou(it, rectSmall) > 0.35f }) continue

                // Inner ring uniformity & outer ring step check
                val ring = sampleRing(pixels, sw, roiTop + minY, minX, bw, bh, clippedTop, clippedBottom, roiTop + chatH)
                if (ring.mad > maxMad) continue
                val reqSteps = if (clippedTop || clippedBottom) 2 else 3
                if (ring.stepsAbove(stepThreshold) < reqSteps) continue

                // Interior foreground ink vs colorful photo check
                val padX = max(2, min((bw * 0.12f).toInt(), (refLineH * 0.22f).toInt()))
                val padY = max(2, min((bh * 0.14f).toInt(), (refLineH * 0.20f).toInt()))
                if (bw - 2 * padX <= 2 || bh - 2 * padY <= 2) continue
                var inkCount = 0
                var highSatInk = 0
                var innerTotal = 0
                for (yy in (minY + padY) until (minY + bh - padY)) {
                    val off = (roiTop + yy) * sw
                    for (xx in (minX + padX) until (minX + bw - padX)) {
                        val c = pixels[off + xx]
                        val r = (c shr 16) and 0xFF
                        val g = (c shr 8) and 0xFF
                        val b = c and 0xFF
                        val diff = max(abs(r - ring.medR), max(abs(g - ring.medG), abs(b - ring.medB)))
                        if (diff > minInkDiff) {
                            inkCount++
                            val mx = max(r, max(g, b))
                            val mn = min(r, min(g, b))
                            val sat = if (mx > 0) ((mx - mn) * 255) / mx else 0
                            if (sat > 80) highSatInk++
                        }
                        innerTotal++
                    }
                }
                val inkFrac = inkCount.toFloat() / max(1, innerTotal)
                val satFrac = highSatInk.toFloat() / max(1, innerTotal)
                if (inkFrac < 0.012f || inkFrac > 0.72f || (satFrac > 0.34f && bh > sw * 0.18f)) {
                    obstaclesOut.add(rectOrig)
                    continue
                }

                val leftFrac = minX.toFloat() / sw
                val rightFrac = (maxX + 1).toFloat() / sw
                val centerFrac = (leftFrac + rightFrac) * 0.5f
                val alignment = when {
                    leftFrac <= 0.24f && rightFrac < 0.90f -> BubbleAlignment.LEFT
                    rightFrac >= 0.78f && leftFrac > 0.12f -> BubbleAlignment.RIGHT
                    abs(centerFrac - 0.5f) < 0.12f && bw < sw * 0.55f -> BubbleAlignment.CENTER
                    else -> if (leftFrac <= 1f - rightFrac) BubbleAlignment.LEFT else BubbleAlignment.RIGHT
                }

                acceptedSmall.add(rectSmall)
                if (alignment == BubbleAlignment.CENTER) {
                    if (bw in (sw * 0.18f).toInt()..(sw * 0.72f).toInt() && bh <= (sw * 0.095f).toInt()) {
                        dateDividersOut.add(rectOrig)
                    }
                    obstaclesOut.add(rectOrig)
                    continue
                }
                if (alignment == BubbleAlignment.RIGHT && !translateUserMessages) {
                    obstaclesOut.add(rectOrig)
                    continue
                }

                // Detect quote-card header gap (e.g. 'ARTIST的回覆') or thin horizontal divider line
                // (Allow even when clippedTop since a quote card right under the header still shows its header line)
                val dividerSmallY = if (isQuoteCandidate && bh >= (sw * 0.12f).roundToInt()) {
                    findQuoteHeaderGapRow(pixels, sw, minX, roiTop + minY, bw, bh, ring.medR, ring.medG, ring.medB)
                } else if (!isQuoteCandidate && bh >= (refLineH * 1.45f).roundToInt()) {
                    findReplyDividerRow(pixels, sw, minX, roiTop + minY, bw, bh, ring.medR, ring.medG, ring.medB)
                } else {
                    null
                }
                val dividerOrigY = dividerSmallY?.let {
                    ((roiTop + minY + it) / scale).roundToInt().coerceIn(rectOrig.top + 8, rectOrig.bottom - 12)
                }

                // Snap near-white bubbles to pure #FFFFFF; keep quote cards a clean uniform light gray
                val bgColor = when {
                    isQuoteCandidate && ring.medR in 192..224 && ring.medG in 192..224 && ring.medB in 192..224 ->
                        Color.rgb(208, 209, 212)
                    ring.medR >= 245 && ring.medG >= 245 && ring.medB >= 245 ->
                        Color.WHITE
                    else ->
                        Color.rgb(ring.medR, ring.medG, ring.medB)
                }
                val luma = 0.299f * Color.red(bgColor) + 0.587f * Color.green(bgColor) + 0.114f * Color.blue(bgColor)
                val fgColor = when {
                    isQuoteCandidate && luma > 140f -> Color.rgb(42, 46, 54)
                    luma > 140f -> Color.rgb(20, 20, 24)
                    else -> Color.rgb(242, 242, 246)
                }
                val cornerRadius = min(rectOrig.h * 0.36f, origW * 0.038f)

                val bodyOrig = if (dividerOrigY != null) {
                    BoxRect.fromLtrb(rectOrig.left, dividerOrigY + 2, rectOrig.right, rectOrig.bottom)
                } else {
                    rectOrig
                }

                val emojiData = if (preserveEmojis && bodyOrig.w >= 16 && bodyOrig.h >= 12) {
                    extractEmojiPatches(origBitmap, bodyOrig, ring.medR, ring.medG, ring.medB, (origW * 0.102f).roundToInt())
                } else {
                    Triple(emptyList(), emptyList(), emptyList())
                }

                bubblesOut.add(
                    DetectedBubble(
                        id = "",
                        bbox = rectOrig,
                        replyDividerY = dividerOrigY,
                        bgColor = bgColor,
                        fgColor = fgColor,
                        cornerRadius = cornerRadius,
                        alignment = alignment,
                        clippedTop = clippedTop,
                        clippedBottom = clippedBottom,
                        visualHash = computeVisualHash(pixels, sw, minX, roiTop + minY, bw, bh),
                        emojiRectsInBubble = emojiData.first,
                        emojiPixels = emojiData.second,
                        emojiSizes = emojiData.third,
                        isQuoteCard = isQuoteCandidate,
                    )
                )
            }
        }
    }

    private fun detectChatRoi(pixels: IntArray, w: Int, h: Int): BoxRect {
        val whiteFrac = FloatArray(h)
        val rowMean = FloatArray(h)
        for (y in 0 until h) {
            var wc = 0
            var sum = 0
            val off = y * w
            for (x in 0 until w) {
                val c = pixels[off + x]
                val r = (c shr 16) and 0xFF
                val g = (c shr 8) and 0xFF
                val b = c and 0xFF
                val mx = max(r, max(g, b))
                val mn = min(r, min(g, b))
                val sat = if (mx > 0) ((mx - mn) * 255) / mx else 0
                if (mx > 230 && sat < 30) wc++
                sum += mx
            }
            whiteFrac[y] = wc.toFloat() / w
            rowMean[y] = sum.toFloat() / w
        }

        val topDefault = (h * 0.145f).roundToInt()
        var topY: Int? = null
        var runNonWhite = 0
        for (y in (h * 0.30f).roundToInt() downTo (h * 0.04f).roundToInt()) {
            if (whiteFrac[y] < 0.60f) {
                runNonWhite++
            } else if (whiteFrac[y] > 0.72f && runNonWhite >= 6) {
                topY = y + 1
                break
            } else {
                runNonWhite = 0
            }
        }
        if (topY == null) {
            val s = (h * 0.10f).roundToInt()
            val e = (h * 0.24f).roundToInt()
            var bestG = 0f
            var bestY = topDefault
            for (y in s until e) {
                val g = abs(rowMean[y + 1] - rowMean[y])
                if (g > bestG) { bestG = g; bestY = y + 1 }
            }
            topY = if (bestG > 4f) bestY else topDefault
        }

        val botDefault = (h * 0.915f).roundToInt()
        var botY: Int? = null
        runNonWhite = 0
        for (y in (h * 0.76f).roundToInt() until h) {
            if (whiteFrac[y] < 0.60f) {
                runNonWhite++
            } else if (whiteFrac[y] > 0.72f && runNonWhite >= 6) {
                botY = y
                break
            } else {
                runNonWhite = 0
            }
        }
        if (botY == null) botY = botDefault

        if (botY - topY < (h * 0.35f).roundToInt()) {
            return BoxRect(0, topDefault, w, botDefault - topDefault)
        }
        return BoxRect(0, topY.coerceIn(0, h - 1), w, (botY - topY).coerceAtLeast(1))
    }

    private fun perimeterMaskRatio(
        mask: BooleanArray, sw: Int, x: Int, y: Int, w: Int, h: Int, clipT: Boolean, clipB: Boolean
    ): Float {
        val inset = max(1, min(3, min(w, h) / 12))
        val hx0 = x + (w * 0.25f).toInt()
        val hx1 = max(hx0 + 1, x + (w * 0.75f).toInt())
        val vy0 = y + (h * 0.25f).toInt()
        val vy1 = max(vy0 + 1, y + (h * 0.75f).toInt())
        var hits = 0
        var total = 0
        if (!clipT) {
            val row = (y + inset) * sw
            for (xx in hx0 until hx1) { if (mask[row + xx]) hits++; total++ }
        }
        if (!clipB) {
            val row = (y + h - 1 - inset) * sw
            for (xx in hx0 until hx1) { if (mask[row + xx]) hits++; total++ }
        }
        for (yy in vy0 until vy1) {
            val row = yy * sw
            if (mask[row + x + inset]) hits++; total++
            if (mask[row + x + w - 1 - inset]) hits++; total++
        }
        return if (total > 0) hits.toFloat() / total else 0f
    }

    private data class RingStats(val medR: Int, val medG: Int, val medB: Int, val mad: Float, val sideSteps: List<Int>) {
        fun stepsAbove(t: Int): Int = sideSteps.count { it >= t }
    }

    private fun sampleRing(
        pixels: IntArray, sw: Int, y: Int, x: Int, w: Int, h: Int, clipT: Boolean, clipB: Boolean, maxY: Int
    ): RingStats {
        val inset = max(2, min(4, min(w, h) / 10))
        val outset = 3
        val hx0 = x + (w * 0.25f).toInt()
        val hx1 = max(hx0 + 1, x + (w * 0.75f).toInt())
        val vy0 = y + (h * 0.25f).toInt()
        val vy1 = max(vy0 + 1, y + (h * 0.75f).toInt())
        val rs = ArrayList<Int>(64)
        val gs = ArrayList<Int>(64)
        val bs = ArrayList<Int>(64)
        val sideSteps = mutableListOf<Int>()

        fun addSide(inCoords: List<Pair<Int, Int>>, outCoords: List<Pair<Int, Int>>?) {
            val diffs = ArrayList<Int>(inCoords.size)
            for (i in inCoords.indices) {
                val (ix, iy) = inCoords[i]
                val ic = pixels[iy * sw + ix]
                val ir = (ic shr 16) and 0xFF; val ig = (ic shr 8) and 0xFF; val ib = ic and 0xFF
                rs.add(ir); gs.add(ig); bs.add(ib)
                if (outCoords != null) {
                    val (ox, oy) = outCoords[i]
                    val oc = pixels[oy * sw + ox]
                    val or = (oc shr 16) and 0xFF; val og = (oc shr 8) and 0xFF; val ob = oc and 0xFF
                    diffs.add(max(abs(ir - or), max(abs(ig - og), abs(ib - ob))))
                }
            }
            if (diffs.isNotEmpty()) {
                diffs.sort()
                sideSteps.add(diffs[diffs.size / 2])
            }
        }

        if (!clipT && y + inset < maxY) {
            val inC = (hx0 until hx1).map { it to (y + inset) }
            val outC = if (y - outset >= 0) (hx0 until hx1).map { it to (y - outset) } else null
            addSide(inC, outC)
        }
        if (!clipB && y + h - 1 - inset >= 0 && y + h - 1 - inset < maxY) {
            val inC = (hx0 until hx1).map { it to (y + h - 1 - inset) }
            val outC = if (y + h - 1 + outset < maxY) (hx0 until hx1).map { it to (y + h - 1 + outset) } else null
            addSide(inC, outC)
        }
        if (x + inset < sw) {
            val inC = (vy0 until vy1).filter { it in 0 until maxY }.map { (x + inset) to it }
            val outC = if (x - outset >= 0) inC.map { (x - outset) to it.second } else null
            if (inC.isNotEmpty()) addSide(inC, outC)
        }
        if (x + w - 1 - inset in 0 until sw) {
            val inC = (vy0 until vy1).filter { it in 0 until maxY }.map { (x + w - 1 - inset) to it }
            val outC = if (x + w - 1 + outset < sw) inC.map { (x + w - 1 + outset) to it.second } else null
            if (inC.isNotEmpty()) addSide(inC, outC)
        }

        if (rs.isEmpty()) return RingStats(255, 255, 255, 999f, emptyList())
        rs.sort(); gs.sort(); bs.sort()
        val mr = rs[rs.size / 2]; val mg = gs[gs.size / 2]; val mb = bs[bs.size / 2]
        val devs = IntArray(rs.size) { i -> max(abs(rs[i] - mr), max(abs(gs[i] - mg), abs(bs[i] - mb))) }
        devs.sort()
        return RingStats(mr, mg, mb, devs[devs.size / 2].toFloat(), sideSteps)
    }

    /** Locate the clean horizontal gap between a quote card's bold header ('ARTIST的回覆') and body. */
    private fun findQuoteHeaderGapRow(
        pixels: IntArray, sw: Int, x: Int, y: Int, w: Int, h: Int, bgR: Int, bgG: Int, bgB: Int
    ): Int? {
        val x0 = x + (w * 0.06f).toInt()
        val x1 = x + (w * 0.85f).toInt()
        if (x1 - x0 < 16) return null
        val yMin = (sw * 0.065f).roundToInt().coerceIn(8, h - 10)
        val yMax = (sw * 0.115f).roundToInt().coerceIn(yMin + 2, h - 6)
        val hdrStart = (sw * 0.025f).roundToInt().coerceAtLeast(3)

        fun darkFrac(ry: Int, thresh: Int): Float {
            val off = (y + ry) * sw
            var hits = 0
            for (rx in x0 until x1) {
                val c = pixels[off + rx]
                val r = (c shr 16) and 0xFF; val g = (c shr 8) and 0xFF; val b = c and 0xFF
                if (max(abs(r - bgR), max(abs(g - bgG), abs(b - bgB))) > thresh) hits++
            }
            return hits.toFloat() / (x1 - x0)
        }

        // Confirm there is a dark header line ('ARTIST的回覆') above yMin
        var hasHeaderInk = false
        for (ry in hdrStart until yMin) {
            if (darkFrac(ry, 55) >= 0.03f) { hasHeaderInk = true; break }
        }
        if (!hasHeaderInk) return null

        var bestY = (yMin + yMax) / 2
        var bestScore = Float.MAX_VALUE
        for (ry in yMin..yMax) {
            val f = darkFrac(ry, 26)
            if (f < bestScore) { bestScore = f; bestY = ry }
        }
        return if (bestScore <= 0.04f) bestY else null
    }

    private fun findReplyDividerRow(
        pixels: IntArray, sw: Int, x: Int, y: Int, w: Int, h: Int, bgR: Int, bgG: Int, bgB: Int
    ): Int? {
        val x0 = x + (w * 0.14f).toInt()
        val x1 = x + (w * 0.86f).toInt()
        if (x1 - x0 < 16) return null
        val yStart = (h * 0.22f).toInt()
        val yEnd = (h * 0.78f).toInt()
        val rowFrac = FloatArray(h)
        for (ry in yStart until yEnd) {
            val off = (y + ry) * sw
            var hits = 0
            for (rx in x0 until x1) {
                val c = pixels[off + rx]
                val r = (c shr 16) and 0xFF; val g = (c shr 8) and 0xFF; val b = c and 0xFF
                val diff = max(abs(r - bgR), max(abs(g - bgG), abs(b - bgB)))
                if (diff in 10..95) hits++
            }
            rowFrac[ry] = hits.toFloat() / (x1 - x0)
        }
        // Look for a crisp 1-3px horizontal band with >= 0.65 uniform coverage and clean margin above/below
        for (ry in (yStart + 2) until (yEnd - 2)) {
            if (rowFrac[ry] >= 0.65f && rowFrac[ry - 2] < 0.20f && rowFrac[ry + 2] < 0.20f) {
                return ry
            }
        }
        return null
    }

    private fun extractEmojiPatches(
        bitmap: Bitmap,
        body: BoxRect,
        bgR: Int,
        bgG: Int,
        bgB: Int,
        refLineH: Int,
    ): Triple<List<BoxRect>, List<IntArray>, List<Pair<Int, Int>>> {
        val bw = body.w; val bh = body.h
        val px = IntArray(bw * bh)
        bitmap.getPixels(px, 0, bw, body.x, body.y, bw, bh)
        val raw = BooleanArray(bw * bh)
        var any = false
        for (i in px.indices) {
            val c = px[i]
            val r = (c shr 16) and 0xFF; val g = (c shr 8) and 0xFF; val b = c and 0xFF
            val diff = max(abs(r - bgR), max(abs(g - bgG), abs(b - bgB)))
            if (diff > 35) {
                val mx = max(r, max(g, b))
                val mn = min(r, min(g, b))
                val sat = if (mx > 0) ((mx - mn) * 255) / mx else 0
                if (sat > 78) { raw[i] = true; any = true }
            }
        }
        if (!any) return Triple(emptyList(), emptyList(), emptyList())

        // Simple scaled dilation radius to unite multi-colored parts of one emoji
        val rad = max(1, (refLineH * 0.055f).roundToInt())
        val dil = BooleanArray(bw * bh)
        for (y in 0 until bh) {
            for (x in 0 until bw) {
                if (!raw[y * bw + x]) continue
                for (dy in -rad..rad) {
                    val ny = y + dy; if (ny !in 0 until bh) continue
                    val off = ny * bw
                    for (dx in -rad..rad) {
                        val nx = x + dx; if (nx !in 0 until bw) continue
                        dil[off + nx] = true
                    }
                }
            }
        }

        val vis = BooleanArray(bw * bh)
        val q = IntArray(bw * bh)
        val minSz = max(10, (refLineH * 0.28f).roundToInt())
        val maxSz = max(minSz + 4, (refLineH * 0.92f).roundToInt())
        val rects = mutableListOf<BoxRect>()
        for (y in 0 until bh) {
            for (x in 0 until bw) {
                val st = y * bw + x
                if (!dil[st] || vis[st]) continue
                var hIdx = 0; var tIdx = 0
                q[tIdx++] = st; vis[st] = true
                var lx = x; var rx = x; var ty = y; var by = y
                while (hIdx < tIdx) {
                    val cur = q[hIdx++]
                    val cx = cur % bw; val cy = cur / bw
                    if (cx < lx) lx = cx; if (cx > rx) rx = cx
                    if (cy < ty) ty = cy; if (cy > by) by = cy
                    if (cx + 1 < bw && dil[cur + 1] && !vis[cur + 1]) { vis[cur + 1] = true; q[tIdx++] = cur + 1 }
                    if (cx - 1 >= 0 && dil[cur - 1] && !vis[cur - 1]) { vis[cur - 1] = true; q[tIdx++] = cur - 1 }
                    if (cy + 1 < bh && dil[cur + bw] && !vis[cur + bw]) { vis[cur + bw] = true; q[tIdx++] = cur + bw }
                    if (cy - 1 >= 0 && dil[cur - bw] && !vis[cur - bw]) { vis[cur - bw] = true; q[tIdx++] = cur - bw }
                }
                val shrink = max(0, rad - 1)
                val x0 = (lx + shrink).coerceIn(0, bw - 1)
                val y0 = (ty + shrink).coerceIn(0, bh - 1)
                val x1 = (rx + 1 - shrink).coerceIn(x0 + 1, bw)
                val y1 = (by + 1 - shrink).coerceIn(y0 + 1, bh)
                val ew = x1 - x0; val eh = y1 - y0
                val aspect = ew.toFloat() / max(1, eh)
                if (ew in minSz..maxSz && eh in minSz..maxSz && aspect in 0.58f..1.65f) {
                    rects.add(BoxRect(x0, y0, ew, eh))
                }
            }
        }
        rects.sortWith(compareBy({ it.y / max(1, refLineH / 2) }, { it.x }))
        val capped = rects.take(3)
        val crops = capped.map { er ->
            val arr = IntArray(er.w * er.h)
            bitmap.getPixels(arr, 0, er.w, body.x + er.x, body.y + er.y, er.w, er.h)
            arr
        }
        return Triple(capped, crops, capped.map { it.w to it.h })
    }

    private fun computeVisualHash(pixels: IntArray, sw: Int, x: Int, y: Int, w: Int, h: Int): String {
        val gw = 16; val gh = 8
        val vals = IntArray(gw * gh)
        var sum = 0
        for (j in 0 until gh) {
            val sy = y + (j * h) / gh
            val off = sy * sw
            for (i in 0 until gw) {
                val sx = x + (i * w) / gw
                val c = pixels[off + sx]
                val lum = (((c shr 16) and 0xFF) * 77 + ((c shr 8) and 0xFF) * 150 + (c and 0xFF) * 29) shr 8
                vals[j * gw + i] = lum
                sum += lum
            }
        }
        val mean = sum / vals.size
        val sb = StringBuilder(gw * gh + 12)
        sb.append(w / 4).append('x').append(h / 4).append(':')
        for (v in vals) sb.append(if (v > mean) '1' else '0')
        return GlossaryEngine.sha1Hex(sb.toString()).take(16)
    }

    private fun isBlank(pixels: IntArray): Boolean {
        var maxV = 0
        var i = 0
        while (i < pixels.size) {
            val c = pixels[i]
            val r = (c shr 16) and 0xFF; val g = (c shr 8) and 0xFF; val b = c and 0xFF
            val m = max(r, max(g, b))
            if (m > maxV) { maxV = m; if (maxV > 8) return false }
            i += 7
        }
        return true
    }

    private fun histogramMedian(hist: IntArray, total: Int): Int {
        val half = total / 2
        var acc = 0
        for (i in hist.indices) {
            acc += hist[i]
            if (acc >= half) return i
        }
        return 128
    }

    private fun iou(a: BoxRect, b: BoxRect): Float {
        val inter = a.intersectionArea(b)
        if (inter <= 0) return 0f
        return inter.toFloat() / max(1, a.area + b.area - inter)
    }
}

data class DiffStats(val meanDiff: Float, val changedFrac: Float, val scrollDy: Int = 0)

/**
 * Monitors pixel changes strictly OUTSIDE currently masked overlay rectangles (and outside
 * status/header/input bars) so Auto mode stays completely still when nothing moves.
 * Also estimates vertical scroll shift (`scrollDy > 0` = content moved down = user scrolled UP
 * into older messages; `scrollDy < 0` = content moved up = user scrolled DOWN into newer messages).
 */
class UnmaskedDiffTracker(private val gw: Int = 90, private val gh: Int = 160) {
    private var prev: ByteArray? = null
    private var prevFineEdge: FloatArray? = null
    private var prevFineLuma: FloatArray? = null
    private var prevFineH: Int = 0

    fun reset() {
        prev = null
        prevFineEdge = null
        prevFineLuma = null
        prevFineH = 0
    }

    fun update(
        bitmap: Bitmap,
        maskedRects: List<BoxRect>,
        origW: Int,
        origH: Int,
        updateBaseline: Boolean = true,
    ): DiffStats {
        val small = Bitmap.createScaledBitmap(bitmap, gw, gh, false)
        val px = IntArray(gw * gh)
        small.getPixels(px, 0, gw, 0, 0, gw, gh)
        if (small !== bitmap) small.recycle()

        val cur = ByteArray(gw * gh)
        for (i in px.indices) {
            val c = px[i]
            val lum = (((c shr 16) and 0xFF) * 77 + ((c shr 8) and 0xFF) * 150 + (c and 0xFF) * 29) shr 8
            cur[i] = lum.toByte()
        }

        // High-res 1D vertical projection (stride 2 in Y, 36 cols in X) for exact capture-px scroll tracking (<0.6ms)
        val bw = bitmap.width
        val bh = bitmap.height
        val fineStepY = 2
        val fineH = max(1, bh / fineStepY)
        val curFineEdge = FloatArray(fineH)
        val curFineLuma = FloatArray(fineH)
        if (bw >= 40 && bh >= 80) {
            val cols = 36
            val xStart = (bw * 0.08f).toInt()
            val xEnd = (bw * 0.92f).toInt().coerceAtLeast(xStart + cols)
            val xStep = max(1, (xEnd - xStart) / cols)
            val rowBuf = IntArray(bw)
            for (fy in 0 until fineH) {
                val y = fy * fineStepY
                bitmap.getPixels(rowBuf, 0, bw, 0, y, bw, 1)
                var prevLum = -1
                var edgeSum = 0
                var lumSum = 0
                var samples = 0
                var x = xStart
                while (x < xEnd) {
                    val c = rowBuf[x]
                    val lum = (((c shr 16) and 0xFF) * 77 + ((c shr 8) and 0xFF) * 150 + (c and 0xFF) * 29) shr 8
                    if (prevLum >= 0) edgeSum += abs(lum - prevLum)
                    prevLum = lum
                    lumSum += lum
                    samples++
                    x += xStep
                }
                if (samples > 1) {
                    curFineEdge[fy] = edgeSum.toFloat() / (samples - 1)
                    curFineLuma[fy] = lumSum.toFloat() / samples
                }
            }
        }

        val old = prev
        val oldFineEdge = prevFineEdge
        val oldFineLuma = prevFineLuma
        val oldFineH = prevFineH
        if (old == null || origW <= 0 || origH <= 0) {
            prev = cur
            prevFineEdge = curFineEdge
            prevFineLuma = curFineLuma
            prevFineH = fineH
            return DiffStats(0f, 0f, 0)
        }
        if (updateBaseline) {
            prev = cur
            prevFineEdge = curFineEdge
            prevFineLuma = curFineLuma
            prevFineH = fineH
        }

        val sx = gw.toFloat() / origW
        val sy = gh.toFloat() / origH
        val scaledMasks = maskedRects.map {
            BoxRect.fromLtrb(
                (it.left * sx).toInt() - 3,
                (it.top * sy).toInt() - 3,
                (it.right * sx).toInt() + 3,
                (it.bottom * sy).toInt() + 3,
            )
        }

        // Ignore top 14% (status bar clock + app header) and bottom 10% (input bar cursor + nav bar)
        val y0 = (gh * 0.14f).toInt()
        val y1 = (gh * 0.90f).toInt()
        var diffSum = 0L
        var changed = 0
        var count = 0
        for (y in y0 until y1) {
            val off = y * gw
            for (x in 0 until gw) {
                var masked = false
                for (m in scaledMasks) {
                    if (x in m.left until m.right && y in m.top until m.bottom) {
                        masked = true; break
                    }
                }
                if (!masked) {
                    val d = abs((cur[off + x].toInt() and 0xFF) - (old[off + x].toInt() and 0xFF))
                    diffSum += d
                    if (d >= 18) changed++
                    count++
                }
            }
        }
        return if (count > 50) {
            val meanD = diffSum.toFloat() / count
            val chFrac = changed.toFloat() / count
            val dyCapturePx = if (chFrac >= 0.015f && oldFineEdge != null && oldFineLuma != null && oldFineH == fineH) {
                val fy0 = (fineH * 0.14f).toInt()
                val fy1 = (fineH * 0.90f).toInt()
                val fineShift = estimateVerticalShiftFine(oldFineEdge, oldFineLuma, curFineEdge, curFineLuma, fy0, fy1)
                (fineShift * fineStepY * (origH.toFloat() / max(1, bh))).toInt()
            } else {
                0
            }
            DiffStats(meanD, chFrac, dyCapturePx)
        } else {
            DiffStats(0f, 0f, 0)
        }
    }

    /**
     * Coarse-to-fine 1D SAD cross-correlation on combined edge + luma row profiles.
     * Positive shift means content moved DOWN (scrolling UP to older messages).
     */
    private fun estimateVerticalShiftFine(
        prevEdge: FloatArray,
        prevLuma: FloatArray,
        curEdge: FloatArray,
        curLuma: FloatArray,
        y0: Int,
        y1: Int,
    ): Int {
        val span = y1 - y0
        if (span < 40) return 0
        val maxShift = (span * 0.42f).toInt().coerceAtLeast(24)

        fun scoreAt(dy: Int): Float {
            var sum = 0f
            var n = 0
            for (y in y0 until y1) {
                val cy = y + dy
                if (cy in y0 until y1) {
                    sum += abs(prevEdge[y] - curEdge[cy]) * 1.4f + abs(prevLuma[y] - curLuma[cy]) * 0.5f
                    n++
                }
            }
            return if (n < span / 3) Float.MAX_VALUE else sum / n
        }

        val zeroErr = scoreAt(0)
        if (zeroErr <= 0.25f) return 0

        // Coarse pass (step 4)
        var bestCoarse = 0
        var bestCoarseErr = zeroErr
        var dy = -maxShift
        while (dy <= maxShift) {
            val err = scoreAt(dy)
            if (err < bestCoarseErr) {
                bestCoarseErr = err
                bestCoarse = dy
            }
            dy += 4
        }

        // Fine pass around bestCoarse (step 1)
        var bestShift = bestCoarse
        var bestErr = bestCoarseErr
        val lo = max(-maxShift, bestCoarse - 4)
        val hi = min(maxShift, bestCoarse + 4)
        for (fdy in lo..hi) {
            val err = scoreAt(fdy)
            if (err < bestErr) {
                bestErr = err
                bestShift = fdy
            }
        }
        return if (abs(bestShift) >= 1 && bestErr < zeroErr * 0.78f) bestShift else 0
    }
}
