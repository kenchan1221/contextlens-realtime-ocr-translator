"""Unit tests for DeepSeek translator payload, response parsing, retry fallback, and cache."""

from __future__ import annotations

import json
from typing import Any

import pytest

from bubble_translator.config import ArtistProfile, DeepSeekConfig
from bubble_translator.models import TranslationItem
from bubble_translator.translator import (
    DeepSeekTranslationError,
    DeepSeekTranslator,
    TranslationCache,
    parse_llm_response,
    profile_fingerprint,
)


class _FakeResponse:
    def __init__(self, status_code: int, body: dict[str, Any] | str) -> None:
        self.status_code = status_code
        self._body = body
        self.text = body if isinstance(body, str) else json.dumps(body, ensure_ascii=False)

    def json(self) -> Any:
        if isinstance(self._body, str):
            return json.loads(self._body)
        return self._body


class _FakeSession:
    def __init__(self, responses: list[_FakeResponse]) -> None:
        self.responses = list(responses)
        self.calls: list[dict[str, Any]] = []

    def post(self, url: str, headers: dict, json: dict, timeout: float) -> _FakeResponse:  # noqa: A002
        self.calls.append({"url": url, "headers": headers, "json": json, "timeout": timeout})
        return self.responses.pop(0)


def test_parse_llm_response_handles_fences_and_order() -> None:
    raw = """```json
    {
      "translations": [
        {"id": "b_02", "translation": "快點睡覺吧", "tone_note": "撒嬌", "slang_notes": []},
        {"id": "b_01", "translation": "三點半了", "tone_note": "驚訝", "slang_notes": [{"term": "세시반", "meaning": "三點半"}]}
      ]
    }
    ```"""
    items = parse_llm_response(raw, [("b_01", "세시반이다"), ("b_02", "얼렁자자")])
    assert [i.bubble_id for i in items] == ["b_01", "b_02"]
    assert items[0].translation == "三點半了"
    assert items[0].slang_notes[0].term == "세시반"
    assert items[1].translation == "快點睡覺吧"


def test_translator_uses_bearer_text_only_and_records_history() -> None:
    payload_text = json.dumps(
        {
            "translations": [
                {"id": "b_01", "translation": "你好", "tone_note": "親切", "slang_notes": []}
            ]
        },
        ensure_ascii=False,
    )
    sess = _FakeSession(
        [_FakeResponse(200, {"choices": [{"message": {"role": "assistant", "content": payload_text}}]})]
    )
    cfg = DeepSeekConfig(api_key="SECRET_KEY", model="deepseek-flash", reasoning_effort="none")
    prof = ArtistProfile(user_nickname="小明", glossary={"점메추": "午餐推薦"})
    tr = DeepSeekTranslator(cfg, session=sess)  # type: ignore[arg-type]

    res = tr.translate_batch([("b_01", "안녕")], prof)
    assert len(res) == 1 and res[0].translation == "你好"
    call = sess.calls[0]
    assert call["url"] == "https://api.deepseek.com/chat/completions"
    assert "SECRET_KEY" not in call["url"]
    assert call["headers"]["Authorization"] == "Bearer SECRET_KEY"
    assert call["json"]["model"] == "deepseek-flash"
    assert call["json"]["response_format"] == {"type": "json_object"}
    assert call["json"]["reasoning_effort"] == "none"
    assert "temperature" in call["json"]
    # Strictly text-only messages
    for msg in call["json"]["messages"]:
        assert isinstance(msg["content"], str)
    sys_text = call["json"]["messages"][0]["content"]
    assert "小明" in sys_text and "점메추" in sys_text
    assert tr.get_context(set()) == ["안녕"]


def test_translator_retries_without_reasoning_effort_on_400() -> None:
    ok_text = json.dumps(
        {"translations": [{"id": "b_01", "translation": "早安", "tone_note": "", "slang_notes": []}]},
        ensure_ascii=False,
    )
    sess = _FakeSession(
        [
            _FakeResponse(400, {"error": {"message": "reasoning_effort is not supported"}}),
            _FakeResponse(200, {"choices": [{"message": {"content": ok_text}}]}),
        ]
    )
    tr = DeepSeekTranslator(DeepSeekConfig(api_key="K", reasoning_effort="low"), session=sess)  # type: ignore[arg-type]
    res = tr.translate_batch([("b_01", "굿모닝")], ArtistProfile())
    assert res[0].translation == "早安"
    assert len(sess.calls) == 2
    assert "temperature" not in sess.calls[0]["json"]
    assert "reasoning_effort" not in sess.calls[1]["json"]
    assert "temperature" in sess.calls[1]["json"]


def test_translator_raises_without_api_key_or_on_402() -> None:
    tr = DeepSeekTranslator(DeepSeekConfig(api_key=""))
    with pytest.raises(DeepSeekTranslationError):
        tr.translate_batch([("b_01", "안녕")], ArtistProfile())

    sess = _FakeSession([_FakeResponse(402, {"error": {"message": "Insufficient Balance"}})])
    tr2 = DeepSeekTranslator(DeepSeekConfig(api_key="K"), session=sess)  # type: ignore[arg-type]
    with pytest.raises(DeepSeekTranslationError, match="402"):
        tr2.translate_batch([("b_01", "안녕")], ArtistProfile())


def test_cache_and_profile_fingerprint() -> None:
    p1 = ArtistProfile(glossary={"a": "b"})
    p2 = ArtistProfile(glossary={"a": "c"})
    fp1, fp2 = profile_fingerprint(p1), profile_fingerprint(p2)
    assert fp1 != fp2
    cache = TranslationCache(max_entries=100)
    k_a = cache.make_key(fp1, "응", "밥 먹었어?")
    k_b = cache.make_key(fp1, "응", "잘 잤어?")
    assert k_a != k_b
    item = TranslationItem("b_01", "응", "吃了")
    cache.put(k_a, item)
    assert cache.get(k_a) is item
    assert cache.get(k_b) is None
