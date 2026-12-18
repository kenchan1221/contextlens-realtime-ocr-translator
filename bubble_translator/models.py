"""Core data models shared across capture, detection, OCR, translation, layout, and UI."""

from __future__ import annotations

from dataclasses import dataclass, field
from enum import Enum
from typing import Any, Literal


class DisplayMode(str, Enum):
    OVERLAY = "overlay"
    SIDECAR = "sidecar"
    HYBRID = "hybrid"


@dataclass(frozen=True, slots=True)
class Rect:
    x: int
    y: int
    w: int
    h: int

    @property
    def left(self) -> int:
        return self.x

    @property
    def top(self) -> int:
        return self.y

    @property
    def right(self) -> int:
        return self.x + self.w

    @property
    def bottom(self) -> int:
        return self.y + self.h

    @property
    def cx(self) -> float:
        return self.x + self.w * 0.5

    @property
    def cy(self) -> float:
        return self.y + self.h * 0.5

    @property
    def area(self) -> int:
        return max(0, self.w) * max(0, self.h)

    def translated(self, dx: int, dy: int) -> Rect:
        return Rect(self.x + dx, self.y + dy, self.w, self.h)

    def intersects(self, other: Rect) -> bool:
        return not (
            self.right <= other.left
            or other.right <= self.left
            or self.bottom <= other.top
            or other.bottom <= self.top
        )

    def clamped_to(self, bounds: Rect) -> Rect:
        x0 = max(self.left, bounds.left)
        y0 = max(self.top, bounds.top)
        x1 = min(self.right, bounds.right)
        y1 = min(self.bottom, bounds.bottom)
        return Rect(x0, y0, max(0, x1 - x0), max(0, y1 - y0))

    @classmethod
    def from_ltrb(cls, left: int, top: int, right: int, bottom: int) -> Rect:
        return cls(left, top, max(0, right - left), max(0, bottom - top))


@dataclass(slots=True)
class WindowState:
    top_hwnd: int
    display_hwnd: int
    title: str
    process: str
    top_rect: Rect
    display_rect: Rect
    dpi: int
    is_minimized: bool
    is_cloaked: bool
    is_visible: bool
    is_foreground: bool

    @property
    def scale(self) -> float:
        return max(1.0, self.dpi / 96.0)

    @property
    def display_offset_in_top(self) -> tuple[int, int]:
        return (
            self.display_rect.left - self.top_rect.left,
            self.display_rect.top - self.top_rect.top,
        )


@dataclass(slots=True)
class EmojiPatch:
    """Small in-memory RGB crop of an inline emoji detected inside a text bubble.

    Never persisted to disk and never sent to any external API.
    """

    rect_in_bubble: Rect
    rgb: Any  # numpy.ndarray (H, W, 3) uint8


@dataclass(slots=True)
class DetectedBubble:
    bbox: Rect  # Physical px relative to display surface (app_proxy_display_window_winui3)
    bg_rgb: tuple[int, int, int]
    fg_rgb: tuple[int, int, int]
    corner_radius: float
    alignment: Literal["left", "center", "right"]
    clipped_top: bool = False
    clipped_bottom: bool = False
    has_translate_icon: bool = False
    visual_hash: str = ""
    emoji_patches: list[EmojiPatch] = field(default_factory=list)
    timestamp_rect: Rect | None = None
    icon_rect: Rect | None = None
    ocr_text: str = ""
    ocr_confidence: float = 0.0
    is_voice_note: bool = False
    bubble_id: str = ""


@dataclass(slots=True)
class DetectionResult:
    chat_roi: Rect  # Physical px relative to display surface
    bubbles: list[DetectedBubble]
    obstacles: list[Rect]  # Non-text obstacles (voice notes, photos, stickers, user messages)


@dataclass(frozen=True, slots=True)
class SlangNote:
    term: str
    meaning: str


@dataclass(slots=True)
class TranslationItem:
    bubble_id: str
    source: str
    translation: str
    tone_note: str = ""
    slang_notes: list[SlangNote] = field(default_factory=list)


@dataclass(slots=True)
class PlacedBubble:
    bubble_key: str
    source: str
    translation: str
    tone_note: str
    slang_notes: list[SlangNote]
    orig_rect: Rect
    draw_rect: Rect
    text_rect: Rect
    bg_rgb: tuple[int, int, int]
    fg_rgb: tuple[int, int, int]
    corner_radius: float
    font_size_px: float
    lines: list[str]
    line_height_px: float
    truncated: bool = False
    has_notes: bool = False
    is_loading: bool = False
    expanded_right: bool = False
    clipped_top: bool = False
    clipped_bottom: bool = False
    emoji_patches: list[EmojiPatch] = field(default_factory=list)
