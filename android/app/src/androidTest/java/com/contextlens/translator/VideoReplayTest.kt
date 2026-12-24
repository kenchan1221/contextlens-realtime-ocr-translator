package com.contextlens.translator

import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.util.Log
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.contextlens.translator.data.BoxRect
import com.contextlens.translator.data.DetectedBubble
import com.contextlens.translator.data.DiagnosticLog
import com.contextlens.translator.data.RuntimeSettings
import com.contextlens.translator.data.db.AppDatabase
import com.contextlens.translator.net.DeepSeekClient
import com.contextlens.translator.nlp.GlossaryEngine
import com.contextlens.translator.service.TranslationCoordinator
import com.contextlens.translator.vision.BatchOcrOutput
import com.contextlens.translator.vision.BubbleDetector
import com.contextlens.translator.vision.KoreanOcrEngine
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Permanent offline Android end-to-end video replay harness.
 *
 * Feeds real MP4 frames through the exact production Burst Capture pipeline:
 *   MediaMetadataRetriever -> Bitmap (720x1553) -> BubbleDetector -> real ML Kit KoreanOcrEngine
 *   -> quote pairing / voice & Hangul filter -> TranslationCoordinator -> BubbleTracker
 *   -> TimelineOrderer -> Room in-memory DB -> exportAllRoomsJson().
 *
 * Push test video before running:
 *   adb push <video.mp4> /data/local/tmp/contextlens_replay.mp4
 * Run via Gradle:
 *   ./gradlew connectedDebugAndroidTest
 */
@RunWith(AndroidJUnit4::class)
class VideoReplayTest {

    private data class ReplayScanSignature(
        val headerTitle: String,
        val bubbles: List<Pair<String, BoxRect>>,
        val ocr: BatchOcrOutput,
    )

    private data class ReplayMetrics(
        val mode: String,
        val decodedFrames: Int,
        val ocrFrames: Int,
        val skippedSameSig: Int,
        val ingestedFrames: Int,
        val roomCount: Int,
        val verifiedCount: Int,
        val verifiedByDate: Map<String, Int>,
        val pendingCount: Int,
        val pendingBatchCount: Int,
        val maxPendingBatchSize: Int,
        val verifiedWithTime: Int,
        val verifiedWithoutTime: Int,
        val sameDayTimeReversals: Int,
        val jsonPath: String,
        val logPath: String,
    )

    @Test
    fun fullFrameReplay() = runBlocking {
        val videoFile = resolveVideoFile()
        assumeTrue("Replay video not found at ${videoFile.absolutePath}", videoFile.exists())
        val m = runReplay(videoFile, mode = "full", sampleIntervalMs = null)
        logMetrics(m)
    }

    @Test
    fun sampling110msReplay() = runBlocking {
        val videoFile = resolveVideoFile()
        assumeTrue("Replay video not found at ${videoFile.absolutePath}", videoFile.exists())
        val m = runReplay(videoFile, mode = "110ms", sampleIntervalMs = 110.0)
        logMetrics(m)
    }

    private fun resolveVideoFile(): File {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val args = InstrumentationRegistry.getArguments()
        args.getString("videoPath")?.let { return File(it) }
        val extFile = File(ctx.getExternalFilesDir(null), "contextlens_replay.mp4")
        if (extFile.exists()) return extFile
        return File(DEFAULT_VIDEO_PATH)
    }

    private suspend fun runReplay(
        videoFile: File,
        mode: String,
        sampleIntervalMs: Double?,
    ): ReplayMetrics {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val retriever = MediaMetadataRetriever()
        retriever.setDataSource(videoFile.absolutePath)

        val totalFrames = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_FRAME_COUNT)?.toIntOrNull()
            ?: error("Could not read METADATA_KEY_VIDEO_FRAME_COUNT")
        val durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()
            ?: 0L
        val fps = if (durationMs > 0L) totalFrames * 1000.0 / durationMs else 16.0

        val frameIndices: List<Int> = if (sampleIntervalMs == null) {
            (0 until totalFrames).toList()
        } else {
            val out = LinkedHashSet<Int>()
            var tMs = 0.0
            while (tMs <= durationMs + 1.0) {
                val idx = ((tMs / 1000.0) * fps).roundToInt().coerceIn(0, totalFrames - 1)
                out.add(idx)
                tMs += sampleIntervalMs
            }
            out.add(totalFrames - 1)
            out.toList()
        }

        val db = Room.inMemoryDatabaseBuilder(ctx, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        val glossary = GlossaryEngine(File(ctx.filesDir, "glossaries"))
        glossary.loadInitial(ctx, "korean_casual_v1")
        val llmClient = DeepSeekClient() // Offline only; never called during burst ingest
        val coordinator = TranslationCoordinator(db, glossary, llmClient)
        val ocrEngine = KoreanOcrEngine()
        val settings = RuntimeSettings(apiKey = "", requireHangul = true)

        DiagnosticLog.clear()
        var lastBurstSig: ReplayScanSignature? = null
        val baselineBySession = hashMapOf<Long, Set<Long>>()
        val maxGap = (TARGET_W * 0.065f).roundToInt()
        val maxDx = (TARGET_W * 0.055f).roundToInt()

        var decodedFrames = 0
        var ocrFrames = 0
        var skippedSameSig = 0
        var ingestedFrames = 0
        val replayBaseMs = System.currentTimeMillis()

        try {
            for (idx in frameIndices) {
                val raw = retriever.getFrameAtIndex(idx) ?: continue
                decodedFrames++
                val simTimeMs = replayBaseMs + ((idx / fps) * 1000.0).toLong()
                val frame = if (raw.width != TARGET_W || raw.height != TARGET_H) {
                    Bitmap.createScaledBitmap(raw, TARGET_W, TARGET_H, true)
                } else {
                    raw
                }
                try {
                    val det = BubbleDetector.detect(frame, preserveEmojis = false)
                    if (det.isBlank) continue

                    val pairedQuoteIndices = hashSetOf<Int>()
                    for (i in det.bubbles.indices) {
                        val cur = det.bubbles[i]
                        val next = det.bubbles.getOrNull(i + 1) ?: continue
                        if (cur.isQuoteCard && !next.isQuoteCard &&
                            next.alignment == cur.alignment &&
                            abs(next.bbox.left - cur.bbox.left) <= maxDx &&
                            (next.bbox.top - cur.bbox.bottom) in -6..maxGap
                        ) {
                            pairedQuoteIndices.add(i)
                        }
                    }

                    val rawHeaderTitle = ocrEngine.readHeaderTitle(frame, det.chatRoi.top)
                    val batchOcr = ocrEngine.readScreenBatch(frame, det.bubbles, pairedQuoteIndices, det.dateDividerRects)
                    ocrFrames++

                    val sig = ReplayScanSignature(rawHeaderTitle, det.bubbles.map { it.visualHash to it.bodyRect }, batchOcr)
                    if (sig == lastBurstSig) {
                        skippedSameSig++
                        continue
                    }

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
                    if (com.contextlens.translator.nlp.ArtistNormalizer.normalizeKey(rawHeaderTitle).isEmpty()) continue

                    val packId = glossary.currentPack().id
                    val (sid, _) = coordinator.resolveArtistSession(rawHeaderTitle, packId)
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
                    lastBurstSig = sig
                    ingestedFrames++
                } finally {
                    if (frame !== raw && !frame.isRecycled) frame.recycle()
                    if (!raw.isRecycled) raw.recycle()
                }
            }

            val (_, jsonStr) = coordinator.exportAllRoomsJson()
            val outDir = ctx.getExternalFilesDir(null) ?: ctx.filesDir
            val prefix = InstrumentationRegistry.getArguments().getString("outPrefix") ?: "replay"
            val jsonFile = File(outDir, "${prefix}_${mode}.json")
            val logFile = File(outDir, "${prefix}_${mode}_diag.log")
            jsonFile.writeText(jsonStr)
            logFile.writeText(DiagnosticLog.dump())

            return parseMetrics(
                mode = mode,
                decodedFrames = decodedFrames,
                ocrFrames = ocrFrames,
                skippedSameSig = skippedSameSig,
                ingestedFrames = ingestedFrames,
                jsonStr = jsonStr,
                jsonPath = jsonFile.absolutePath,
                logPath = logFile.absolutePath,
            )
        } finally {
            ocrEngine.close()
            retriever.release()
            db.close()
        }
    }

    private fun parseMetrics(
        mode: String,
        decodedFrames: Int,
        ocrFrames: Int,
        skippedSameSig: Int,
        ingestedFrames: Int,
        jsonStr: String,
        jsonPath: String,
        logPath: String,
    ): ReplayMetrics {
        val root = Json.parseToJsonElement(jsonStr).jsonObject
        val rooms = root["rooms"]?.jsonArray ?: emptyList()
        var verifiedCount = 0
        var pendingCount = 0
        var pendingBatchCount = 0
        var maxPendingBatch = 0
        var withTime = 0
        var withoutTime = 0
        var reversals = 0
        val byDate = linkedMapOf<String, Int>()

        for (rEl in rooms) {
            val room = rEl.jsonObject
            val roomName = room["artist_name"]?.jsonPrimitive?.content ?: "?"
            val roomByDate = linkedMapOf<String, Int>()
            val verified = room["verified_messages"]?.jsonArray ?: emptyList()
            verifiedCount += verified.size
            var roomRev = 0
            var prevDate: String? = null
            var prevMin: Int? = null
            for (mEl in verified) {
                val m = mEl.jsonObject
                val d = m["sent_date"]?.jsonPrimitive?.content ?: "null"
                byDate[d] = (byDate[d] ?: 0) + 1
                roomByDate[d] = (roomByDate[d] ?: 0) + 1
                val tStr = m["sent_time"]?.takeIf { it.jsonPrimitive.isString }?.jsonPrimitive?.content
                val tMin = tStr?.let { s ->
                    val p = s.split(":")
                    if (p.size == 2) p[0].toIntOrNull()?.times(60)?.plus(p[1].toIntOrNull() ?: 0) else null
                }
                if (tMin != null) {
                    withTime++
                    if (prevDate == d && prevMin != null && tMin < prevMin) {
                        reversals++
                        roomRev++
                    }
                    prevMin = tMin
                } else {
                    withoutTime++
                }
                if (prevDate != d) {
                    prevDate = d
                    prevMin = tMin
                }
            }
            val batches = room["pending_batches"]?.jsonArray ?: emptyList()
            pendingBatchCount += batches.size
            var roomPending = 0
            for (bEl in batches) {
                val c = bEl.jsonObject["count"]?.jsonPrimitive?.content?.toIntOrNull() ?: 0
                pendingCount += c
                roomPending += c
                if (c > maxPendingBatch) maxPendingBatch = c
            }
            Log.i(
                TAG,
                "ROOM[$roomName]: verified=${verified.size}, pending=$roomPending (${batches.size} batches), " +
                    "reversals=$roomRev, dates=${roomByDate.toSortedMap()}",
            )
        }

        return ReplayMetrics(
            mode = mode,
            decodedFrames = decodedFrames,
            ocrFrames = ocrFrames,
            skippedSameSig = skippedSameSig,
            ingestedFrames = ingestedFrames,
            roomCount = rooms.size,
            verifiedCount = verifiedCount,
            verifiedByDate = byDate,
            pendingCount = pendingCount,
            pendingBatchCount = pendingBatchCount,
            maxPendingBatchSize = maxPendingBatch,
            verifiedWithTime = withTime,
            verifiedWithoutTime = withoutTime,
            sameDayTimeReversals = reversals,
            jsonPath = jsonPath,
            logPath = logPath,
        )
    }

    private fun logMetrics(m: ReplayMetrics) {
        val summary = buildString {
            appendLine("========== REPLAY METRICS (${m.mode}) ==========")
            appendLine("decodedFrames=${m.decodedFrames}, ocrFrames=${m.ocrFrames}, skippedSameSig=${m.skippedSameSig}, ingestedFrames=${m.ingestedFrames}")
            appendLine("rooms=${m.roomCount}, verified=${m.verifiedCount}, byDate=${m.verifiedByDate}")
            appendLine("pending=${m.pendingCount}, pendingBatches=${m.pendingBatchCount}, maxPendingBatch=${m.maxPendingBatchSize}")
            appendLine("withTime=${m.verifiedWithTime}, withoutTime=${m.verifiedWithoutTime}, sameDayReversals=${m.sameDayTimeReversals}")
            appendLine("json=${m.jsonPath}")
            appendLine("log=${m.logPath}")
            appendLine("==============================================")
        }
        Log.i(TAG, summary)
        println(summary)
    }

    companion object {
        private const val TAG = "VideoReplayTest"
        private const val DEFAULT_VIDEO_PATH = "/data/local/tmp/contextlens_replay.mp4"
        private const val TARGET_W = 720
        private const val TARGET_H = 1553
    }
}
