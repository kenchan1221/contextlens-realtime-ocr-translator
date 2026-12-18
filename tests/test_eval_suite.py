"""Unit tests for the eval suite regression gate, normalizer, and router."""

from __future__ import annotations

import json
from pathlib import Path

from eval.normalizer import GlossaryAndNormalizer
from eval.router import route_batch
from eval.run_eval import DEFAULT_GLOSSARY, _CANTONESE_RE, compare_reports


def test_cantonese_filter_allows_standard_compounds() -> None:
    assert not _CANTONESE_RE.search("沒關係，這跟我有關聯")
    assert not _CANTONESE_RE.search("請保持聯繫")
    assert _CANTONESE_RE.search("係咁架")
    assert _CANTONESE_RE.search("唔好意思")
    assert _CANTONESE_RE.search("食咗飯未")


def test_normalizer_and_glossary_parity_smoke() -> None:
    gn = GlossaryAndNormalizer.from_file(DEFAULT_GLOSSARY)
    r1 = gn.normalize("ㅋㅋㅋㅋㅋㅋㅋㅋㅋ 진짜 마니 조아!!!")
    assert r1.normalized == "ㅋㅋㅋ 진짜 많이 좋아!!"
    assert "laugh_heavy" in r1.tone_cues
    assert "aegyo" in r1.tone_cues
    # Unrelated word must not be corrupted
    assert gn.normalize("그때지").normalized == "그때지"
    assert gn.normalize("진짜 때지").normalized == "진짜 돼지"
    hits = {t for t, _ in gn.match_terms("두쫀쿠랑 파떡치 먹고 싶어")}
    assert hits == {"두쫀쿠", "파떡치"}


def test_router_tiers() -> None:
    lite = route_batch([{"original": "오늘 날씨 좋다", "normalized": "오늘 날씨 좋다", "reply_to": "", "matched_terms": []}])
    assert lite.tier == "lite"
    assert lite.model == "deepseek-flash"
    assert lite.reasoning_effort == "none"

    std = route_batch([{"original": "응안돼", "normalized": "응 안 돼", "reply_to": "내일 밤샐래", "matched_terms": []}])
    assert std.tier in ("standard", "strong")
    assert std.model == "deepseek-flash"

    strong = route_batch(
        [
            {
                "original": "사실 나 팔랑귀라서 파떡치랑 망빙이랑 두쫀쿠 추천해주면 바로 시켜 먹어",
                "normalized": "사실 나 팔랑귀라서 파떡치랑 망빙이랑 두쫀쿠 추천해주면 바로 시켜 먹어",
                "reply_to": "",
                "matched_terms": [("파떡치", "x"), ("망빙", "y"), ("두쫀쿠", "z")],
            }
        ]
    )
    assert strong.tier == "strong"
    assert strong.model == "deepseek-flash"
    assert strong.reasoning_effort == "none"


def test_compare_reports_gate(tmp_path: Path) -> None:
    base = tmp_path / "base.json"
    ok = tmp_path / "ok.json"
    bad_acc = tmp_path / "bad_acc.json"
    bad_p95 = tmp_path / "bad_p95.json"

    base.write_text(json.dumps({"accuracy_pct": 92.0, "latency_ms": {"p95": 1000.0}}), encoding="utf-8")
    ok.write_text(json.dumps({"accuracy_pct": 91.5, "latency_ms": {"p95": 1100.0}}), encoding="utf-8")
    bad_acc.write_text(json.dumps({"accuracy_pct": 88.0, "latency_ms": {"p95": 950.0}}), encoding="utf-8")
    bad_p95.write_text(json.dumps({"accuracy_pct": 93.0, "latency_ms": {"p95": 1400.0}}), encoding="utf-8")

    assert compare_reports(base, ok, max_acc_drop=2.0, max_p95_increase_pct=25.0) == 0
    assert compare_reports(base, bad_acc, max_acc_drop=2.0, max_p95_increase_pct=25.0) == 1
    assert compare_reports(base, bad_p95, max_acc_drop=2.0, max_p95_increase_pct=25.0) == 1
