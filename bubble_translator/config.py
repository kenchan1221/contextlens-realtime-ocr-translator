"""Configuration and artist profile loading (YAML + .env)."""

from __future__ import annotations

import os
from pathlib import Path
from typing import Literal

import yaml
from pydantic import BaseModel, Field

from .models import DisplayMode


class DeepSeekConfig(BaseModel):
    api_key: str = ""
    model: str = "deepseek-flash"
    # deepseek-flash enables high thinking by default; "none" keeps chat translation fast
    reasoning_effort: Literal["none", "low", "high", "max"] | None = "none"
    temperature: float = 0.2
    timeout_seconds: float = 25.0
    max_retries: int = 2
    context_window: int = 12
    base_url: str = "https://api.deepseek.com"


class TargetWindowConfig(BaseModel):
    process_names: list[str] = Field(default_factory=lambda: ["YourPhoneAppProxyHost.exe"])
    display_child_class: str = "app_proxy_display_window_winui3"
    title_keywords: list[str] = Field(default_factory=list)


class CaptureConfig(BaseModel):
    poll_interval_ms: int = 100
    settle_delay_ms: int = 220
    diff_threshold: float = 2.0
    scroll_threshold: float = 5.5
    translate_user_messages: bool = False
    preserve_emojis: bool = True


class OcrConfig(BaseModel):
    backend: Literal["rapidocr"] = "rapidocr"
    upscale_factor: float = 2.5
    min_confidence: float = 0.25
    require_hangul: bool = True
    ocr_cache_size: int = 400


class HotkeyConfig(BaseModel):
    toggle_overlay: str = "ctrl+shift+t"
    force_rescan: str = "ctrl+shift+r"
    cycle_mode: str = "ctrl+shift+s"


class OverlayConfig(BaseModel):
    display_mode: DisplayMode = DisplayMode.OVERLAY
    font_family: str = "Microsoft JhengHei UI"
    min_font_ratio: float = 0.78
    max_bubble_width_ratio: float = 0.76
    min_vertical_gap_px: int = 4
    opacity: float = 1.0
    peek_opacity: float = 0.12
    peek_key: Literal["alt", "ctrl", "shift", "none"] = "alt"
    show_overflow_badge: bool = True
    show_notes_dot: bool = True
    hotkeys: HotkeyConfig = Field(default_factory=HotkeyConfig)


class ArtistProfile(BaseModel):
    name: str = "default"
    display_name: str = "預設藝人"
    target_language: str = "繁體中文（書面語）"
    style_instructions: str = (
        "請使用自然、流暢、準確的標準繁體中文書面語（避免粵語口語字如「係、咁、咗」，"
        "亦避免過度生硬的機翻腔）。在維持書面語的前提下，忠實傳達原文的親切、輕鬆、"
        "撒嬌或幽默語氣；遇到偶像連發的短句時，請結合前後文推斷主詞與語境，但仍為每則氣泡"
        "各自輸出簡潔自然的對應譯文。"
    )
    user_nickname: str = ""
    fandom_name: str = ""
    glossary: dict[str, str] = Field(default_factory=dict)
    extra_notes: str = ""


class AppConfig(BaseModel):
    deepseek: DeepSeekConfig = Field(default_factory=DeepSeekConfig)
    target_window: TargetWindowConfig = Field(default_factory=TargetWindowConfig)
    capture: CaptureConfig = Field(default_factory=CaptureConfig)
    ocr: OcrConfig = Field(default_factory=OcrConfig)
    overlay: OverlayConfig = Field(default_factory=OverlayConfig)
    active_profile: str = "default"
    profiles_dir: str = "profiles"
    cache_max_entries: int = 600


def load_dotenv(env_path: Path) -> dict[str, str]:
    """Minimal .env parser (KEY=VALUE, optional single/double quotes, # comments)."""
    values: dict[str, str] = {}
    if not env_path.is_file():
        return values
    for raw_line in env_path.read_text(encoding="utf-8").splitlines():
        line = raw_line.strip()
        if not line or line.startswith("#") or "=" not in line:
            continue
        key, val = line.split("=", 1)
        key = key.strip()
        val = val.strip()
        if len(val) >= 2 and val[0] == val[-1] and val[0] in ("'", '"'):
            val = val[1:-1]
        if key:
            values[key] = val
    return values


def load_config(base_dir: Path, config_path: Path | None = None) -> AppConfig:
    cfg_file = config_path or (base_dir / "config.yaml")
    data: dict = {}
    if cfg_file.is_file():
        loaded = yaml.safe_load(cfg_file.read_text(encoding="utf-8"))
        if isinstance(loaded, dict):
            data = loaded
    cfg = AppConfig.model_validate(data)

    # API key precedence: process env -> .env -> config.yaml
    dotenv = load_dotenv(base_dir / ".env")
    env_key = os.environ.get("DEEPSEEK_API_KEY", "").strip()
    if env_key:
        cfg.deepseek.api_key = env_key
    elif dotenv.get("DEEPSEEK_API_KEY", "").strip():
        cfg.deepseek.api_key = dotenv["DEEPSEEK_API_KEY"].strip()
    else:
        cfg.deepseek.api_key = cfg.deepseek.api_key.strip()

    if cfg.deepseek.model.strip().lower().startswith("gemini-"):
        cfg.deepseek.model = "deepseek-flash"

    return cfg


def load_profiles(base_dir: Path, cfg: AppConfig) -> dict[str, ArtistProfile]:
    profiles_path = Path(cfg.profiles_dir)
    if not profiles_path.is_absolute():
        profiles_path = base_dir / profiles_path

    profiles: dict[str, ArtistProfile] = {}
    if profiles_path.is_dir():
        for path in sorted(profiles_path.glob("*.y*ml")):
            try:
                raw = yaml.safe_load(path.read_text(encoding="utf-8"))
                if not isinstance(raw, dict):
                    continue
                raw.setdefault("name", path.stem)
                profile = ArtistProfile.model_validate(raw)
                profiles[profile.name] = profile
            except Exception:
                continue

    if "default" not in profiles:
        profiles["default"] = ArtistProfile()
    return profiles
