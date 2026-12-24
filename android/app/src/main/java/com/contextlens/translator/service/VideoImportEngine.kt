package com.contextlens.translator.service

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import com.contextlens.translator.data.BoxRect
import com.contextlens.translator.data.DetectedBubble
import com.contextlens.translator.data.RuntimeSettings
import com.contextlens.translator.nlp.ArtistNormalizer
import com.contextlens.translator.vision.BatchOcrOutput
import com.contextlens.translator.vision.BubbleDetector
import com.contextlens.translator.vision.KoreanOcrEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

data class VideoImportProgress(
    val processedFrames: Int,
    val totalFrames: Int,
    val newlyAdded: Int,
    val touchedRooms: Int,
    val currentArtist: String,
)

data class VideoImportOutcome(
    val processedFrames: Int,
    val totalFrames: Int,
    val newlyAdded: Int,
    val touchedSessionIds: Set<Long>,
    val elapsedMs: Long,
)

/**
 * Offline MP4 video importer that feeds decoded frames through the exact same
 * BubbleDetector -> ML Kit KoreanOcrEngine -> TranslationCoordinator -> BubbleTracker
 * -> TimelineOrderer pipeline as Burst Capture, without real-time OCR frame drops.
 */
object VideoImportEngine {

    private const val MAX_WIDTH = 1080

    private data class ImportScanSignature(
        val headerTitle: String,
        val bubbles: List<Pair<String, BoxRect>>,
        val ocr: BatchOcrOutput,
    )

    suspend fun importVideo(
        context: Context,
        uri: Uri,
        coordinator: TranslationCoordinator,
        glossaryId: String,
        settings: RuntimeSettings,
        sampleIntervalMs: Double = 110.0,
        onProgress: suspend (VideoImportProgress) -> Unit = {},
    ): VideoImportOutcome = withContext(Dispatchers.Default) {
        val startMs = System.currentTimeMillis()
        val retriever = MediaMetadataRetriever()
        val ocrEngine = KoreanOcrEngine()
        var processed = 0
        var totalSampled = 0
        var newlyAdded = 0
        val touchedSessions = linkedSetOf<Long>()

        try {
            retriever.setDataSource(context, uri)
            val totalFrames = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_FRAME_COUNT)?.toIntOrNull()
                ?: 0
            val durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()
                ?: 0L
            require(totalFrames > 0 || durationMs > 0L) { "無法讀取影片影格資訊" }

            val fps = if (totalFrames > 0 && durationMs > 0L) {
                totalFrames * 1000.0 / durationMs
            } else {
                16.0
            }

            val frameIndices: List<Int> = if (totalFrames > 0) {
                val out = LinkedHashSet<Int>()
                var tMs = 0.0
                val endMs = if (durationMs > 0L) durationMs.toDouble() else (totalFrames * 1000.0 / fps)
                while (tMs <= endMs + 1.0) {
                    val idx = ((tMs / 1000.0) * fps).roundToInt().coerceIn(0, totalFrames - 1)
                    out.add(idx)
                    tMs += sampleIntervalMs
                }
                out.add(totalFrames - 1)
                out.toList()
            } else {
                emptyList()
            }
            totalSampled = frameIndices.size

            var lastSig: ImportScanSignature? = null
            val baselineBySession = hashMapOf<Long, Set<Long>>()
            val replayBaseMs = System.currentTimeMillis()
            var lastArtist = ""

            for (idx in frameIndices) {
                currentCoroutineContext().ensureActive()
                val raw = try {
                    retriever.getFrameAtIndex(idx)
                } catch (_: Throwable) {
                    null
                }
                processed++
                if (raw == null) {
                    if (processed % 10 == 0 || processed == totalSampled) {
                        onProgress(VideoImportProgress(processed, totalSampled, newlyAdded, touchedSessions.size, lastArtist))
                    }
                    continue
                }

                val frame = if (raw.width > MAX_WIDTH) {
                    val targetW = MAX_WIDTH
                    val targetH = max(16, (raw.height.toFloat() * targetW / max(1, raw.width)).roundToInt())
                    Bitmap.createScaledBitmap(raw, targetW, targetH, true)
                } else {
                    raw
                }
                val simTimeMs = replayBaseMs + ((idx / fps) * 1000.0).toLong()

                try {
                    val det = BubbleDetector.detect(frame, preserveEmojis = false)
                    if (det.bubbles.isEmpty() && det.dateDividerRects.isEmpty()) continue

                    val maxGap = (frame.width * 0.065f).roundToInt()
                    val maxDx = (frame.width * 0.055f).roundToInt()
                    val pairedQuoteIndices = hashSetOf<Int>()
                    for (i in 0 until det.bubbles.size - 1) {
                        val cur = det.bubbles[i]
                        val next = det.bubbles[i + 1]
                        if (cur.isQuoteCard && !next.isQuoteCard &&
                            cur.alignment == next.alignment &&
                            abs(next.bbox.left - cur.bbox.left) <= maxDx &&
                            (next.bbox.top - cur.bbox.bottom) in -6..maxGap
                        ) {
                            pairedQuoteIndices.add(i)
                        }
                    }

                    val rawHeaderTitle = ocrEngine.readHeaderTitle(frame, det.chatRoi.top)
                    if (ArtistNormalizer.normalizeKey(rawHeaderTitle).isEmpty()) continue

                    val batchOcr = ocrEngine.readScreenBatch(frame, det.bubbles, pairedQuoteIndices, det.dateDividerRects)
                    val sig = ImportScanSignature(rawHeaderTitle, det.bubbles.map { it.visualHash to it.bodyRect }, batchOcr)
                    if (sig == lastSig) continue

                    val validBubbles = mutableListOf<DetectedBubble>()
                    for (i in det.bubbles.indices) {
                        val b = det.bubbles[i]
                        val ocr = batchOcr.bubbles[i]
                        if (KoreanOcrEngine.isVoiceNoteText(ocr.bodyText)) continue
                        if (!KoreanOcrEngine.isTranslatable(ocr.bodyText, requireHangul = settings.requireHangul)) continue
                        validBubbles.add(
                            b.copy(
                                ocrText = ocr.bodyText,
                                replyToText = ocr.replyToText,
                                quoteHeaderText = ocr.quoteHeaderText,
                                sentTimeMin = ocr.sentTimeMin,
                            )
                        )
                    }
                    for (i in validBubbles.indices) {
                        val cur = validBubbles[i]
                        if (!cur.isQuoteCard) continue
                        val next = validBubbles.getOrNull(i + 1)
                        val stackedAboveReply = next != null &&
                            !next.isQuoteCard &&
                            next.alignment == cur.alignment &&
                            abs(next.bbox.left - cur.bbox.left) <= maxDx &&
                            (next.bbox.top - cur.bbox.bottom) in -6..maxGap
                        if (cur.quoteHeaderText.isBlank() && !stackedAboveReply) {
                            validBubbles[i] = cur.copy(isQuoteCard = false, replyDividerY = null)
                        } else if (cur.quoteHeaderText.isBlank() && cur.replyDividerY != null && stackedAboveReply) {
                            validBubbles[i] = cur.copy(quoteHeaderText = "ARTIST的回覆")
                        }
                        if (stackedAboveReply && next!!.replyToText.isBlank()) {
                            validBubbles[i + 1] = next.copy(replyToText = cur.ocrText)
                        }
                    }
                    if (validBubbles.isEmpty() && batchOcr.dateDividers.isEmpty()) continue

                    val res = withContext(Dispatchers.IO) {
                        val (sid, _) = coordinator.resolveArtistSession(rawHeaderTitle, glossaryId)
                        val baseline = baselineBySession.getOrPut(sid) {
                            coordinator.snapshotVerifiedIds(sid)
                        }
                        coordinator.ingestBurstScreen(
                            bubbles = validBubbles,
                            settings = settings,
                            rawArtistTitle = rawHeaderTitle,
                            dateDividers = batchOcr.dateDividers,
                            baselineVerifiedIds = baseline,
                            frameTimeMs = simTimeMs,
                        )
                    }
                    lastSig = sig
                    if (res.sessionId > 0L) {
                        touchedSessions.add(res.sessionId)
                        lastArtist = res.artistName
                    }
                    newlyAdded += res.newlyAddedCount
                } finally {
                    if (frame !== raw && !frame.isRecycled) frame.recycle()
                    if (!raw.isRecycled) raw.recycle()
                }

                if (processed % 4 == 0 || processed == totalSampled) {
                    onProgress(VideoImportProgress(processed, totalSampled, newlyAdded, touchedSessions.size, lastArtist))
                }
            }
        } finally {
            runCatching { ocrEngine.close() }
            runCatching { retriever.release() }
        }

        VideoImportOutcome(
            processedFrames = processed,
            totalFrames = totalSampled,
            newlyAdded = newlyAdded,
            touchedSessionIds = touchedSessions,
            elapsedMs = System.currentTimeMillis() - startMs,
        )
    }
}
