"""Unit tests for full Python port of ContextLens timeline, date OCR, and artist routing."""

from datetime import date

from bubble_translator.video_timeline import (
    MultiRoomTimelineSession,
    ScreenObs,
    artist_keys_match,
    normalize_artist_key,
    parse_date_divider,
    parse_timestamp_minutes,
)


def test_artist_normalizer_merges_ocr_variants_and_rejects_chat_list() -> None:
    assert normalize_artist_key("CHATS") == ""
    assert normalize_artist_key("最近的聊天室") == ""
    assert normalize_artist_key("bubble + 8") == ""

    session = MultiRoomTimelineSession()
    r1 = session.resolve_room("하늘L")
    r2 = session.resolve_room("하늘나")
    r3 = session.resolve_room("하늘이")
    r4 = session.resolve_room("하늘이")
    assert r1 is not None and r1 is r2 and r2 is r3 and r3 is r4
    assert r1.display_name == "하늘이"

    h1 = session.resolve_room("지민")
    h2 = session.resolve_room("지민아")
    assert h1 is not None and h1 is h2
    assert h1.display_name == "지민아"

    l1 = session.resolve_room("ALEX")
    assert l1 is not None
    assert len(session.rooms) == 3
    assert artist_keys_match("하늘", "하늘이")


def test_parse_date_divider_strict_weekday_and_garble_rejection() -> None:
    today = date(2026, 12, 22)
    assert parse_date_divider("2026年12月22日星期二", today) == "2026-12-22"
    assert parse_date_divider("2026年12月22日星期二,", today) == "2026-12-22"
    assert parse_date_divider("2026年12月18日", today) == "2026-12-18"
    assert parse_date_divider("2026年12月17日星期四", today) == "2026-12-17"

    # Garbled OCR suffixes / truncated days / mismatched weekday must be rejected
    assert parse_date_divider("2026年12月2日皇期E", today) is None
    assert parse_date_divider("2026年12月2日期", today) is None
    assert parse_date_divider("2026年12月22日星", today) is None
    assert parse_date_divider("2026年12月16日星其", today) is None
    assert parse_date_divider("2026年12月22日星期:", today) is None
    assert parse_date_divider("2026年12月1", today) is None
    assert parse_date_divider("2026年12月19日星期一", today) is None


def test_parse_timestamp_minutes() -> None:
    assert parse_timestamp_minutes("13:18") == 13 * 60 + 18
    assert parse_timestamp_minutes("00:02") == 2
    assert parse_timestamp_minutes("오후 2:05") == 14 * 60 + 5
    assert parse_timestamp_minutes("not a time") is None


def test_upward_scroll_bridge_promotes_adjacent_day_batches_in_order() -> None:
    session = MultiRoomTimelineSession()
    room = session.resolve_room("하늘이")
    assert room is not None

    # Frame 1: see 2026-12-22 divider with 2 messages below it and 1 message above it (22:42)
    room.ingest_frame(
        obs=[
            ScreenObs(center_y=200, height=70, source_text="꿈에서 만나용", sent_time_min=22 * 60 + 42),
            ScreenObs(center_y=600, height=70, source_text="안녀엉", sent_time_min=13 * 60 + 13),
        ],
        date_dividers=[(400, "2026-12-22")],
        frame_time_ms=1000,
    )
    assert len(room.verified) == 1
    assert len(room.pending_by_batch) == 1

    # Frame 2: photo gap breaks bubble overlap, creates a second pending batch (12:03)
    room.ingest_frame(
        obs=[
            ScreenObs(center_y=500, height=70, source_text="점심 맛있게 먹었어?", sent_time_min=12 * 60 + 3),
        ],
        date_dividers=[],
        frame_time_ms=2500,
    )
    assert len(room.pending_by_batch) == 2

    # Frame 3: hit adjacent 2026-12-21 divider -> both pending batches auto-promote in chronological order
    room.ingest_frame(
        obs=[
            ScreenObs(center_y=600, height=70, source_text="좋은 아침이야", sent_time_min=8 * 60 + 15),
        ],
        date_dividers=[(350, "2026-12-21")],
        frame_time_ms=4000,
    )
    assert len(room.pending_by_batch) == 0
    dec21 = [m for m in room.verified if m.sent_date == "2026-12-21"]
    assert len(dec21) == 3
    assert room.count_same_day_reversals() == 0


def test_ocr_clock_typo_does_not_veto_adjacent_or_two_day_bridge() -> None:
    session = MultiRoomTimelineSession()
    room = session.resolve_room("하늘이")
    assert room is not None

    room.ingest_frame(
        obs=[
            ScreenObs(center_y=200, height=70, source_text="잘 자용", sent_time_min=22 * 60 + 42),
            ScreenObs(center_y=600, height=70, source_text="안녀엉", sent_time_min=13 * 60 + 13),
        ],
        date_dividers=[(400, "2026-12-22")],
        frame_time_ms=1000,
    )
    # Photo gap + isolated OCR clock typo (22:19 -> 02:19 -> 22:19)
    room.ingest_frame(
        obs=[
            ScreenObs(center_y=200, height=70, source_text="오늘 너무 재밌었어", sent_time_min=22 * 60 + 19),
            ScreenObs(center_y=360, height=70, source_text="진짜 최고였당", sent_time_min=2 * 60 + 19),
            ScreenObs(center_y=520, height=70, source_text="내일도 화이팅", sent_time_min=22 * 60 + 19),
        ],
        date_dividers=[],
        frame_time_ms=2500,
    )
    # Hit 2026-12-21 -> must promote all 4 messages despite the 02:19 OCR typo
    room.ingest_frame(
        obs=[
            ScreenObs(center_y=600, height=70, source_text="굿모닝", sent_time_min=8 * 60 + 10),
        ],
        date_dividers=[(350, "2026-12-21")],
        frame_time_ms=4000,
    )
    assert len(room.pending_by_batch) == 0
    assert sum(1 for m in room.verified if m.sent_date == "2026-12-21") == 5
