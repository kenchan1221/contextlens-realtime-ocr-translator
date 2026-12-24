"""Full Python port of ContextLens Android artist routing, date-divider OCR,
visual bubble tracking, and strict chronological timeline ordering.

Mirrors the Android Kotlin pipeline:
  - ArtistNormalizer (fuzzy room merging + non-chat screen rejection)
  - BubbleDetector.detectCenteredDateDividers (wallpaper-agnostic local peak detection)
  - KoreanOcrEngine.prepareContrastStripBitmap + parseDateDivider + parseTimestampMinutes
  - BubbleTracker (cross-frame dy tracking + multi-frame OCR consensus)
  - TimelineOrderer + UpwardScrollBridge (strict verified/pending timeline with adjacent-day sandwich promotion)
"""

from __future__ import annotations

import hashlib
import re
from dataclasses import dataclass, field
from datetime import date, timedelta
from typing import Any

import cv2
import numpy as np

from .models import Rect

# ---------------------------------------------------------------------------
# 1. ArtistNormalizer (exact port of ArtistNormalizer.kt)
# ---------------------------------------------------------------------------

_SUBTITLE_NOISE_RE = re.compile(
    r"^(?:bubble|artist|dear\s*u|home|chats?|friends?|more|settings?|"
    r"채팅|친구|더보기|聊天|好友|設定|設置|最近的聊天室|contextlens)(?:\s*\+?\s*\d*)?$",
    re.IGNORECASE,
)
_HANGUL_SYL_RE = re.compile(r"[\uAC00-\uD7A3]")
_ALNUM_HANGUL_RE = re.compile(r"[\uAC00-\uD7A3a-zA-Z0-9]+")


def _edit_distance(a: str, b: str) -> int:
    if a == b:
        return 0
    if not a:
        return len(b)
    if not b:
        return len(a)
    prev = list(range(len(b) + 1))
    for i, ca in enumerate(a, start=1):
        curr = [i] + [0] * len(b)
        for j, cb in enumerate(b, start=1):
            cost = 0 if ca == cb else 1
            curr[j] = min(prev[j] + 1, curr[j - 1] + 1, prev[j - 1] + cost)
        prev = curr
    return prev[-1]


def clean_artist_display(raw: str) -> str:
    cleaned = re.sub(r"\s+", " ", raw).strip()
    if not cleaned or _SUBTITLE_NOISE_RE.match(cleaned):
        return ""
    # Strip leading/trailing decorative symbols while keeping core name
    cleaned = re.sub(r"^[^\uAC00-\uD7A3a-zA-Z0-9]+|[^\uAC00-\uD7A3a-zA-Z0-9.?!~]+$", "", cleaned).strip()
    if not cleaned or _SUBTITLE_NOISE_RE.match(cleaned):
        return ""
    return cleaned[:28]


def normalize_artist_key(raw: str) -> str:
    disp = clean_artist_display(raw)
    if not disp:
        return ""
    tokens = _ALNUM_HANGUL_RE.findall(disp)
    key = "".join(tokens).lower()
    if not key or _SUBTITLE_NOISE_RE.match(key):
        return ""
    # If Hangul is present, prefer Hangul core when trailing 1-2 Latin noise chars come from emoticon OCR (e.g. "하늘L" -> "하늘")
    hangul = "".join(_HANGUL_SYL_RE.findall(key))
    if len(hangul) >= 2 and len(key) - len(hangul) <= 2:
        return hangul
    return key


def artist_keys_match(a: str, b: str) -> bool:
    if not a or not b:
        return False
    if a == b:
        return True
    shorter, longer = (a, b) if len(a) <= len(b) else (b, a)
    if len(shorter) >= 2 and longer.startswith(shorter):
        return True
    if len(shorter) >= 2 and shorter in longer and len(longer) - len(shorter) <= 2:
        return True
    dist = _edit_distance(a, b)
    max_len = max(len(a), len(b))
    if max_len >= 3 and dist <= 1:
        return True
    if max_len >= 5 and dist <= 2:
        return True
    return False


# ---------------------------------------------------------------------------
# 2. Wallpaper-Agnostic Date Divider Detection & Contrast Strip Preparation
# ---------------------------------------------------------------------------

def detect_centered_date_dividers(
    frame_bgr: np.ndarray,
    chat_roi: Rect,
    bubble_rects: list[Rect],
    *,
    work_width: int = 360,
    max_dividers: int = 6,
) -> list[Rect]:
    """Port of BubbleDetector.detectCenteredDateDividers (supports dark & textured photo wallpapers)."""
    orig_h, orig_w = frame_bgr.shape[:2]
    if orig_w < 100 or orig_h < 150 or chat_roi.h < 40:
        return []

    scale = work_width / float(orig_w) if orig_w > work_width else 1.0
    sw = max(60, int(round(orig_w * scale)))
    sh = max(100, int(round(orig_h * scale)))
    small = cv2.resize(frame_bgr, (sw, sh), interpolation=cv2.INTER_AREA) if scale != 1.0 else frame_bgr
    gray = cv2.cvtColor(small, cv2.COLOR_BGR2GRAY).astype(np.int16)

    roi_top = max(0, min(sh - 1, int(round(chat_roi.top * scale))))
    roi_bot = max(roi_top + 1, min(sh, int(round(chat_roi.bottom * scale))))
    chat_h = roi_bot - roi_top
    if chat_h < 40:
        return []

    occupied = np.zeros(chat_h, dtype=bool)
    for r in bubble_rects:
        y0 = max(0, int(round(r.top * scale)) - roi_top - 2)
        y1 = min(chat_h, int(round(r.bottom * scale)) - roi_top + 2)
        if y1 > y0:
            occupied[y0:y1] = True

    c_x0, c_x1 = int(sw * 0.22), int(sw * 0.78)
    l_x0, l_x1 = int(sw * 0.03), int(sw * 0.14)
    r_x0, r_x1 = int(sw * 0.86), int(sw * 0.97)
    c_w = max(1, c_x1 - c_x0)
    flank_w = max(1, (l_x1 - l_x0) + (r_x1 - r_x0))

    roi_gray = gray[roi_top:roi_bot, :]
    dx_c = np.abs(np.diff(roi_gray[:, c_x0:c_x1], axis=1))
    dx_l = np.abs(np.diff(roi_gray[:, l_x0:l_x1], axis=1))
    dx_r = np.abs(np.diff(roi_gray[:, r_x0:r_x1], axis=1))

    center_edge = (dx_c >= 16).sum(axis=1).astype(np.float32) / c_w
    flank_edge = ((dx_l >= 24).sum(axis=1) + (dx_r >= 24).sum(axis=1)).astype(np.float32) / flank_w
    center_edge[occupied] = 0.0

    min_h = max(5, int(sw * 0.016))
    max_h = int(sw * 0.088)
    out: list[Rect] = []
    ry = 2
    while ry < chat_h - min_h:
        if not occupied[ry] and center_edge[ry] >= 0.045:
            start = ry
            peak_c = 0.0
            flank_sum = 0.0
            while ry < chat_h and not occupied[ry] and center_edge[ry] >= 0.025 and (ry - start) <= max_h:
                if center_edge[ry] > peak_c:
                    peak_c = float(center_edge[ry])
                flank_sum += float(flank_edge[ry])
                ry += 1
            bh = ry - start
            avg_flank = flank_sum / max(1, bh)

            bg_vals: list[float] = []
            for by in range(max(0, start - 6), max(0, start - 1)):
                if not occupied[by]:
                    bg_vals.append(float(center_edge[by]))
            for by in range(min(chat_h, ry + 2), min(chat_h, ry + 7)):
                if not occupied[by]:
                    bg_vals.append(float(center_edge[by]))
            local_bg = sum(bg_vals) / len(bg_vals) if bg_vals else 0.0

            clean_flank = avg_flank <= 0.045
            textured_pass = len(bg_vals) >= 3 and peak_c >= local_bg + 0.032
            if min_h <= bh <= max_h and peak_c >= 0.055 and (clean_flank or textured_pass):
                mid_row = roi_gray[start + bh // 2, c_x0:c_x1]
                mid_dx = np.abs(np.diff(mid_row)) >= 16
                half = len(mid_dx) // 2
                if int(mid_dx[:half].sum()) >= 2 and int(mid_dx[half:].sum()) >= 2:
                    pad_y = max(4, int(sw * 0.016))
                    left = max(0, int(round((sw * 0.10) / scale)))
                    right = min(orig_w, int(round((sw * 0.90) / scale)))
                    top = max(0, int(round((roi_top + max(0, start - pad_y)) / scale)))
                    bot = min(orig_h, int(round((roi_top + min(chat_h, ry + pad_y)) / scale)))
                    rect = Rect(left, top, max(1, right - left), max(1, bot - top))
                    if all(abs((it.top + it.bottom) - (rect.top + rect.bottom)) >= max(16, rect.h) for it in out):
                        out.append(rect)
                        if len(out) >= max_dividers:
                            break
        else:
            ry += 1
    out.sort(key=lambda r: r.top)
    return out


def prepare_contrast_strip(
    frame_bgr: np.ndarray,
    region: Rect,
    *,
    target_h: float = 96.0,
    sparse: bool = False,
) -> np.ndarray | None:
    """Histogram-polarity contrast stretch -> crisp dark-on-white strip for OCR."""
    h_img, w_img = frame_bgr.shape[:2]
    x0 = max(0, min(w_img - 1, region.left))
    y0 = max(0, min(h_img - 1, region.top))
    x1 = max(x0 + 1, min(w_img, region.right))
    y1 = max(y0 + 1, min(h_img, region.bottom))
    if x1 - x0 < 12 or y1 - y0 < 8:
        return None

    crop = frame_bgr[y0:y1, x0:x1]
    gray = cv2.cvtColor(crop, cv2.COLOR_BGR2GRAY)
    med = float(np.percentile(gray, 50))
    low = float(np.percentile(gray, 3 if sparse else 10))
    high = float(np.percentile(gray, 97 if sparse else 92))
    if high - low < 16.0:
        return None

    dark_spread = med - low
    light_spread = high - med
    invert = (light_spread > dark_spread) if abs(light_spread - dark_spread) >= 12.0 else (med < 128.0)

    norm = np.clip((gray.astype(np.float32) - low) / (high - low) * 255.0, 0, 255).astype(np.uint8)
    if invert:
        norm = 255 - norm

    scale = min(3.0, max(1.0, target_h / norm.shape[0]))
    resized = cv2.resize(
        norm,
        (max(8, int(round(norm.shape[1] * scale))), max(8, int(round(norm.shape[0] * scale)))),
        interpolation=cv2.INTER_CUBIC,
    )
    padded = cv2.copyMakeBorder(resized, 12, 12, 12, 12, cv2.BORDER_CONSTANT, value=255)
    return cv2.cvtColor(padded, cv2.COLOR_GRAY2BGR)


# ---------------------------------------------------------------------------
# 3. Date & Timestamp Parsing (exact port of KoreanOcrEngine.kt)
# ---------------------------------------------------------------------------

_TIMESTAMP_RE = re.compile(
    r"(?<!\d)(?:(오전|오후|AM|PM|上午|下午)\s*)?([01]?\d|2[0-3])\s*[:;.]\s*([0-5]\d)(?:\s*(AM|PM))?(?:\D|$)",
    re.IGNORECASE,
)
_DATE_DIVIDER_RE = re.compile(
    r"(20[2-3]\d)\s*[년年/\-.]\s*(1[0-2]|0?[1-9])\s*[월月/\-.]\s*([12]\d|3[01]|0?[1-9])(?:[일日.]|(?![\d])(?:$|\s))"
)
_TRUNCATED_CJK_DAY_RE = re.compile(
    r"(20[2-3]\d)\s*[년年]\s*(1[0-2]|0?[1-9])\s*[월月]\s*([12]\d|3[01]|0?[1-9])(?!\d|[일日])"
)
_HAS_WEEKDAY_PREFIX_RE = re.compile(r"(?:星期|週|周|요일)")
_DOW_ZH_RE = re.compile(r"(?:星期|週|周)([一二三四五六日天])")
_DOW_KO_RE = re.compile(r"([월화수목금토일])요일")
_DOW_EN_RE = re.compile(r"\b(Mon|Tue|Wed|Thu|Fri|Sat|Sun)[a-z]*\b", re.IGNORECASE)
_TODAY_RE = re.compile(r"^(?:今天|今日|오늘|today)$", re.IGNORECASE)
_YESTERDAY_RE = re.compile(r"^(?:昨天|昨日|어제|yesterday)$", re.IGNORECASE)

_DOW_MAP = {
    "一": 0, "월": 0, "mon": 0,
    "二": 1, "화": 1, "tue": 1,
    "三": 2, "수": 2, "wed": 2,
    "四": 3, "목": 3, "thu": 3,
    "五": 4, "금": 4, "fri": 4,
    "六": 5, "토": 5, "sat": 5,
    "日": 6, "天": 6, "일": 6, "sun": 6,
}


def parse_timestamp_minutes(raw: str) -> int | None:
    cleaned = raw.strip()
    if not cleaned or len(cleaned) > 18:
        return None
    m = _TIMESTAMP_RE.search(cleaned)
    if not m:
        return None
    h = int(m.group(2))
    mn = int(m.group(3))
    mer = (m.group(1) or m.group(4) or "").upper()
    if mer and not (1 <= h <= 12):
        return None
    if mer in ("PM", "오후", "下午") and 1 <= h <= 11:
        h += 12
    if mer in ("AM", "오전", "上午") and h == 12:
        h = 0
    return h * 60 + mn if 0 <= h <= 23 and 0 <= mn <= 59 else None


def format_time_min(time_min: int | None) -> str | None:
    if time_min is None or not (0 <= time_min < 1440):
        return None
    return f"{time_min // 60:02d}:{time_min % 60:02d}"


def _parse_dow_hint(text: str) -> int | None:
    for rx in (_DOW_ZH_RE, _DOW_KO_RE, _DOW_EN_RE):
        m = rx.search(text)
        if m:
            return _DOW_MAP.get(m.group(1).lower())
    return None


def parse_date_divider(raw: str, today: date | None = None) -> str | None:
    today = today or date.today()
    cleaned = raw.strip()
    if not cleaned or len(cleaned) > 42:
        return None
    if _TODAY_RE.match(cleaned):
        return today.isoformat()
    if _YESTERDAY_RE.match(cleaned):
        return (today - timedelta(days=1)).isoformat()

    dow_hint = _parse_dow_hint(cleaned)
    if dow_hint is None and _HAS_WEEKDAY_PREFIX_RE.search(cleaned):
        return None
    if _TRUNCATED_CJK_DAY_RE.search(cleaned):
        return None

    m = _DATE_DIVIDER_RE.search(cleaned)
    if not m:
        return None
    if dow_hint is None:
        trailing = re.sub(r"[\s.,·•~\-()\[\]:;!?]+", "", cleaned[m.end() :])
        if trailing:
            return None

    y, mo, d = int(m.group(1)), int(m.group(2)), int(m.group(3))
    try:
        dt = date(y, mo, d)
    except ValueError:
        return None

    if dt.year < today.year - 1 or dt > today + timedelta(days=1):
        return None
    if dow_hint is not None and dt.weekday() != dow_hint:
        if dt.year != today.year:
            try:
                rep = date(today.year, mo, d)
                if rep <= today + timedelta(days=1) and rep.weekday() == dow_hint:
                    return rep.isoformat()
            except ValueError:
                pass
        return None
    if dow_hint is None and dt.year < today.year:
        is_jan_boundary = today.month == 1 and dt.year == today.year - 1 and dt.month == 12
        if not is_jan_boundary:
            return None
    return dt.isoformat()


# ---------------------------------------------------------------------------
# 4. Strict Chronological Timeline + Visual Tracking + UpwardScrollBridge
# ---------------------------------------------------------------------------

def _norm_core(text: str) -> str:
    return re.sub(r"\s+", "", text).strip().lower()


def _dice_sim(a: str, b: str) -> float:
    na, nb = _norm_core(a), _norm_core(b)
    if not na or not nb:
        return 0.0
    if na == nb:
        return 1.0
    if len(na) < 2 or len(nb) < 2:
        return 1.0 if na == nb else 0.0
    sa = {na[i : i + 2] for i in range(len(na) - 1)}
    sb = {nb[i : i + 2] for i in range(len(nb) - 1)}
    return 2.0 * len(sa & sb) / (len(sa) + len(sb))


def _is_weak_short(text: str) -> bool:
    core = _norm_core(text)
    if len(core) <= 3:
        return True
    if re.fullmatch(r"[ㅋㅎㅠㅜ!?.~]+", core):
        return True
    return False


@dataclass
class ScreenObs:
    center_y: int
    height: int
    source_text: str
    reply_to_text: str = ""
    sent_time_min: int | None = None
    clipped: bool = False
    ocr_conf: float = 0.9


@dataclass
class TimelineMsg:
    row_id: int
    order_rank: float
    source_text: str
    reply_to_text: str = ""
    sent_date: str | None = None
    date_confirmed: bool = False
    sent_time_min: int | None = None
    pending_batch_id: int | None = None
    pending_before_date: str | None = None
    ocr_conf: float = 0.9

    @property
    def source_hash(self) -> str:
        return hashlib.sha1(f"{_norm_core(self.source_text)}|{_norm_core(self.reply_to_text)}".encode()).hexdigest()[:16]


@dataclass
class _UpwardBridge:
    ceiling_date: str
    batches: list[int] = field(default_factory=list)
    last_time_ms: int = 0


class ArtistTimelineRoom:
    """Per-artist strict chronological timeline with visual tracking & adjacent-day sandwich bridge."""

    RANK_STEP = 1000.0

    def __init__(self, artist_key: str, display_name: str) -> None:
        self.artist_key = artist_key
        self.display_name = display_name
        self.aliases: set[str] = {display_name}
        self._alias_votes: dict[str, int] = {display_name: 1}
        self._next_row_id = 1
        self._next_batch_id = 1
        self.verified: list[TimelineMsg] = []
        self.pending_by_batch: dict[int, list[TimelineMsg]] = {}
        self._prev_frame_rows: list[tuple[int, int, str]] = []  # (row_id, center_y, text)
        self._prev_frame_ms: int = -1
        self._bridge: _UpwardBridge | None = None

    def _find_by_id(self, row_id: int) -> TimelineMsg | None:
        for m in self.verified:
            if m.row_id == row_id:
                return m
        for rows in self.pending_by_batch.values():
            for m in rows:
                if m.row_id == row_id:
                    return m
        return None

    def _estimate_frame_links(self, obs: list[ScreenObs], frame_time_ms: int) -> tuple[dict[int, int], int | None]:
        """1-to-1 visual tracker returning (obs_idx -> existing_row_id, estimated_dy)."""
        if not self._prev_frame_rows or frame_time_ms - self._prev_frame_ms > 3000:
            return {}, None

        # Candidate pairwise deltas
        deltas: list[int] = []
        for o in obs:
            for _, py, ptxt in self._prev_frame_rows:
                sim = _dice_sim(o.source_text, ptxt)
                if sim >= 0.72:
                    deltas.append(o.center_y - py)
        if not deltas:
            return {}, None

        # Consensus dy (median cluster within ±45px)
        best_dy = deltas[0]
        best_cnt = 0
        for d in deltas:
            cnt = sum(1 for x in deltas if abs(x - d) <= 45)
            if cnt > best_cnt:
                best_cnt = cnt
                best_dy = d
        cluster = [x for x in deltas if abs(x - best_dy) <= 45]
        est_dy = int(round(sum(cluster) / len(cluster)))

        # Greedy 1-to-1 match using predicted position
        links: dict[int, int] = {}
        used_rows: set[int] = set()
        for idx, o in enumerate(obs):
            best_rid: int | None = None
            best_score = 0.0
            for rid, py, ptxt in self._prev_frame_rows:
                if rid in used_rows:
                    continue
                pos_err = abs((py + est_dy) - o.center_y)
                if pos_err > 65:
                    continue
                sim = _dice_sim(o.source_text, ptxt)
                if sim < 0.62:
                    continue
                score = sim - pos_err * 0.003
                if score > best_score:
                    best_score = score
                    best_rid = rid
            if best_rid is not None:
                links[idx] = best_rid
                used_rows.add(best_rid)
        return links, est_dy

    def _match_in_list(
        self,
        existing: list[TimelineMsg],
        obs: list[ScreenObs],
        indices: list[int],
        links: dict[int, int],
        *,
        allowed_date: str | None = None,
        before_date: str | None = None,
    ) -> dict[int, TimelineMsg]:
        """Match screen indices to an existing ordered list (verified or a pending batch)."""
        by_id = {m.row_id: m for m in existing}
        matched: dict[int, TimelineMsg] = {}
        used_ids: set[int] = set()

        # 1. Visual tracker links first
        for si in indices:
            rid = links.get(si)
            if rid is None or rid in used_ids:
                continue
            m = by_id.get(rid)
            if m is None:
                continue
            if allowed_date and m.sent_date and m.sent_date != allowed_date:
                continue
            if before_date and m.sent_date and m.sent_date >= before_date:
                continue
            matched[si] = m
            used_ids.add(m.row_id)

        # 2. Text/context fallback for remaining indices
        for si in indices:
            if si in matched:
                continue
            o = obs[si]
            # Avoid single weak short-text anchor unless neighbors also match
            best_m: TimelineMsg | None = None
            best_sim = 0.0
            for m in existing:
                if m.row_id in used_ids:
                    continue
                if allowed_date and m.sent_date and m.sent_date != allowed_date:
                    continue
                if before_date and m.sent_date and m.sent_date >= before_date:
                    continue
                if o.sent_time_min is not None and m.sent_time_min is not None:
                    if abs(o.sent_time_min - m.sent_time_min) > 2:
                        continue
                sim = _dice_sim(o.source_text, m.source_text)
                if sim >= 0.84 and sim > best_sim:
                    best_sim = sim
                    best_m = m
            if best_m is not None:
                if _is_weak_short(o.source_text) and not matched:
                    continue
                matched[si] = best_m
                used_ids.add(best_m.row_id)
        return matched

    def _upgrade_consensus(self, m: TimelineMsg, o: ScreenObs) -> None:
        if o.sent_time_min is not None and m.sent_time_min is None:
            m.sent_time_min = o.sent_time_min
        if not o.clipped and (len(o.source_text) > len(m.source_text) or (len(o.source_text) == len(m.source_text) and o.ocr_conf > m.ocr_conf)):
            m.source_text = o.source_text
            m.ocr_conf = o.ocr_conf
        if o.reply_to_text and not m.reply_to_text:
            m.reply_to_text = o.reply_to_text

    def _insert_verified(self, msg: TimelineMsg) -> None:
        self.verified.append(msg)
        self._sort_verified()

    def _sort_verified(self) -> None:
        # Preserve date grouping, then chronological time (when present), then relative order_rank
        self.verified.sort(
            key=lambda m: (
                m.sent_date or "9999-99-99",
                m.order_rank,
            )
        )
        # Re-normalize ranks within each date while keeping observed screen order
        for idx, m in enumerate(self.verified, start=1):
            m.order_rank = idx * self.RANK_STEP

    def _promote_batch(self, batch_id: int, target_date: str) -> int:
        rows = self.pending_by_batch.pop(batch_id, None)
        if not rows:
            return 0
        # Filter duplicates already in target_date
        existing_day = [m for m in self.verified if m.sent_date == target_date]
        promoted = 0
        # Determine insertion rank block for target_date
        base_rank = (max((m.order_rank for m in existing_day), default=0.0)) + self.RANK_STEP
        for i, r in enumerate(rows):
            dup = any(
                _dice_sim(r.source_text, em.source_text) >= 0.88
                and (r.sent_time_min is None or em.sent_time_min is None or abs(r.sent_time_min - em.sent_time_min) <= 1)
                for em in existing_day
            )
            if dup:
                continue
            r.sent_date = target_date
            r.date_confirmed = True
            r.pending_batch_id = None
            r.pending_before_date = None
            r.order_rank = base_rank + i * 10.0
            self.verified.append(r)
            existing_day.append(r)
            promoted += 1
        self._sort_verified()
        return promoted

    def _is_bridge_consistent(
        self,
        batch_ids_oldest_first: list[int],
        target_date: str,
        *,
        is_adjacent_day: bool,
    ) -> bool:
        times: list[int] = []
        for bid in batch_ids_oldest_first:
            for r in self.pending_by_batch.get(bid, []):
                if r.pending_before_date and r.pending_before_date <= target_date:
                    return False
                if r.sent_time_min is not None:
                    times.append(r.sent_time_min)
        if is_adjacent_day:
            return True
        for i in range(1, len(times)):
            prev, cur = times[i - 1], times[i]
            if prev - cur > 360:
                returns_later = any(times[k] >= prev - 15 for k in range(i + 1, len(times)))
                if not returns_later:
                    return False
        return True

    def ingest_frame(
        self,
        obs: list[ScreenObs],
        date_dividers: list[tuple[int, str]],
        frame_time_ms: int,
    ) -> int:
        """Ingest one screen frame into verified / pending timeline. Returns newly added count."""
        if not obs:
            return 0

        links, est_dy = self._estimate_frame_links(obs, frame_time_ms)
        sorted_divs = sorted(date_dividers, key=lambda x: x[0])

        # Partition screen indices by date dividers above them
        groups: dict[int, list[int]] = {}
        for i, o in enumerate(obs):
            div_idx = -1
            for di, (dy, _) in enumerate(sorted_divs):
                if dy < o.center_y:
                    div_idx = di
            groups.setdefault(div_idx, []).append(i)

        newly_added = 0
        screen_row_ids: dict[int, int] = {}
        touched_pending_batches: list[tuple[int, str | None]] = []
        promoted_now: set[int] = set()

        for div_idx in sorted(groups.keys()):
            idxs = groups[div_idx]
            explicit_date = sorted_divs[div_idx][1] if div_idx >= 0 else None
            upper_bound = sorted_divs[div_idx + 1][1] if (div_idx + 1) < len(sorted_divs) else None

            # Check overlap with verified messages
            v_match = self._match_in_list(
                self.verified, obs, idxs, links, allowed_date=explicit_date, before_date=upper_bound
            )
            resolved_date = explicit_date
            if resolved_date is None and v_match:
                # Require at least one non-weak anchor to inherit date
                reliable = [m for si, m in v_match.items() if not _is_weak_short(obs[si].source_text) and m.sent_date]
                if reliable:
                    resolved_date = reliable[0].sent_date

            # Check overlap with pending batches
            best_batch_id: int | None = None
            best_batch_match: dict[int, TimelineMsg] = {}
            for bid, brows in list(self.pending_by_batch.items()):
                bm = self._match_in_list(brows, obs, idxs, links)
                if len(bm) > len(best_batch_match):
                    best_batch_match = bm
                    best_batch_id = bid

            if resolved_date is not None:
                # Promote overlapping reliable pending batch if compatible
                if best_batch_id is not None and any(not _is_weak_short(obs[si].source_text) for si in best_batch_match):
                    brows = self.pending_by_batch.get(best_batch_id, [])
                    b_bound = next((r.pending_before_date for r in brows if r.pending_before_date), None)
                    if b_bound is None or resolved_date < b_bound:
                        self._promote_batch(best_batch_id, resolved_date)
                        promoted_now.add(best_batch_id)
                        v_match = self._match_in_list(self.verified, obs, idxs, links, allowed_date=resolved_date)

                # Place verified bubbles in order
                day_rows = [m for m in self.verified if m.sent_date == resolved_date]
                base_rank = max((m.order_rank for m in day_rows), default=0.0)
                for pos, si in enumerate(idxs):
                    if si in v_match:
                        m = v_match[si]
                        self._upgrade_consensus(m, obs[si])
                        screen_row_ids[si] = m.row_id
                    else:
                        # Compute anchor-aware rank so upward-scrolled messages go BEFORE matched anchors
                        next_anchor = next((v_match[k].order_rank for k in idxs[pos + 1 :] if k in v_match), None)
                        prev_anchor = next((v_match[k].order_rank for k in reversed(idxs[:pos]) if k in v_match), None)
                        if prev_anchor is not None and next_anchor is not None:
                            rank = (prev_anchor + next_anchor) / 2.0
                        elif next_anchor is not None:
                            rank = next_anchor - (len(idxs) - pos) * 10.0
                        elif prev_anchor is not None:
                            rank = prev_anchor + (pos + 1) * 10.0
                        else:
                            rank = base_rank + (pos + 1) * self.RANK_STEP
                        o = obs[si]
                        m = TimelineMsg(
                            row_id=self._next_row_id,
                            order_rank=rank,
                            source_text=o.source_text,
                            reply_to_text=o.reply_to_text,
                            sent_date=resolved_date,
                            date_confirmed=True,
                            sent_time_min=o.sent_time_min,
                            ocr_conf=o.ocr_conf,
                        )
                        self._next_row_id += 1
                        self._insert_verified(m)
                        screen_row_ids[si] = m.row_id
                        newly_added += 1
            else:
                # Pending batch placement
                if best_batch_id is None:
                    best_batch_id = self._next_batch_id
                    self._next_batch_id += 1
                    self.pending_by_batch[best_batch_id] = []
                brows = self.pending_by_batch[best_batch_id]
                for pos, si in enumerate(idxs):
                    if si in best_batch_match:
                        m = best_batch_match[si]
                        self._upgrade_consensus(m, obs[si])
                        if upper_bound and (m.pending_before_date is None or upper_bound < m.pending_before_date):
                            m.pending_before_date = upper_bound
                        screen_row_ids[si] = m.row_id
                    else:
                        next_a = next((best_batch_match[k].order_rank for k in idxs[pos + 1 :] if k in best_batch_match), None)
                        prev_a = next((best_batch_match[k].order_rank for k in reversed(idxs[:pos]) if k in best_batch_match), None)
                        if prev_a is not None and next_a is not None:
                            rank = (prev_a + next_a) / 2.0
                        elif next_a is not None:
                            rank = next_a - (len(idxs) - pos) * 10.0
                        elif prev_a is not None:
                            rank = prev_a + (pos + 1) * 10.0
                        else:
                            rank = (max((r.order_rank for r in brows), default=0.0)) + (pos + 1) * self.RANK_STEP
                        o = obs[si]
                        m = TimelineMsg(
                            row_id=self._next_row_id,
                            order_rank=rank,
                            source_text=o.source_text,
                            reply_to_text=o.reply_to_text,
                            sent_time_min=o.sent_time_min,
                            pending_batch_id=best_batch_id,
                            pending_before_date=upper_bound,
                            ocr_conf=o.ocr_conf,
                        )
                        self._next_row_id += 1
                        brows.append(m)
                        screen_row_ids[si] = m.row_id
                        newly_added += 1
                brows.sort(key=lambda r: r.order_rank)
                for idx_r, r in enumerate(brows, start=1):
                    r.order_rank = idx_r * self.RANK_STEP
                touched_pending_batches.append((best_batch_id, upper_bound))

        # UpwardScrollBridge (adjacent-day & 2-3 day gap sandwich promotion)
        bridge = self._bridge
        if bridge is not None and (
            frame_time_ms - bridge.last_time_ms > 25_000
            or (est_dy is not None and est_dy < -360 and len(links) >= 2)
        ):
            bridge = None

        if sorted_divs:
            if bridge is not None:
                c_dt = date.fromisoformat(bridge.ceiling_date)
                lower = next(
                    (
                        ds
                        for _, ds in sorted_divs
                        if 1 <= (c_dt - date.fromisoformat(ds)).days <= 3
                    ),
                    None,
                )
                if lower is not None:
                    gap_days = (c_dt - date.fromisoformat(lower)).days
                    cands = [b for b in reversed(bridge.batches) if b not in promoted_now and b in self.pending_by_batch]
                    if cands and self._is_bridge_consistent(cands, lower, is_adjacent_day=(gap_days == 1)):
                        for bid in cands:
                            self._promote_batch(bid, lower)
                            promoted_now.add(bid)
                    bridge = None
                elif any(ds != bridge.ceiling_date for _, ds in sorted_divs):
                    bridge = None

            top_div_date = sorted_divs[0][1]
            above_bids = [bid for bid, ub in touched_pending_batches if ub == top_div_date or ub is None]
            if bridge is not None and bridge.ceiling_date == top_div_date:
                for bid in above_bids:
                    if bid not in bridge.batches:
                        bridge.batches.append(bid)
                bridge.last_time_ms = frame_time_ms
            else:
                bridge = _UpwardBridge(ceiling_date=top_div_date, batches=list(dict.fromkeys(above_bids)), last_time_ms=frame_time_ms)
        elif bridge is not None:
            for bid, _ in touched_pending_batches:
                if bid not in promoted_now:
                    if bid not in bridge.batches:
                        bridge.batches.append(bid)
                    for r in self.pending_by_batch.get(bid, []):
                        if r.pending_before_date is None or bridge.ceiling_date < r.pending_before_date:
                            r.pending_before_date = bridge.ceiling_date
            bridge.last_time_ms = frame_time_ms
        self._bridge = bridge

        self._prev_frame_rows = [
            (screen_row_ids[i], obs[i].center_y, obs[i].source_text)
            for i in range(len(obs))
            if i in screen_row_ids
        ]
        self._prev_frame_ms = frame_time_ms
        return newly_added

    def count_same_day_reversals(self) -> int:
        reversals = 0
        last_by_day: dict[str, int] = {}
        for m in self.verified:
            if not m.sent_date or m.sent_time_min is None:
                continue
            prev = last_by_day.get(m.sent_date)
            if prev is not None and m.sent_time_min < prev - 1:
                reversals += 1
            last_by_day[m.sent_date] = m.sent_time_min
        return reversals

    def to_room_dict(self) -> dict[str, Any]:
        def _msg_dict(idx: int, m: TimelineMsg) -> dict[str, Any]:
            d: dict[str, Any] = {
                "id": f"{self.artist_key}_{m.row_id:04d}",
                "index": idx,
                "order_rank": m.order_rank,
                "sent_date": m.sent_date,
                "date_confirmed": m.date_confirmed,
                "sent_time": format_time_min(m.sent_time_min),
                "source_text": m.source_text,
            }
            if m.reply_to_text:
                d["reply_to"] = m.reply_to_text
            return d

        pending_groups = []
        pending_total = 0
        for bid in sorted(self.pending_by_batch.keys()):
            rows = self.pending_by_batch[bid]
            if not rows:
                continue
            pending_total += len(rows)
            times = [format_time_min(r.sent_time_min) for r in rows if r.sent_time_min is not None]
            span = f"{times[0]}-{times[-1]}" if len(times) >= 2 and times[0] != times[-1] else (times[0] if times else "")
            entry: dict[str, Any] = {
                "batch_id": bid,
                "count": len(rows),
                "messages": [_msg_dict(i + 1, r) for i, r in enumerate(rows)],
            }
            if span:
                entry["time_span"] = span
            pending_groups.append(entry)

        return {
            "artist_name": self.display_name,
            "artist_key": self.artist_key,
            "aliases": sorted(self.aliases),
            "verified_count": len(self.verified),
            "pending_count": pending_total,
            "pending_batch_count": len(pending_groups),
            "same_day_reversals": self.count_same_day_reversals(),
            "verified_messages": [_msg_dict(i + 1, m) for i, m in enumerate(self.verified)],
            "pending_batches": pending_groups,
        }


class MultiRoomTimelineSession:
    """Routes frames across multiple ArtistTimelineRooms with fuzzy artist matching."""

    def __init__(self) -> None:
        self.rooms: list[ArtistTimelineRoom] = []

    def resolve_room(self, raw_header: str) -> ArtistTimelineRoom | None:
        key = normalize_artist_key(raw_header)
        if not key:
            return None
        disp = clean_artist_display(raw_header) or key
        for room in self.rooms:
            if artist_keys_match(key, room.artist_key):
                room.aliases.add(disp)
                room._alias_votes[disp] = room._alias_votes.get(disp, 0) + 1
                # Prefer longer key first, then highest vote count among equal-length variants
                best_disp = max(
                    room._alias_votes.items(),
                    key=lambda kv: (len(normalize_artist_key(kv[0])), kv[1]),
                )[0]
                room.display_name = best_disp
                room.artist_key = normalize_artist_key(best_disp) or room.artist_key
                return room
        room = ArtistTimelineRoom(artist_key=key, display_name=disp)
        self.rooms.append(room)
        return room
