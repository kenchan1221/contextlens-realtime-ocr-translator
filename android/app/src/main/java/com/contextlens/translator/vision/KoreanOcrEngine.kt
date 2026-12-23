package com.contextlens.translator.vision

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import com.contextlens.translator.data.BoxRect
import com.contextlens.translator.data.BubbleAlignment
import com.contextlens.translator.data.DetectedBubble
import com.contextlens.translator.data.DiagnosticLog
import com.contextlens.translator.nlp.OcrLineCleaner
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import com.google.mlkit.vision.text.korean.KoreanTextRecognizerOptions
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

data class OcrBubbleResult(
    val bodyText: String,
    val replyToText: String = "",
    val quoteHeaderText: String = "",
    val sentTimeMin: Int? = null,
)

data class BatchOcrOutput(
    val bubbles: List<OcrBubbleResult>,
    val dateDividers: List<Pair<Int, String>>, // (centerY, "YYYY-MM-DD")
)

/**
 * On-device offline Korean OCR via Google ML Kit (bundled model; zero images leave the phone).
 * Masks rounded bubble corners and inline emojis before recognition, stretches contrast on
 * muted gray quote cards, and caches results in RAM keyed by visual hash.
 */
class KoreanOcrEngine(private val cacheMax: Int = 300) {

    private val recognizer by lazy {
        TextRecognition.getClient(KoreanTextRecognizerOptions.Builder().build())
    }

    @Volatile
    private var chineseInitialized = false

    // Lazy-loaded only when the user taps the pill to translate their own reply draft (Chinese + Latin)
    private val chineseRecognizer by lazy {
        chineseInitialized = true
        TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
    }

    private val cacheLock = Any()
    private val cache = object : LinkedHashMap<String, OcrBubbleResult>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, OcrBubbleResult>?): Boolean =
            size > cacheMax
    }
    private val headerCache = object : LinkedHashMap<String, String>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?): Boolean =
            size > 24
    }

    fun clearCache() {
        synchronized(cacheLock) {
            cache.clear()
            headerCache.clear()
        }
    }

    /**
     * Reads the centered chatroom header title with visual-hash caching (0ms while scrolling
     * inside the same room; runs offline Korean/Latin OCR only when the header pixels change).
     */
    suspend fun readHeaderTitle(frame: Bitmap, chatRoiTop: Int): String {
        val detected = BubbleDetector.detectHeaderTitleRect(frame, chatRoiTop) ?: return ""
        val (rect, hash, isDark) = detected
        val cacheKey = "$hash:${if (isDark) 'd' else 'l'}"
        synchronized(cacheLock) { headerCache[cacheKey] }?.let { return it }

        val prepared = prepareRegionBitmap(
            frame = frame,
            region = rect,
            bgColor = if (isDark) Color.rgb(20, 20, 24) else Color.WHITE,
            cornerRadius = 0f,
            maskTopCorners = false,
            maskBottomCorners = false,
            emojiRects = emptyList(),
            boostContrast = true,
        ) ?: return ""
        val raw = try {
            runRecognizerJoined(prepared)
        } finally {
            prepared.recycle()
        }
        synchronized(cacheLock) { headerCache[cacheKey] = raw }
        return raw
    }

    fun close() {
        runCatching { recognizer.close() }
        if (chineseInitialized) {
            runCatching { chineseRecognizer.close() }
        }
    }

    /**
     * Batch-OCR all uncached bubbles by stitching their cleaned/padded crops into one vertical
     * white-background sprite strip (chunked at 3600px height) so ML Kit runs 1–2 times instead
     * of 10–15 times sequentially. Falls back to single-crop OCR if any slot returns empty.
     */
    suspend fun readBubbles(
        frame: Bitmap,
        bubbles: List<DetectedBubble>,
        pairedQuoteIndices: Set<Int> = emptySet(),
    ): List<OcrBubbleResult> = readScreenBatch(frame, bubbles, pairedQuoteIndices, emptyList()).bubbles

    /**
     * Batch-OCR all uncached bubbles plus each bubble's side `HH:mm` timestamp and centered date
     * divider pills inside the SAME vertical sprite strip (zero extra ML Kit calls).
     */
    suspend fun readScreenBatch(
        frame: Bitmap,
        bubbles: List<DetectedBubble>,
        pairedQuoteIndices: Set<Int> = emptySet(),
        dateDividerRects: List<BoxRect> = emptyList(),
    ): BatchOcrOutput {
        if (bubbles.isEmpty() && dateDividerRects.isEmpty()) return BatchOcrOutput(emptyList(), emptyList())
        val results = arrayOfNulls<OcrBubbleResult>(bubbles.size)

        data class CropTask(
            val itemIdx: Int,
            val slotKind: Int, // 0=body, 1=quoteHeader, 2=inlineReply, 3=timestamp, 4=dateDivider
            val bitmap: Bitmap,
        )

        val tasks = mutableListOf<CropTask>()
        val cacheKeys = arrayOfNulls<String>(bubbles.size)
        for (i in bubbles.indices) {
            val b = bubbles[i]
            // The visual hash covers the bubble, not the clock outside it. Identical
            // reactions can have completely different clocks, even on the same screen.
            if (!b.isQuoteCard && b.alignment == BubbleAlignment.LEFT && !b.clippedBottom) {
                prepareTimestampBitmap(frame, b.bbox)?.let { tasks.add(CropTask(i, 3, it)) }
            }
            val key = if (b.visualHash.isNotEmpty()) "${b.visualHash}:${if (b.isQuoteCard) 'q' else 'b'}" else ""
            cacheKeys[i] = key
            if (key.isNotEmpty()) {
                val cached = synchronized(cacheLock) { cache[key] }
                if (cached != null) {
                    results[i] = cached
                    continue
                }
            }
            prepareRegionBitmap(
                frame = frame,
                region = b.bodyRect,
                bgColor = b.bgColor,
                cornerRadius = b.cornerRadius,
                maskTopCorners = !b.clippedTop && b.quoteRect == null,
                maskBottomCorners = !b.clippedBottom,
                emojiRects = b.emojiRectsInBubble,
                boostContrast = b.isQuoteCard,
            )?.let { tasks.add(CropTask(i, 0, it)) }

            val quote = b.quoteRect
            if (b.isQuoteCard && quote != null && quote.h >= 12 && i !in pairedQuoteIndices) {
                prepareRegionBitmap(
                    frame = frame,
                    region = quote,
                    bgColor = b.bgColor,
                    cornerRadius = b.cornerRadius,
                    maskTopCorners = !b.clippedTop,
                    maskBottomCorners = false,
                    emojiRects = emptyList(),
                    boostContrast = true,
                )?.let { tasks.add(CropTask(i, 1, it)) }
            } else if (!b.isQuoteCard && quote != null && quote.h >= 16) {
                prepareRegionBitmap(
                    frame = frame,
                    region = quote,
                    bgColor = b.bgColor,
                    cornerRadius = b.cornerRadius,
                    maskTopCorners = !b.clippedTop,
                    maskBottomCorners = false,
                    emojiRects = emptyList(),
                    boostContrast = true,
                )?.let { tasks.add(CropTask(i, 2, it)) }
            }
        }

        // Also stitch centered date-divider candidates (cap at 5 per screen)
        val cappedDividers = dateDividerRects.take(5)
        for (di in cappedDividers.indices) {
            prepareContrastStripBitmap(frame, cappedDividers[di], targetH = 112f)?.let {
                tasks.add(CropTask(di, 4, it))
            }
        }

        val rawOut = Array(tasks.size) { "" }
        try {
            // Chunk into vertical strips <= 3600px tall
            val gap = 28
            val maxStripH = 3600
            var cursor = 0
            while (cursor < tasks.size) {
                var end = cursor
                var stripH = gap
                var maxW = 0
                while (end < tasks.size) {
                    val bmp = tasks[end].bitmap
                    val nextH = stripH + bmp.height + gap
                    if (end > cursor && nextH > maxStripH) break
                    stripH = nextH
                    maxW = max(maxW, bmp.width)
                    end++
                }
                val chunkSize = end - cursor
                if (chunkSize == 1) {
                    val rawSingle = runRecognizerJoined(tasks[cursor].bitmap)
                    rawOut[cursor] = if (tasks[cursor].slotKind == 0 || tasks[cursor].slotKind == 2) {
                        OcrLineCleaner.cleanJoinedText(rawSingle)
                    } else {
                        rawSingle
                    }
                } else {
                    val stripW = maxW + 32
                    val strip = Bitmap.createBitmap(stripW, stripH, Bitmap.Config.ARGB_8888)
                    val sc = Canvas(strip)
                    sc.drawColor(Color.WHITE)
                    val bands = IntArray(chunkSize * 2)
                    var y = gap
                    for (k in 0 until chunkSize) {
                        val bmp = tasks[cursor + k].bitmap
                        sc.drawBitmap(bmp, 16f, y.toFloat(), null)
                        bands[k * 2] = y
                        bands[k * 2 + 1] = y + bmp.height
                        y += bmp.height + gap
                    }
                    val lines = runRecognizerLines(strip)
                    strip.recycle()

                    val perSlot = Array(chunkSize) { mutableListOf<Triple<Int, Int, String>>() }
                    for ((cy, lx, txt) in lines) {
                        for (k in 0 until chunkSize) {
                            if (cy in (bands[k * 2] - 10)..(bands[k * 2 + 1] + 10)) {
                                perSlot[k].add(Triple(cy, lx, txt))
                                break
                            }
                        }
                    }
                    for (k in 0 until chunkSize) {
                        val kind = tasks[cursor + k].slotKind
                        val orderedLines = perSlot[k]
                            .sortedWith(compareBy({ it.first }, { it.second }))
                            .map { it.third }
                        val cleaned = if (kind == 0 || kind == 2) {
                            OcrLineCleaner.cleanBubbleLines(orderedLines)
                        } else {
                            MULTI_SPACE_RE.replace(orderedLines.joinToString(" "), " ").trim()
                        }
                        val task = tasks[cursor + k]
                        val retryReaction = kind == 0 && bubbles[task.itemIdx].isCompactBody() &&
                            !containsHangul(cleaned) && !isVoiceNoteText(cleaned)
                        rawOut[cursor + k] = if (kind == 0 && (orderedLines.isEmpty() || retryReaction)) {
                            val isolated = OcrLineCleaner.cleanJoinedText(runRecognizerJoined(task.bitmap))
                            if (orderedLines.isEmpty() || REACTION_RE.matches(isolated)) isolated else cleaned
                        } else {
                            cleaned
                        }
                    }
                }
                cursor = end
            }
        } finally {
            for (t in tasks) t.bitmap.recycle()
        }

        val bodies = hashMapOf<Int, String>()
        val headers = hashMapOf<Int, String>()
        val replies = hashMapOf<Int, String>()
        val timestamps = hashMapOf<Int, Int?>()
        val dividerTexts = hashMapOf<Int, String>()
        for (k in tasks.indices) {
            val t = tasks[k]
            when (t.slotKind) {
                0 -> bodies[t.itemIdx] = rawOut[k]
                1 -> headers[t.itemIdx] = rawOut[k]
                2 -> replies[t.itemIdx] = rawOut[k]
                3 -> timestamps[t.itemIdx] = parseTimestampMinutes(rawOut[k])
                4 -> dividerTexts[t.itemIdx] = rawOut[k]
            }
        }

        for (i in bubbles.indices) {
            val b = bubbles[i]
            val cached = results[i]
            val content = cached ?: if (b.isQuoteCard) {
                val hdr = if (i in pairedQuoteIndices && b.quoteRect != null) {
                    "ARTIST的回覆"
                } else {
                    normalizeQuoteHeader(headers[i].orEmpty())
                }
                OcrBubbleResult(
                    bodyText = stripReplyHeader(bodies[i].orEmpty()),
                    replyToText = "",
                    quoteHeaderText = hdr,
                    sentTimeMin = null,
                )
            } else {
                OcrBubbleResult(
                    bodyText = bodies[i].orEmpty(),
                    replyToText = stripReplyHeader(replies[i].orEmpty()),
                    quoteHeaderText = "",
                )
            }
            results[i] = content.copy(sentTimeMin = timestamps[i])
            val key = cacheKeys[i].orEmpty()
            if (cached == null && key.isNotEmpty() && content.bodyText.isNotBlank() &&
                (!b.isCompactBody() || containsHangul(content.bodyText))
            ) {
                synchronized(cacheLock) { cache[key] = content }
            }
        }
        val parsedDividers = mutableListOf<Pair<Int, String>>()
        for (di in cappedDividers.indices) {
            val koRaw = dividerTexts[di].orEmpty()
            var zhRaw = ""
            var dStr = parseDateDivider(koRaw)
            // Fallback to bundled offline Chinese recognizer for `YYYY年M月D日` / `今天` / `昨天`
            if (dStr == null) {
                val retryBmp = prepareContrastStripBitmap(frame, cappedDividers[di], targetH = 112f)
                if (retryBmp != null) {
                    zhRaw = try {
                        runRecognizerJoined(retryBmp, chineseRecognizer)
                    } finally {
                        retryBmp.recycle()
                    }
                    dStr = parseDateDivider(zhRaw)
                }
            }
            val r = cappedDividers[di]
            val cy = (r.top + r.bottom) / 2
            if (koRaw.isNotBlank() || zhRaw.isNotBlank()) {
                DiagnosticLog.log("DATE_OCR", "y=$cy ko='$koRaw' zh='$zhRaw' -> ${dStr ?: "REJECTED"}")
            }
            if (dStr != null) {
                parsedDividers.add(cy to dStr)
            }
        }
        return BatchOcrOutput(results.map { it ?: OcrBubbleResult("") }, parsedDividers)
    }

    private fun DetectedBubble.isCompactBody(): Boolean =
        !isQuoteCard && !clippedTop && !clippedBottom && bodyRect.w <= bodyRect.h * 2

    private fun prepareTimestampBitmap(frame: Bitmap, bubbleRect: BoxRect): Bitmap? {
        val x0 = bubbleRect.right + max(4, (frame.width * 0.008f).toInt())
        val x1 = min(frame.width, bubbleRect.right + (frame.width * 0.165f).toInt())
        val y0 = max(0, bubbleRect.bottom - (frame.width * 0.044f).toInt())
        val y1 = min(frame.height, bubbleRect.bottom + (frame.width * 0.016f).toInt())
        if (x1 - x0 < 18 || y1 - y0 < 10) return null
        return prepareContrastStripBitmap(frame, BoxRect.fromLtrb(x0, y0, x1, y1), targetH = 66f, sparse = true)
    }

    private fun prepareContrastStripBitmap(frame: Bitmap, region: BoxRect, targetH: Float, sparse: Boolean = false): Bitmap? {
        val x0 = region.left.coerceIn(0, frame.width - 1)
        val y0 = region.top.coerceIn(0, frame.height - 1)
        val w = region.w.coerceIn(1, frame.width - x0)
        val h = region.h.coerceIn(1, frame.height - y0)
        if (w < 12 || h < 8) return null

        val crop = Bitmap.createBitmap(frame, x0, y0, w, h)
        val px = IntArray(w * h)
        crop.getPixels(px, 0, w, 0, 0, w, h)
        crop.recycle()

        val hist = IntArray(256)
        val lums = IntArray(px.size)
        for (i in px.indices) {
            val c = px[i]
            val l = (((c shr 16) and 0xFF) * 77 + ((c shr 8) and 0xFF) * 150 + (c and 0xFF) * 29) shr 8
            lums[i] = l
            hist[l]++
        }
        fun pct(p: Float): Int {
            val t = (px.size * p).toInt().coerceIn(0, px.size - 1)
            var a = 0
            for (i in 0..255) { a += hist[i]; if (a > t) return i }
            return 255
        }
        val med = pct(0.50f)
        // Thin HH:mm strokes often cover less than 8% of the side crop.
        val low = pct(if (sparse) 0.03f else 0.10f)
        val high = pct(if (sparse) 0.97f else 0.92f)
        if (high - low < 16) return null // flat/blank patch, skip OCR

        val darkSpread = med - low
        val lightSpread = high - med
        val invert = if (abs(lightSpread - darkSpread) >= 12) {
            lightSpread > darkSpread
        } else {
            med < 128
        }
        val span = (high - low).toFloat()
        for (i in px.indices) {
            val norm = (((lums[i] - low) / span) * 255f).roundToInt().coerceIn(0, 255)
            val v = if (invert) 255 - norm else norm
            px[i] = Color.rgb(v, v, v)
        }
        val stretched = Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888)
        val scale = (targetH / h).coerceIn(1f, 3.0f)
        val pad = 12
        val pw = (w * scale).roundToInt() + pad * 2
        val ph = (h * scale).roundToInt() + pad * 2
        val out = Bitmap.createBitmap(pw, ph, Bitmap.Config.ARGB_8888)
        Canvas(out).apply {
            drawColor(Color.WHITE)
            drawBitmap(stretched, null, RectF(pad.toFloat(), pad.toFloat(), (pw - pad).toFloat(), (ph - pad).toFloat()), null)
        }
        stretched.recycle()
        return out
    }

    suspend fun readBubble(frame: Bitmap, bubble: DetectedBubble): OcrBubbleResult =
        readBubbles(frame, listOf(bubble)).first()

    /**
     * Reads the user's typed Chinese/English reply draft from the detected input bar region.
     * Inverts dark input bars, strips the outer pill rim and thin colored blinking caret (`|`),
     * upscales short single-line boxes, and uses the lazy-loaded offline Chinese ML Kit model.
     */
    suspend fun readInputDraft(frame: Bitmap, inputBarRect: BoxRect): String {
        val x0 = inputBarRect.left.coerceIn(0, frame.width - 1)
        val y0 = inputBarRect.top.coerceIn(0, frame.height - 1)
        val w = inputBarRect.w.coerceIn(1, frame.width - x0)
        val h = inputBarRect.h.coerceIn(1, frame.height - y0)
        if (w < 16 || h < 12) return ""

        val crop = Bitmap.createBitmap(frame, x0, y0, w, h)
        val px = IntArray(w * h)
        crop.getPixels(px, 0, w, 0, 0, w, h)
        crop.recycle()

        // Estimate background color using median luminance along the crop's interior perimeter
        val lums = IntArray(256)
        var cnt = 0
        for (x in 0 until w) {
            for (y in intArrayOf(min(h - 1, 6), max(0, h - 7))) {
                val c = px[y * w + x]
                val l = (((c shr 16) and 0xFF) * 77 + ((c shr 8) and 0xFF) * 150 + (c and 0xFF) * 29) shr 8
                lums[l]++; cnt++
            }
        }
        var acc = 0
        var medLum = 245
        for (i in 0..255) { acc += lums[i]; if (acc >= cnt / 2) { medLum = i; break } }
        val isDark = medLum < 128
        val bgRgb = if (isDark) Color.rgb(medLum, medLum, medLum) else Color.WHITE

        // Erase thin tall colorful blinking carets (e.g., bubble's cyan/blue '|') so ML Kit doesn't emit 'I'/'|'
        val minCaretH = max(10, (h * 0.28f).roundToInt())
        val caretCols = BooleanArray(w)
        for (x in 0 until w) {
            var run = 0
            var maxRun = 0
            for (y in 0 until h) {
                val c = px[y * w + x]
                val r = (c shr 16) and 0xFF; val g = (c shr 8) and 0xFF; val b = c and 0xFF
                val mx = max(r, max(g, b)); val mn = min(r, min(g, b))
                val sat = if (mx > 0) ((mx - mn) * 255) / mx else 0
                if (sat > 85 && (mx - mn) > 35) {
                    run++
                    if (run > maxRun) maxRun = run
                } else {
                    run = 0
                }
            }
            if (maxRun >= minCaretH) caretCols[x] = true
        }
        var cx = 0
        while (cx < w) {
            if (caretCols[cx]) {
                val start = cx
                while (cx < w && caretCols[cx]) cx++
                // Only erase narrow 1..5px vertical bars (never wide colorful emoji/stickers)
                if (cx - start <= 5) {
                    val xL = max(0, start - 1)
                    val xR = min(w, cx + 1)
                    for (y in 0 until h) {
                        val off = y * w
                        for (xx in xL until xR) px[off + xx] = bgRgb
                    }
                }
            } else {
                cx++
            }
        }

        val cleaned = Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888)
        val work = if (isDark) invertBitmap(cleaned) else stretchToWhiteBg(cleaned, bgLuma = medLum.toFloat().coerceAtLeast(200f))
        cleaned.recycle()

        val wc = Canvas(work)
        val fillPaint = Paint().apply { color = Color.WHITE; style = Paint.Style.FILL }
        val rim = max(3f, min(8f, h * 0.12f))
        wc.drawRect(0f, 0f, w.toFloat(), rim, fillPaint)
        wc.drawRect(0f, h - rim, w.toFloat(), h.toFloat(), fillPaint)
        wc.drawRect(0f, 0f, rim, h.toFloat(), fillPaint)
        wc.drawRect(w - rim, 0f, w.toFloat(), h.toFloat(), fillPaint)

        val scale = if (h < 100) (120f / h).coerceAtMost(2.5f) else 1f
        val pad = 18
        val pw = (w * scale).roundToInt() + pad * 2
        val ph = (h * scale).roundToInt() + pad * 2
        val padded = Bitmap.createBitmap(pw, ph, Bitmap.Config.ARGB_8888)
        Canvas(padded).apply {
            drawColor(Color.WHITE)
            drawBitmap(work, null, RectF(pad.toFloat(), pad.toFloat(), (pw - pad).toFloat(), (ph - pad).toFloat()), null)
        }
        work.recycle()

        val rawLines = try {
            runRecognizerLines(padded, chineseRecognizer)
        } finally {
            padded.recycle()
        }
        val joined = rawLines
            .sortedWith(compareBy({ it.first }, { it.second }))
            .joinToString(" ") { it.third }
        val normalized = MULTI_SPACE_RE.replace(joined, " ")
            .trim()
            .trim('|', '｜')
            .trim()
        // Drop stray single-char placeholder/cursor artifact or known empty input-box hints
        if (normalized.isEmpty()) return ""
        if (INPUT_PLACEHOLDER_RE.matches(normalized)) return ""
        return normalized
    }

    private fun prepareRegionBitmap(
        frame: Bitmap,
        region: BoxRect,
        bgColor: Int,
        cornerRadius: Float,
        maskTopCorners: Boolean,
        maskBottomCorners: Boolean,
        emojiRects: List<BoxRect>,
        boostContrast: Boolean = false,
    ): Bitmap? {
        val x0 = region.left.coerceIn(0, frame.width - 1)
        val y0 = region.top.coerceIn(0, frame.height - 1)
        val w = region.w.coerceIn(1, frame.width - x0)
        val h = region.h.coerceIn(1, frame.height - y0)
        if (w < 8 || h < 8) return null

        val luma = 0.299f * Color.red(bgColor) + 0.587f * Color.green(bgColor) + 0.114f * Color.blue(bgColor)
        val invert = luma < 128f
        val shouldStretch = boostContrast && !invert && luma < 238f
        val fillColor = when {
            invert -> Color.rgb(255 - Color.red(bgColor), 255 - Color.green(bgColor), 255 - Color.blue(bgColor))
            shouldStretch -> Color.WHITE
            else -> bgColor
        }

        val pad = max(14, (min(w, h) * 0.25f).roundToInt())
        val crop = Bitmap.createBitmap(frame, x0, y0, w, h)
        val work = when {
            invert -> invertBitmap(crop)
            shouldStretch -> stretchToWhiteBg(crop, bgLuma = luma)
            else -> crop.copy(Bitmap.Config.ARGB_8888, true)
        }
        crop.recycle()

        // Mask out antialiased outer rim, rounded corner triangles, and inline emojis
        val wc = Canvas(work)
        val paint = Paint().apply { color = fillColor; style = Paint.Style.FILL }
        val rim = 3f
        wc.drawRect(0f, 0f, w.toFloat(), rim, paint)
        wc.drawRect(0f, h - rim, w.toFloat(), h.toFloat(), paint)
        wc.drawRect(0f, 0f, rim, h.toFloat(), paint)
        wc.drawRect(w - rim, 0f, w.toFloat(), h.toFloat(), paint)

        val cr = min(cornerRadius, min(w, h) * 0.45f)
        if (maskTopCorners && cr > 4f) {
            maskCornerTriangle(wc, 0f, 0f, cr * 0.55f, true, true, paint)
            maskCornerTriangle(wc, w.toFloat(), 0f, cr * 0.55f, false, true, paint)
        }
        if (maskBottomCorners && cr > 4f) {
            maskCornerTriangle(wc, 0f, h.toFloat(), cr * 0.55f, true, false, paint)
            maskCornerTriangle(wc, w.toFloat(), h.toFloat(), cr * 0.55f, false, false, paint)
        }
        for (er in emojiRects) {
            val ep = max(3, (max(er.w, er.h) * 0.14f).roundToInt())
            wc.drawRect(
                RectF((er.left - ep).toFloat(), (er.top - ep).toFloat(), (er.right + ep).toFloat(), (er.bottom + ep).toFloat()),
                paint,
            )
        }

        // Upscale tiny short bubbles so ML Kit reads crisp Hangul jamo
        val scale = when {
            w <= 2 * h && h < 144 -> (144f / h).coerceAtMost(3f)
            h < 76 -> (84f / h).coerceAtMost(2.2f)
            else -> 1f
        }
        val paddedW = (w * scale).roundToInt() + pad * 2
        val paddedH = (h * scale).roundToInt() + pad * 2
        val padded = Bitmap.createBitmap(paddedW, paddedH, Bitmap.Config.ARGB_8888)
        val pc = Canvas(padded)
        pc.drawColor(fillColor)
        pc.drawBitmap(work, null, RectF(pad.toFloat(), pad.toFloat(), (paddedW - pad).toFloat(), (paddedH - pad).toFloat()), null)
        work.recycle()
        return padded
    }

    private suspend fun runRecognizerLines(
        bitmap: Bitmap,
        client: TextRecognizer = recognizer,
    ): List<Triple<Int, Int, String>> {
        val input = InputImage.fromBitmap(bitmap, 0)
        return suspendCancellableCoroutine { cont ->
            client.process(input)
                .addOnSuccessListener { visionText ->
                    val lines = visionText.textBlocks
                        .flatMap { it.lines }
                        .mapNotNull { line ->
                            val t = line.text.trim()
                            if (t.isEmpty()) null
                            else Triple(line.boundingBox?.centerY() ?: 0, line.boundingBox?.left ?: 0, t)
                        }
                    if (cont.isActive) cont.resume(lines)
                }
                .addOnFailureListener {
                    if (cont.isActive) cont.resume(emptyList())
                }
        }
    }

    private suspend fun runRecognizerJoined(
        bitmap: Bitmap,
        client: TextRecognizer = recognizer,
    ): String {
        val lines = runRecognizerLines(bitmap, client)
            .sortedWith(compareBy({ it.first }, { it.second }))
            .map { it.third }
        return MULTI_SPACE_RE.replace(lines.joinToString(" "), " ").trim()
    }

    private fun maskCornerTriangle(c: Canvas, cx: Float, cy: Float, r: Float, left: Boolean, top: Boolean, p: Paint) {
        val x0 = if (left) cx else cx - r
        val x1 = if (left) cx + r else cx
        val y0 = if (top) cy else cy - r
        val y1 = if (top) cy + r else cy
        c.drawRect(x0, y0, x1, y1, p)
    }

    /** Linearly stretch muted gray-on-gray quote text to crisp dark-on-white for ML Kit. */
    private fun stretchToWhiteBg(src: Bitmap, bgLuma: Float): Bitmap {
        val w = src.width; val h = src.height
        val px = IntArray(w * h)
        src.getPixels(px, 0, w, 0, 0, w, h)
        val hi = (bgLuma - 6f).coerceIn(140f, 245f)
        val lo = (hi - 115f).coerceIn(20f, hi - 35f)
        val span = max(1f, hi - lo)
        for (i in px.indices) {
            val c = px[i]
            val lum = 0.299f * Color.red(c) + 0.587f * Color.green(c) + 0.114f * Color.blue(c)
            val v = (((lum - lo) / span) * 255f).roundToInt().coerceIn(0, 255)
            px[i] = Color.rgb(v, v, v)
        }
        return Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888).copy(Bitmap.Config.ARGB_8888, true)
    }

    private fun invertBitmap(src: Bitmap): Bitmap {
        val w = src.width; val h = src.height
        val px = IntArray(w * h)
        src.getPixels(px, 0, w, 0, 0, w, h)
        for (i in px.indices) {
            val c = px[i]
            px[i] = Color.rgb(255 - Color.red(c), 255 - Color.green(c), 255 - Color.blue(c))
        }
        return Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888).copy(Bitmap.Config.ARGB_8888, true)
    }

    companion object {
        private val HANGUL_RE = Regex("[\uAC00-\uD7A3\u3130-\u318F\u1100-\u11FF]")
        private val REACTION_RE = Regex("(?:[ㅋㅎㅠㅜ]\\s*){2,}")
        private val VOICE_NOTE_RE = Regex("^[\\W_▷▶►▸▻•·|｜Il\\s]*\\d{1,2}\\s*[:;.]\\s*\\d{2}[\\W_\\s]*$")
        private val MULTI_SPACE_RE = Regex("\\s+")
        private val REPLY_HEADER_RE = Regex(
            "^(?:ARTIST(?:\\s*의\\s*답장|的回覆|的回复|[^\\uAC00-\\uD7A3\\u3130-\\u318F\\n]{0,6})?|Reply(?:\\s+from\\s+ARTIST)?|Replied to[^:\\n]*:?|답장)\\s*",
            RegexOption.IGNORE_CASE,
        )
        private val QUOTE_HEADER_MATCH_RE = Regex("(ARTIST|답장|Reply|回覆|回复)", RegexOption.IGNORE_CASE)
        private val INPUT_PLACEHOLDER_RE = Regex(
            "^(?:請?輸入訊息|请?输入消息|메시지를\\s*입력하?세요\\.?|Enter\\s+a\\s+message\\.?|Message\\.?|[|｜])$",
            RegexOption.IGNORE_CASE,
        )
        private val TIMESTAMP_RE = Regex(
            "(?<!\\d)(?:(오전|오후|AM|PM|上午|下午)\\s*)?([01]?\\d|2[0-3])\\s*[:;.]\\s*([0-5]\\d)(?:\\s*(AM|PM))?(?:\\D|$)",
            RegexOption.IGNORE_CASE,
        )
        private val DATE_DIVIDER_RE = Regex(
            "(20[2-3]\\d)\\s*[년年/\\-.]\\s*(1[0-2]|0?[1-9])\\s*[월月/\\-.]\\s*([12]\\d|3[01]|0?[1-9])(?:[일日.]|(?![\\d])(?:$|\\s))"
        )
        private val TRUNCATED_CJK_DAY_RE = Regex(
            "(20[2-3]\\d)\\s*[년年]\\s*(1[0-2]|0?[1-9])\\s*[월月]\\s*([12]\\d|3[01]|0?[1-9])(?!\\d|[일日])"
        )
        private val HAS_WEEKDAY_PREFIX_RE = Regex("(?:星期|週|周|요일)")
        private val SHORT_MD_DATE_RE = Regex(
            "(?:^|\\D)(1[0-2]|0?[1-9])\\s*[월月]\\s*([12]\\d|3[01]|0?[1-9])\\s*[일日]?"
        )
        private val EN_MONTH_DATE_RE = Regex(
            "(Jan(?:uary)?|Feb(?:ruary)?|Mar(?:ch)?|Apr(?:il)?|May|Jun(?:e)?|Jul(?:y)?|Aug(?:ust)?|Sep(?:t(?:ember)?)?|Oct(?:ober)?|Nov(?:ember)?|Dec(?:ember)?)\\.?\\s+([12]?\\d|3[01])(?:st|nd|rd|th)?(?:,?\\s*(20[2-3]\\d))?",
            RegexOption.IGNORE_CASE,
        )
        private val TODAY_WORD_RE = Regex("^(?:今天|今日|오늘|today)$", RegexOption.IGNORE_CASE)
        private val YESTERDAY_WORD_RE = Regex("^(?:昨天|昨日|어제|yesterday)$", RegexOption.IGNORE_CASE)

        fun parseTimestampMinutes(raw: String): Int? {
            val cleaned = raw.trim()
            if (cleaned.isEmpty() || cleaned.length > 18) return null
            val m = TIMESTAMP_RE.find(cleaned) ?: return null
            var h = m.groupValues[2].toIntOrNull() ?: return null
            val min = m.groupValues[3].toIntOrNull() ?: return null
            val mer = (m.groupValues[1].ifEmpty { m.groupValues[4] }).uppercase()
            if (mer.isNotEmpty() && h !in 1..12) return null
            if (mer in listOf("PM", "오후", "下午") && h in 1..11) h += 12
            if (mer in listOf("AM", "오전", "上午") && h == 12) h = 0
            return if (h in 0..23 && min in 0..59) h * 60 + min else null
        }

        private val DOW_ZH_RE = Regex("(?:星期|週|周)([一二三四五六日天])")
        private val DOW_KO_RE = Regex("([월화수목금토일])요일")
        private val DOW_EN_RE = Regex("\\b(Mon|Tue|Wed|Thu|Fri|Sat|Sun)[a-z]*\\b", RegexOption.IGNORE_CASE)

        private fun parseDayOfWeekHint(text: String): java.time.DayOfWeek? {
            DOW_ZH_RE.find(text)?.let { m ->
                return when (m.groupValues[1]) {
                    "一" -> java.time.DayOfWeek.MONDAY
                    "二" -> java.time.DayOfWeek.TUESDAY
                    "三" -> java.time.DayOfWeek.WEDNESDAY
                    "四" -> java.time.DayOfWeek.THURSDAY
                    "五" -> java.time.DayOfWeek.FRIDAY
                    "六" -> java.time.DayOfWeek.SATURDAY
                    "日", "天" -> java.time.DayOfWeek.SUNDAY
                    else -> null
                }
            }
            DOW_KO_RE.find(text)?.let { m ->
                return when (m.groupValues[1]) {
                    "월" -> java.time.DayOfWeek.MONDAY
                    "화" -> java.time.DayOfWeek.TUESDAY
                    "수" -> java.time.DayOfWeek.WEDNESDAY
                    "목" -> java.time.DayOfWeek.THURSDAY
                    "금" -> java.time.DayOfWeek.FRIDAY
                    "토" -> java.time.DayOfWeek.SATURDAY
                    "일" -> java.time.DayOfWeek.SUNDAY
                    else -> null
                }
            }
            DOW_EN_RE.find(text)?.let { m ->
                return when (m.groupValues[1].lowercase()) {
                    "mon" -> java.time.DayOfWeek.MONDAY
                    "tue" -> java.time.DayOfWeek.TUESDAY
                    "wed" -> java.time.DayOfWeek.WEDNESDAY
                    "thu" -> java.time.DayOfWeek.THURSDAY
                    "fri" -> java.time.DayOfWeek.FRIDAY
                    "sat" -> java.time.DayOfWeek.SATURDAY
                    "sun" -> java.time.DayOfWeek.SUNDAY
                    else -> null
                }
            }
            return null
        }

        private fun validateParsedDate(
            dt: java.time.LocalDate,
            today: java.time.LocalDate,
            dowHint: java.time.DayOfWeek?,
        ): String? {
            if (dt.year < 2020 || dt.isAfter(today.plusDays(1))) return null
            if (dowHint != null && dt.dayOfWeek != dowHint) {
                // Attempt 1-digit year repair if the month/day match today's year & day-of-week checksum
                if (dt.year != today.year) {
                    val repaired = runCatching { java.time.LocalDate.of(today.year, dt.monthValue, dt.dayOfMonth) }.getOrNull()
                    if (repaired != null && !repaired.isAfter(today.plusDays(1)) && repaired.dayOfWeek == dowHint) {
                        return repaired.toString()
                    }
                }
                return null
            }
            // Without a verified weekday checksum, reject stale past-year OCR misreads (e.g. 2026 -> 2020)
            // except December of last year during January.
            if (dowHint == null && dt.year < today.year) {
                val isRecentYearBoundary = today.monthValue == 1 && dt.year == today.year - 1 && dt.monthValue == 12
                if (!isRecentYearBoundary) return null
            }
            return dt.toString()
        }

        fun parseDateDivider(
            raw: String,
            today: java.time.LocalDate = java.time.LocalDate.now(),
        ): String? {
            val cleaned = raw.trim()
            if (cleaned.isEmpty() || cleaned.length > 42) return null
            if (TODAY_WORD_RE.matches(cleaned)) return today.toString()
            if (YESTERDAY_WORD_RE.matches(cleaned)) return today.minusDays(1).toString()

            val dowHint = parseDayOfWeekHint(cleaned)
            // If OCR saw "星期"/"요일" but garbled the weekday char, the divider is washed out -> reject and wait for clean frame
            if (dowHint == null && HAS_WEEKDAY_PREFIX_RE.containsMatchIn(cleaned)) return null
            // Reject truncated CJK dates missing `日`/`일` (e.g. "2026年12月1" cut off from "2026年12月19日")
            if (TRUNCATED_CJK_DAY_RE.containsMatchIn(cleaned)) return null

            DATE_DIVIDER_RE.find(cleaned)?.let { m ->
                if (dowHint == null) {
                    val trailing = cleaned.substring(m.range.last + 1)
                        .replace(Regex("[\\s.,·•~\\-()\\[\\]:;!?]+"), "")
                    if (trailing.isNotEmpty()) return null
                }
                val y = m.groupValues[1].toIntOrNull()
                val mo = m.groupValues[2].toIntOrNull()
                val d = m.groupValues[3].toIntOrNull()
                return if (y != null && mo != null && d != null) {
                    runCatching { java.time.LocalDate.of(y, mo, d) }.getOrNull()?.let { dt ->
                        validateParsedDate(dt, today, dowHint)
                    }
                } else {
                    null
                }
            }
            EN_MONTH_DATE_RE.find(cleaned)?.let { m ->
                val mon = when (m.groupValues[1].take(3).lowercase()) {
                    "jan" -> 1; "feb" -> 2; "mar" -> 3; "apr" -> 4; "may" -> 5; "jun" -> 6
                    "jul" -> 7; "aug" -> 8; "sep" -> 9; "oct" -> 10; "nov" -> 11; "dec" -> 12
                    else -> 0
                }
                val d = m.groupValues[2].toIntOrNull() ?: 0
                val y = m.groupValues[3].toIntOrNull() ?: today.year
                if (mon in 1..12 && d in 1..31) {
                    runCatching {
                        var dt = java.time.LocalDate.of(y, mon, d)
                        if (m.groupValues[3].isEmpty() && dt.isAfter(today)) dt = dt.minusYears(1)
                        dt
                    }.getOrNull()?.let { dt ->
                        validateParsedDate(dt, today, dowHint)?.let { return it }
                    }
                }
            }
            SHORT_MD_DATE_RE.find(cleaned)?.let { m ->
                val mo = m.groupValues[1].toIntOrNull() ?: 0
                val d = m.groupValues[2].toIntOrNull() ?: 0
                if (mo in 1..12 && d in 1..31) {
                    runCatching {
                        var dt = java.time.LocalDate.of(today.year, mo, d)
                        if (dt.isAfter(today)) dt = dt.minusYears(1)
                        dt
                    }.getOrNull()?.let { dt ->
                        validateParsedDate(dt, today, dowHint)?.let { return it }
                    }
                }
            }
            return null
        }

        fun isVoiceNoteText(text: String): Boolean = VOICE_NOTE_RE.matches(text.trim())

        fun containsHangul(text: String): Boolean = HANGUL_RE.containsMatchIn(text)

        fun isTranslatable(text: String, requireHangul: Boolean = true): Boolean {
            val t = text.trim()
            if (t.isEmpty()) return false
            if (isVoiceNoteText(t)) return false
            if (t.none { it.isLetter() }) return false
            if (t.equals("ARTIST", ignoreCase = true)) return false
            if (requireHangul && !containsHangul(t)) return false
            return true
        }

        fun stripReplyHeader(text: String): String =
            REPLY_HEADER_RE.replace(text.trim(), "").trim()

        fun isQuoteHeaderText(text: String): Boolean =
            QUOTE_HEADER_MATCH_RE.containsMatchIn(text)

        fun normalizeQuoteHeader(raw: String): String {
            val t = raw.trim()
            return if (t.isNotEmpty() && isQuoteHeaderText(t)) "ARTIST的回覆" else ""
        }
    }
}
