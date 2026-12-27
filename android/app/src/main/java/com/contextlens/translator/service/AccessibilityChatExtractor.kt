package com.contextlens.translator.service

import android.graphics.Color
import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import com.contextlens.translator.data.BoxRect
import com.contextlens.translator.data.BubbleAlignment
import com.contextlens.translator.data.DetectedBubble
import com.contextlens.translator.nlp.ArtistNormalizer
import com.contextlens.translator.vision.KoreanOcrEngine
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Result of a zero-screenshot, zero-OCR Accessibility tree extraction (A1 mode).
 * All coordinates are in native screen pixels (`screenW x screenH`).
 */
data class AccessibilityScreenSnapshot(
    val packageName: String,
    val rawHeaderTitle: String,
    val chatRoi: BoxRect,
    val bubbles: List<DetectedBubble>,
    val dateDividers: List<Pair<Int, String>>, // (centerY, "YYYY-MM-DD")
    val inputDraftText: String,
    val totalNodeCount: Int,
    val hasBottomInputBar: Boolean = false,
    val rejectReason: String = "",
    val rawTextSample: String = "",
    val timestampRects: List<BoxRect> = emptyList(),
    val debugGeometry: String = "",
    val isAtChatBottom: Boolean = false,
)

/**
 * Pure-Kotlin AccessibilityNodeInfo parser for chat apps (Bubble, WhatsApp, LINE, KakaoTalk, Weverse, etc.).
 * Extracts room title, chat ROI, message bubbles with exact screen bounds, side HH:mm timestamps,
 * centered date dividers, reply quote cards, and bottom EditText draft text in ~2ms with zero OCR.
 */
object AccessibilityChatExtractor {

    private data class RawTextNode(
        val text: String,
        val rect: Rect,
        val containerRect: Rect?,
        val cardContainerRect: Rect?,
        val parent0Rect: Rect?,
        val parent1Rect: Rect?,
        val className: String,
        val viewId: String,
        val isEditable: Boolean,
        val insideScrollable: Boolean,
        val itemGroupId: Int = -1,
        val adapterRowIndex: Int = -1,
    )

    private val TIME_ONLY_REGEX = Regex(
        """^(?:(?:오전|오후|上午|下午|AM|PM|am|pm)\s*)?(\d{1,2})\s*[:：]\s*(\d{2})(?:\s*(?:AM|PM|am|pm))?$"""
    )

    private val QUOTE_HEADER_KEYWORDS = listOf(
        "artist的回覆", "artist的回复", "artist's reply", "artist의 답장", "답장", "回覆", "回复",
    )

    private val SYSTEM_NOISE_EXACT = setOf(
        "artist", "您上次讀到這裡。", "您上次读到这里。", "여기까지 읽으셨습니다.", "여기까지 읽으셨습니다",
    )

    private val NON_CHATROOM_HEADERS = setOf(
        "chats", "chat", "friends", "more", "settings", "store", "my", "home", "feed",
        "notification", "notifications", "profile", "bubble",
        "聊天", "聊天室", "好友", "更多", "設定", "设置", "通知", "商店", "我的",
    )

    fun extract(
        root: AccessibilityNodeInfo?,
        screenW: Int,
        screenH: Int,
        requireHangul: Boolean,
    ): AccessibilityScreenSnapshot? {
        if (root == null || screenW <= 0 || screenH <= 0) return null
        val pkg = root.packageName?.toString()?.trim().orEmpty()
        val nodes = ArrayList<RawTextNode>(64)
        var bestListRect: Rect? = null
        var bestListArea = 0L
        var bestListAtBottom = false
        var totalNodes = 0
        var hasBottomInputBar = false
        var nextItemGroupId = 0
        val rowMediaRects = HashMap<Int, Rect>()
        val rowAdapterIndex = HashMap<Int, Int>()

        fun walk(
            node: AccessibilityNodeInfo?,
            depth: Int,
            inScrollable: Boolean,
            itemGroupId: Int,
            adapterRowIndex: Int,
        ) {
            if (node == null || totalNodes >= 900 || depth > 22) return
            totalNodes++

            val cls = node.className?.toString().orEmpty()
            val isScrollContainer = node.isScrollable ||
                cls.contains("RecyclerView", ignoreCase = true) ||
                cls.contains("ListView", ignoreCase = true)
            if (isScrollContainer) {
                val lr = Rect()
                node.getBoundsInScreen(lr)
                val area = max(0, lr.width()).toLong() * max(0, lr.height()).toLong()
                if (lr.height() >= screenH * 0.35f && area > bestListArea) {
                    bestListArea = area
                    bestListRect = lr
                    val canScrollDown = runCatching {
                        node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD }
                    }.getOrDefault(true)
                    bestListAtBottom = !canScrollDown
                }
            }

            val nextInScroll = inScrollable || isScrollContainer
            val curRowIndex = if (adapterRowIndex >= 0) {
                adapterRowIndex
            } else if (inScrollable) {
                runCatching { node.collectionItemInfo?.rowIndex ?: -1 }.getOrDefault(-1)
            } else {
                -1
            }
            val isEdit = node.isEditable || cls.contains("EditText", ignoreCase = true)
            if (itemGroupId >= 0 && curRowIndex >= 0 && itemGroupId !in rowAdapterIndex) {
                rowAdapterIndex[itemGroupId] = curRowIndex
            }
            if (inScrollable && itemGroupId >= 0 && node.isVisibleToUser &&
                (cls.contains("ImageView", ignoreCase = true) || cls.contains("VideoView", ignoreCase = true) || cls.contains("SurfaceView", ignoreCase = true))
            ) {
                val mr = Rect()
                node.getBoundsInScreen(mr)
                // Exclude small left-edge circular avatars (left < 11% or width < 14%) and full-screen wallpapers
                if (mr.left >= (screenW * 0.11f).toInt() &&
                    mr.width() in (screenW * 0.14f).toInt()..(screenW * 0.80f).toInt() &&
                    mr.height() >= (screenW * 0.12f).toInt() &&
                    mr.bottom > 0 && mr.top < screenH
                ) {
                    val prev = rowMediaRects[itemGroupId]
                    val area = mr.width().toLong() * mr.height().toLong()
                    val prevArea = if (prev != null) prev.width().toLong() * prev.height().toLong() else 0L
                    if (area > prevArea) {
                        rowMediaRects[itemGroupId] = mr
                    }
                }
            }
            if (isEdit && node.isVisibleToUser && !hasBottomInputBar) {
                val er = Rect()
                node.getBoundsInScreen(er)
                if (er.top >= (screenH * 0.35f).toInt() && er.width() > 20 && er.height() > 10 && er.top < screenH) {
                    hasBottomInputBar = true
                }
            }
            val txt = node.text?.toString()?.trim().orEmpty()
            if (txt.isNotEmpty() && node.isVisibleToUser) {
                val r = Rect()
                node.getBoundsInScreen(r)
                if (r.width() > 2 && r.height() > 2 && r.bottom > 0 && r.top < screenH && r.right > 0 && r.left < screenW) {
                    val vid = runCatching { node.viewIdResourceName.orEmpty() }.getOrDefault("")
                    val containerRect = if (!isEdit && nextInScroll) {
                        findBubbleContainerRect(node, r, screenW, screenH)
                    } else {
                        null
                    }
                    val cardContainerRect = if (!isEdit && nextInScroll) {
                        findQuoteCardContainerRect(node, r, screenW, screenH)
                    } else {
                        null
                    }
                    val (p0r, p1r) = if (!isEdit && nextInScroll) {
                        readParentRects(node)
                    } else {
                        null to null
                    }
                    nodes.add(
                        RawTextNode(
                            text = txt,
                            rect = r,
                            containerRect = containerRect,
                            cardContainerRect = cardContainerRect,
                            parent0Rect = p0r,
                            parent1Rect = p1r,
                            className = cls,
                            viewId = vid,
                            isEditable = isEdit,
                            insideScrollable = nextInScroll,
                            itemGroupId = itemGroupId,
                            adapterRowIndex = curRowIndex,
                        )
                    )
                }
            }

            val count = node.childCount
            for (i in 0 until count) {
                val child = runCatching { node.getChild(i) }.getOrNull() ?: continue
                val childGroupId = if (isScrollContainer && !inScrollable) nextItemGroupId++ else itemGroupId
                val childRowIndex = if (isScrollContainer && !inScrollable) {
                    runCatching { child.collectionItemInfo?.rowIndex ?: -1 }.getOrDefault(-1)
                } else {
                    curRowIndex
                }
                walk(child, depth + 1, nextInScroll, childGroupId, childRowIndex)
                @Suppress("DEPRECATION")
                runCatching { child.recycle() }
            }
        }

        walk(root, 0, false, -1, -1)

        // 1. Determine Chat ROI from the primary scrollable list (or safe screen defaults),
        // strictly clamped below any non-scrollable top bar / "bubble ♥ + 11" banner that
        // overlays the top of the RecyclerView so pills never float over the chatroom header.
        val rawChatTop = bestListRect?.top?.coerceIn((screenH * 0.06f).toInt(), (screenH * 0.25f).toInt())
            ?: (screenH * 0.12f).toInt()
        val topOverlayBottom = nodes
            .filter { !it.isEditable && !it.insideScrollable && it.rect.top < (screenH * 0.20f).toInt() && it.rect.bottom <= (screenH * 0.25f).toInt() }
            .maxOfOrNull { it.rect.bottom }
            ?: 0
        val chatTop = max(rawChatTop, if (topOverlayBottom > 0) topOverlayBottom + (screenH * 0.008f).toInt() else 0)
            .coerceAtMost((screenH * 0.28f).toInt())
        val chatBot = bestListRect?.bottom?.coerceIn((screenH * 0.45f).toInt(), (screenH * 0.96f).toInt())
            ?: (screenH * 0.91f).toInt()
        val chatRoi = BoxRect.fromLtrb(0, chatTop, screenW, chatBot)

        // 2. Extract bottom EditText draft (for zero-OCR Keyboard Reply Helper)
        val bottomEditNodes = nodes.filter { it.isEditable && it.rect.top >= (screenH * 0.35f).toInt() }
        if (bottomEditNodes.isNotEmpty()) hasBottomInputBar = true
        val inputDraft = bottomEditNodes
            .maxByOrNull { it.rect.width() }
            ?.text
            .orEmpty()

        val rawSample = nodes.take(6).joinToString(", ") {
            "'${it.text.replace('\n', ' ').take(14)}'@(${it.rect.left},${it.rect.top})"
        }

        // 3. Extract chatroom header title (top bar above chatRoi, outside the scrollable list)
        val headerNode = nodes
            .filter { !it.isEditable && !it.insideScrollable && it.rect.bottom <= chatTop + (screenH * 0.04f).toInt() && it.rect.top < (screenH * 0.14f).toInt() }
            .filter { !isBannerOrBadgeNoise(it.text) }
            .sortedWith(
                compareByDescending<RawTextNode> { it.viewId.contains("title", true) || it.viewId.contains("name", true) }
                    .thenBy { abs(it.rect.centerX() - screenW / 2) }
                    .thenBy { it.rect.top }
            )
            .firstOrNull()
        val rawHeaderTitle = headerNode?.text.orEmpty()
        val headerKey = ArtistNormalizer.normalizeKey(rawHeaderTitle)

        // Guard: skip non-chatroom tabs (CHATS list, FRIENDS, MORE, SETTINGS, Store, etc.)
        if (rawHeaderTitle.trim().lowercase() in NON_CHATROOM_HEADERS) {
            return AccessibilityScreenSnapshot(
                packageName = pkg,
                rawHeaderTitle = rawHeaderTitle,
                chatRoi = chatRoi,
                bubbles = emptyList(),
                dateDividers = emptyList(),
                inputDraftText = "",
                totalNodeCount = totalNodes,
                hasBottomInputBar = hasBottomInputBar,
                rejectReason = "non_chatroom_header:$rawHeaderTitle",
                rawTextSample = rawSample,
            )
        }

        // 4. Filter nodes inside chatRoi (strictly excluding header/input bar and non-list overlays)
        val rawChatNodes = nodes
            .filter { !it.isEditable }
            .filter { it.rect.bottom > chatTop + 8 && it.rect.top < chatBot - 8 }
            .filter { it !== headerNode }

        // If RecyclerView populates CollectionItemInfo.rowIndex, use adapter order (handling both
        // normal and reverseLayout) so fast-fling getBoundsInScreen() tearing never inverts message order.
        val indexedNodes = rawChatNodes.filter { it.adapterRowIndex >= 0 }
        val distinctRowIndices = indexedNodes.map { it.adapterRowIndex }.distinct()
        val useAdapterOrder = indexedNodes.size == rawChatNodes.size && distinctRowIndices.size >= 2
        val reverseRowOrder = if (useAdapterOrder) {
            var concordant = 0
            var discordant = 0
            val byRow = indexedNodes.groupBy { it.adapterRowIndex }.mapValues { (_, list) -> list.minOf { it.rect.top } }
            val sortedRows = byRow.keys.sorted()
            for (i in 0 until sortedRows.size - 1) {
                val yA = byRow[sortedRows[i]] ?: continue
                val yB = byRow[sortedRows[i + 1]] ?: continue
                if (yA < yB) concordant++ else if (yA > yB) discordant++
            }
            discordant > concordant
        } else {
            false
        }
        val chatNodes = if (useAdapterOrder) {
            if (reverseRowOrder) {
                rawChatNodes.sortedWith(
                    compareByDescending<RawTextNode> { it.adapterRowIndex }
                        .thenBy { it.rect.top }
                        .thenBy { it.rect.left }
                )
            } else {
                rawChatNodes.sortedWith(
                    compareBy<RawTextNode> { it.adapterRowIndex }
                        .thenBy { it.rect.top }
                        .thenBy { it.rect.left }
                )
            }
        } else {
            rawChatNodes.sortedWith(compareBy<RawTextNode> { it.rect.top }.thenBy { it.rect.left })
        }

        // 5. Identify ARTIST badge rows, timestamps, date dividers, and quote-card headers
        val artistBadgeYs = ArrayList<Int>()
        val rowArtistBadge = HashSet<Int>()
        val rowVoiceNote = HashSet<Int>()
        val anyTextRowGroups = HashSet<Int>()
        val timeNodes = ArrayList<Triple<Rect, Int, Int>>() // (rect, minutes, itemGroupId)
        val dateDividers = ArrayList<Triple<Int, String, Int>>() // (centerY, isoDate, adapterRowIndex)
        val quoteHeaderNodes = ArrayList<RawTextNode>()
        val candidateMsgNodes = ArrayList<RawTextNode>()

        // Pre-pass: collect all "ARTIST" badge rows first so sender nicknames sitting to the left
        // of (or 1-2px above) the badge are always filtered out regardless of visit order.
        for (n in chatNodes) {
            if (n.text.equals("artist", ignoreCase = true)) {
                artistBadgeYs.add(n.rect.centerY())
                if (n.itemGroupId >= 0) rowArtistBadge.add(n.itemGroupId)
            }
        }

        for (n in chatNodes) {
            val t = n.text
            val lower = t.lowercase()

            if (lower == "artist") continue
            if (lower in SYSTEM_NOISE_EXACT || isBannerOrBadgeNoise(t)) continue

            // Check centered date divider first (100% exact text, no OCR corruption!)
            val parsedDate = KoreanOcrEngine.parseDateDivider(t)
            if (parsedDate != null) {
                val cy = n.rect.centerY()
                if (dateDividers.none { abs(it.first - cy) < 30 }) {
                    dateDividers.add(Triple(cy, parsedDate, n.adapterRowIndex))
                }
                continue
            }

            // Check side HH:mm timestamp
            val parsedMin = parseTimeMinutes(t)
            if (parsedMin != null) {
                timeNodes.add(Triple(n.rect, parsedMin, n.itemGroupId))
                continue
            }

            // Check quote card header ("ARTIST的回覆" / "ARTIST's reply")
            if (QUOTE_HEADER_KEYWORDS.any { lower == it || (lower.contains("artist") && lower.contains(it)) }) {
                quoteHeaderNodes.add(n)
                continue
            }

            // Skip sender name labels sitting on the same row as an "ARTIST" badge or matching the room title
            val sameRowAsArtistBadge = artistBadgeYs.any { abs(it - n.rect.centerY()) <= (screenW * 0.045f).toInt() }
            if (sameRowAsArtistBadge) continue
            if (headerKey.isNotEmpty() && ArtistNormalizer.normalizeKey(t) == headerKey && n.rect.height() < (screenW * 0.07f).toInt()) {
                continue
            }
            if (n.viewId.contains("nick", true) || n.viewId.contains("sender", true) || n.viewId.contains("profile", true)) {
                continue
            }

            // Skip right-aligned user's own messages:
            // 1. Short user bubbles sitting in the right half of the screen
            // 2. Long multi-line user bubbles pinned to the right margin (right > 88%, left > 19%)
            val isRightUserBubble =
                (n.rect.left > (screenW * 0.34f).toInt() && n.rect.centerX() > (screenW * 0.60f).toInt()) ||
                    (n.rect.right > (screenW * 0.88f).toInt() && n.rect.left > (screenW * 0.19f).toInt())
            if (isRightUserBubble) {
                continue
            }

            // Track voice note rows so they can be recorded as non-translated timeline anchors
            if (KoreanOcrEngine.isVoiceNoteText(t)) {
                if (n.itemGroupId >= 0) rowVoiceNote.add(n.itemGroupId)
                continue
            }
            // Mark any row carrying a real left-side text message (including English-only bubbles
            // skipped by `requireHangul`) so step 6b never turns it into a fake `[圖片/媒體]` anchor.
            if (n.itemGroupId >= 0) anyTextRowGroups.add(n.itemGroupId)
            if (!KoreanOcrEngine.isTranslatable(t, requireHangul = requireHangul)) continue

            candidateMsgNodes.add(n)
        }

        // Guard: require a bottom message input bar (EditText), an ARTIST badge, or a clear chatroom
        // layout (header + left-side candidate messages + HH:mm timestamps) so non-chatroom pages
        // (chat list, friends, settings, profile, image viewer — already filtered by NON_CHATROOM_HEADERS)
        // are never translated, while valid chatrooms whose EditText hasn't attached yet still scan.
        val hasChatroomSignals = candidateMsgNodes.isNotEmpty() &&
            timeNodes.isNotEmpty() &&
            rawHeaderTitle.isNotBlank()
        if (!hasBottomInputBar && artistBadgeYs.isEmpty() && !hasChatroomSignals) {
            return AccessibilityScreenSnapshot(
                packageName = pkg,
                rawHeaderTitle = rawHeaderTitle,
                chatRoi = chatRoi,
                bubbles = emptyList(),
                dateDividers = emptyList(),
                inputDraftText = "",
                totalNodeCount = totalNodes,
                hasBottomInputBar = false,
                rejectReason = "no_input_bar",
                rawTextSample = rawSample,
            )
        }

        // 6. Build DetectedBubbles with exact screen rects, paired timestamps & quote cards
        // On Bubble (and most modern chat apps), the message TextView's own bounds ALREADY include
        // the native speech-bubble background and internal padding. Adding extra fallback padding
        // inflates the overlay into the avatar (left) and HH:mm timestamp (right).
        val minBubbleH = (screenW * 0.088f).toInt()
        val orderedEntries = ArrayList<Pair<Int, DetectedBubble>>(candidateMsgNodes.size + 4)
        val pairedTimeIndices = HashSet<Int>()
        val textMsgGroups = HashSet<Int>()

        for ((idx, n) in candidateMsgNodes.withIndex()) {
            if (n.itemGroupId >= 0) textMsgGroups.add(n.itemGroupId)
            // Check if this node sits directly beneath a quote-card header ("ARTIST的回覆")
            val matchingQuoteHeader = quoteHeaderNodes.firstOrNull { qh ->
                abs(qh.rect.left - n.rect.left) <= (screenW * 0.08f).toInt() &&
                    (n.rect.top - qh.rect.bottom) in -10..(screenW * 0.06f).toInt()
            }
            val isQuoteCard = matchingQuoteHeader != null

            // Prefer exact parent container rect when available:
            // - Regular bubbles: 1:1 match with the chat app's own speech-bubble ViewGroup (`containerRect`)
            // - Quote cards ("ARTIST的回覆"): 1:1 match with the grey quote-card ViewGroup enclosing both
            //   the quote header and fan message (`cardContainerRect`), eliminating double-box borders.
            val baseRect = if (isQuoteCard) {
                val qh = matchingQuoteHeader!!
                n.cardContainerRect?.takeIf { cr ->
                    cr.left <= min(qh.rect.left, n.rect.left) + 2 &&
                        cr.top <= qh.rect.top + 2 &&
                        cr.right >= max(qh.rect.right, n.rect.right) - 2 &&
                        cr.bottom >= n.rect.bottom - 2 &&
                        (cr.bottom - cr.top) <= (n.rect.bottom - qh.rect.top) + (screenW * 0.14f).toInt()
                }
            } else {
                n.containerRect
            }

            val l: Int
            val t: Int
            val r: Int
            val b: Int
            if (baseRect != null) {
                l = baseRect.left.coerceIn(0, screenW - 4)
                t = baseRect.top.coerceIn(chatTop, chatBot - 4)
                r = baseRect.right.coerceIn(l + 4, screenW)
                b = baseRect.bottom.coerceIn(t + 4, chatBot)
            } else {
                val rawTop = if (isQuoteCard) min(matchingQuoteHeader!!.rect.top, n.rect.top) else n.rect.top
                val rawLeft = if (isQuoteCard) min(matchingQuoteHeader!!.rect.left, n.rect.left) else n.rect.left
                val rawRight = if (isQuoteCard) max(matchingQuoteHeader!!.rect.right, n.rect.right) else n.rect.right
                val rawBot = n.rect.bottom

                val px = if (isQuoteCard) (screenW * 0.024f).toInt().coerceIn(10, 28) else 0
                val py = if (isQuoteCard) (screenW * 0.020f).toInt().coerceIn(8, 24) else 0

                l = (rawLeft - px).coerceIn(0, screenW - 4)
                t = (rawTop - py).coerceIn(chatTop, chatBot - 4)
                r = (rawRight + px).coerceIn(l + 4, screenW)
                b = (rawBot + py).coerceIn(t + 4, chatBot)
            }
            val bbox = BoxRect.fromLtrb(l, t, r, b)
            // Skip bubbles squashed into a tiny edge sliver at the very top/bottom of chatRoi
            // (e.g. a message 90% scrolled behind the header or bottom input bar).
            if (bbox.h < (minBubbleH * 0.45f).toInt()) continue

            val clippedTop = n.rect.top <= chatTop + 6
            val clippedBottom = n.rect.bottom >= chatBot - 6

            // Pair HH:mm timestamp: prefer exact same RecyclerView itemGroupId (100% immune to fast-fling
            // y-drift), falling back to spatial proximity only when no same-item timestamp exists.
            val pairedTimeIdx = if (isQuoteCard) {
                null
            } else {
                val sameGroupIdx = if (n.itemGroupId >= 0) {
                    timeNodes.indices
                        .filter { ti -> timeNodes[ti].third == n.itemGroupId }
                        .minByOrNull { ti -> abs(timeNodes[ti].first.bottom - n.rect.bottom) }
                } else {
                    null
                }
                sameGroupIdx ?: timeNodes.indices
                    .filter { ti ->
                        val tr = timeNodes[ti].first
                        tr.left >= n.rect.right - (screenW * 0.04f).toInt() &&
                            tr.top <= n.rect.bottom + (screenW * 0.03f).toInt() &&
                            tr.bottom >= n.rect.top - (screenW * 0.02f).toInt()
                    }
                    .minByOrNull { ti -> abs(timeNodes[ti].first.bottom - n.rect.bottom) }
            }
            if (pairedTimeIdx != null) pairedTimeIndices.add(pairedTimeIdx)
            val pairedTimeMin = pairedTimeIdx?.let { timeNodes[it].second }

            val dividerY = if (isQuoteCard) {
                (matchingQuoteHeader!!.rect.bottom + 2).coerceIn(bbox.top + 12, bbox.bottom - 18)
            } else {
                null
            }

            orderedEntries.add(
                n.adapterRowIndex to DetectedBubble(
                    id = "a11y_$idx",
                    bbox = bbox,
                    replyDividerY = dividerY,
                    bgColor = if (isQuoteCard) Color.rgb(232, 234, 237) else Color.WHITE,
                    fgColor = if (isQuoteCard) Color.rgb(66, 70, 78) else Color.rgb(20, 22, 26),
                    cornerRadius = if (isQuoteCard) (screenW * 0.018f).coerceIn(10f, 24f) else (screenW * 0.019f).coerceIn(12f, 24f),
                    alignment = BubbleAlignment.LEFT,
                    clippedTop = clippedTop,
                    clippedBottom = clippedBottom,
                    visualHash = "a11y_${n.text.hashCode()}_${bbox.top / 8}",
                    ocrText = n.text,
                    isQuoteCard = isQuoteCard,
                    quoteHeaderText = matchingQuoteHeader?.text.orEmpty(),
                    sentTimeMin = pairedTimeMin,
                )
            )
        }

        // 6b. Capture Artist sticker / photo / voice rows as lightweight non-translated timeline anchors
        // so scrolling past tall stickers or photo bursts never breaks the verified chronological chain.
        var mediaIdx = 0
        for (ti in timeNodes.indices) {
            if (ti in pairedTimeIndices) continue
            val (tr, parsedMin, gid) = timeNodes[ti]
            if (gid >= 0 && (gid in textMsgGroups || gid in anyTextRowGroups)) continue
            // Skip right-aligned user's own messages (their HH:mm sits on the left side of the bubble)
            if (tr.left < (screenW * 0.24f).toInt()) continue
            val mediaRect = if (gid >= 0) rowMediaRects[gid] else null
            val isVoice = gid >= 0 && gid in rowVoiceNote
            // Require an actual media/voice view in this row; never synthesize `[圖片/媒體]` from a lone HH:mm
            if (!isVoice && mediaRect == null) continue

            val label = when {
                isVoice -> "[語音訊息]"
                mediaRect != null && mediaRect.width() < (screenW * 0.48f).toInt() -> "[貼圖]"
                else -> "[圖片/媒體]"
            }
            val l = (mediaRect?.left ?: (screenW * 0.14f).toInt()).coerceIn(0, screenW - 8)
            val t = (mediaRect?.top ?: (tr.top - (screenW * 0.12f).toInt())).coerceIn(chatTop, chatBot - 8)
            val r = (mediaRect?.right ?: (tr.left - 8)).coerceIn(l + 8, screenW)
            val b = (mediaRect?.bottom ?: tr.bottom).coerceIn(t + 8, chatBot)
            val bbox = BoxRect.fromLtrb(l, t, r, b)
            val rowIdx = if (gid >= 0) (rowAdapterIndex[gid] ?: -1) else -1
            orderedEntries.add(
                rowIdx to DetectedBubble(
                    id = "a11y_media_${mediaIdx++}",
                    bbox = bbox,
                    bgColor = Color.TRANSPARENT,
                    fgColor = Color.TRANSPARENT,
                    cornerRadius = 0f,
                    alignment = BubbleAlignment.LEFT,
                    clippedTop = bbox.top <= chatTop + 6,
                    clippedBottom = bbox.bottom >= chatBot - 6,
                    visualHash = "a11y_media_${label.hashCode()}_${parsedMin}_${bbox.top / 16}",
                    ocrText = label,
                    isMediaAnchor = true,
                    sentTimeMin = parsedMin,
                )
            )
        }

        val sortedEntries = if (useAdapterOrder && orderedEntries.all { it.first >= 0 }) {
            if (reverseRowOrder) {
                orderedEntries.sortedWith(compareByDescending<Pair<Int, DetectedBubble>> { it.first }.thenBy { it.second.bbox.top })
            } else {
                orderedEntries.sortedWith(compareBy<Pair<Int, DetectedBubble>> { it.first }.thenBy { it.second.bbox.top })
            }
        } else {
            orderedEntries.sortedBy { it.second.bbox.top }
        }
        val bubbles = ArrayList<DetectedBubble>(sortedEntries.map { it.second })

        // Link each quote card directly above a reply bubble as `replyToText`
        val maxGap = (screenW * 0.075f).toInt()
        val maxDx = (screenW * 0.08f).toInt()
        for (i in bubbles.indices) {
            val cur = bubbles[i]
            if (!cur.isQuoteCard) continue
            val next = bubbles.getOrNull(i + 1) ?: continue
            if (!next.isQuoteCard &&
                abs(next.bbox.left - cur.bbox.left) <= maxDx &&
                (next.bbox.top - cur.bbox.bottom) in -12..maxGap &&
                next.replyToText.isBlank()
            ) {
                bubbles[i + 1] = next.copy(replyToText = cur.ocrText)
            }
        }

        // Torn-frame guard: during ultra-fast RecyclerView flings, getBoundsInScreen() can return
        // stale/recycled out-of-order y coordinates EVEN when adapterRowIndex is present. If we let
        // a torn frame reach TimelineOrderer, comparing torn centerY against dateDivider.y misassigns
        // dates and creates duplicate rows across adjacent days. Reject any frame with inverted y or
        // backward HH:mm jump without a date divider between them.
        val sortedDividersWithRow = dateDividers.sortedBy { it.first }
        val sortedDividers = sortedDividersWithRow.map { it.first to it.second }
        if (useAdapterOrder && sortedDividersWithRow.isNotEmpty()) {
            for ((divY, _, divRow) in sortedDividersWithRow) {
                if (divRow < 0) continue
                for ((bRow, b) in sortedEntries) {
                    if (bRow < 0 || bRow == divRow) continue
                    val bY = b.bbox.top + b.bbox.h / 2
                    val bubbleBeforeDiv = if (reverseRowOrder) bRow > divRow else bRow < divRow
                    val inverted = if (bubbleBeforeDiv) bY > divY + 24 else bY < divY - 24
                    if (inverted) {
                        return AccessibilityScreenSnapshot(
                            packageName = pkg,
                            rawHeaderTitle = rawHeaderTitle,
                            chatRoi = chatRoi,
                            bubbles = emptyList(),
                            dateDividers = emptyList(),
                            inputDraftText = inputDraft,
                            totalNodeCount = totalNodes,
                            hasBottomInputBar = hasBottomInputBar,
                            rejectReason = "torn_frame_div_inv:${bY}vs${divY}",
                            rawTextSample = rawSample,
                        )
                    }
                }
            }
        }
        if (bubbles.size >= 2) {
            var prevCenterY = Int.MIN_VALUE
            var prevTime: Int? = null
            var prevTimeY = Int.MIN_VALUE
            for (b in bubbles) {
                val curY = b.bbox.top + b.bbox.h / 2
                if (prevCenterY != Int.MIN_VALUE && curY < prevCenterY - 24) {
                    return AccessibilityScreenSnapshot(
                        packageName = pkg,
                        rawHeaderTitle = rawHeaderTitle,
                        chatRoi = chatRoi,
                        bubbles = emptyList(),
                        dateDividers = emptyList(),
                        inputDraftText = inputDraft,
                        totalNodeCount = totalNodes,
                        hasBottomInputBar = hasBottomInputBar,
                        rejectReason = "torn_frame_y_inv:${prevCenterY}->$curY",
                        rawTextSample = rawSample,
                    )
                }
                prevCenterY = curY

                val hasDivBetween = sortedDividers.any { (dy, _) -> dy in prevTimeY..curY }
                if (hasDivBetween) {
                    prevTime = null
                }
                val curT = b.sentTimeMin
                if (curT != null && prevTime != null) {
                    val backDelta = prevTime - curT
                    if (backDelta in 1..360) {
                        return AccessibilityScreenSnapshot(
                            packageName = pkg,
                            rawHeaderTitle = rawHeaderTitle,
                            chatRoi = chatRoi,
                            bubbles = emptyList(),
                            dateDividers = emptyList(),
                            inputDraftText = inputDraft,
                            totalNodeCount = totalNodes,
                            hasBottomInputBar = hasBottomInputBar,
                            rejectReason = "torn_frame_time_inv:${prevTime}->$curT",
                            rawTextSample = rawSample,
                        )
                    }
                }
                if (curT != null) {
                    prevTime = curT
                    prevTimeY = curY
                }
            }
        }

        fun fmtR(r: Rect?): String = if (r == null) "null" else "(${r.left},${r.top},${r.right},${r.bottom})"
        val geoSample = candidateMsgNodes.take(2).mapIndexed { i, n ->
            val b = bubbles.getOrNull(i)?.bbox
            val bStr = if (b == null) "null" else "(${b.left},${b.top},${b.right},${b.bottom})"
            "#${i} txt=${fmtR(n.rect)} c=${fmtR(n.containerRect)} p0=${fmtR(n.parent0Rect)} p1=${fmtR(n.parent1Rect)} box=$bStr"
        }.joinToString(" | ")

        return AccessibilityScreenSnapshot(
            packageName = pkg,
            rawHeaderTitle = rawHeaderTitle,
            chatRoi = chatRoi,
            bubbles = bubbles,
            dateDividers = sortedDividers,
            inputDraftText = inputDraft,
            totalNodeCount = totalNodes,
            hasBottomInputBar = hasBottomInputBar,
            rejectReason = "",
            rawTextSample = rawSample,
            timestampRects = timeNodes.map { (tr, _, _) -> BoxRect.fromLtrb(tr.left, tr.top, tr.right, tr.bottom) },
            debugGeometry = geoSample,
            isAtChatBottom = bestListAtBottom,
        )
    }

    internal fun parseTimeMinutes(raw: String): Int? {
        val t = raw.trim()
        val m = TIME_ONLY_REGEX.matchEntire(t) ?: return null
        var h = m.groupValues[1].toIntOrNull() ?: return null
        val min = m.groupValues[2].toIntOrNull() ?: return null
        if (min !in 0..59) return null
        val isPm = t.contains("오후") || t.contains("下午") || t.contains("PM", ignoreCase = true)
        val isAm = t.contains("오전") || t.contains("上午") || t.contains("AM", ignoreCase = true)
        if (isPm && h in 1..11) h += 12
        else if (isAm && h == 12) h = 0
        if (h !in 0..23) return null
        return h * 60 + min
    }

    private fun isBannerOrBadgeNoise(text: String): Boolean {
        val t = text.trim()
        if (t.isEmpty()) return true
        val lower = t.lowercase()
        if (lower.startsWith("bubble") && t.length <= 20) return true
        if (lower.startsWith("+") && t.length <= 6) return true
        if (Regex("""^d\s*\+\s*\d+$""", RegexOption.IGNORE_CASE).matches(t)) return true
        if (lower == "happy" || lower == "anniversary" || lower == "happy anniversary") return true
        if (lower.contains("sent a special message") || t.contains("發送了特別訊息") || t.contains("发送了特别消息") || t.contains("특별한 메시지를 보냈습니다")) return true
        if (Regex("""^\d+(?:\.\d+)?\s*(kb|mb|gb)$""", RegexOption.IGNORE_CASE).matches(t)) return true
        return false
    }

    private fun readParentRects(node: AccessibilityNodeInfo): Pair<Rect?, Rect?> {
        val p0 = runCatching { node.parent }.getOrNull() ?: return null to null
        val r0 = Rect().also { p0.getBoundsInScreen(it) }
        val p1 = runCatching { p0.parent }.getOrNull()
        val r1 = p1?.let { Rect().also { r -> it.getBoundsInScreen(r) } }
        @Suppress("DEPRECATION")
        runCatching { p1?.recycle() }
        @Suppress("DEPRECATION")
        runCatching { p0.recycle() }
        return r0 to r1
    }

    /**
     * Walks up at most 2 parent ViewGroups from a message TextView to find the exact speech-bubble
     * background container rect (strictly excluding full-row containers that include avatar/header/time).
     */
    private fun findBubbleContainerRect(
        node: AccessibilityNodeInfo,
        textRect: Rect,
        screenW: Int,
        screenH: Int,
    ): Rect? {
        var best: Rect? = null
        var cur: AccessibilityNodeInfo? = runCatching { node.parent }.getOrNull()
        var level = 0
        val maxLeftExtra = (screenW * 0.032f).toInt()
        val maxRightExtra = (screenW * 0.032f).toInt()
        val maxVertExtra = (screenW * 0.028f).toInt()
        val maxContainerW = min((screenW * 0.78f).toInt(), textRect.width() + (screenW * 0.064f).toInt())
        val maxContainerH = textRect.height() + (screenW * 0.056f).toInt()

        while (cur != null && level < 2) {
            val pr = Rect()
            cur.getBoundsInScreen(pr)
            val valid = cur.childCount <= 1 &&
                pr.left <= textRect.left + 2 &&
                pr.top <= textRect.top + 2 &&
                pr.right >= textRect.right - 2 &&
                pr.bottom >= textRect.bottom - 2 &&
                (pr.width() > textRect.width() + 2 || pr.height() > textRect.height() + 2) &&
                pr.width() <= maxContainerW &&
                pr.height() <= maxContainerH &&
                pr.top >= 0 && pr.bottom <= screenH &&
                (textRect.left - pr.left) <= maxLeftExtra &&
                (pr.right - textRect.right) <= maxRightExtra &&
                (textRect.top - pr.top) <= maxVertExtra &&
                (pr.bottom - textRect.bottom) <= maxVertExtra
            if (valid) {
                best = pr
                // Stop at the innermost parent that already encloses the text with real speech-bubble
                // padding, rather than climbing into a wider outer row wrapper.
                if (pr.width() >= textRect.width() + 8 && pr.height() >= textRect.height() + 8) {
                    break
                }
            }
            val next = runCatching { cur.parent }.getOrNull()
            @Suppress("DEPRECATION")
            runCatching { cur.recycle() }
            cur = next
            level++
        }
        if (cur != null) {
            @Suppress("DEPRECATION")
            runCatching { cur.recycle() }
        }
        return best
    }

    /**
     * Walks up at most 3 parent ViewGroups to find the exact outer quote-card container
     * (enclosing both the "ARTIST的回覆" header and the quoted fan message body, without grabbing
     * the full-width chat row that includes avatar/nickname).
     */
    private fun findQuoteCardContainerRect(
        node: AccessibilityNodeInfo,
        textRect: Rect,
        screenW: Int,
        screenH: Int,
    ): Rect? {
        var best: Rect? = null
        var cur: AccessibilityNodeInfo? = runCatching { node.parent }.getOrNull()
        var level = 0
        val maxLeftExtra = (screenW * 0.08f).toInt()
        val maxRightExtra = (screenW * 0.16f).toInt()
        val maxTopExtra = (screenW * 0.16f).toInt()
        val maxBotExtra = (screenW * 0.08f).toInt()
        val maxCardW = (screenW * 0.80f).toInt()

        while (cur != null && level < 3) {
            val pr = Rect()
            cur.getBoundsInScreen(pr)
            val valid = pr.left <= textRect.left + 2 &&
                pr.top <= textRect.top + 2 &&
                pr.right >= textRect.right - 2 &&
                pr.bottom >= textRect.bottom - 2 &&
                pr.width() <= maxCardW &&
                pr.top >= 0 && pr.bottom <= screenH &&
                (textRect.left - pr.left) <= maxLeftExtra &&
                (pr.right - textRect.right) <= maxRightExtra &&
                (textRect.top - pr.top) <= maxTopExtra &&
                (pr.bottom - textRect.bottom) <= maxBotExtra
            if (valid) {
                best = pr
                // Stop at the innermost parent that already encloses the text with real speech-bubble
                // padding, rather than climbing into a wider outer row wrapper.
                if (pr.width() >= textRect.width() + 8 && pr.height() >= textRect.height() + 8) {
                    break
                }
            }
            val next = runCatching { cur.parent }.getOrNull()
            @Suppress("DEPRECATION")
            runCatching { cur.recycle() }
            cur = next
            level++
        }
        if (cur != null) {
            @Suppress("DEPRECATION")
            runCatching { cur.recycle() }
        }
        return best
    }
}
