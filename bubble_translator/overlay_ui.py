"""PySide6 click-through transparent overlay window with per-bubble opaque masking."""

from __future__ import annotations

import math
from typing import Sequence

import numpy as np
from PySide6.QtCore import QPointF, QRectF, Qt
from PySide6.QtGui import (
    QColor,
    QFont,
    QFontMetricsF,
    QImage,
    QPainter,
    QPainterPath,
    QPen,
)
from PySide6.QtWidgets import QWidget

from .config import OverlayConfig
from .models import PlacedBubble, Rect
from .win32_capture import configure_overlay_window


class QtTextMeasurer:
    """Exact QFontMetricsF measurer matching OverlayWidget's painter coordinate space."""

    def __init__(self, font_family: str) -> None:
        self._family = font_family
        self._cache: dict[int, QFontMetricsF] = {}

    def set_font_family(self, font_family: str) -> None:
        if font_family != self._family:
            self._family = font_family
            self._cache.clear()

    def _metrics(self, font_size_px: float) -> QFontMetricsF:
        px = max(8, int(round(font_size_px)))
        fm = self._cache.get(px)
        if fm is None:
            font = QFont(self._family)
            font.setPixelSize(px)
            font.setStyleStrategy(QFont.StyleStrategy.PreferAntialias)
            fm = QFontMetricsF(font)
            self._cache[px] = fm
        return fm

    def measure_width(self, text: str, font_size_px: float) -> float:
        if not text:
            return 0.0
        return float(self._metrics(font_size_px).horizontalAdvance(text))


class OverlayWidget(QWidget):
    """Frameless, click-through, non-activating overlay aligned to the Phone Link surface."""

    def __init__(self, cfg: OverlayConfig) -> None:
        super().__init__(None)
        self._cfg = cfg
        self._display_w = 500
        self._display_h = 1000
        self._chat_roi = Rect(0, 140, 500, 780)
        self._bubbles: list[PlacedBubble] = []
        self._scroll_dy = 0
        self._scroll_faded = False
        self._peek_active = False
        self._status_banner = ""
        self._status_is_error = False
        self._pulse_phase = 0.0
        self._win32_configured = False

        self.setWindowFlags(
            Qt.WindowType.FramelessWindowHint
            | Qt.WindowType.Tool
            | Qt.WindowType.WindowTransparentForInput
            | Qt.WindowType.WindowDoesNotAcceptFocus
            | Qt.WindowType.NoDropShadowWindowHint
        )
        self.setAttribute(Qt.WidgetAttribute.WA_TranslucentBackground, True)
        self.setAttribute(Qt.WidgetAttribute.WA_TransparentForMouseEvents, True)
        self.setAttribute(Qt.WidgetAttribute.WA_ShowWithoutActivating, True)
        self.setFocusPolicy(Qt.FocusPolicy.NoFocus)
        self.setWindowOpacity(self._cfg.opacity)

    def ensure_win32_style(self) -> None:
        hwnd = int(self.winId())
        if hwnd:
            configure_overlay_window(hwnd)
            self._win32_configured = True

    def showEvent(self, event) -> None:  # type: ignore[override]
        super().showEvent(event)
        self.ensure_win32_style()

    def update_config(self, cfg: OverlayConfig) -> None:
        self._cfg = cfg
        self._apply_opacity()
        self.update()

    def set_display_size(self, w: int, h: int) -> None:
        if w > 0 and h > 0 and (w != self._display_w or h != self._display_h):
            self._display_w = w
            self._display_h = h
            self.update()

    def set_bubbles(self, chat_roi: Rect, bubbles: Sequence[PlacedBubble]) -> None:
        self._chat_roi = chat_roi
        self._bubbles = list(bubbles)
        self._scroll_dy = 0
        self._scroll_faded = False
        self.update()

    def apply_scroll_shift(self, dy_px: int | None) -> None:
        if dy_px is None:
            if not self._scroll_faded:
                self._scroll_faded = True
                self.update()
            return
        self._scroll_dy += dy_px
        self._scroll_faded = False
        self.update()

    def set_peek(self, active: bool) -> None:
        if active != self._peek_active:
            self._peek_active = active
            self._apply_opacity()

    def set_status_banner(self, text: str, *, is_error: bool = False) -> None:
        if text != self._status_banner or is_error != self._status_is_error:
            self._status_banner = text
            self._status_is_error = is_error
            self.update()

    def tick_animation(self) -> None:
        if any(b.is_loading for b in self._bubbles):
            self._pulse_phase = (self._pulse_phase + 0.18) % (math.tau)
            self.update()

    def clear_bubbles(self) -> None:
        if self._bubbles or self._scroll_dy != 0:
            self._bubbles = []
            self._scroll_dy = 0
            self._scroll_faded = False
            self.update()

    def _apply_opacity(self) -> None:
        target = self._cfg.peek_opacity if self._peek_active else self._cfg.opacity
        self.setWindowOpacity(max(0.0, min(1.0, float(target))))

    def paintEvent(self, event) -> None:  # type: ignore[override]
        painter = QPainter(self)
        painter.setRenderHints(
            QPainter.RenderHint.Antialiasing
            | QPainter.RenderHint.TextAntialiasing
            | QPainter.RenderHint.SmoothPixmapTransform
        )
        sx = self.width() / max(1, self._display_w)
        sy = self.height() / max(1, self._display_h)
        painter.scale(sx, sy)

        roi = self._chat_roi
        painter.save()
        painter.setClipRect(QRectF(roi.x, roi.y, roi.w, roi.h))

        if self._bubbles:
            if self._scroll_faded:
                painter.setOpacity(0.18)
            for pb in self._bubbles:
                self._draw_bubble(painter, pb, self._scroll_dy)

        painter.restore()

        if self._status_banner:
            self._draw_status_banner(painter)

        painter.end()

    def _draw_bubble(self, painter: QPainter, pb: PlacedBubble, dy: int) -> None:
        r = pb.draw_rect.translated(0, dy)
        if r.bottom < self._chat_roi.top or r.top > self._chat_roi.bottom:
            return

        if not pb.is_loading and not pb.translation:
            return

        if pb.is_loading:
            # Keep original Korean readable while pulsing a subtle indicator dot inside corner
            alpha = int(110 + 100 * (0.5 + 0.5 * math.sin(self._pulse_phase)))
            dot_sz = max(7.0, min(11.0, pb.font_size_px * 0.44))
            painter.setPen(Qt.PenStyle.NoPen)
            painter.setBrush(QColor(56, 168, 224, alpha))
            painter.drawEllipse(
                QRectF(r.right - dot_sz * 0.6, r.top - dot_sz * 0.3, dot_sz, dot_sz)
            )
            return

        # Slight 0.5px bleed to mask antialiased edge without crowding tight 4px bubble gaps
        bleed = 0.5
        top = float(r.top) - bleed
        bottom = float(r.bottom) + bleed
        rad = float(max(6.0, min(pb.corner_radius, r.w * 0.48, r.h * 0.48)))
        if pb.clipped_top and dy == 0:
            top -= rad
        if pb.clipped_bottom and dy == 0:
            bottom += rad

        pill_rect = QRectF(float(r.left) - bleed, top, float(r.w) + 2 * bleed, bottom - top)
        path = QPainterPath()
        path.addRoundedRect(pill_rect, rad, rad)

        bg_color = QColor(pb.bg_rgb[0], pb.bg_rgb[1], pb.bg_rgb[2], 255)
        luma = 0.299 * pb.bg_rgb[0] + 0.587 * pb.bg_rgb[1] + 0.114 * pb.bg_rgb[2]
        if pb.expanded_right:
            border = QColor(0, 0, 0, 26) if luma > 140 else QColor(255, 255, 255, 28)
            painter.setPen(QPen(border, 1.0))
        else:
            painter.setPen(Qt.PenStyle.NoPen)
        painter.setBrush(bg_color)
        painter.drawPath(path)

        # Render translated lines vertically centered inside draw_rect
        font = QFont(self._cfg.font_family)
        font.setPixelSize(max(8, int(round(pb.font_size_px))))
        font.setStyleStrategy(QFont.StyleStrategy.PreferAntialias)
        painter.setFont(font)
        fm = QFontMetricsF(font)
        painter.setPen(QColor(pb.fg_rgb[0], pb.fg_rgb[1], pb.fg_rgb[2], 255))

        lines = pb.lines or [""]
        n = len(lines)
        total_h = (n - 1) * pb.line_height_px + fm.height()
        tr = pb.text_rect.translated(0, dy)
        start_y = r.top + (r.h - total_h) * 0.5

        for idx, line in enumerate(lines):
            y_top = start_y + idx * pb.line_height_px
            baseline = y_top + fm.ascent()
            painter.drawText(QPointF(float(tr.left), baseline), line)

        # Draw preserved inline emoji patches right after the last line (RAM-only crops)
        if pb.emoji_patches and not pb.truncated:
            last_idx = n - 1
            last_line = lines[last_idx]
            last_y_top = start_y + last_idx * pb.line_height_px
            cursor_x = float(tr.left) + fm.horizontalAdvance(last_line)
            if last_line:
                cursor_x += pb.font_size_px * 0.22
            emoji_sz = pb.font_size_px * 1.04
            ey = last_y_top + (fm.height() - emoji_sz) * 0.5
            for ep in pb.emoji_patches[:3]:
                if cursor_x + emoji_sz > tr.right + 2:
                    break
                rgb = np.ascontiguousarray(ep.rgb, dtype=np.uint8)
                eh, ew, _ = rgb.shape
                if eh <= 0 or ew <= 0:
                    continue
                qimg = QImage(rgb.data, ew, eh, ew * 3, QImage.Format.Format_RGB888)
                painter.drawImage(QRectF(cursor_x, ey, emoji_sz, emoji_sz), qimg)
                cursor_x += emoji_sz + 2.0

        # Subtle overflow / notes indicators
        if pb.truncated and self._cfg.show_overflow_badge:
            badge_w = max(14.0, pb.font_size_px * 0.85)
            badge_h = max(11.0, pb.font_size_px * 0.62)
            bx = r.right - badge_w + 2.0
            by = r.bottom - badge_h + 2.0
            painter.setPen(Qt.PenStyle.NoPen)
            painter.setBrush(QColor(235, 130, 40, 235))
            painter.drawRoundedRect(QRectF(bx, by, badge_w, badge_h), 4.0, 4.0)
            bf = QFont(self._cfg.font_family)
            bf.setPixelSize(max(8, int(round(badge_h * 0.85))))
            bf.setBold(True)
            painter.setFont(bf)
            painter.setPen(QColor(255, 255, 255))
            painter.drawText(
                QRectF(bx, by - 1.0, badge_w, badge_h),
                Qt.AlignmentFlag.AlignCenter,
                "…",
            )
        elif pb.has_notes and self._cfg.show_notes_dot:
            dot = max(6.0, min(8.0, pb.font_size_px * 0.34))
            painter.setPen(Qt.PenStyle.NoPen)
            painter.setBrush(QColor(86, 180, 233, 230))
            painter.drawEllipse(QRectF(r.right - dot - 4.0, r.top + 4.0, dot, dot))

    def _draw_status_banner(self, painter: QPainter) -> None:
        pad_x = 14.0
        pad_y = 7.0
        font = QFont(self._cfg.font_family)
        font.setPixelSize(max(12, int(round(self._display_w * 0.030))))
        painter.setFont(font)
        fm = QFontMetricsF(font)
        tw = min(self._display_w - 40.0, fm.horizontalAdvance(self._status_banner))
        bw = tw + pad_x * 2
        bh = fm.height() + pad_y * 2
        bx = (self._display_w - bw) * 0.5
        by = float(self._chat_roi.top) + 10.0

        painter.setPen(Qt.PenStyle.NoPen)
        bg = QColor(185, 45, 45, 225) if self._status_is_error else QColor(24, 28, 36, 215)
        painter.setBrush(bg)
        painter.drawRoundedRect(QRectF(bx, by, bw, bh), bh * 0.45, bh * 0.45)
        painter.setPen(QColor(250, 250, 252))
        painter.drawText(QRectF(bx, by, bw, bh), Qt.AlignmentFlag.AlignCenter, self._status_banner)
