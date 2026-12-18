"""4-level anti-overlap layout solver for in-place chat bubble replacement.

Levels (in priority order):
  1. Fit translated text inside the original bubble's width and height.
  2. Expand the opaque pill horizontally into adjacent empty space (keeping height fixed).
  3. Gently shrink font size (down to min_font_ratio) to fit without vertical expansion.
  4. Grow vertically ONLY into verified collision-free slack (respecting ARTIST label guard),
     otherwise cleanly truncate with '…' so adjacent bubbles/elements never overlap.
"""

from __future__ import annotations

import math
import statistics
import unicodedata
from typing import Protocol, Sequence

from .config import OverlayConfig
from .models import DetectedBubble, PlacedBubble, Rect, TranslationItem

_NO_LINE_START = set("，。！？、；：）」』】》〉…,.!?;:)]}%~")
_NO_LINE_END = set("（「『【《〈([{")


class TextMeasurer(Protocol):
    def measure_width(self, text: str, font_size_px: float) -> float: ...


class ApproxTextMeasurer:
    """Fast heuristic measurer for headless tests (in UI, QtTextMeasurer is used)."""

    def measure_width(self, text: str, font_size_px: float) -> float:
        total = 0.0
        for ch in text:
            if ch.isspace():
                total += 0.30
            elif unicodedata.east_asian_width(ch) in ("W", "F"):
                total += 1.00
            else:
                total += 0.56
        return total * font_size_px


def _tokenize(text: str) -> list[str]:
    """Split text into atomic tokens: CJK chars individually, ASCII words together."""
    tokens: list[str] = []
    buf: list[str] = []
    for ch in text:
        if ch == "\n":
            if buf:
                tokens.append("".join(buf))
                buf.clear()
            tokens.append("\n")
        elif ch.isascii() and (ch.isalnum() or ch in ("'", "-", "_")):
            buf.append(ch)
        else:
            if buf:
                tokens.append("".join(buf))
                buf.clear()
            tokens.append(ch)
    if buf:
        tokens.append("".join(buf))
    return tokens


def wrap_text(
    text: str,
    max_width_px: float,
    font_size_px: float,
    measurer: TextMeasurer,
    trailing_reserve_px: float = 0.0,
) -> list[str]:
    """Wrap mixed CJK/Latin text cleanly inside max_width_px."""
    if not text:
        return [""]
    max_w = max(font_size_px * 1.1, max_width_px)
    tokens = _tokenize(text.strip())
    lines: list[str] = []
    cur = ""

    for tok in tokens:
        if tok == "\n":
            lines.append(cur.rstrip())
            cur = ""
            continue
        if not cur and tok.isspace():
            continue
        candidate = cur + tok
        if measurer.measure_width(candidate, font_size_px) <= max_w:
            cur = candidate
            continue

        if not cur:
            # Single long ASCII token wider than max_w -> split by character
            part = ""
            for ch in tok:
                if part and measurer.measure_width(part + ch, font_size_px) > max_w:
                    lines.append(part)
                    part = ch
                else:
                    part += ch
            cur = part
            continue

        # Simple CJK kinsoku (避頭尾): never strand closing punctuation at line start
        if tok in _NO_LINE_START:
            if len(cur) >= 2 and cur[-1] not in _NO_LINE_END:
                lines.append(cur[:-1].rstrip())
                cur = cur[-1] + tok
                continue
            if measurer.measure_width(candidate, font_size_px) <= max_w * 1.18:
                lines.append(candidate)
                cur = ""
                continue
        if len(cur) >= 2 and cur[-1] in _NO_LINE_END:
            lines.append(cur[:-1].rstrip())
            cur = cur[-1] + tok
            continue

        lines.append(cur.rstrip())
        cur = "" if tok.isspace() else tok

    if cur or not lines:
        lines.append(cur.rstrip())

    # Reserve trailing horizontal room on the last line for preserved inline emoji patches
    if trailing_reserve_px > 0 and lines:
        last_w = measurer.measure_width(lines[-1], font_size_px)
        if last_w + trailing_reserve_px > max_w:
            lines.append("")

    return lines


def truncate_lines(
    lines: list[str],
    max_lines: int,
    max_width_px: float,
    font_size_px: float,
    measurer: TextMeasurer,
) -> tuple[list[str], bool]:
    if max_lines <= 0:
        max_lines = 1
    if len(lines) <= max_lines:
        return lines, False
    kept = list(lines[:max_lines])
    # Merge a little context from dropped line if last kept line is short
    last = kept[-1]
    if len(lines) > max_lines and lines[max_lines]:
        last = (last + lines[max_lines]).strip()
    ell = "…"
    while last and measurer.measure_width(last + ell, font_size_px) > max_width_px:
        last = last[:-1].rstrip()
    kept[-1] = (last + ell) if last else ell
    return kept, True


def estimate_base_font_px(bubbles: Sequence[DetectedBubble], display_width: int) -> float:
    """Infer crisp base font size in physical px from median single-line bubble height."""
    single_heights = [
        b.bbox.h
        for b in bubbles
        if not b.clipped_top
        and not b.clipped_bottom
        and b.bbox.h <= max(28, int(display_width * 0.145))
    ]
    if single_heights:
        base = statistics.median(single_heights) * 0.44
    else:
        base = display_width * 0.044
    return float(max(13.0, min(30.0, base)))


def _emoji_reserve_width(bubble: DetectedBubble, font_size_px: float) -> float:
    count = min(3, len(bubble.emoji_patches))
    if count <= 0:
        return 0.0
    emoji_sz = font_size_px * 1.05
    return font_size_px * 0.25 + count * (emoji_sz + 2.0)


def _compute_padding(
    bubble: DetectedBubble, font_size_px: float, display_width: int
) -> tuple[float, float]:
    pad_x = max(7.0, min(18.0, display_width * 0.030))
    pad_y = max(4.0, min(12.0, font_size_px * 0.28))
    return pad_x, pad_y


def _max_horizontal_span(
    bubble: DetectedBubble,
    chat_roi: Rect,
    obstacles: Sequence[Rect],
    all_bubbles: Sequence[DetectedBubble],
    max_width_ratio: float,
) -> tuple[int, int]:
    """Return allowed (min_left, max_right) for horizontal slack expansion."""
    r = bubble.bbox
    margin = max(8, int(chat_roi.w * 0.035))
    cap_w = max(r.w, int(chat_roi.w * max_width_ratio))

    if bubble.alignment == "left":
        min_left = r.left
        max_right = min(chat_roi.right - margin, r.left + cap_w)
        # Never expand into another element sitting on the same horizontal band
        for obs in obstacles:
            if obs.bottom > r.top and obs.top < r.bottom and obs.left >= r.right:
                max_right = min(max_right, obs.left - 4)
        for ob in all_bubbles:
            if ob is bubble:
                continue
            orr = ob.bbox
            if orr.bottom > r.top and orr.top < r.bottom and orr.left >= r.right:
                max_right = min(max_right, orr.left - 4)
        return min_left, max(r.right, max_right)

    # Right-aligned bubble expands leftward if user enabled translate_user_messages
    max_right = r.right
    min_left = max(chat_roi.left + margin, r.right - cap_w)
    for obs in obstacles:
        if obs.bottom > r.top and obs.top < r.bottom and obs.right <= r.left:
            min_left = max(min_left, obs.right + 4)
    for ob in all_bubbles:
        if ob is bubble:
            continue
        orr = ob.bbox
        if orr.bottom > r.top and orr.top < r.bottom and orr.right <= r.left:
            min_left = max(min_left, orr.right + 4)
    return min(r.left, min_left), max_right


def _safe_bottom_bound(
    bubble: DetectedBubble,
    span_left: int,
    span_right: int,
    chat_roi: Rect,
    obstacles: Sequence[Rect],
    later_bubbles: Sequence[DetectedBubble],
    min_gap: int,
) -> int:
    """Compute the lowest y this bubble may grow to without touching anything below."""
    r = bubble.bbox
    if bubble.clipped_bottom:
        return r.bottom

    limit = chat_roi.bottom - 2
    artist_header_threshold = int(chat_roi.w * 0.075)
    artist_header_guard = int(chat_roi.w * 0.048)

    for ob in later_bubbles:
        orr = ob.bbox
        if orr.top < r.bottom - 2:
            continue
        if orr.right <= span_left or orr.left >= span_right:
            continue
        gap = orr.top - r.bottom
        # Leave space for the 'ARTIST <name>' label sitting above a new sender group
        guard = (
            max(min_gap, artist_header_guard)
            if (ob.alignment == "left" and gap >= artist_header_threshold)
            else min_gap
        )
        limit = min(limit, orr.top - guard)

    for obs in obstacles:
        if obs.top < r.bottom - 2:
            continue
        if obs.right <= span_left or obs.left >= span_right:
            continue
        limit = min(limit, obs.top - min_gap)

    return max(r.bottom, limit)


def _content_height(num_lines: int, font_size_px: float) -> tuple[float, float]:
    line_h = font_size_px * 1.24
    if num_lines <= 1:
        return font_size_px * 1.12, line_h
    return (num_lines - 1) * line_h + font_size_px * 1.12, line_h


def _make_rect_for_width(bubble: DetectedBubble, width: int, height: int) -> Rect:
    r = bubble.bbox
    w = max(r.w, width)
    h = max(r.h, height)
    if bubble.alignment == "right":
        return Rect(r.right - w, r.top, w, h)
    return Rect(r.left, r.top, w, h)


def solve_layout(
    bubbles: Sequence[DetectedBubble],
    items: Sequence[tuple[str, TranslationItem | None, bool]],
    chat_roi: Rect,
    obstacles: Sequence[Rect],
    cfg: OverlayConfig,
    measurer: TextMeasurer,
) -> list[PlacedBubble]:
    """Compute non-overlapping PlacedBubble rectangles for all detected bubbles.

    `items` must be aligned 1-to-1 with `bubbles`: (cache_key, translation_or_None, is_loading).
    """
    if not bubbles:
        return []

    base_font = estimate_base_font_px(bubbles, chat_roi.w)
    min_font = max(11.0, base_font * max(0.65, min(1.0, cfg.min_font_ratio)))
    min_gap = max(2, int(cfg.min_vertical_gap_px))

    placed: list[PlacedBubble] = []
    # Also respect previously placed bubbles in case an earlier one expanded downward
    placed_rects: list[Rect] = []

    for i, bubble in enumerate(bubbles):
        key, tr, is_loading = items[i]
        orig = bubble.bbox
        pad_x0, pad_y0 = _compute_padding(bubble, base_font, chat_roi.w)

        if tr is None or is_loading:
            placed_rect = Rect(orig.x, orig.y, orig.w, orig.h)
            placed.append(
                PlacedBubble(
                    bubble_key=key,
                    source=bubble.ocr_text,
                    translation="",
                    tone_note="",
                    slang_notes=[],
                    orig_rect=orig,
                    draw_rect=placed_rect,
                    text_rect=Rect(
                        int(round(orig.x + pad_x0)),
                        int(round(orig.y + pad_y0)),
                        max(4, int(round(orig.w - 2 * pad_x0))),
                        max(4, int(round(orig.h - 2 * pad_y0))),
                    ),
                    bg_rgb=bubble.bg_rgb,
                    fg_rgb=bubble.fg_rgb,
                    corner_radius=bubble.corner_radius,
                    font_size_px=base_font,
                    lines=[],
                    line_height_px=base_font * 1.24,
                    is_loading=bool(is_loading),
                    clipped_top=bubble.clipped_top,
                    clipped_bottom=bubble.clipped_bottom,
                )
            )
            placed_rects.append(placed_rect)
            continue

        text = tr.translation.strip()
        span_l, span_r = _max_horizontal_span(
            bubble, chat_roi, obstacles, bubbles, cfg.max_bubble_width_ratio
        )
        max_w = max(orig.w, span_r - span_l)
        later = bubbles[i + 1 :]

        chosen: tuple[float, int, list[str], float] | None = None  # (font, w, lines, line_h)

        def try_fit(font_px: float, target_w: int, target_h: int) -> tuple[list[str], float, int] | None:
            px, py = _compute_padding(bubble, font_px, chat_roi.w)
            inner_w = max(font_px * 1.1, target_w - 2 * px)
            emoji_res = _emoji_reserve_width(bubble, font_px)
            lines = wrap_text(text, inner_w, font_px, measurer, trailing_reserve_px=emoji_res)
            ch_needed, lh = _content_height(len(lines), font_px)
            if ch_needed + 2 * py <= target_h + 1.0:
                # Tightest pill width >= orig.w that still fits these exact lines
                widest = max(measurer.measure_width(ln, font_px) for ln in lines)
                if emoji_res > 0:
                    last_w = measurer.measure_width(lines[-1], font_px) + emoji_res
                    widest = max(widest, last_w)
                tight_w = max(orig.w, min(target_w, int(math.ceil(widest + 2 * px + 2.0))))
                return lines, lh, tight_w
            return None

        # Level 1: fit inside original bubble rect at base font
        fit1 = try_fit(base_font, orig.w, orig.h)
        if fit1 is not None:
            chosen = (base_font, orig.w, fit1[0], fit1[1])

        # Level 2: expand horizontally into adjacent empty space at base font
        if chosen is None and max_w > orig.w:
            fit2 = try_fit(base_font, max_w, orig.h)
            if fit2 is not None:
                chosen = (base_font, fit2[2], fit2[0], fit2[1])

        # Level 3: gently shrink font size (still keeping original height)
        if chosen is None:
            scale = 0.94
            while scale >= cfg.min_font_ratio - 1e-6:
                f_px = max(min_font, base_font * scale)
                # Prefer original width first at slightly smaller font, then expanded width
                fit_o = try_fit(f_px, orig.w, orig.h)
                if fit_o is not None:
                    chosen = (f_px, orig.w, fit_o[0], fit_o[1])
                    break
                if max_w > orig.w:
                    fit_e = try_fit(f_px, max_w, orig.h)
                    if fit_e is not None:
                        chosen = (f_px, fit_e[2], fit_e[0], fit_e[1])
                        break
                scale -= 0.04

        truncated = False
        if chosen is not None:
            f_px, draw_w, lines, lh = chosen
            draw_h = orig.h
        else:
            # Level 4: safe vertical expansion ONLY into verified slack, else truncate with '…'
            f_px = min_font
            draw_w = max_w
            px, py = _compute_padding(bubble, f_px, chat_roi.w)
            inner_w = max(f_px * 1.1, draw_w - 2 * px)
            emoji_res = _emoji_reserve_width(bubble, f_px)
            lines = wrap_text(text, inner_w, f_px, measurer, trailing_reserve_px=emoji_res)
            ch_needed, lh = _content_height(len(lines), f_px)
            needed_h = int(math.ceil(ch_needed + 2 * py))

            safe_bot = _safe_bottom_bound(
                bubble, span_l, span_r, chat_roi, obstacles, later, min_gap
            )
            max_h = max(orig.h, safe_bot - orig.top)
            if needed_h <= max_h:
                draw_h = max(orig.h, needed_h)
            else:
                draw_h = max_h
                avail_h = max(f_px, draw_h - 2 * py)
                max_lines = max(1, int(math.floor((avail_h - f_px * 1.12) / lh)) + 1)
                lines, truncated = truncate_lines(lines, max_lines, inner_w, f_px, measurer)

        draw_rect = _make_rect_for_width(bubble, draw_w, draw_h)

        # Avoid awkwardly slicing right through the middle of the narrow 'A' icon when expanding
        expanded_right = draw_rect.right > orig.right + 1
        if expanded_right and bubble.icon_rect is not None:
            ir = bubble.icon_rect
            if ir.left < draw_rect.right < ir.right + 4 and ir.right + 4 <= span_r:
                draw_rect = Rect(draw_rect.x, draw_rect.y, ir.right + 4 - draw_rect.x, draw_rect.h)

        # Final hard clamp so draw_rect can never intrude on an already-placed bubble above
        for pr in placed_rects:
            if draw_rect.intersects(pr):
                new_top = max(draw_rect.top, pr.bottom + min_gap)
                if new_top < draw_rect.bottom - 10:
                    draw_rect = Rect.from_ltrb(draw_rect.left, new_top, draw_rect.right, draw_rect.bottom)

        px, py = _compute_padding(bubble, f_px, chat_roi.w)
        text_rect = Rect(
            int(round(draw_rect.left + px)),
            int(round(draw_rect.top + py)),
            max(4, int(round(draw_rect.w - 2 * px))),
            max(4, int(round(draw_rect.h - 2 * py))),
        )

        placed.append(
            PlacedBubble(
                bubble_key=key,
                source=tr.source or bubble.ocr_text,
                translation=text,
                tone_note=tr.tone_note,
                slang_notes=list(tr.slang_notes),
                orig_rect=orig,
                draw_rect=draw_rect,
                text_rect=text_rect,
                bg_rgb=bubble.bg_rgb,
                fg_rgb=bubble.fg_rgb,
                corner_radius=bubble.corner_radius,
                font_size_px=f_px,
                lines=lines,
                line_height_px=lh,
                truncated=truncated,
                has_notes=bool(tr.tone_note or tr.slang_notes),
                is_loading=False,
                expanded_right=expanded_right,
                clipped_top=bubble.clipped_top,
                clipped_bottom=bubble.clipped_bottom,
                emoji_patches=list(bubble.emoji_patches),
            )
        )
        placed_rects.append(draw_rect)

    return placed
