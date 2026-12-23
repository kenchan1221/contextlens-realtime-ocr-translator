"""ContextLens PC CLI Video Importer & Multi-Provider LLM Translator (Full Port).

Ports the full Android Burst / Video Import pipeline to desktop Python:
  1. OpenCV frame decoding -> BubbleDetector -> wallpaper-agnostic Date Divider detector.
  2. Local RapidOCR (Korean PP-OCRv5 for bubbles/headers + Chinese PP-OCRv5 for date dividers & HH:mm).
  3. ArtistNormalizer fuzzy room grouping (merges OCR variants, ignores CHATS/transition frames).
  4. Visual BubbleTracker + Multi-frame OCR consensus + Strict Chronological Timeline + UpwardScrollBridge.
  5. Exports Android-compatible JSON (`verified_messages` + `pending_batches`) and optionally
     translates via DeepSeek, Qwen (DashScope Intl/CN), OpenAI, or any OpenAI-compatible API.

API keys are NEVER stored in code — pass via environment variable or `--api-key`.

Examples:
  # Full offline OCR + Timeline extraction (no API key needed)
  python import_video.py --video recording.mp4 --skip-translate --out extracted.json

  # Extract + translate with DeepSeek (reads $env:DEEPSEEK_API_KEY)
  python import_video.py --video recording.mp4 --provider deepseek --out out_deepseek.json

  # Reuse extracted JSON with Qwen Intl (reads $env:QWEN_API_KEY)
  python import_video.py --input-json extracted.json --provider qwen --out out_qwen.json
"""

from __future__ import annotations

import argparse
import json
import os
import re
import time
import urllib.request
from datetime import datetime
from pathlib import Path
from typing import Any

import cv2
import numpy as np

from bubble_translator.bubble_detector import detect_bubbles
from bubble_translator.config import OcrConfig
from bubble_translator.models import Rect
from bubble_translator.ocr_engine import LocalKoreanOcr, is_translatable_text
from bubble_translator.video_timeline import (
    MultiRoomTimelineSession,
    ScreenObs,
    detect_centered_date_dividers,
    parse_date_divider,
    parse_timestamp_minutes,
    prepare_contrast_strip,
)

ROOT = Path(__file__).resolve().parent
DEFAULT_GLOSSARY = ROOT / "shared" / "glossaries" / "korean_casual_v1.json"

PROVIDER_PRESETS: dict[str, tuple[str, str, str]] = {
    "deepseek": (
        "https://api.deepseek.com/v1/chat/completions",
        "deepseek-flash",
        "DEEPSEEK_API_KEY",
    ),
    "qwen": (
        "https://dashscope-intl.aliyuncs.com/compatible-mode/v1/chat/completions",
        "qwen3.8-flash",
        "QWEN_API_KEY",
    ),
    "qwen-cn": (
        "https://dashscope.aliyuncs.com/compatible-mode/v1/chat/completions",
        "qwen3.8-flash",
        "QWEN_API_KEY",
    ),
    "openai": (
        "https://api.openai.com/v1/chat/completions",
        "gpt-4o-mini",
        "OPENAI_API_KEY",
    ),
}


class _ChineseStripOcr:
    """Lazy-initialized PP-OCRv5 Chinese recognizer for date dividers & HH:mm timestamps."""

    def __init__(self) -> None:
        self._engine: Any = None

    def ensure_loaded(self) -> None:
        if self._engine is not None:
            return
        from rapidocr import EngineType, LangDet, LangRec, ModelType, OCRVersion, RapidOCR

        self._engine = RapidOCR(
            params={
                "Det.engine_type": EngineType.ONNXRUNTIME,
                "Det.lang_type": LangDet.CH,
                "Det.model_type": ModelType.MOBILE,
                "Det.ocr_version": OCRVersion.PPOCRV5,
                "Rec.engine_type": EngineType.ONNXRUNTIME,
                "Rec.lang_type": LangRec.CH,
                "Rec.model_type": ModelType.MOBILE,
                "Rec.ocr_version": OCRVersion.PPOCRV5,
                "Global.use_cls": False,
                "Det.box_thresh": 0.35,
                "Det.thresh": 0.22,
            }
        )

    def read_line(self, img_bgr: np.ndarray, *, skip_det: bool = False) -> str:
        self.ensure_loaded()
        if skip_det:
            res = self._engine(img_bgr, use_det=False, use_cls=False, use_rec=True)
            txts = getattr(res, "txts", None)
        else:
            res = self._engine(img_bgr, use_det=True, use_cls=False, use_rec=True)
            txts = getattr(res, "txts", None)
            if not txts:
                res = self._engine(img_bgr, use_det=False, use_cls=False, use_rec=True)
                txts = getattr(res, "txts", None)
        if not txts:
            return ""
        return " ".join(str(t).strip() for t in txts if str(t).strip()).strip()


def _read_header_title(ocr: LocalKoreanOcr, frame_bgr: np.ndarray, roi_top: int) -> str:
    h, w = frame_bgr.shape[:2]
    y0 = max(0, int(h * 0.042))
    y1 = min(roi_top, int(h * 0.115))
    x0 = int(w * 0.18)
    x1 = int(w * 0.82)
    if y1 - y0 < 16 or x1 - x0 < 40:
        return ""
    crop = frame_bgr[y0:y1, x0:x1]
    ocr.ensure_loaded()
    with ocr._run_lock:
        res = ocr._engine(crop, use_det=True, use_cls=False, use_rec=True)
        txt, _ = ocr._extract_result(res)
    return txt.strip()


def _read_bubble_timestamp(
    ch_ocr: _ChineseStripOcr,
    frame_bgr: np.ndarray,
    bbox: Rect,
    ts_cache: dict[str, int | None],
) -> int | None:
    h, w = frame_bgr.shape[:2]
    x0 = bbox.right + max(4, int(w * 0.008))
    x1 = min(w, bbox.right + int(w * 0.165))
    y0 = max(0, bbox.bottom - int(w * 0.044))
    y1 = min(h, bbox.bottom + int(w * 0.016))
    if x1 - x0 < 18 or y1 - y0 < 10:
        return None
    strip = prepare_contrast_strip(frame_bgr, Rect(x0, y0, x1 - x0, y1 - y0), target_h=48.0, sparse=True)
    if strip is None:
        return None
    key = str(hash((cv2.resize(strip, (24, 12)) // 32).tobytes()))
    if key in ts_cache:
        return ts_cache[key]
    raw = ch_ocr.read_line(strip, skip_det=True)
    val = parse_timestamp_minutes(raw)
    if len(ts_cache) > 1000:
        ts_cache.clear()
    ts_cache[key] = val
    return val


def extract_video_timeline(
    video_path: Path,
    *,
    sample_ms: float = 200.0,
    max_frames: int | None = None,
    require_hangul: bool = True,
) -> dict[str, Any]:
    """Decode MP4 and run full Android-equivalent OCR + date/time/room timeline pipeline."""
    cap = cv2.VideoCapture(str(video_path))
    if not cap.isOpened():
        raise RuntimeError(f"Cannot open video: {video_path}")

    fps = cap.get(cv2.CAP_PROP_FPS) or 16.0
    total_frames = int(cap.get(cv2.CAP_PROP_FRAME_COUNT))
    duration_s = total_frames / fps if fps > 0 else 0.0

    indices: list[int] = []
    t_ms = 0.0
    end_ms = duration_s * 1000.0
    seen_idx: set[int] = set()
    while t_ms <= end_ms + 1.0:
        idx = max(0, min(total_frames - 1, int(round((t_ms / 1000.0) * fps))))
        if idx not in seen_idx:
            seen_idx.add(idx)
            indices.append(idx)
        t_ms += sample_ms
    if max_frames is not None:
        indices = indices[:max_frames]

    ko_ocr = LocalKoreanOcr(OcrConfig(require_hangul=require_hangul))
    ko_ocr.ensure_loaded()
    ch_ocr = _ChineseStripOcr()
    ch_ocr.ensure_loaded()

    session = MultiRoomTimelineSession()
    last_header_hash = ""
    last_header_raw = ""
    last_sig = ""
    ts_cache: dict[str, int | None] = {}
    div_cache: dict[str, str | None] = {}
    ingested_frames = 0
    skipped_same_sig = 0
    t0 = time.perf_counter()

    for step, fidx in enumerate(indices, start=1):
        cap.set(cv2.CAP_PROP_POS_FRAMES, fidx)
        ok, frame = cap.read()
        if not ok or frame is None:
            continue

        det = detect_bubbles(frame, preserve_emojis=False)
        if not det.bubbles:
            continue

        hh_crop = cv2.resize(
            frame[int(frame.shape[0] * 0.04) : int(frame.shape[0] * 0.11), int(frame.shape[1] * 0.2) : int(frame.shape[1] * 0.8)],
            (32, 12),
        )
        h_hash = str(hash((hh_crop // 24).tobytes()))
        if h_hash != last_header_hash:
            last_header_raw = _read_header_title(ko_ocr, frame, det.chat_roi.top)
            last_header_hash = h_hash

        room = session.resolve_room(last_header_raw)
        if room is None:
            continue

        # Detect & OCR centered date dividers (wallpaper-agnostic, cached)
        div_rects = detect_centered_date_dividers(frame, det.chat_roi, [b.bbox for b in det.bubbles])
        parsed_divs: list[tuple[int, str]] = []
        for dr in div_rects:
            strip = prepare_contrast_strip(frame, dr, target_h=64.0, sparse=False)
            if strip is None:
                continue
            d_key = str(hash((cv2.resize(strip, (32, 12)) // 32).tobytes()))
            if d_key in div_cache:
                d_str = div_cache[d_key]
            else:
                zh_raw = ch_ocr.read_line(strip, skip_det=True)
                d_str = parse_date_divider(zh_raw)
                if d_str is None and (not zh_raw or "202" in zh_raw or "年" in zh_raw):
                    zh_raw2 = ch_ocr.read_line(strip, skip_det=False)
                    d_str = parse_date_divider(zh_raw2)
                if len(div_cache) > 500:
                    div_cache.clear()
                div_cache[d_key] = d_str
            if d_str is not None:
                parsed_divs.append(((dr.top + dr.bottom) // 2, d_str))

        # OCR bubbles + side HH:mm timestamps
        obs: list[ScreenObs] = []
        sig_parts = [room.artist_key, str(parsed_divs)]
        for b in det.bubbles:
            if b.clipped_top or b.clipped_bottom:
                continue
            txt, score = ko_ocr.read_bubble(frame, b)
            if not is_translatable_text(txt, require_hangul=require_hangul):
                continue
            t_min = _read_bubble_timestamp(ch_ocr, frame, b.bbox, ts_cache)
            obs.append(
                ScreenObs(
                    center_y=(b.bbox.top + b.bbox.bottom) // 2,
                    height=b.bbox.h,
                    source_text=txt,
                    sent_time_min=t_min,
                    clipped=False,
                    ocr_conf=score,
                )
            )
            sig_parts.append(f"{b.visual_hash}:{b.bbox.top}:{txt}:{t_min}")

        if not obs:
            continue
        sig = "|".join(sig_parts)
        if sig == last_sig:
            skipped_same_sig += 1
            continue
        last_sig = sig

        sim_ms = int(round((fidx / fps) * 1000.0))
        room.ingest_frame(obs, parsed_divs, frame_time_ms=sim_ms)
        ingested_frames += 1

        if step % 40 == 0 or step == len(indices):
            v_tot = sum(len(r.verified) for r in session.rooms)
            p_tot = sum(sum(len(v) for v in r.pending_by_batch.values()) for r in session.rooms)
            print(
                f"[TIMELINE] {step}/{len(indices)} frames | rooms={len(session.rooms)} | "
                f"verified={v_tot} pending={p_tot} | elapsed={time.perf_counter() - t0:.1f}s",
                flush=True,
            )

    cap.release()
    room_dicts = [r.to_room_dict() for r in session.rooms if r.verified or r.pending_by_batch]
    by_date: dict[str, int] = {}
    for rd in room_dicts:
        for m in rd["verified_messages"]:
            d = m.get("sent_date") or "unknown"
            by_date[d] = by_date.get(d, 0) + 1

    return {
        "schema_version": 1,
        "exported_at": datetime.now().replace(microsecond=0).isoformat(),
        "video": str(video_path),
        "duration_sec": round(duration_s, 2),
        "sampled_frames": len(indices),
        "ingested_frames": ingested_frames,
        "skipped_same_sig": skipped_same_sig,
        "ocr_elapsed_sec": round(time.perf_counter() - t0, 2),
        "room_count": len(room_dicts),
        "verified_total": sum(rd["verified_count"] for rd in room_dicts),
        "pending_total": sum(rd["pending_count"] for rd in room_dicts),
        "same_day_reversals_total": sum(rd["same_day_reversals"] for rd in room_dicts),
        "verified_by_date": dict(sorted(by_date.items())),
        "rooms": room_dicts,
    }


def _load_glossary_terms(path: Path) -> list[dict[str, str]]:
    if not path.exists():
        return []
    data = json.loads(path.read_text(encoding="utf-8"))
    raw_terms = data.get("terms", {})
    if isinstance(raw_terms, dict):
        return [{"term": k, "translation": str(v)} for k, v in raw_terms.items()]
    if isinstance(raw_terms, list):
        return [t for t in raw_terms if isinstance(t, dict)]
    return []


def _match_glossary(texts: list[str], terms: list[dict[str, str]], limit: int = 12) -> list[dict[str, str]]:
    joined = " ".join(texts)
    matched: list[dict[str, str]] = []
    for t in terms:
        term = t.get("term", "")
        if term and term in joined:
            matched.append(t)
            if len(matched) >= limit:
                break
    return matched


def _call_llm_batch(
    *,
    endpoint: str,
    api_key: str,
    model: str,
    provider: str,
    items: list[dict[str, Any]],
    context_prev: list[str],
    glossary_hits: list[dict[str, str]],
) -> tuple[list[dict[str, Any]], float, dict[str, int]]:
    system_prompt = (
        "你是專精韓文即時通訊與流行口語的翻譯引擎，將韓文聊天氣泡翻譯為自然流暢的「繁體中文書面語」。\n"
        "規則：\n"
        "1. 避免粵語口語字（如「係、咁、咗」）與生硬機翻腔，保留親切、輕鬆、撒嬌或幽默語氣。\n"
        "2. 結合上文推斷短句主詞與語境，每則氣泡各自回傳對應譯文。\n"
        "3. 僅回傳嚴格 JSON 物件，格式：{\"items\": [{\"id\": \"...\", \"translation\": \"...\", \"tone_note\": \"簡短語氣詞或空字串\", \"slang_notes\": [{\"term\": \"...\", \"meaning\": \"...\"}]}]}。"
    )
    glossary_block = ""
    if glossary_hits:
        lines = [f"- {g['term']} = {g.get('translation', '')}" for g in glossary_hits]
        glossary_block = "領域詞彙參考：\n" + "\n".join(lines) + "\n\n"
    ctx_block = ""
    if context_prev:
        ctx_block = "前文語境（僅供參考，不需翻譯）：\n" + "\n".join(f"- {c}" for c in context_prev[-8:]) + "\n\n"
    payload_items = [{"id": it["id"], "text": it["source_text"]} for it in items]
    user_prompt = (
        f"{glossary_block}{ctx_block}"
        f"請翻譯以下 {len(items)} 則訊息並只回傳 JSON：\n"
        f"{json.dumps(payload_items, ensure_ascii=False)}"
    )

    body: dict[str, Any] = {
        "model": model,
        "messages": [
            {"role": "system", "content": system_prompt},
            {"role": "user", "content": user_prompt},
        ],
        "temperature": 0.2,
        "response_format": {"type": "json_object"},
    }
    if provider == "deepseek" or "deepseek" in model.lower():
        body["reasoning_effort"] = "none"
    elif provider in ("qwen", "qwen-cn") or "qwen" in model.lower():
        body["enable_thinking"] = False

    req = urllib.request.Request(
        endpoint,
        data=json.dumps(body).encode("utf-8"),
        headers={"Authorization": f"Bearer {api_key}", "Content-Type": "application/json"},
    )
    t0 = time.perf_counter()
    with urllib.request.urlopen(req, timeout=60) as resp:
        raw = json.loads(resp.read().decode("utf-8"))
    latency_ms = (time.perf_counter() - t0) * 1000.0
    content = raw["choices"][0]["message"]["content"].strip()
    if content.startswith("```"):
        content = re.sub(r"^```(?:json)?\s*|\s*```$", "", content, flags=re.DOTALL).strip()
    parsed = json.loads(content)
    usage = raw.get("usage", {})
    return parsed.get("items", []), latency_ms, {
        "prompt_tokens": int(usage.get("prompt_tokens", 0)),
        "completion_tokens": int(usage.get("completion_tokens", 0)),
    }


def translate_dataset(
    data: dict[str, Any],
    *,
    provider: str,
    endpoint: str,
    model: str,
    api_key: str,
    batch_size: int = 12,
    include_pending: bool = True,
) -> dict[str, Any]:
    terms = _load_glossary_terms(DEFAULT_GLOSSARY)
    latencies: list[float] = []
    total_prompt_tok = 0
    total_comp_tok = 0
    errors = 0
    translated_count = 0

    def translate_list(room_name: str, msgs: list[dict[str, Any]]) -> list[dict[str, Any]]:
        nonlocal total_prompt_tok, total_comp_tok, errors, translated_count
        out: list[dict[str, Any]] = []
        ctx_prev: list[str] = []
        for i in range(0, len(msgs), batch_size):
            chunk = msgs[i : i + batch_size]
            for j, m in enumerate(chunk):
                if "id" not in m:
                    m["id"] = f"{room_name}_{i + j + 1:04d}"
            hits = _match_glossary([m["source_text"] for m in chunk], terms)
            try:
                res_items, lat_ms, usage = _call_llm_batch(
                    endpoint=endpoint,
                    api_key=api_key,
                    model=model,
                    provider=provider,
                    items=chunk,
                    context_prev=ctx_prev,
                    glossary_hits=hits,
                )
                latencies.append(lat_ms)
                total_prompt_tok += usage["prompt_tokens"]
                total_comp_tok += usage["completion_tokens"]
                by_id = {str(r.get("id", "")): r for r in res_items}
                for m in chunk:
                    r = by_id.get(m["id"], {})
                    tr = str(r.get("translation", "")).strip()
                    if tr:
                        translated_count += 1
                    out.append(
                        {
                            **m,
                            "translation": tr,
                            "tone_note": str(r.get("tone_note", "")).strip(),
                            "slang_notes": r.get("slang_notes", []),
                        }
                    )
                    ctx_prev.append(m["source_text"])
                print(f"[{provider}/{model}] {room_name} batch {i // batch_size + 1}: {len(chunk)} msgs in {lat_ms:.0f}ms", flush=True)
            except Exception as exc:
                errors += 1
                print(f"[{provider}/{model}] batch error: {exc}", flush=True)
                for m in chunk:
                    out.append({**m, "translation": "", "error": str(exc)})
        return out

    out_rooms: list[dict[str, Any]] = []
    for room in data.get("rooms", []):
        rname = room["artist_name"]
        if "verified_messages" in room:
            v_tr = translate_list(rname, room.get("verified_messages", []))
            p_batches = []
            for pb in room.get("pending_batches", []):
                p_msgs = translate_list(f"{rname}#p{pb['batch_id']}", pb.get("messages", [])) if include_pending else pb.get("messages", [])
                p_batches.append({**pb, "messages": p_msgs})
            out_rooms.append({**room, "verified_messages": v_tr, "pending_batches": p_batches})
        else:
            out_rooms.append({**room, "messages": translate_list(rname, room.get("messages", []))})

    avg_lat = round(sum(latencies) / len(latencies), 1) if latencies else 0.0
    p95_lat = round(sorted(latencies)[int(len(latencies) * 0.95) - 1], 1) if latencies else 0.0
    return {
        **data,
        "provider": provider,
        "model": model,
        "endpoint": endpoint,
        "translation_summary": {
            "translated_messages": translated_count,
            "batches": len(latencies),
            "errors": errors,
            "avg_batch_latency_ms": avg_lat,
            "p95_batch_latency_ms": p95_lat,
            "prompt_tokens": total_prompt_tok,
            "completion_tokens": total_comp_tok,
        },
        "rooms": out_rooms,
    }


def main() -> int:
    parser = argparse.ArgumentParser(description="ContextLens PC Video Importer (Full Timeline + Multi-Provider LLM)")
    parser.add_argument("--video", type=Path, help="Input MP4 video path")
    parser.add_argument("--input-json", type=Path, help="Reuse already extracted timeline JSON")
    parser.add_argument("--sample-ms", type=float, default=200.0, help="Frame sampling interval in ms (default: 200)")
    parser.add_argument("--max-frames", type=int, default=None, help="Optional cap on sampled frames")
    parser.add_argument("--skip-translate", action="store_true", help="Only run OCR + timeline extraction")
    parser.add_argument("--provider", choices=["deepseek", "qwen", "qwen-cn", "openai", "custom"], default="deepseek")
    parser.add_argument("--endpoint", type=str, default="", help="Override API endpoint URL")
    parser.add_argument("--model", type=str, default="", help="Override model ID")
    parser.add_argument("--api-key", type=str, default="", help="API key (or set env var)")
    parser.add_argument("--batch-size", type=int, default=12, help="Messages per LLM batch")
    parser.add_argument("--verified-only", action="store_true", help="Skip translating pending batches")
    parser.add_argument("--out", type=Path, required=True, help="Output JSON path")
    args = parser.parse_args()

    if not args.video and not args.input_json:
        parser.error("Must provide --video or --input-json")

    if args.input_json:
        extracted = json.loads(args.input_json.read_text(encoding="utf-8"))
    else:
        extracted = extract_video_timeline(args.video, sample_ms=args.sample_ms, max_frames=args.max_frames)

    if args.skip_translate:
        args.out.parent.mkdir(parents=True, exist_ok=True)
        args.out.write_text(json.dumps(extracted, ensure_ascii=False, indent=2), encoding="utf-8")
        print(
            f"Saved full timeline to {args.out}\n"
            f"Summary: rooms={extracted['room_count']} verified={extracted['verified_total']} "
            f"pending={extracted['pending_total']} reversals={extracted['same_day_reversals_total']} "
            f"by_date={extracted['verified_by_date']}"
        )
        return 0

    preset_url, preset_model, env_var = PROVIDER_PRESETS.get(args.provider, ("", "", "CONTEXTLENS_API_KEY"))
    endpoint = args.endpoint or preset_url
    model = args.model or preset_model
    api_key = args.api_key or os.environ.get(env_var, "") or os.environ.get("CONTEXTLENS_API_KEY", "")
    if not endpoint or not model or not api_key:
        parser.error(f"Missing endpoint/model/api-key (set --api-key or env {env_var})")

    translated = translate_dataset(
        extracted,
        provider=args.provider,
        endpoint=endpoint,
        model=model,
        api_key=api_key,
        batch_size=args.batch_size,
        include_pending=not args.verified_only,
    )
    args.out.parent.mkdir(parents=True, exist_ok=True)
    args.out.write_text(json.dumps(translated, ensure_ascii=False, indent=2), encoding="utf-8")
    print(f"Saved translated timeline to {args.out}")
    print("Summary:", json.dumps(translated["translation_summary"], ensure_ascii=False))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
