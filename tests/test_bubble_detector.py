"""Unit tests for bubble segmentation, ROI detection, and text filters."""

from __future__ import annotations

import cv2
import numpy as np

from bubble_translator.bubble_detector import detect_bubbles, detect_chat_roi, is_frame_blank
from bubble_translator.ocr_engine import contains_hangul, is_translatable_text, is_voice_note_text


def _draw_rounded_pill(
    img: np.ndarray, x: int, y: int, w: int, h: int, r: int, color: tuple[int, int, int]
) -> None:
    cv2.rectangle(img, (x + r, y), (x + w - r, y + h), color, -1)
    cv2.rectangle(img, (x, y + r), (x + w, y + h - r), color, -1)
    cv2.circle(img, (x + r, y + r), r, color, -1)
    cv2.circle(img, (x + w - r, y + r), r, color, -1)
    cv2.circle(img, (x + r, y + h - r), r, color, -1)
    cv2.circle(img, (x + w - r, y + h - r), r, color, -1)


def _make_synthetic_chat_frame() -> np.ndarray:
    """Build a 500x1080 synthetic bubble-like screen (white header/input, dark photo bg)."""
    frame = np.full((1080, 500, 3), (12, 12, 16), dtype=np.uint8)
    # Subtle gradient simulating dark photo wallpaper (must NOT trigger false positives)
    grad = np.linspace(0, 38, 500, dtype=np.uint8)[None, :, None]
    frame[150:990, :] = frame[150:990, :] + grad
    # White header & bottom input bar
    frame[0:150, :] = (255, 255, 255)
    frame[990:1080, :] = (255, 255, 255)

    # Artist bubble 1 (left, clipped top at y=150)
    _draw_rounded_pill(frame, 70, 140, 150, 56, 20, (255, 255, 255))
    frame[0:150, :] = (255, 255, 255)
    cv2.rectangle(frame, (86, 164), (170, 178), (20, 20, 20), -1)  # simulated text strokes
    # Colored emoji square inside bubble 1
    cv2.circle(frame, (194, 172), 11, (40, 210, 250), -1)

    # Artist bubble 2 (left, full)
    _draw_rounded_pill(frame, 70, 250, 110, 52, 20, (255, 255, 255))
    cv2.rectangle(frame, (88, 268), (158, 282), (25, 25, 25), -1)

    # User bubble (right, should be skipped by default and treated as obstacle)
    _draw_rounded_pill(frame, 320, 350, 140, 52, 20, (255, 255, 255))
    cv2.rectangle(frame, (340, 368), (435, 382), (25, 25, 25), -1)

    # Date divider (center, should be skipped)
    _draw_rounded_pill(frame, 185, 450, 130, 34, 14, (240, 240, 240))
    cv2.rectangle(frame, (205, 462), (295, 470), (60, 60, 60), -1)

    return frame


def test_detect_roi_and_bubbles_synthetic() -> None:
    frame = _make_synthetic_chat_frame()
    assert not is_frame_blank(frame)
    roi = detect_chat_roi(frame)
    assert 148 <= roi.top <= 152
    assert 988 <= roi.bottom <= 992

    res = detect_bubbles(frame, translate_user_messages=False, preserve_emojis=True)
    assert len(res.bubbles) == 2
    assert res.bubbles[0].clipped_top is True
    assert len(res.bubbles[0].emoji_patches) == 1
    assert res.bubbles[1].clipped_top is False
    # Right user bubble + center date divider should be obstacles
    assert len(res.obstacles) >= 2


def test_detect_dark_mode_bubbles() -> None:
    frame = np.full((1080, 500, 3), (8, 8, 10), dtype=np.uint8)
    frame[0:150, :] = (255, 255, 255)
    frame[990:1080, :] = (255, 255, 255)
    _draw_rounded_pill(frame, 70, 260, 140, 52, 20, (54, 54, 58))
    cv2.rectangle(frame, (90, 278), (185, 290), (240, 240, 240), -1)
    res = detect_bubbles(frame)
    assert len(res.bubbles) == 1
    assert res.bubbles[0].fg_rgb == (242, 242, 246)


def test_blank_frame_detected() -> None:
    assert is_frame_blank(np.zeros((400, 200, 3), dtype=np.uint8))


def test_text_filters() -> None:
    assert is_voice_note_text("0:04")
    assert is_voice_note_text("▶ 01:23")
    assert not is_voice_note_text("세시반이다")
    assert contains_hangul("ㅋㅋㅋ")
    assert contains_hangul("ㅃㅃ")
    assert contains_hangul("밥 먹었어?")
    assert not contains_hangul("Hello 123")
    assert is_translatable_text("얼렁자자", require_hangul=True)
    assert is_translatable_text("ㅋㅋㅋ", require_hangul=True)
    assert not is_translatable_text("0:04", require_hangul=True)
    assert not is_translatable_text("0:04", require_hangul=False)
    assert not is_translatable_text("ARTIST", require_hangul=False)
