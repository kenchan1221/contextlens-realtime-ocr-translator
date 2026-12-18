"""Optional docked companion sidecar panel showing source, translation, and tone/slang notes."""

from __future__ import annotations

import ctypes.wintypes as wt
from typing import Sequence

from PySide6.QtCore import Qt
from PySide6.QtWidgets import (
    QFrame,
    QHBoxLayout,
    QLabel,
    QScrollArea,
    QVBoxLayout,
    QWidget,
)

from .models import PlacedBubble, Rect
from .win32_capture import (
    SWP_NOACTIVATE,
    SWP_NOZORDER,
    WDA_EXCLUDEFROMCAPTURE,
    get_virtual_screen_rect,
    user32,
)

_CARD_STYLE = """
QFrame#BubbleCard {
    background-color: #1c2028;
    border: 1px solid #2c3340;
    border-radius: 10px;
}
QLabel#SrcLabel {
    color: #9aa4b2;
    font-size: 11px;
}
QLabel#DstLabel {
    color: #f3f6fa;
    font-size: 13.5px;
    font-weight: 500;
}
QLabel#ToneBadge {
    background-color: #1f3b4d;
    color: #7ccbf5;
    border-radius: 6px;
    padding: 1px 6px;
    font-size: 10.5px;
}
QLabel#TruncBadge {
    background-color: #4d3219;
    color: #f7b267;
    border-radius: 6px;
    padding: 1px 6px;
    font-size: 10.5px;
}
QLabel#NoteLabel {
    color: #b7c2d0;
    font-size: 11px;
}
"""


class SidecarWidget(QWidget):
    """Scrollable companion panel docked beside the Phone Link window."""

    def __init__(self, font_family: str = "Microsoft JhengHei UI") -> None:
        super().__init__(None)
        self._font_family = font_family
        self._last_signature: tuple[tuple[str, str, bool], ...] = ()
        self._last_dock_rect: Rect | None = None

        self.setWindowTitle("Bubble 翻譯側欄")
        self.setWindowFlags(
            Qt.WindowType.Window
            | Qt.WindowType.Tool
            | Qt.WindowType.WindowDoesNotAcceptFocus
        )
        self.setAttribute(Qt.WidgetAttribute.WA_ShowWithoutActivating, True)
        self.setStyleSheet(
            f"""
            QWidget {{
                background-color: #13161c;
                color: #eef2f6;
                font-family: "{font_family}", "Microsoft JhengHei", sans-serif;
            }}
            QLabel {{
                background-color: transparent;
            }}
            QScrollArea {{
                border: none;
                background-color: #13161c;
            }}
            QScrollBar:vertical {{
                width: 6px;
                background: transparent;
            }}
            QScrollBar::handle:vertical {{
                background: #364052;
                border-radius: 3px;
            }}
            {_CARD_STYLE}
            """
        )

        root = QVBoxLayout(self)
        root.setContentsMargins(10, 10, 10, 10)
        root.setSpacing(8)

        header = QHBoxLayout()
        self._title_lbl = QLabel("Bubble 對照側欄")
        self._title_lbl.setStyleSheet("font-size: 13px; font-weight: 600; color: #e6ecf5;")
        self._profile_lbl = QLabel("")
        self._profile_lbl.setStyleSheet(
            "font-size: 11px; color: #7ccbf5; background: #1a2a36; "
            "border-radius: 6px; padding: 2px 8px;"
        )
        header.addWidget(self._title_lbl)
        header.addStretch(1)
        header.addWidget(self._profile_lbl)
        root.addLayout(header)

        self._status_lbl = QLabel("等待偵測對話氣泡…")
        self._status_lbl.setStyleSheet("font-size: 11px; color: #8c96a6;")
        self._status_lbl.setWordWrap(True)
        root.addWidget(self._status_lbl)

        self._scroll = QScrollArea()
        self._scroll.setWidgetResizable(True)
        self._container = QWidget()
        self._cards_layout = QVBoxLayout(self._container)
        self._cards_layout.setContentsMargins(0, 0, 4, 0)
        self._cards_layout.setSpacing(8)
        self._cards_layout.addStretch(1)
        self._scroll.setWidget(self._container)
        root.addWidget(self._scroll, 1)

    def showEvent(self, event) -> None:  # type: ignore[override]
        super().showEvent(event)
        hwnd = int(self.winId())
        if hwnd:
            user32.SetWindowDisplayAffinity(hwnd, WDA_EXCLUDEFROMCAPTURE)

    def set_profile_name(self, name: str) -> None:
        self._profile_lbl.setText(name)

    def set_status(self, text: str) -> None:
        self._status_lbl.setText(text)
        self._status_lbl.setVisible(bool(text))

    def dock_beside(self, target_rect: Rect, width_px: int = 440) -> None:
        """Position sidecar adjacent to target_rect in physical pixels."""
        vscr = get_virtual_screen_rect()
        gap = 10
        w = max(320, min(width_px, int(vscr.w * 0.35)))
        h = max(360, target_rect.h)
        y = max(vscr.top + 8, min(target_rect.top, vscr.bottom - h - 8))
        if target_rect.right + gap + w <= vscr.right:
            x = target_rect.right + gap
        elif target_rect.left - gap - w >= vscr.left:
            x = target_rect.left - gap - w
        else:
            x = max(vscr.left + 8, vscr.right - w - 8)

        dock_rect = Rect(x, y, w, h)
        if dock_rect == self._last_dock_rect:
            return
        self._last_dock_rect = dock_rect
        hwnd = int(self.winId())
        if hwnd:
            user32.SetWindowPos(
                hwnd, wt.HWND(0), x, y, w, h, SWP_NOACTIVATE | SWP_NOZORDER
            )

    def set_bubbles(self, bubbles: Sequence[PlacedBubble]) -> None:
        sig = tuple((b.bubble_key, b.translation, b.is_loading) for b in bubbles)
        if sig == self._last_signature:
            return
        self._last_signature = sig

        while self._cards_layout.count() > 1:
            item = self._cards_layout.takeAt(0)
            w = item.widget()
            if w is not None:
                w.deleteLater()

        for b in bubbles:
            card = QFrame()
            card.setObjectName("BubbleCard")
            cl = QVBoxLayout(card)
            cl.setContentsMargins(10, 8, 10, 8)
            cl.setSpacing(4)

            if b.source:
                src = QLabel(b.source)
                src.setObjectName("SrcLabel")
                src.setWordWrap(True)
                src.setTextInteractionFlags(Qt.TextInteractionFlag.TextSelectableByMouse)
                cl.addWidget(src)

            dst_text = "翻譯中…" if b.is_loading else (b.translation or "（尚未翻譯）")
            dst = QLabel(dst_text)
            dst.setObjectName("DstLabel")
            dst.setWordWrap(True)
            dst.setTextInteractionFlags(Qt.TextInteractionFlag.TextSelectableByMouse)
            cl.addWidget(dst)

            if b.tone_note or b.truncated:
                badges = QHBoxLayout()
                badges.setSpacing(6)
                if b.tone_note:
                    tb = QLabel(b.tone_note)
                    tb.setObjectName("ToneBadge")
                    badges.addWidget(tb)
                if b.truncated:
                    trb = QLabel("氣泡已省略・此處為全文")
                    trb.setObjectName("TruncBadge")
                    badges.addWidget(trb)
                badges.addStretch(1)
                cl.addLayout(badges)

            for note in b.slang_notes:
                nl = QLabel(f"• {note.term}：{note.meaning}")
                nl.setObjectName("NoteLabel")
                nl.setWordWrap(True)
                nl.setTextInteractionFlags(Qt.TextInteractionFlag.TextSelectableByMouse)
                cl.addWidget(nl)

            self._cards_layout.insertWidget(self._cards_layout.count() - 1, card)
