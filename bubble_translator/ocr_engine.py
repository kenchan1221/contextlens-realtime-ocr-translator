"""Local Korean OCR engine backed by RapidOCR (PP-OCRv5 ONNX) with in-memory LRU caching."""

from __future__ import annotations

import re
import threading
from collections import OrderedDict
from typing import Any

import cv2
import numpy as np

from .config import OcrConfig
from .models import DetectedBubble

# Matches Korean Hangul syllables, compatibility jamo (ㅋㅋㅋ, ㅠㅠ, ㅃㅃ, ㄱㅇㅇ), and jamo
_HANGUL_RE = re.compile(r"[\uAC00-\uD7A3\u3130-\u318F\u1100-\u11FF]")
_VOICE_NOTE_RE = re.compile(r"^[\W_▷▶►▸▻•·|｜Il\s]*\d{1,2}\s*[:;.]\s*\d{2}[\W_\s]*$")
_ONLY_PUNCT_NUM_RE = re.compile(r"^[\W_\d\s]+$")
_MULTI_SPACE_RE = re.compile(r"\s+")


def is_voice_note_text(text: str) -> bool:
    return bool(_VOICE_NOTE_RE.match(text.strip()))


def contains_hangul(text: str) -> bool:
    return bool(_HANGUL_RE.search(text))


def is_translatable_text(text: str, *, require_hangul: bool = True) -> bool:
    cleaned = text.strip()
    if not cleaned:
        return False
    if is_voice_note_text(cleaned):
        return False
    if _ONLY_PUNCT_NUM_RE.match(cleaned):
        return False
    if cleaned.upper() == "ARTIST":
        return False
    if require_hangul and not contains_hangul(cleaned):
        return False
    return True


class LocalKoreanOcr:
    """Lazy-initialized thread-safe RapidOCR Korean recognizer."""

    def __init__(self, cfg: OcrConfig) -> None:
        self._cfg = cfg
        self._engine: Any = None
        self._init_lock = threading.Lock()
        self._run_lock = threading.Lock()
        self._cache: OrderedDict[str, tuple[str, float]] = OrderedDict()

    def ensure_loaded(self) -> None:
        if self._engine is not None:
            return
        with self._init_lock:
            if self._engine is not None:
                return
            from rapidocr import EngineType, LangDet, LangRec, ModelType, OCRVersion, RapidOCR

            candidates = [
                (OCRVersion.PPOCRV5, LangDet.CH, ModelType.MOBILE),
                (OCRVersion.PPOCRV4, LangDet.CH, ModelType.MOBILE),
                (OCRVersion.PPOCRV4, LangDet.MULTI, ModelType.MOBILE),
            ]
            last_err: Exception | None = None
            dummy = np.full((64, 160, 3), 255, dtype=np.uint8)
            for ver, det_lang, model_type in candidates:
                try:
                    engine = RapidOCR(
                        params={
                            "Det.engine_type": EngineType.ONNXRUNTIME,
                            "Det.lang_type": det_lang,
                            "Det.model_type": model_type,
                            "Det.ocr_version": ver,
                            "Rec.engine_type": EngineType.ONNXRUNTIME,
                            "Rec.lang_type": LangRec.KOREAN,
                            "Rec.model_type": model_type,
                            "Rec.ocr_version": ver,
                            "Global.use_cls": False,
                            "Det.box_thresh": 0.4,
                            "Det.thresh": 0.25,
                            "Det.unclip_ratio": 1.7,
                        }
                    )
                    # Trigger lazy ONNX download/session load now so fallback works cleanly
                    engine(dummy, use_det=True, use_cls=False, use_rec=False)
                    engine(dummy, use_det=False, use_cls=False, use_rec=True)
                    self._engine = engine
                    return
                except Exception as exc:
                    last_err = exc
            raise RuntimeError(f"Failed to initialize RapidOCR Korean model: {last_err}")

    def clear_cache(self) -> None:
        with self._run_lock:
            self._cache.clear()

    @staticmethod
    def _clean_bubble_crop(
        frame_bgr: np.ndarray, bubble: DetectedBubble
    ) -> tuple[np.ndarray, tuple[int, int, int]]:
        """Extract bubble crop with outer rounded corners & inline emojis masked to bubble bg."""
        r = bubble.bbox
        crop = frame_bgr[r.top : r.bottom, r.left : r.right].copy()
        bg_bgr = (bubble.bg_rgb[2], bubble.bg_rgb[1], bubble.bg_rgb[0])
        if crop.size == 0:
            return crop, bg_bgr

        bh, bw = crop.shape[:2]
        # Mask out the 4 dark background triangles & 1-2px antialiased rim outside the pill
        inset = 2 if min(bw, bh) >= 24 else 1
        rad = int(round(max(3.0, min(bubble.corner_radius + 1.0, bw * 0.45, bh * 0.45))))
        mask = np.zeros((bh, bw), dtype=np.uint8)
        top_r = inset if bubble.clipped_top else rad
        bot_r = inset if bubble.clipped_bottom else rad
        cv2.rectangle(mask, (max(inset, rad), inset), (bw - max(inset, rad) - 1, bh - inset - 1), 255, -1)
        cv2.rectangle(mask, (inset, top_r), (bw - inset - 1, bh - bot_r - 1), 255, -1)
        if not bubble.clipped_top:
            cv2.circle(mask, (rad, rad), max(1, rad - inset), 255, -1)
            cv2.circle(mask, (bw - rad - 1, rad), max(1, rad - inset), 255, -1)
        if not bubble.clipped_bottom:
            cv2.circle(mask, (rad, bh - rad - 1), max(1, rad - inset), 255, -1)
            cv2.circle(mask, (bw - rad - 1, bh - rad - 1), max(1, rad - inset), 255, -1)
        crop[mask == 0] = bg_bgr

        # Mask out detected inline emojis (with slight pad) so OCR never reads emoji rims
        for ep in bubble.emoji_patches:
            er = ep.rect_in_bubble
            epad = max(2, int(round(max(er.w, er.h) * 0.14)))
            cv2.rectangle(
                crop,
                (max(0, er.left - epad), max(0, er.top - epad)),
                (min(bw - 1, er.right + epad), min(bh - 1, er.bottom + epad)),
                bg_bgr,
                thickness=-1,
            )

        # Invert dark-mode bubbles to dark-on-light for best PP-OCR accuracy
        luma = 0.299 * bubble.bg_rgb[0] + 0.587 * bubble.bg_rgb[1] + 0.114 * bubble.bg_rgb[2]
        if luma < 128:
            crop = 255 - crop
            bg_bgr = (255 - bg_bgr[0], 255 - bg_bgr[1], 255 - bg_bgr[2])

        return crop, bg_bgr

    def _prepare_crop(
        self, frame_bgr: np.ndarray, bubble: DetectedBubble
    ) -> np.ndarray:
        crop, border_color = self._clean_bubble_crop(frame_bgr, bubble)
        if crop.size == 0:
            return crop

        scale = max(1.0, float(self._cfg.upscale_factor))
        if scale > 1.01:
            crop = cv2.resize(
                crop,
                (int(round(crop.shape[1] * scale)), int(round(crop.shape[0] * scale))),
                interpolation=cv2.INTER_CUBIC,
            )

        pad = max(14, int(min(crop.shape[0], crop.shape[1]) * 0.28))
        crop = cv2.copyMakeBorder(
            crop, pad, pad, pad, pad, cv2.BORDER_CONSTANT, value=border_color
        )
        return crop

    @staticmethod
    def _extract_result(res: Any) -> tuple[str, float]:
        if res is None:
            return "", 0.0
        txts = getattr(res, "txts", None)
        scores = getattr(res, "scores", None)
        boxes = getattr(res, "boxes", None)
        if not txts:
            return "", 0.0

        items: list[tuple[float, float, float, str, float]] = []
        for i, txt in enumerate(txts):
            if not txt:
                continue
            sc = float(scores[i]) if scores is not None and i < len(scores) else 0.0
            if boxes is not None and i < len(boxes) and boxes[i] is not None:
                pts = np.asarray(boxes[i])
                cx = float(pts[:, 0].mean())
                cy = float(pts[:, 1].mean())
                bh = float(pts[:, 1].max() - pts[:, 1].min())
            else:
                cx, cy, bh = float(i), 0.0, 20.0
            items.append((cy, cx, bh, str(txt).strip(), sc))

        if not items:
            return "", 0.0

        med_h = float(np.median([it[2] for it in items])) or 20.0
        # Sort top-to-bottom, grouping same visual line, then left-to-right
        items.sort(key=lambda it: it[0])
        lines: list[list[tuple[float, float, float, str, float]]] = []
        for it in items:
            if not lines or abs(it[0] - lines[-1][0][0]) > med_h * 0.55:
                lines.append([it])
            else:
                lines[-1].append(it)
        ordered_texts: list[str] = []
        ordered_scores: list[float] = []
        for line in lines:
            line.sort(key=lambda it: it[1])
            line_str = " ".join(it[3] for it in line if it[3])
            if line_str:
                ordered_texts.append(line_str)
                ordered_scores.extend(it[4] for it in line)

        joined = _MULTI_SPACE_RE.sub(" ", " ".join(ordered_texts)).strip()
        avg_score = float(np.mean(ordered_scores)) if ordered_scores else 0.0
        return joined, avg_score

    def read_bubble(
        self, frame_bgr: np.ndarray, bubble: DetectedBubble
    ) -> tuple[str, float]:
        key = bubble.visual_hash
        with self._run_lock:
            cached = self._cache.get(key)
            if cached is not None:
                self._cache.move_to_end(key)
                return cached

        self.ensure_loaded()
        prep = self._prepare_crop(frame_bgr, bubble)
        if prep.size == 0:
            return "", 0.0

        with self._run_lock:
            res = self._engine(prep, use_det=True, use_cls=False, use_rec=True)
            text, score = self._extract_result(res)

            # Fallback for very short 1-line bubbles (e.g. 'ㅃㅃ', '응') where DBNet may skip
            if (not text or score < self._cfg.min_confidence) and bubble.bbox.h <= int(
                frame_bgr.shape[1] * 0.145
            ):
                tight, bg_bgr = self._clean_bubble_crop(frame_bgr, bubble)
                diff = np.abs(
                    tight.astype(np.float32) - np.array(bg_bgr, dtype=np.float32)[None, None, :]
                ).max(axis=2)
                ys, xs = np.where(diff > 35.0)
                if ys.size >= 4:
                    th, tw = tight.shape[:2]
                    py = max(2, int((ys.max() - ys.min()) * 0.28))
                    px = max(3, int((ys.max() - ys.min()) * 0.35))
                    tight = tight[
                        max(0, int(ys.min()) - py) : min(th, int(ys.max()) + py + 1),
                        max(0, int(xs.min()) - px) : min(tw, int(xs.max()) + px + 1),
                    ]
                # Resize height near PP-OCRv5 recognizer's native 48px
                if tight.shape[0] > 0 and tight.shape[1] > 0:
                    target_h = 48.0
                    s = max(1.0, target_h / tight.shape[0])
                    tight = cv2.resize(
                        tight,
                        (max(8, int(round(tight.shape[1] * s))), int(round(tight.shape[0] * s))),
                        interpolation=cv2.INTER_CUBIC,
                    )
                    tight = cv2.copyMakeBorder(
                        tight, 4, 4, 8, 8, cv2.BORDER_CONSTANT, value=bg_bgr
                    )
                    res_rec = self._engine(tight, use_det=False, use_cls=False, use_rec=True)
                    rec_text, rec_score = self._extract_result(res_rec)
                    if rec_text and (rec_score > score or not text):
                        text, score = rec_text, rec_score

            if score < self._cfg.min_confidence:
                text = ""

            self._cache[key] = (text, score)
            self._cache.move_to_end(key)
            while len(self._cache) > self._cfg.ocr_cache_size:
                self._cache.popitem(last=False)

        return text, score
