"""Unit tests for config, .env precedence, profile loading, and hotkey parsing."""

from __future__ import annotations

import sys
from pathlib import Path

import pytest

from bubble_translator.config import load_config, load_profiles


def test_config_and_env_precedence(tmp_path: Path, monkeypatch) -> None:
    (tmp_path / "config.yaml").write_text(
        "deepseek:\n  api_key: from_yaml\n  model: deepseek-flash\nactive_profile: demo\n",
        encoding="utf-8",
    )
    (tmp_path / ".env").write_text('DEEPSEEK_API_KEY="from_dotenv"\n', encoding="utf-8")
    monkeypatch.delenv("DEEPSEEK_API_KEY", raising=False)
    cfg = load_config(tmp_path)
    assert cfg.deepseek.api_key == "from_dotenv"
    assert cfg.deepseek.model == "deepseek-flash"

    monkeypatch.setenv("DEEPSEEK_API_KEY", "from_env")
    cfg2 = load_config(tmp_path)
    assert cfg2.deepseek.api_key == "from_env"


def test_load_profiles_falls_back_to_default(tmp_path: Path) -> None:
    cfg = load_config(tmp_path)
    profs = load_profiles(tmp_path, cfg)
    assert "default" in profs
    assert "書面語" in profs["default"].target_language


@pytest.mark.skipif(sys.platform != "win32", reason="Win32 virtual-key parser")
def test_parse_hotkey() -> None:
    from bubble_translator.win32_capture import MOD_CONTROL, MOD_NOREPEAT, MOD_SHIFT, parse_hotkey

    parsed = parse_hotkey("ctrl+shift+t")
    assert parsed == (MOD_NOREPEAT | MOD_CONTROL | MOD_SHIFT, ord("T"))
    assert parse_hotkey("alt+f4")[1] == 0x73  # type: ignore[index]
    assert parse_hotkey("") is None
