"""OpenCV-based chat ROI detection, bubble segmentation, emoji extraction, and scroll diffing."""

from __future__ import annotations

import hashlib
from typing import Literal

import cv2
import numpy as np

from .models import DetectedBubble, DetectionResult, EmojiPatch, Rect


def is_frame_blank(frame_bgr: np.ndarray, roi: Rect | None = None) -> bool:
    if frame_bgr is None or frame_bgr.size == 0:
        return True
    sub = frame_bgr
    if roi is not None and roi.w > 10 and roi.h > 10:
        sub = frame_bgr[roi.top : roi.bottom, roi.left : roi.right]
    if sub.size == 0:
        return True
    return int(sub.max()) <= 5


def detect_chat_roi(frame_bgr: np.ndarray) -> Rect:
    """Dynamically locate the scrollable chat region between header bar and input bar."""
    h, w = frame_bgr.shape[:2]
    hsv = cv2.cvtColor(frame_bgr, cv2.COLOR_BGR2HSV)
    gray = hsv[:, :, 2]
    sat = hsv[:, :, 1]
    white_mask = (gray > 230) & (sat < 30)
    white_frac = white_mask.mean(axis=1)

    # 1. Top header bottom: find last white-bar row followed by >=6 non-white rows
    top_default = int(h * 0.145)
    top_y: int | None = None
    scan_top_start = int(h * 0.04)
    scan_top_end = int(h * 0.30)
    run_non_white = 0
    for y in range(scan_top_end, scan_top_start - 1, -1):
        if white_frac[y] < 0.60:
            run_non_white += 1
        elif white_frac[y] > 0.72 and run_non_white >= 6:
            top_y = y + 1
            break
        else:
            run_non_white = 0

    # Handle light-on-light mode (pure white wallpaper) via horizontal divider line
    if top_y is None:
        row_mean = gray.astype(np.float32).mean(axis=1)
        band = row_mean[int(h * 0.10) : int(h * 0.24)]
        if band.size > 4:
            grad = np.abs(np.diff(band))
            idx = int(np.argmax(grad))
            if grad[idx] > 4.0:
                top_y = int(h * 0.10) + idx + 1
    if top_y is None:
        top_y = top_default

    # 2. Bottom input bar top: find highest white-bar row preceded above by >=6 non-white rows
    bot_default = int(h * 0.915)
    bot_y: int | None = None
    scan_bot_start = int(h * 0.76)
    scan_bot_end = h - 1
    run_non_white = 0
    for y in range(scan_bot_start, scan_bot_end + 1):
        if white_frac[y] < 0.60:
            run_non_white += 1
        elif white_frac[y] > 0.72 and run_non_white >= 6:
            bot_y = y
            break
        else:
            run_non_white = 0

    if bot_y is None:
        row_mean = gray.astype(np.float32).mean(axis=1)
        band = row_mean[int(h * 0.84) : int(h * 0.96)]
        if band.size > 4:
            grad = np.abs(np.diff(band))
            idx = int(np.argmax(grad))
            if grad[idx] > 4.0:
                bot_y = int(h * 0.84) + idx
    if bot_y is None:
        bot_y = bot_default

    if bot_y - top_y < int(h * 0.35):
        top_y, bot_y = top_default, bot_default

    return Rect(0, max(0, top_y), w, max(1, min(h, bot_y) - max(0, top_y)))


def _sample_ring_colors(
    chat_bgr: np.ndarray,
    x: int,
    y: int,
    w: int,
    h: int,
    clipped_top: bool,
    clipped_bottom: bool,
) -> tuple[np.ndarray, float, int]:
    """Return (median_inner_bgr, inner_mad, sharp_outer_step_count)."""
    ch, cw = chat_bgr.shape[:2]
    inset = max(2, min(4, min(w, h) // 10))
    outset = 3
    hx0 = x + int(w * 0.25)
    hx1 = max(hx0 + 1, x + int(w * 0.75))
    vy0 = y + int(h * 0.25)
    vy1 = max(vy0 + 1, y + int(h * 0.75))

    inner_samples = []
    outer_pairs = []

    if not clipped_top and y + inset < ch:
        in_t = chat_bgr[y + inset, hx0:hx1]
        inner_samples.append(in_t)
        if y - outset >= 0:
            outer_pairs.append((in_t, chat_bgr[y - outset, hx0:hx1]))
    if not clipped_bottom and y + h - 1 - inset >= 0:
        in_b = chat_bgr[y + h - 1 - inset, hx0:hx1]
        inner_samples.append(in_b)
        if y + h - 1 + outset < ch:
            outer_pairs.append((in_b, chat_bgr[y + h - 1 + outset, hx0:hx1]))
    if x + inset < cw:
        in_l = chat_bgr[vy0:vy1, x + inset]
        inner_samples.append(in_l)
        if x - outset >= 0:
            outer_pairs.append((in_l, chat_bgr[vy0:vy1, x - outset]))
    if x + w - 1 - inset >= 0:
        in_r = chat_bgr[vy0:vy1, x + w - 1 - inset]
        inner_samples.append(in_r)
        if x + w - 1 + outset < cw:
            outer_pairs.append((in_r, chat_bgr[vy0:vy1, x + w - 1 + outset]))

    if not inner_samples:
        return np.array([255, 255, 255], dtype=np.float32), 999.0, 0

    all_in = np.concatenate(inner_samples, axis=0).astype(np.float32)
    med = np.median(all_in, axis=0)
    mad = float(np.median(np.abs(all_in - med)))

    steps: list[float] = []
    for in_s, out_s in outer_pairs:
        diff = np.abs(in_s.astype(np.float32) - out_s.astype(np.float32)).max(axis=1)
        steps.append(float(np.median(diff)))
    return med, mad, int(sum(1 for s in steps if s >= 18.0))


def _estimate_outer_step_count_subtle(
    chat_bgr: np.ndarray,
    x: int,
    y: int,
    w: int,
    h: int,
    clipped_top: bool,
    clipped_bottom: bool,
    threshold: float = 11.0,
) -> int:
    ch, cw = chat_bgr.shape[:2]
    inset = max(2, min(4, min(w, h) // 10))
    outset = 3
    hx0 = x + int(w * 0.25)
    hx1 = max(hx0 + 1, x + int(w * 0.75))
    vy0 = y + int(h * 0.25)
    vy1 = max(vy0 + 1, y + int(h * 0.75))
    count = 0
    if not clipped_top and y - outset >= 0 and y + inset < ch:
        if float(np.median(np.abs(chat_bgr[y + inset, hx0:hx1].astype(np.float32) - chat_bgr[y - outset, hx0:hx1].astype(np.float32)).max(axis=1))) >= threshold:
            count += 1
    if not clipped_bottom and y + h - 1 + outset < ch and y + h - 1 - inset >= 0:
        if float(np.median(np.abs(chat_bgr[y + h - 1 - inset, hx0:hx1].astype(np.float32) - chat_bgr[y + h - 1 + outset, hx0:hx1].astype(np.float32)).max(axis=1))) >= threshold:
            count += 1
    if x - outset >= 0 and x + inset < cw:
        if float(np.median(np.abs(chat_bgr[vy0:vy1, x + inset].astype(np.float32) - chat_bgr[vy0:vy1, x - outset].astype(np.float32)).max(axis=1))) >= threshold:
            count += 1
    if x + w - 1 + outset < cw and x + w - 1 - inset >= 0:
        if float(np.median(np.abs(chat_bgr[vy0:vy1, x + w - 1 - inset].astype(np.float32) - chat_bgr[vy0:vy1, x + w - 1 + outset].astype(np.float32)).max(axis=1))) >= threshold:
            count += 1
    return count


def _extract_emoji_patches(
    bubble_bgr: np.ndarray, bg_bgr: np.ndarray, ref_line_h: int
) -> list[EmojiPatch]:
    """Detect small high-saturation inline emoji blobs inside a text bubble (RAM only)."""
    bh, bw = bubble_bgr.shape[:2]
    if bw < 16 or bh < 12:
        return []
    hsv = cv2.cvtColor(bubble_bgr, cv2.COLOR_BGR2HSV)
    diff = np.abs(bubble_bgr.astype(np.float32) - bg_bgr[None, None, :]).max(axis=2)
    mask = ((hsv[:, :, 1] > 78) & (diff > 35.0)).astype(np.uint8) * 255
    if mask.sum() == 0:
        return []
    ksize = max(3, int(ref_line_h * 0.10) | 1)
    kernel = cv2.getStructuringElement(cv2.MORPH_ELLIPSE, (ksize, ksize))
    closed = cv2.dilate(mask, kernel, iterations=1)
    cnts, _ = cv2.findContours(closed, cv2.RETR_EXTERNAL, cv2.CHAIN_APPROX_SIMPLE)

    min_sz = max(8, int(ref_line_h * 0.28))
    max_sz = max(min_sz + 4, int(ref_line_h * 0.92))
    patches: list[EmojiPatch] = []
    for c in cnts:
        ex, ey, ew, eh = cv2.boundingRect(c)
        if not (min_sz <= ew <= max_sz and min_sz <= eh <= max_sz):
            continue
        aspect = ew / max(1, eh)
        if not (0.58 <= aspect <= 1.65):
            continue
        # Shrink back slightly from dilation halo so crop wraps the actual emoji tightly
        shrink = max(0, (ksize - 1) // 2 - 1)
        px0 = max(0, ex + shrink)
        py0 = max(0, ey + shrink)
        px1 = min(bw, ex + ew - shrink)
        py1 = min(bh, ey + eh - shrink)
        if px1 - px0 < 6 or py1 - py0 < 6:
            px0, py0, px1, py1 = ex, ey, ex + ew, ey + eh
        rgb = cv2.cvtColor(bubble_bgr[py0:py1, px0:px1], cv2.COLOR_BGR2RGB).copy()
        patches.append(EmojiPatch(rect_in_bubble=Rect.from_ltrb(px0, py0, px1, py1), rgb=rgb))

    patches.sort(key=lambda p: (p.rect_in_bubble.y // max(1, ref_line_h // 2), p.rect_in_bubble.x))
    return patches


def _compute_visual_hash(bubble_bgr: np.ndarray) -> str:
    """Fast perceptual hash so scrolled copies of the same bubble skip redundant OCR."""
    bh, bw = bubble_bgr.shape[:2]
    gray = cv2.cvtColor(bubble_bgr, cv2.COLOR_BGR2GRAY)
    small = cv2.resize(gray, (32, 16), interpolation=cv2.INTER_AREA)
    thresh = float(small.mean())
    bits = np.packbits((small > thresh).astype(np.uint8).ravel()).tobytes()
    h = hashlib.sha1()
    h.update(f"{bw // 4}x{bh // 4}:".encode("ascii"))
    h.update(bits)
    return h.hexdigest()[:16]


def _detect_translate_icon_hint(
    chat_bgr: np.ndarray, bx: int, by: int, bw: int, bh: int
) -> tuple[bool, Rect | None, Rect | None]:
    """Check for Dear U bubble's circular 'A' translate icon & timestamp beside a left bubble."""
    ch, cw = chat_bgr.shape[:2]
    icon_w = max(14, int(cw * 0.085))
    ix0 = bx + bw + 2
    ix1 = min(cw, ix0 + icon_w)
    if ix1 - ix0 < 10:
        return False, None, None

    # 'A' icon sits roughly aligned above the timestamp near the lower half of the bubble
    ts_h = max(10, int(cw * 0.045))
    iy0 = max(0, by + bh - int(cw * 0.095))
    iy1 = max(iy0 + 1, min(ch, by + bh - int(cw * 0.032)))
    icon_rect = Rect.from_ltrb(ix0, iy0, ix1, iy1)
    ts_rect = Rect.from_ltrb(ix0, max(0, by + bh - ts_h), min(cw, ix0 + int(cw * 0.14)), min(ch, by + bh + 2))

    patch = cv2.cvtColor(chat_bgr[iy0:iy1, ix0:ix1], cv2.COLOR_BGR2GRAY)
    if patch.size == 0:
        return False, icon_rect, ts_rect
    edges = cv2.Canny(patch, 50, 140)
    edge_frac = float((edges > 0).mean())
    has_icon = edge_frac >= 0.09 and float(patch.std()) >= 22.0
    return has_icon, icon_rect, ts_rect


def _iou(a: Rect, b: Rect) -> float:
    inter = a.clamped_to(b).area
    if inter <= 0:
        return 0.0
    return inter / max(1, a.area + b.area - inter)


def detect_bubbles(
    frame_bgr: np.ndarray,
    *,
    translate_user_messages: bool = False,
    preserve_emojis: bool = True,
) -> DetectionResult:
    """Detect candidate text bubbles and non-text obstacles inside the Phone Link display frame."""
    roi = detect_chat_roi(frame_bgr)
    chat = frame_bgr[roi.top : roi.bottom, roi.left : roi.right]
    ch, cw = chat.shape[:2]
    if cw < 80 or ch < 80:
        return DetectionResult(chat_roi=roi, bubbles=[], obstacles=[])

    hsv = cv2.cvtColor(chat, cv2.COLOR_BGR2HSV)
    val = hsv[:, :, 2]
    sat = hsv[:, :, 1]
    ref_line_h = max(20, int(cw * 0.102))

    # Build candidate binary masks: (mask, pass_name, subtle_step)
    masks: list[tuple[np.ndarray, str, bool]] = []
    # Pass 1: bright neutral solid bubbles (standard on dark/photo/colored wallpapers)
    white_mask = ((val > 218) & (sat < 42)).astype(np.uint8) * 255
    if cw >= 360:
        k = cv2.getStructuringElement(cv2.MORPH_RECT, (3, 3))
        white_mask = cv2.morphologyEx(white_mask, cv2.MORPH_CLOSE, k, iterations=1)
    masks.append((white_mask, "light", False))

    bg_median_val = float(np.median(val))
    bg_median_sat = float(np.median(sat))

    # Pass 2: dark-gray solid bubbles (dark mode with dark bubbles on near-black bg)
    if bg_median_val < 95:
        dark_mask = ((val >= 26) & (val <= 92) & (sat < 30)).astype(np.uint8) * 255
        k = cv2.getStructuringElement(cv2.MORPH_RECT, (3, 3))
        dark_mask = cv2.morphologyEx(dark_mask, cv2.MORPH_OPEN, k, iterations=1)
        masks.append((dark_mask, "dark", False))

    # Pass 3: subtle light-gray/tinted bubbles on pure-white background
    if bg_median_val > 235 and bg_median_sat < 22:
        bg_bgr = np.median(chat.reshape(-1, 3), axis=0).astype(np.float32)
        dist = np.abs(chat.astype(np.float32) - bg_bgr[None, None, :]).max(axis=2)
        subtle_mask = ((dist > 10.0) & (dist < 90.0)).astype(np.uint8) * 255
        masks.append((subtle_mask, "subtle", True))

    accepted_rects: list[Rect] = []
    bubbles: list[DetectedBubble] = []
    obstacles: list[Rect] = []

    min_w = max(24, int(cw * 0.085))
    max_w = int(cw * 0.84)
    min_h = max(16, int(cw * 0.055))
    min_h_clipped = max(12, int(cw * 0.036))
    max_h = int(ch * 0.85)

    for mask, pass_name, subtle in masks:
        cnts, _ = cv2.findContours(mask, cv2.RETR_EXTERNAL, cv2.CHAIN_APPROX_SIMPLE)
        for c in cnts:
            x, y, w, h = cv2.boundingRect(c)
            clipped_top = y <= 2
            clipped_bottom = (y + h) >= (ch - 2)

            if not (min_w <= w <= max_w):
                continue
            if h < (min_h_clipped if (clipped_top or clipped_bottom) else min_h) or h > max_h:
                continue

            area = float(cv2.contourArea(c))
            fill = area / max(1, w * h)
            min_fill = 0.72 if (clipped_top or clipped_bottom) else 0.78
            if fill < min_fill:
                # Irregular bright region (e.g. sticker) — track as obstacle if sizable
                if w >= int(cw * 0.14) and h >= int(cw * 0.10):
                    obstacles.append(Rect(roi.left + x, roi.top + y, w, h))
                continue

            rect_disp = Rect(roi.left + x, roi.top + y, w, h)
            if any(_iou(rect_disp, r) > 0.35 for r in accepted_rects):
                continue

            bg_bgr, mad, sharp_steps = _sample_ring_colors(
                chat, x, y, w, h, clipped_top, clipped_bottom
            )
            max_mad = 7.0 if pass_name == "dark" else 10.5
            if mad > max_mad:
                continue

            if subtle:
                sharp_steps = _estimate_outer_step_count_subtle(
                    chat, x, y, w, h, clipped_top, clipped_bottom, threshold=11.0
                )
            req_steps = 2 if (clipped_top or clipped_bottom) else 3
            if sharp_steps < req_steps:
                continue

            # Interior ink vs photo check
            pad_x = max(2, min(int(w * 0.12), int(ref_line_h * 0.25)))
            pad_y = max(2, min(int(h * 0.14), int(ref_line_h * 0.22)))
            inner = chat[y + pad_y : y + h - pad_y, x + pad_x : x + w - pad_x]
            if inner.size == 0:
                continue
            inner_diff = np.abs(inner.astype(np.float32) - bg_bgr[None, None, :]).max(axis=2)
            ink_mask = inner_diff > 32.0
            ink_frac = float(ink_mask.mean())
            if ink_frac < 0.012 or ink_frac > 0.68:
                obstacles.append(rect_disp)
                continue

            inner_hsv = cv2.cvtColor(inner, cv2.COLOR_BGR2HSV)
            high_sat_frac = float(((inner_hsv[:, :, 1] > 78) & ink_mask).mean())
            if high_sat_frac > 0.32 and h > int(cw * 0.18):
                obstacles.append(rect_disp)
                continue

            left_frac = x / cw
            right_frac = (x + w) / cw
            center_frac = (left_frac + right_frac) * 0.5
            if left_frac <= 0.24 and right_frac < 0.90:
                alignment: Literal["left", "center", "right"] = "left"
            elif right_frac >= 0.78 and left_frac > 0.12:
                alignment = "right"
            elif abs(center_frac - 0.5) < 0.12 and w < cw * 0.55:
                alignment = "center"
            else:
                alignment = "left" if left_frac <= (1.0 - right_frac) else "right"

            accepted_rects.append(rect_disp)

            if alignment == "center" or (alignment == "right" and not translate_user_messages):
                obstacles.append(rect_disp)
                continue

            crop_bgr = chat[y : y + h, x : x + w]
            emoji_patches = (
                _extract_emoji_patches(crop_bgr, bg_bgr, ref_line_h) if preserve_emojis else []
            )
            bg_rgb = (int(round(bg_bgr[2])), int(round(bg_bgr[1])), int(round(bg_bgr[0])))
            luma = 0.299 * bg_rgb[0] + 0.587 * bg_rgb[1] + 0.114 * bg_rgb[2]
            fg_rgb = (22, 22, 26) if luma > 140 else (242, 242, 246)
            corner_radius = float(min(h * 0.42, cw * 0.042))

            has_icon = False
            icon_rect = None
            ts_rect = None
            if alignment == "left":
                has_icon, ir, tr = _detect_translate_icon_hint(chat, x, y, w, h)
                if ir is not None:
                    icon_rect = ir.translated(roi.left, roi.top)
                if tr is not None:
                    ts_rect = tr.translated(roi.left, roi.top)

            bubbles.append(
                DetectedBubble(
                    bbox=rect_disp,
                    bg_rgb=bg_rgb,
                    fg_rgb=fg_rgb,
                    corner_radius=corner_radius,
                    alignment=alignment,
                    clipped_top=clipped_top,
                    clipped_bottom=clipped_bottom,
                    has_translate_icon=has_icon,
                    visual_hash=_compute_visual_hash(crop_bgr),
                    emoji_patches=emoji_patches,
                    timestamp_rect=ts_rect,
                    icon_rect=icon_rect,
                )
            )

    bubbles.sort(key=lambda b: (b.bbox.top, b.bbox.left))
    for idx, b in enumerate(bubbles, start=1):
        b.bubble_id = f"b_{idx:02d}"

    return DetectionResult(chat_roi=roi, bubbles=bubbles, obstacles=obstacles)


class FrameDiffTracker:
    """Lightweight downscaled grayscale diff + vertical scroll-delta estimator."""

    def __init__(self, width: int = 120, height: int = 200) -> None:
        self._w = width
        self._h = height
        self._prev: np.ndarray | None = None
        self._hann = cv2.createHanningWindow((width, height), cv2.CV_32F)

    def reset(self) -> None:
        self._prev = None

    def update(self, frame_bgr: np.ndarray, roi: Rect) -> tuple[float, int | None]:
        """Return (mean_abs_diff, estimated_vertical_shift_px_or_None)."""
        sub = frame_bgr[roi.top : roi.bottom, roi.left : roi.right]
        if sub.size == 0:
            return 0.0, None
        gray = cv2.cvtColor(sub, cv2.COLOR_BGR2GRAY)
        small = cv2.resize(gray, (self._w, self._h), interpolation=cv2.INTER_AREA).astype(
            np.float32
        )
        if self._prev is None or self._prev.shape != small.shape:
            self._prev = small
            return 999.0, None

        diff = float(np.abs(small - self._prev).mean())
        shift_px: int | None = None
        if diff >= 2.5:
            (dx, dy), response = cv2.phaseCorrelate(self._prev, small, self._hann)
            if response >= 0.25 and abs(dx) < 6.0 and abs(dy) < self._h * 0.42:
                shift_px = int(round(dy * (roi.h / self._h)))
        self._prev = small
        return diff, shift_px
