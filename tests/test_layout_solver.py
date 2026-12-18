"""Unit tests for the 4-level anti-overlap layout solver."""

from __future__ import annotations

from bubble_translator.config import OverlayConfig
from bubble_translator.layout_solver import (
    ApproxTextMeasurer,
    estimate_base_font_px,
    solve_layout,
    wrap_text,
)
from bubble_translator.models import DetectedBubble, Rect, SlangNote, TranslationItem


def _bubble(
    x: int,
    y: int,
    w: int,
    h: int,
    *,
    bid: str = "b_01",
    clipped_top: bool = False,
    clipped_bottom: bool = False,
    alignment: str = "left",
    icon_rect: Rect | None = None,
) -> DetectedBubble:
    return DetectedBubble(
        bbox=Rect(x, y, w, h),
        bg_rgb=(255, 255, 255),
        fg_rgb=(22, 22, 26),
        corner_radius=20.0,
        alignment=alignment,  # type: ignore[arg-type]
        clipped_top=clipped_top,
        clipped_bottom=clipped_bottom,
        visual_hash=bid,
        ocr_text="테스트",
        bubble_id=bid,
        icon_rect=icon_rect,
    )


def test_level1_fits_inside_original_box() -> None:
    roi = Rect(0, 150, 500, 840)
    b = _bubble(70, 250, 140, 51)
    tr = TranslationItem("b_01", "세시반이다", "三點半了")
    placed = solve_layout([b], [("k1", tr, False)], roi, [], OverlayConfig(), ApproxTextMeasurer())
    assert len(placed) == 1
    p = placed[0]
    assert p.draw_rect == b.bbox
    assert not p.expanded_right
    assert not p.truncated
    assert p.lines == ["三點半了"]


def test_level2_expands_horizontally_for_expanded_abbreviation() -> None:
    roi = Rect(0, 150, 500, 840)
    b = _bubble(70, 250, 68, 51, icon_rect=Rect(140, 254, 42, 30))
    tr = TranslationItem(
        "b_01",
        "점메추",
        "請推薦午餐菜單",
        tone_note="親切",
        slang_notes=[SlangNote("점메추", "午餐菜單推薦")],
    )
    placed = solve_layout([b], [("k1", tr, False)], roi, [], OverlayConfig(), ApproxTextMeasurer())
    p = placed[0]
    assert p.expanded_right
    assert p.draw_rect.w > b.bbox.w
    assert p.draw_rect.h == b.bbox.h  # Height preserved so it won't hit next bubble
    assert p.draw_rect.left == b.bbox.left
    assert p.has_notes
    assert not p.truncated


def test_level2_respects_adjacent_obstacle() -> None:
    roi = Rect(0, 150, 500, 840)
    b = _bubble(70, 250, 80, 51)
    obstacle = Rect(200, 240, 120, 70)
    tr = TranslationItem("b_01", "점메추 해줘", "請幫我推薦一下今天的午餐菜單")
    placed = solve_layout(
        [b], [("k1", tr, False)], roi, [obstacle], OverlayConfig(), ApproxTextMeasurer()
    )
    assert placed[0].draw_rect.right <= obstacle.left - 4


def test_level4_never_overlaps_tightly_stacked_bubbles() -> None:
    roi = Rect(0, 150, 500, 840)
    b1 = _bubble(70, 200, 180, 48, bid="b_01")
    b2 = _bubble(70, 254, 180, 48, bid="b_02")  # only 6px vertical gap
    long_text = "這是一段非常長非常長而且遠超過原本單行氣泡容量的翻譯文字，絕對不能蓋到下面那一則氣泡上面，否則會造成畫面重疊難以閱讀。"
    tr1 = TranslationItem("b_01", "긴문장", long_text)
    tr2 = TranslationItem("b_02", "안녕", "你好")
    cfg = OverlayConfig(min_vertical_gap_px=4)
    placed = solve_layout(
        [b1, b2],
        [("k1", tr1, False), ("k2", tr2, False)],
        roi,
        [],
        cfg,
        ApproxTextMeasurer(),
    )
    assert not placed[0].draw_rect.intersects(placed[1].draw_rect)
    assert placed[0].draw_rect.bottom <= placed[1].draw_rect.top - 2
    assert placed[0].truncated
    assert placed[0].lines[-1].endswith("…")
    assert not placed[1].truncated


def test_level4_preserves_artist_header_gap() -> None:
    roi = Rect(0, 150, 500, 840)
    b1 = _bubble(70, 200, 180, 48, bid="b_01")
    b2 = _bubble(70, 300, 180, 48, bid="b_02")  # 52px gap (>= 0.075 * 500) -> ARTIST header sits here
    long_text = "這是一段較長的文字，用來測試向下擴展時是否會保留下方藝人名稱標籤的空間，避免把標籤整個遮住。"
    placed = solve_layout(
        [b1, b2],
        [("k1", TranslationItem("b_01", "a", long_text), False), ("k2", TranslationItem("b_02", "b", "好"), False)],
        roi,
        [],
        OverlayConfig(),
        ApproxTextMeasurer(),
    )
    assert placed[0].draw_rect.bottom <= b2.bbox.top - int(500 * 0.048)


def test_never_shrinks_narrower_than_original_bubble() -> None:
    roi = Rect(0, 150, 500, 840)
    b = _bubble(70, 250, 260, 51)
    tr = TranslationItem("b_01", "매우 길지만 짧은 뜻", "好的")
    placed = solve_layout([b], [("k1", tr, False)], roi, [], OverlayConfig(), ApproxTextMeasurer())
    assert placed[0].draw_rect.w >= b.bbox.w
    assert placed[0].draw_rect.h >= b.bbox.h


def test_untranslated_idle_bubble_is_not_marked_loading() -> None:
    roi = Rect(0, 150, 500, 840)
    b = _bubble(70, 250, 120, 51)
    placed = solve_layout([b], [("k1", None, False)], roi, [], OverlayConfig(), ApproxTextMeasurer())
    assert placed[0].is_loading is False
    assert placed[0].translation == ""


def test_wrap_text_and_base_font_estimation() -> None:
    m = ApproxTextMeasurer()
    lines = wrap_text("今天天氣真好，一起去吃飯吧！", 120, 20, m)
    assert len(lines) >= 2
    assert not lines[1].startswith("，")
    b = _bubble(70, 200, 120, 50)
    assert 18.0 <= estimate_base_font_px([b], 500) <= 25.0
