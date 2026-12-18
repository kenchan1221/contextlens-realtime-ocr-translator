"""Reference Python port of Kotlin's KoreanNormalizer & GlossaryEngine (shared JSON pack)."""

from __future__ import annotations

import json
import re
from dataclasses import dataclass, field
from pathlib import Path
from typing import Any

_ZERO_WIDTH_RE = re.compile(r"[\u200B-\u200D\uFEFF]")
_MULTI_SPACE_RE = re.compile(r"\s+")
_LONG_LAUGH_RE = re.compile(r"ㅋ{4,}")
_LONG_HEH_RE = re.compile(r"ㅎ{4,}")
_LONG_CRY_RE = re.compile(r"[ㅠㅜ]{4,}")
_LONG_BANG_RE = re.compile(r"!{3,}")
_LONG_Q_RE = re.compile(r"\?{3,}")
_LONG_TILDE_RE = re.compile(r"~{2,}")
_DOTS_RE = re.compile(r"\.{3,}")
_JVM_BACKREF_RE = re.compile(r"\$(\d+)")
_SINGLE_CHAR_WHITELIST = {"텅", "붐"}


@dataclass(slots=True)
class NormalizedText:
    original: str
    normalized: str
    applied_notes: list[str] = field(default_factory=list)
    tone_cues: set[str] = field(default_factory=set)

    @property
    def chars_saved(self) -> int:
        return len(self.original) - len(self.normalized)


class GlossaryAndNormalizer:
    """Loads shared/glossaries/*.json and executes normalization + longest-first term matching."""

    def __init__(self, pack: dict[str, Any]) -> None:
        self.pack = pack
        self.terms: dict[str, str] = {
            str(k): str(v) for k, v in (pack.get("terms") or {}).items() if str(k).strip()
        }
        self._sorted_terms = sorted(self.terms.items(), key=lambda kv: len(kv[0]), reverse=True)
        self._rules: list[tuple[re.Pattern[str], str, str, str]] = []
        for rule in pack.get("regex_rules") or []:
            pat = str(rule.get("pattern", ""))
            rep = _JVM_BACKREF_RE.sub(r"\\\1", str(rule.get("replacement", "")))
            note = str(rule.get("note", ""))
            cue = str(rule.get("tone_cue", ""))
            if not pat:
                continue
            try:
                self._rules.append((re.compile(pat), rep, note, cue))
            except re.error:
                continue

    @classmethod
    def from_file(cls, path: Path) -> GlossaryAndNormalizer:
        data = json.loads(path.read_text(encoding="utf-8"))
        return cls(data)

    def normalize(self, raw: str, *, enabled: bool = True) -> NormalizedText:
        cleaned = _ZERO_WIDTH_RE.sub("", raw).strip()
        if not enabled or not cleaned:
            return NormalizedText(original=raw, normalized=cleaned)

        tones: set[str] = set()
        notes: list[str] = []
        text = _MULTI_SPACE_RE.sub(" ", cleaned)

        laughs = list(_LONG_LAUGH_RE.finditer(text))
        if laughs:
            if max(len(m.group(0)) for m in laughs) >= 6:
                tones.add("laugh_heavy")
            text = _LONG_LAUGH_RE.sub("ㅋㅋㅋ", text)
            notes.append("壓縮連打笑聲 ㅋ")
        if _LONG_HEH_RE.search(text):
            text = _LONG_HEH_RE.sub("ㅎㅎㅎ", text)
            notes.append("壓縮連打笑聲 ㅎ")
        if _LONG_CRY_RE.search(text):
            tones.add("crying_cute")
            text = _LONG_CRY_RE.sub(lambda m: m.group(0)[0] * 3, text)
            notes.append("壓縮連打 ㅠ/ㅜ")
        if _LONG_BANG_RE.search(text):
            tones.add("excited")
            text = _LONG_BANG_RE.sub("!!", text)
        if _LONG_Q_RE.search(text):
            tones.add("surprised_question")
            text = _LONG_Q_RE.sub("??", text)
        if _LONG_TILDE_RE.search(text):
            text = _LONG_TILDE_RE.sub("~", text)
        if _DOTS_RE.search(text):
            text = _DOTS_RE.sub("…", text)

        for rx, rep, note, cue in self._rules:
            nxt = rx.sub(rep, text)
            if nxt != text:
                text = nxt
                if note and note not in notes:
                    notes.append(note)
                if cue:
                    tones.add(cue)

        text = _MULTI_SPACE_RE.sub(" ", text).strip()
        return NormalizedText(original=raw, normalized=text, applied_notes=notes, tone_cues=tones)

    def match_terms(self, *texts: str, max_matches: int = 10) -> list[tuple[str, str]]:
        combined = "\n".join(texts)
        if not combined.strip():
            return []
        hits: list[tuple[str, str]] = []
        seen: set[str] = set()
        for term, meaning in self._sorted_terms:
            if len(term) == 1 and term not in _SINGLE_CHAR_WHITELIST:
                continue
            if term in combined and term not in seen:
                seen.add(term)
                hits.append((term, meaning))
                if len(hits) >= max_matches:
                    break
        return hits
