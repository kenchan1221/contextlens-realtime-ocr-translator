"""Reference Python port of Kotlin's complexity-based ModelRouter (parity with Android)."""

from __future__ import annotations

import re
from dataclasses import dataclass

TIER_ORDER = {"lite": 0, "standard": 1, "strong": 2}

_DIALECT_CUES = re.compile(
    r"(카더라|뭐라카노|맞제|그라제|억수로|단디|와 이라노|알았데이|묵어라|하능교|아이가)"
)
_IDIOM_CUES = re.compile(
    r"(팔랑귀|긴가민가|땅굴|귀가 얇|입이 짧|손이 [크커]|식은 죽|배보다 배꼽|"
    r"눈에 밟|그림의 떡|발이 넓|김칫국|속을? 버[릴리]|양심 ?없|눈 떠봐야)"
)
_SARCASM_OR_ELLIPSIS = re.compile(r"(\.{2,}|…)\s*\?|맞아요\?|\?!|!\?")
_AMBIGUOUS_SHORT = {
    "마자", "마자요", "맞아", "맞아요", "응", "응 안 돼", "응안돼", "그건 돼", "그건됨",
    "들킴", "아니", "아니야", "몰라", "글쎄", "별로", "진짜", "진짜?", "나도", "싫어",
    "아직", "괜찮아", "그니까",
}


@dataclass(frozen=True, slots=True)
class RouteDecision:
    tier: str
    model: str
    reasoning_effort: str | None
    reasons: tuple[str, ...]


def route_batch(
    items: list[dict],
    *,
    lite_model: str = "deepseek-flash",
    standard_model: str = "deepseek-flash",
    strong_model: str = "deepseek-flash",
    strong_reasoning_effort: str = "none",
    enabled: bool = True,
) -> RouteDecision:
    if not enabled:
        return RouteDecision("standard", standard_model, "none", ("routing_disabled",))
    if not items:
        return RouteDecision("lite", lite_model, "none", ("empty",))

    reasons: list[str] = []
    score = 0
    total_chars = sum(len(it["normalized"]) for it in items)
    max_chars = max(len(it["normalized"]) for it in items)
    has_reply = any(bool(it.get("reply_to", "").strip()) for it in items)
    total_hits = sum(len(it.get("matched_terms") or ()) for it in items)

    if max_chars >= 55 or total_chars >= 140:
        score += 3
        reasons.append(f"long_text({max_chars}/{total_chars})")
    elif max_chars >= 22 or total_chars >= 55:
        score += 1
        reasons.append(f"medium_text({max_chars}/{total_chars})")

    if len(items) >= 10:
        score += 1
        reasons.append(f"large_burst({len(items)})")

    if has_reply:
        score += 2
        reasons.append("reply_to_chain")

    if any(it["normalized"].strip() in _AMBIGUOUS_SHORT for it in items):
        score += 1 if has_reply else 2
        reasons.append("ambiguous_short")

    if total_hits >= 3:
        score += 3
        reasons.append(f"dense_slang({total_hits})")
    elif total_hits >= 1:
        score += 2
        reasons.append(f"slang_hit({total_hits})")

    joined = " ".join(f"{it['original']} {it['normalized']}" for it in items)
    if _IDIOM_CUES.search(joined):
        score += 3
        reasons.append("idiom_cue")
    if _DIALECT_CUES.search(joined):
        score += 3
        reasons.append("dialect_cue")
    if _SARCASM_OR_ELLIPSIS.search(joined):
        score += 2
        reasons.append("rhetorical_or_sarcasm")

    max_unspaced = max(
        (max((len(tok) for tok in re.split(r"[\s\n]+", it["normalized"])), default=0) for it in items),
        default=0,
    )
    if max_unspaced >= 15:
        score += 2
        reasons.append(f"unspaced_run({max_unspaced})")

    if score >= 5:
        tier = "strong"
    elif score >= 2:
        tier = "standard"
    else:
        tier = "lite"
    if not reasons:
        reasons.append("simple_short")

    if tier == "lite":
        return RouteDecision("lite", lite_model, "none", tuple(reasons))
    if tier == "standard":
        return RouteDecision("standard", standard_model, "none", tuple(reasons))
    return RouteDecision("strong", strong_model, strong_reasoning_effort or None, tuple(reasons))
