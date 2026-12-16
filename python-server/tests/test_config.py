from pathlib import Path

import pytest
from pydantic import ValidationError

from config.loader import AppConfig, load_config

CONFIG_PATH = Path(__file__).resolve().parent.parent / "config" / "models.yaml"


def test_load_default_models_config() -> None:
    cfg = load_config(CONFIG_PATH)

    assert isinstance(cfg, AppConfig)
    assert cfg.stt.provider == "deepgram"
    assert cfg.stt.model == "nova-3"
    assert cfg.stt.sample_rate == 16000
    assert cfg.stt.api_key_env == "DEEPGRAM_API_KEY"

    assert cfg.tts.provider == "deepgram"
    assert cfg.tts.model == "aura-2"
    assert cfg.tts.encoding == "linear16"
    assert cfg.tts.sample_rate == 16000
    assert cfg.tts.api_key_env == "DEEPGRAM_API_KEY"
    assert len(cfg.tts.voices) == 3
    assert cfg.tts.default_voice in cfg.tts.voices

    assert cfg.llm.provider in {"gemini", "openrouter", "openai_compatible"}
    assert cfg.llm.api_key_env == "GEMINI_API_KEY"
    assert "sk-" not in cfg.llm.api_key_env

    assert cfg.memory.provider == "neon"
    assert cfg.memory.database_url_env == "DATABASE_URL"
    assert cfg.memory.embedding_model == "gemini-embedding-2"
    assert cfg.memory.embedding_dimensions == 1536
    assert cfg.memory.embedding_api_key_env == "GEMINI_API_KEY"
    assert cfg.session.live_idle_timeout_secs == 60
    assert cfg.session.auth_token_env == "VOICEAPP_TOKEN"


def test_get_voice_profile_and_unknown_voice() -> None:
    cfg = load_config(CONFIG_PATH)
    default_profile = cfg.get_voice(cfg.tts.default_voice)
    assert default_profile.id == cfg.tts.default_voice
    assert default_profile.provider_voice_id

    with pytest.raises(ValueError, match="Unknown voice profile"):
        cfg.get_voice("nonexistent-voice-id")


def test_missing_config_file_raises(tmp_path: Path) -> None:
    with pytest.raises(FileNotFoundError):
        load_config(tmp_path / "missing.yaml")


def test_invalid_default_voice_rejected(tmp_path: Path) -> None:
    bad_yaml = tmp_path / "bad_models.yaml"
    bad_yaml.write_text(
        """
stt:
  provider: deepgram
  model: nova-3
  api_key_env: DEEPGRAM_API_KEY
  sample_rate: 16000
tts:
  provider: deepgram
  model: aura-2
  api_key_env: DEEPGRAM_API_KEY
  encoding: linear16
  sample_rate: 16000
  default_voice: missing_profile
  voices:
    assistant:
      id: assistant
      name: Thalia
      provider_voice_id: aura-2-thalia-en
llm:
  provider: openrouter
  base_url: https://openrouter.ai/api/v1
  model: google/gemini-2.5-flash
  api_key_env: OPENROUTER_API_KEY
memory:
  provider: neon
  database_url_env: DATABASE_URL
  embedding_model: openai/text-embedding-3-small
  embedding_api_key_env: OPENROUTER_API_KEY
  embedding_base_url: https://openrouter.ai/api/v1
""".strip(),
        encoding="utf-8",
    )

    with pytest.raises(ValidationError):
        load_config(bad_yaml)

