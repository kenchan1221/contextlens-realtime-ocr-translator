"""Text-only DeepSeek (OpenAI-compatible) REST translator with JSON output and in-memory cache."""

from __future__ import annotations

import hashlib
import json
import logging
import re
import threading
import time
from collections import OrderedDict
from typing import Any

import requests

from .config import ArtistProfile, DeepSeekConfig
from .models import SlangNote, TranslationItem

logger = logging.getLogger(__name__)

_WS_RE = re.compile(r"\s+")
_FENCE_RE = re.compile(r"^```(?:json)?\s*|\s*```$", re.IGNORECASE | re.DOTALL)


def normalize_source(text: str) -> str:
    return _WS_RE.sub(" ", text).strip()


def profile_fingerprint(profile: ArtistProfile) -> str:
    payload = json.dumps(
        {
            "lang": profile.target_language,
            "style": profile.style_instructions,
            "nick": profile.user_nickname,
            "fandom": profile.fandom_name,
            "glossary": sorted(profile.glossary.items()),
            "extra": profile.extra_notes,
        },
        ensure_ascii=False,
        sort_keys=True,
    )
    return hashlib.sha1(payload.encode("utf-8")).hexdigest()[:12]


def build_system_instruction(profile: ArtistProfile) -> str:
    lines = [
        "你是專精於韓文日常即時通訊、美食文化、流行縮寫與多輪語境的專業翻譯員。",
        f"目標語言：{profile.target_language}。",
        f"語氣與風格要求：{profile.style_instructions}",
    ]
    if profile.user_nickname.strip():
        lines.append(
            f"讀者暱稱：「{profile.user_nickname.strip()}」。"
            "若訊息中出現此暱稱，請原樣保留，切勿當作一般韓文詞彙翻譯。"
        )
    if profile.fandom_name.strip():
        lines.append(f"社群／粉絲名稱：「{profile.fandom_name.strip()}」。")
    if profile.glossary:
        lines.append("專屬詞彙與梗對照表（請優先採用）：")
        for term, meaning in profile.glossary.items():
            lines.append(f"- {term} => {meaning}")
    if profile.extra_notes.strip():
        lines.append(f"補充背景：{profile.extra_notes.strip()}")

    lines.extend(
        [
            "",
            "翻譯規則：",
            "1. 輸入 JSON 中的 `context` 是近期已發送的對話，僅供理解前後文、主詞與時態，"
            "請勿將 `context` 輸出到結果；請只針對 `items` 逐一翻譯。",
            "2. `translation` 將直接覆蓋在窄版手機氣泡中，請在完整保留語意與語氣的前提下盡量精煉，"
            "切勿在 `translation` 內塞入括號解釋或翻譯備註。",
            "3. 若原文有明顯語氣（如撒嬌、開玩笑、驚訝、關心），請用 2～6 字簡述於 `tone_note`（無則留空字串）。",
            "4. 若原文包含縮寫、流行語、子音詞（如 ㅋㅋㅋ、ㅠㅠ、ㅂㅂ、ㄱㅇㅇ、ㄹㅇ、점메추、오운완）"
            "或專屬梗，請在 `translation` 中翻成自然對應的繁體中文書面語或語氣詞（例如 ㅋㅋㅋ→哈哈、"
            "ㅠㅠ→嗚嗚、ㅂㅂ→掰掰），不要殘留未翻譯的韓文字母，並將值得補充的詞彙列在 `slang_notes`（無則回傳空陣列）。",
            "5. 輸入文字來自本地 OCR，若出現極輕微的辨識錯字（例如相似字母或漏筆劃），"
            "請依上下文合理還原正確含義後再翻譯。",
            "6. 若某則內容本身已是目標語言或專有名詞且無須改動，保留即可。",
            "7. 請僅輸出一個合法的 JSON 物件（不要加 Markdown 圍欄或任何多餘文字），"
            "`translations` 必須包含且僅包含 `items` 中每一個 `id`，順序一致。",
            "",
            "EXAMPLE JSON OUTPUT:",
            '{"translations":[{"id":"b_01","translation":"三點半了","tone_note":"驚訝","slang_notes":[{"term":"점메추","meaning":"午餐菜單推薦"}]}]}',
        ]
    )
    return "\n".join(lines)


def parse_llm_response(
    raw_text: str, requested_items: list[tuple[str, str]]
) -> list[TranslationItem]:
    """Parse JSON object output into ordered TranslationItem objects."""
    cleaned = _FENCE_RE.sub("", raw_text.strip()).strip()
    data = json.loads(cleaned)
    raw_list = data.get("translations", []) if isinstance(data, dict) else []
    by_id: dict[str, dict[str, Any]] = {}
    for entry in raw_list:
        if isinstance(entry, dict) and entry.get("id"):
            by_id[str(entry["id"])] = entry

    results: list[TranslationItem] = []
    for bid, src in requested_items:
        entry = by_id.get(bid)
        if not entry:
            continue
        translation = str(entry.get("translation", "")).strip()
        if not translation:
            continue
        tone = str(entry.get("tone_note", "")).strip()
        notes: list[SlangNote] = []
        raw_notes = entry.get("slang_notes", [])
        if isinstance(raw_notes, list):
            for n in raw_notes:
                if isinstance(n, dict):
                    term = str(n.get("term", "")).strip()
                    meaning = str(n.get("meaning", "")).strip()
                    if term and meaning:
                        notes.append(SlangNote(term=term, meaning=meaning))
        results.append(
            TranslationItem(
                bubble_id=bid,
                source=src,
                translation=translation,
                tone_note=tone,
                slang_notes=notes,
            )
        )
    return results


class TranslationCache:
    """Thread-safe in-memory LRU cache keyed by (profile_fp, normalized_source[, prev])."""

    def __init__(self, max_entries: int = 600) -> None:
        self._max = max(50, max_entries)
        self._lock = threading.Lock()
        self._store: OrderedDict[str, TranslationItem] = OrderedDict()

    @staticmethod
    def make_key(profile_fp: str, source: str, prev_source: str = "") -> str:
        norm = normalize_source(source)
        if len(norm) <= 2 and prev_source:
            p = normalize_source(prev_source)[-20:]
            return f"{profile_fp}|{norm}|<{p}"
        return f"{profile_fp}|{norm}"

    def get(self, key: str) -> TranslationItem | None:
        with self._lock:
            item = self._store.get(key)
            if item is not None:
                self._store.move_to_end(key)
            return item

    def put(self, key: str, item: TranslationItem) -> None:
        with self._lock:
            self._store[key] = item
            self._store.move_to_end(key)
            while len(self._store) > self._max:
                self._store.popitem(last=False)

    def clear(self) -> None:
        with self._lock:
            self._store.clear()


class DeepSeekTranslationError(RuntimeError):
    """Raised when the DeepSeek API call fails."""


class DeepSeekTranslator:
    """Text-only DeepSeek /chat/completions client with JSON mode, reasoning_effort, and retries."""

    def __init__(self, cfg: DeepSeekConfig, session: requests.Session | None = None) -> None:
        self._cfg = cfg
        self._session = session or requests.Session()
        self._disable_reasoning_effort = cfg.reasoning_effort is None
        self._lock = threading.Lock()
        self._history: list[str] = []

    @property
    def has_api_key(self) -> bool:
        return bool(self._cfg.api_key.strip())

    def record_history(self, texts: list[str]) -> None:
        max_keep = max(10, self._cfg.context_window * 2)
        with self._lock:
            for t in texts:
                norm = normalize_source(t)
                if not norm:
                    continue
                if self._history and self._history[-1] == norm:
                    continue
                if norm not in self._history[-self._cfg.context_window :]:
                    self._history.append(norm)
            if len(self._history) > max_keep:
                self._history = self._history[-max_keep:]

    def get_context(self, exclude: set[str]) -> list[str]:
        with self._lock:
            filtered = [t for t in self._history if t not in exclude]
            return filtered[-self._cfg.context_window :]

    def clear_history(self) -> None:
        with self._lock:
            self._history.clear()

    def _build_payload(
        self,
        profile: ArtistProfile,
        items: list[tuple[str, str]],
        context: list[str],
        include_effort: bool,
    ) -> dict[str, Any]:
        user_obj = {
            "context": context,
            "items": [{"id": bid, "text": src} for bid, src in items],
        }
        effort = self._cfg.reasoning_effort if include_effort else None
        thinking_active = effort is not None and effort != "none"
        payload: dict[str, Any] = {
            "model": self._cfg.model,
            "stream": False,
            "messages": [
                {"role": "system", "content": build_system_instruction(profile)},
                {"role": "user", "content": json.dumps(user_obj, ensure_ascii=False)},
            ],
            "response_format": {"type": "json_object"},
        }
        if effort is not None:
            payload["reasoning_effort"] = effort
        if not thinking_active:
            payload["temperature"] = self._cfg.temperature
        return payload

    def translate_batch(
        self,
        items: list[tuple[str, str]],
        profile: ArtistProfile,
        extra_context: list[str] | None = None,
    ) -> list[TranslationItem]:
        """Translate [(bubble_id, korean_text), ...] via DeepSeek REST API (text only)."""
        if not items:
            return []
        if not self.has_api_key:
            raise DeepSeekTranslationError("尚未設定 DEEPSEEK_API_KEY")

        exclude = {normalize_source(src) for _, src in items}
        context = self.get_context(exclude)
        if extra_context:
            for c in extra_context:
                nc = normalize_source(c)
                if nc and nc not in exclude and nc not in context:
                    context.append(nc)
            context = context[-self._cfg.context_window :]

        base = self._cfg.base_url.strip().rstrip("/") or "https://api.deepseek.com"
        url = base if base.endswith("/chat/completions") else f"{base}/chat/completions"
        headers = {
            "Content-Type": "application/json",
            "Authorization": f"Bearer {self._cfg.api_key}",
        }

        last_err: Exception | None = None
        for attempt in range(self._cfg.max_retries + 1):
            include_effort = not self._disable_reasoning_effort
            payload = self._build_payload(profile, items, context, include_effort)
            try:
                resp = self._session.post(
                    url, headers=headers, json=payload, timeout=self._cfg.timeout_seconds
                )
            except requests.RequestException as exc:
                last_err = DeepSeekTranslationError(f"網路請求失敗：{exc.__class__.__name__}")
                if attempt < self._cfg.max_retries:
                    time.sleep(0.8 * (2**attempt))
                    continue
                raise last_err from exc

            if resp.status_code == 200:
                try:
                    body = resp.json()
                    choices = body.get("choices", [])
                    if not choices:
                        raise DeepSeekTranslationError("DeepSeek 回傳空的 choices")
                    raw_text = str(choices[0].get("message", {}).get("content") or "")
                    if not raw_text.strip():
                        raise DeepSeekTranslationError("DeepSeek 回傳空白內容")
                    parsed = parse_llm_response(raw_text, items)
                    self.record_history([src for _, src in items])
                    return parsed
                except (ValueError, KeyError, TypeError, DeepSeekTranslationError) as exc:
                    last_err = DeepSeekTranslationError(f"解析 DeepSeek JSON 失敗：{exc}")
                    if attempt < self._cfg.max_retries:
                        time.sleep(0.5)
                        continue
                    raise last_err from exc

            err_msg = ""
            try:
                err_msg = str(resp.json().get("error", {}).get("message", ""))
            except Exception:
                err_msg = resp.text[:200]

            if resp.status_code == 400 and include_effort and (
                "reasoning" in err_msg.lower() or "unknown" in err_msg.lower()
            ):
                self._disable_reasoning_effort = True
                logger.info("Model %s rejected reasoning_effort; retrying without it.", self._cfg.model)
                continue

            if resp.status_code in (429, 500, 502, 503, 504) and attempt < self._cfg.max_retries:
                last_err = DeepSeekTranslationError(f"DeepSeek API HTTP {resp.status_code}: {err_msg}")
                time.sleep(0.9 * (2**attempt))
                continue

            if resp.status_code in (401, 403):
                raise DeepSeekTranslationError("DEEPSEEK_API_KEY 無效或無權限，請檢查設定。")
            if resp.status_code == 402:
                raise DeepSeekTranslationError("DeepSeek 帳戶餘額不足（HTTP 402）。")

            raise DeepSeekTranslationError(f"DeepSeek API HTTP {resp.status_code}: {err_msg}")

        raise last_err or DeepSeekTranslationError("DeepSeek 翻譯失敗")
