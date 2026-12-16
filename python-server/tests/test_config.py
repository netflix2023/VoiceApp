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

    assert cfg.tts.provider == "cartesia"
    assert len(cfg.tts.voices) == 3
    assert cfg.tts.default_voice in cfg.tts.voices

    assert cfg.llm.provider in {"openrouter", "openai_compatible"}
    assert cfg.llm.api_key_env
    assert "sk-" not in cfg.llm.api_key_env

    assert cfg.memory.index_name
    assert cfg.memory.embed_model
    assert cfg.memory.api_key_env == "PINECONE_API_KEY"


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
  provider: cartesia
  model: sonic-2
  api_key_env: CARTESIA_API_KEY
  default_voice: missing_profile
  voices:
    assistant:
      id: assistant
      name: Assistant
      provider_voice_id: abc-123
llm:
  provider: openrouter
  base_url: https://openrouter.ai/api/v1
  model: google/gemini-2.5-flash
  api_key_env: OPENROUTER_API_KEY
memory:
  provider: pinecone
  index_name: voiceapp-memory
  namespace: default
  embed_model: llama-text-embed-v2
  api_key_env: PINECONE_API_KEY
""".strip(),
        encoding="utf-8",
    )

    with pytest.raises(ValidationError):
        load_config(bad_yaml)

