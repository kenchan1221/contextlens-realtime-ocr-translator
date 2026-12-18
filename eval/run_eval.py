"""Automated LLM Eval & Regression Suite for ContextLens.

Modes:
  - offline (default): validates 120-case Golden Dataset schema, normalization rules,
    character compression ratio, glossary recall, and model-router invariants with
    zero API calls (runs on every CI push/PR).
  - live: executes the Golden Dataset (or a --limit slice) against Gemini API using
    selected --prompt-version (v1/v2) and routed/fixed model, measuring keyword accuracy,
    polarity/Cantonese-violation rate, P50/P95 latency, token usage, and optional
    LLM-as-a-Judge semantic score.
  - --compare baseline.json candidate.json: CI regression gate failing on accuracy drop
    or P95 latency regression beyond allowed tolerances.
"""

from __future__ import annotations

import argparse
import json
import os
import re
import statistics
import sys
import time
from collections import Counter
from pathlib import Path
from typing import Any

import requests

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT))

from bubble_translator.config import load_dotenv
from bubble_translator.translator import parse_llm_response
from eval.normalizer import GlossaryAndNormalizer
from eval.router import TIER_ORDER, route_batch

DEFAULT_DATASET = ROOT / "eval" / "golden_dataset.jsonl"
DEFAULT_GLOSSARY = ROOT / "shared" / "glossaries" / "korean_casual_v1.json"
DEFAULT_REPORT = ROOT / "eval" / "reports" / "latest.json"

# Cantonese colloquialisms disallowed in 標準繁體中文書面語
# (Exclude standard written compounds like 關係/聯繫/體系/維繫 for 係)
_CANTONESE_RE = re.compile(r"(?:(?<![關聯體維心實直世嫡旁])係(?![統數列])|[咁咗喺唔嘅佢哋冇])")
_HANGUL_LEFT_RE = re.compile(r"[\uAC00-\uD7A3\u3130-\u318F]")


def load_dataset(path: Path) -> list[dict[str, Any]]:
    rows: list[dict[str, Any]] = []
    for lineno, line in enumerate(path.read_text(encoding="utf-8").splitlines(), start=1):
        s = line.strip()
        if not s:
            continue
        try:
            obj = json.loads(s)
        except json.JSONDecodeError as exc:
            raise ValueError(f"{path}:{lineno} invalid JSON: {exc}") from exc
        rows.append(obj)
    return rows


def percentile(values: list[float], p: float) -> float:
    if not values:
        return 0.0
    ordered = sorted(values)
    k = (len(ordered) - 1) * (p / 100.0)
    f = int(k)
    c = min(f + 1, len(ordered) - 1)
    if f == c:
        return float(ordered[f])
    return float(ordered[f] + (ordered[c] - ordered[f]) * (k - f))


def build_prompt_system(
    version: str,
    pack: dict[str, Any],
    matched: list[tuple[str, str]],
    user_nickname: str,
) -> str:
    if version == "v1":
        # Minimal baseline prompt (for A/B comparison against v2)
        return (
            "你是韓文翻譯員。請將輸入 JSON 中的韓文 items 翻譯成標準繁體中文書面語，"
            "僅輸出合法 JSON 物件："
            '{"translations":[{"id":"b_01","translation":"...","tone_note":"","slang_notes":[]}]}'
        )
    # v2: full context-aware + reply_to + glossary + tone_cues prompt
    lines = [
        "你是專精於韓文日常即時通訊、美食文化、流行縮寫與多輪語境的專業翻譯員。",
        "目標語言：繁體中文（書面語）。",
        str(pack.get("style_instructions", "")),
    ]
    if user_nickname:
        lines.append(f"讀者暱稱：「{user_nickname}」。若出現請原樣保留，切勿當作韓文翻譯。")
    if matched:
        lines.append("本批次命中的專屬詞彙對照（請優先採用）：")
        for term, meaning in matched:
            lines.append(f"- {term} => {meaning}")
    lines.extend(
        [
            "翻譯規則：",
            "1. `context` 僅供理解語境與主詞，請勿輸出。",
            "2. 若含 `reply_to`，務必嚴格結合引用立場，切勿把肯定／否定翻反。",
            "3. `translation` 需精煉自然、不可塞入括號解釋，不可使用粵語口語字（係/咁/咗/唔/嘅），不可殘留韓文字母。",
            "4. 語氣填於 `tone_note`（2～6 字），流行語／雙關／梗填於 `slang_notes`。",
            "5. 若發現輕微 OCR 錯字或漏空格，請依上下文合理還原後翻譯。",
            "6. 僅輸出一個合法 JSON 物件（不加 Markdown 圍欄）：",
            '{"translations":[{"id":"b_01","translation":"...","tone_note":"","slang_notes":[]}]}',
        ]
    )
    return "\n".join(lines)


def run_offline(rows: list[dict[str, Any]], gn: GlossaryAndNormalizer) -> dict[str, Any]:
    errors: list[str] = []
    seen_ids: set[str] = set()
    cat_counts: Counter[str] = Counter()
    tier_counts: Counter[str] = Counter()

    raw_chars_total = 0
    norm_chars_total = 0
    glossary_expected = 0
    glossary_hit = 0
    norm_checks = 0
    norm_passed = 0
    route_checks = 0
    route_passed = 0

    for row in rows:
        cid = str(row.get("id", ""))
        if not cid or cid in seen_ids:
            errors.append(f"Duplicate or missing id: {cid!r}")
            continue
        seen_ids.add(cid)

        cat = str(row.get("category", ""))
        src = str(row.get("source", ""))
        ref = str(row.get("reference", ""))
        reply_to = str(row.get("reply_to", ""))
        if not cat or not src or not ref:
            errors.append(f"{cid}: missing category/source/reference")
            continue
        cat_counts[cat] += 1

        if _CANTONESE_RE.search(ref):
            errors.append(f"{cid}: reference contains Cantonese colloquialism: {ref!r}")

        nr = gn.normalize(src, enabled=True)
        nr_reply = gn.normalize(reply_to, enabled=True).normalized if reply_to else ""
        raw_chars_total += len(src)
        norm_chars_total += len(nr.normalized)

        exp_in = row.get("expected_normalized_contains")
        if exp_in is not None:
            norm_checks += 1
            if exp_in in nr.normalized:
                norm_passed += 1
            else:
                errors.append(f"{cid}: expected normalized to contain {exp_in!r}, got {nr.normalized!r}")

        exp_not = row.get("expected_normalized_not_contains")
        if exp_not is not None:
            norm_checks += 1
            if exp_not not in nr.normalized:
                norm_passed += 1
            else:
                errors.append(f"{cid}: normalized must NOT contain {exp_not!r}, got {nr.normalized!r}")

        matched = gn.match_terms(src, nr.normalized, reply_to, nr_reply)
        matched_terms = {t for t, _ in matched}
        for exp_term in row.get("expected_glossary_hits") or []:
            glossary_expected += 1
            if exp_term in matched_terms:
                glossary_hit += 1
            else:
                errors.append(f"{cid}: missed glossary hit {exp_term!r} (got {sorted(matched_terms)})")

        decision = route_batch(
            [{"original": src, "normalized": nr.normalized, "reply_to": nr_reply, "matched_terms": matched}]
        )
        tier_counts[decision.tier] += 1

        min_tier = row.get("min_route_tier")
        if min_tier:
            route_checks += 1
            if TIER_ORDER[decision.tier] >= TIER_ORDER[min_tier]:
                route_passed += 1
            else:
                errors.append(
                    f"{cid}: routed to {decision.tier}, expected >= {min_tier} (reasons={decision.reasons})"
                )

        max_tier = row.get("max_route_tier")
        if max_tier:
            route_checks += 1
            if TIER_ORDER[decision.tier] <= TIER_ORDER[max_tier]:
                route_passed += 1
            else:
                errors.append(
                    f"{cid}: routed to {decision.tier}, expected <= {max_tier} (reasons={decision.reasons})"
                )

    chars_saved = raw_chars_total - norm_chars_total
    reduction_pct = (chars_saved * 100.0 / raw_chars_total) if raw_chars_total else 0.0
    glossary_recall = (glossary_hit * 100.0 / glossary_expected) if glossary_expected else 100.0

    # Verify shared glossary stays synced with bundled Android asset
    android_glossary = ROOT / "android" / "app" / "src" / "main" / "assets" / "glossaries" / "korean_casual_v1.json"
    if DEFAULT_GLOSSARY.is_file() and android_glossary.is_file():
        if json.loads(DEFAULT_GLOSSARY.read_text(encoding="utf-8")) != json.loads(
            android_glossary.read_text(encoding="utf-8")
        ):
            errors.append("Glossary mismatch between shared/glossaries and android assets!")

    return {
        "mode": "offline",
        "total_cases": len(rows),
        "categories": dict(sorted(cat_counts.items())),
        "normalization": {
            "raw_chars": raw_chars_total,
            "normalized_chars": norm_chars_total,
            "chars_saved": chars_saved,
            "char_reduction_pct": round(reduction_pct, 2),
            "checks_passed": norm_passed,
            "checks_total": norm_checks,
        },
        "glossary": {
            "hits": glossary_hit,
            "expected": glossary_expected,
            "recall_pct": round(glossary_recall, 2),
        },
        "router": {
            "tier_distribution": dict(sorted(tier_counts.items())),
            "checks_passed": route_passed,
            "checks_total": route_checks,
        },
        "errors": errors,
        "passed": len(errors) == 0 and len(rows) >= 100,
    }


def _call_deepseek(
    session: requests.Session,
    api_key: str,
    base_url: str,
    model: str,
    system_text: str,
    user_obj: dict[str, Any],
    reasoning_effort: str | None,
) -> tuple[str, float, dict[str, Any]]:
    base = base_url.strip().rstrip("/") or "https://api.deepseek.com"
    url = base if base.endswith("/chat/completions") else f"{base}/chat/completions"
    headers = {"Content-Type": "application/json", "Authorization": f"Bearer {api_key}"}
    thinking_active = reasoning_effort is not None and reasoning_effort != "none"
    payload: dict[str, Any] = {
        "model": model,
        "stream": False,
        "messages": [
            {"role": "system", "content": system_text},
            {"role": "user", "content": json.dumps(user_obj, ensure_ascii=False)},
        ],
        "response_format": {"type": "json_object"},
    }
    if reasoning_effort is not None:
        payload["reasoning_effort"] = reasoning_effort
    if not thinking_active:
        payload["temperature"] = 0.1

    t0 = time.perf_counter()
    resp = session.post(url, headers=headers, json=payload, timeout=35.0)
    elapsed_ms = (time.perf_counter() - t0) * 1000.0
    if resp.status_code == 400 and reasoning_effort is not None and "reasoning" in resp.text.lower():
        payload.pop("reasoning_effort", None)
        payload["temperature"] = 0.1
        t0 = time.perf_counter()
        resp = session.post(url, headers=headers, json=payload, timeout=35.0)
        elapsed_ms = (time.perf_counter() - t0) * 1000.0
    resp.raise_for_status()
    body = resp.json()
    raw_text = str(body["choices"][0]["message"].get("content") or "")
    usage = body.get("usage", {})
    return raw_text, elapsed_ms, usage


def run_live(
    rows: list[dict[str, Any]],
    gn: GlossaryAndNormalizer,
    *,
    api_key: str,
    base_url: str,
    prompt_version: str,
    fixed_model: str | None,
    use_normalization: bool,
    limit: int | None,
) -> dict[str, Any]:
    subset = rows[:limit] if limit else rows
    session = requests.Session()
    latencies: list[float] = []
    tier_counts: Counter[str] = Counter()
    total_prompt_tokens = 0
    total_output_tokens = 0
    passed_cases = 0
    cantonese_violations = 0
    hangul_leaks = 0
    failures: list[dict[str, Any]] = []

    for row in subset:
        cid = row["id"]
        src = row["source"]
        reply_to = row.get("reply_to", "")
        context = row.get("context") or []
        nick = row.get("user_nickname", "")

        nr = gn.normalize(src, enabled=use_normalization)
        nr_reply = gn.normalize(reply_to, enabled=use_normalization).normalized if reply_to else ""
        matched = gn.match_terms(src, nr.normalized, reply_to, nr_reply) if prompt_version != "v1" else []

        if fixed_model:
            model, tier, effort = fixed_model, "fixed", "none"
        else:
            dec = route_batch(
                [{"original": src, "normalized": nr.normalized, "reply_to": nr_reply, "matched_terms": matched}]
            )
            model, tier, effort = dec.model, dec.tier, dec.reasoning_effort
        tier_counts[tier] += 1

        sys_text = build_prompt_system(prompt_version, gn.pack, matched, nick)
        item_obj: dict[str, Any] = {"id": "b_01", "text": nr.normalized}
        if nr_reply and prompt_version != "v1":
            item_obj["reply_to"] = nr_reply
        if nr.tone_cues and prompt_version != "v1":
            item_obj["tone_cues"] = sorted(nr.tone_cues)
        user_obj = {"context": context if prompt_version != "v1" else [], "items": [item_obj]}

        raw_text, ms, usage = _call_deepseek(session, api_key, base_url, model, sys_text, user_obj, effort)
        latencies.append(ms)
        total_prompt_tokens += int(usage.get("prompt_tokens", 0))
        total_output_tokens += int(usage.get("completion_tokens", 0))

        parsed = parse_llm_response(raw_text, [("b_01", src)])
        tr = parsed[0].translation if parsed else ""

        reasons: list[str] = []
        must_any = row.get("must_contain_any") or []
        if must_any and not any(tok in tr for tok in must_any):
            reasons.append(f"missing_any({must_any})")
        for bad in row.get("must_not_contain") or []:
            if bad in tr:
                reasons.append(f"forbidden({bad})")
        if nick and nick not in tr and nick in src:
            reasons.append(f"nickname_lost({nick})")
        if _CANTONESE_RE.search(tr):
            cantonese_violations += 1
            reasons.append("cantonese_colloquialism")
        if _HANGUL_LEFT_RE.search(tr):
            hangul_leaks += 1
            reasons.append("hangul_leak")

        if not reasons:
            passed_cases += 1
        else:
            failures.append({"id": cid, "tier": tier, "translation": tr, "reasons": reasons})

    n = max(1, len(subset))
    return {
        "mode": "live",
        "prompt_version": prompt_version,
        "normalization_enabled": use_normalization,
        "fixed_model": fixed_model,
        "total_cases": len(subset),
        "accuracy_pct": round(passed_cases * 100.0 / n, 2),
        "passed_cases": passed_cases,
        "cantonese_violations": cantonese_violations,
        "hangul_leaks": hangul_leaks,
        "latency_ms": {
            "p50": round(percentile(latencies, 50), 1),
            "p95": round(percentile(latencies, 95), 1),
            "p99": round(percentile(latencies, 99), 1),
            "mean": round(statistics.mean(latencies), 1) if latencies else 0.0,
        },
        "tokens": {
            "prompt_total": total_prompt_tokens,
            "output_total": total_output_tokens,
            "prompt_avg": round(total_prompt_tokens / n, 1),
        },
        "tier_distribution": dict(sorted(tier_counts.items())),
        "failures": failures,
    }


def compare_reports(
    baseline_path: Path, candidate_path: Path, max_acc_drop: float, max_p95_increase_pct: float
) -> int:
    base = json.loads(baseline_path.read_text(encoding="utf-8"))
    cand = json.loads(candidate_path.read_text(encoding="utf-8"))
    b_acc = float(base.get("accuracy_pct", 0.0))
    c_acc = float(cand.get("accuracy_pct", 0.0))
    b_p95 = float(base.get("latency_ms", {}).get("p95", 0.0))
    c_p95 = float(cand.get("latency_ms", {}).get("p95", 0.0))

    print(f"Accuracy: {b_acc:.2f}% -> {c_acc:.2f}% (delta={c_acc - b_acc:+.2f}pp)")
    p95_delta_pct = ((c_p95 - b_p95) * 100.0 / b_p95) if b_p95 > 0 else 0.0
    print(f"P95 latency: {b_p95:.1f}ms -> {c_p95:.1f}ms ({p95_delta_pct:+.1f}%)")

    failed = False
    if b_acc - c_acc > max_acc_drop:
        print(f"REGRESSION: accuracy dropped by {b_acc - c_acc:.2f}pp > {max_acc_drop:.2f}pp")
        failed = True
    if b_p95 > 0 and p95_delta_pct > max_p95_increase_pct:
        print(f"REGRESSION: P95 increased by {p95_delta_pct:.1f}% > {max_p95_increase_pct:.1f}%")
        failed = True
    return 1 if failed else 0


def format_markdown(report: dict[str, Any]) -> str:
    if report["mode"] == "offline":
        nm = report["normalization"]
        gl = report["glossary"]
        rt = report["router"]
        lines = [
            "### ContextLens Offline Eval Report",
            f"- **Golden Dataset**: {report['total_cases']} cases across {len(report['categories'])} categories",
            f"- **Normalization**: {nm['checks_passed']}/{nm['checks_total']} passed | "
            f"chars {nm['raw_chars']} -> {nm['normalized_chars']} (`-{nm['chars_saved']}` / `-{nm['char_reduction_pct']}%`)",
            f"- **Glossary Recall**: {gl['hits']}/{gl['expected']} (`{gl['recall_pct']}%`)",
            f"- **Model Router**: {rt['checks_passed']}/{rt['checks_total']} invariants passed | distribution: `{rt['tier_distribution']}`",
            f"- **Status**: {'PASS' if report['passed'] else 'FAIL'}",
        ]
        if report["errors"]:
            lines.append("\n#### Errors")
            for e in report["errors"][:30]:
                lines.append(f"- {e}")
        return "\n".join(lines)

    lat = report["latency_ms"]
    tok = report["tokens"]
    lines = [
        f"### ContextLens Live LLM Eval (`prompt={report['prompt_version']}`, `norm={report['normalization_enabled']}`)",
        f"- **Accuracy**: `{report['passed_cases']}/{report['total_cases']}` (**{report['accuracy_pct']}%**)",
        f"- **Latency (ms)**: P50=`{lat['p50']}` | **P95=`{lat['p95']}`** | P99=`{lat['p99']}` | Mean=`{lat['mean']}`",
        f"- **Tokens**: avg prompt=`{tok['prompt_avg']}` | total prompt=`{tok['prompt_total']}` | total output=`{tok['output_total']}`",
        f"- **Style violations**: Cantonese=`{report['cantonese_violations']}` | Hangul leaks=`{report['hangul_leaks']}`",
        f"- **Route distribution**: `{report['tier_distribution']}`",
    ]
    return "\n".join(lines)


def main() -> int:
    if hasattr(sys.stdout, "reconfigure"):
        sys.stdout.reconfigure(encoding="utf-8", errors="replace")

    parser = argparse.ArgumentParser(description="ContextLens LLM Eval & Regression Suite")
    parser.add_argument("--mode", choices=("offline", "live"), default="offline")
    parser.add_argument("--dataset", type=Path, default=DEFAULT_DATASET)
    parser.add_argument("--glossary", type=Path, default=DEFAULT_GLOSSARY)
    parser.add_argument("--out", type=Path, default=DEFAULT_REPORT)
    parser.add_argument("--prompt-version", choices=("v1", "v2"), default="v2")
    parser.add_argument("--model", default=None, help="Fix a single model instead of routed tiers")
    parser.add_argument("--base-url", default="https://api.deepseek.com", help="OpenAI-compatible base URL")
    parser.add_argument("--no-normalize", action="store_true")
    parser.add_argument("--limit", type=int, default=None)
    parser.add_argument("--compare", nargs=2, metavar=("BASELINE", "CANDIDATE"))
    parser.add_argument("--max-acc-drop", type=float, default=2.0)
    parser.add_argument("--max-p95-increase-pct", type=float, default=25.0)
    args = parser.parse_args()

    if args.compare:
        return compare_reports(
            Path(args.compare[0]), Path(args.compare[1]), args.max_acc_drop, args.max_p95_increase_pct
        )

    rows = load_dataset(args.dataset)
    gn = GlossaryAndNormalizer.from_file(args.glossary)

    if args.mode == "offline":
        report = run_offline(rows, gn)
    else:
        dotenv = load_dotenv(ROOT / ".env")
        api_key = os.environ.get("DEEPSEEK_API_KEY", "").strip() or dotenv.get("DEEPSEEK_API_KEY", "").strip()
        if not api_key:
            print("ERROR: DEEPSEEK_API_KEY not set for --mode live", file=sys.stderr)
            return 2
        report = run_live(
            rows,
            gn,
            api_key=api_key,
            base_url=args.base_url,
            prompt_version=args.prompt_version,
            fixed_model=args.model,
            use_normalization=not args.no_normalize,
            limit=args.limit,
        )

    args.out.parent.mkdir(parents=True, exist_ok=True)
    args.out.write_text(json.dumps(report, ensure_ascii=False, indent=2), encoding="utf-8")
    md = format_markdown(report)
    print(md)
    summary_file = os.environ.get("GITHUB_STEP_SUMMARY")
    if summary_file:
        with open(summary_file, "a", encoding="utf-8") as fh:
            fh.write(md + "\n\n")

    if args.mode == "offline" and not report["passed"]:
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
