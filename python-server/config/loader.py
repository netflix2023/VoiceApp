from pathlib import Path
from typing import Literal

import yaml
from pydantic import BaseModel, Field, model_validator


class VoiceProfile(BaseModel):
    """Named TTS voice profile mapped to a Cartesia voice ID."""

    id: str = Field(min_length=1)
    name: str = Field(min_length=1)
    provider_voice_id: str = Field(min_length=1)
    description: str = ""


class SttConfig(BaseModel):
    """Speech-to-text provider settings."""

    provider: Literal["deepgram"] = "deepgram"
    model: str = Field(min_length=1)
    api_key_env: str = Field(min_length=1)
    language: str = "en-US"
    sample_rate: int = Field(default=16000, gt=0)


class TtsConfig(BaseModel):
    """Text-to-speech provider settings and named voice profiles."""

    provider: Literal["deepgram"] = "deepgram"
    model: str = Field(min_length=1)
    api_key_env: str = Field(min_length=1)
    encoding: str = "linear16"
    sample_rate: int = Field(default=16000, gt=0)
    default_voice: str = Field(min_length=1)
    voices: dict[str, VoiceProfile] = Field(min_length=1)

    @model_validator(mode="after")
    def validate_default_voice(self) -> "TtsConfig":
        if self.default_voice not in self.voices:
            raise ValueError(
                f"default_voice '{self.default_voice}' is not present in voices"
            )
        return self


class LlmConfig(BaseModel):
    """OpenAI-compatible LLM provider settings."""

    provider: Literal["gemini", "openrouter", "openai_compatible"] = "openai_compatible"
    base_url: str = Field(min_length=1)
    model: str = Field(min_length=1)
    api_key_env: str = Field(min_length=1)
    temperature: float = Field(default=0.4, ge=0.0, le=2.0)
    max_tokens: int = Field(default=200, gt=0)
    reasoning_effort: str | None = "none"
    system_prompt: str = (
        "You are VoiceApp, a concise hands-free voice assistant. Reply in 1 to 3 "
        "short, natural spoken sentences with no Markdown, bullet lists, or code "
        "blocks unless explicitly in Silent Mode."
    )


class MemoryConfig(BaseModel):
    """Neon PostgreSQL + pgvector memory settings."""

    provider: Literal["neon"] = "neon"
    database_url_env: str = Field(min_length=1)
    embedding_model: str = Field(min_length=1)
    embedding_dimensions: int = Field(default=1536, gt=0)
    embedding_api_key_env: str = Field(min_length=1)
    embedding_base_url: str = Field(min_length=1)
    top_k: int = Field(default=5, gt=0)
    resume_window_minutes: int = Field(default=15, gt=0)


class VadConfig(BaseModel):
    """Silero VAD tuning thresholds for noisy environments."""

    confidence: float = Field(default=0.7, ge=0.0, le=1.0)
    start_secs: float = Field(default=0.2, gt=0.0)
    stop_secs: float = Field(default=0.6, gt=0.0)


class AudioConfig(BaseModel):
    """CPU audio filtering and VAD configuration."""

    noise_suppression: bool = True
    vad: VadConfig = Field(default_factory=VadConfig)


class SessionConfig(BaseModel):
    """Session timeout and Tailscale shared-secret auth configuration."""

    live_idle_timeout_secs: int = Field(default=60, gt=0)
    auth_token_env: str = Field(default="VOICEAPP_TOKEN", min_length=1)


class AppConfig(BaseModel):
    """Top-level configuration loaded from models.yaml."""

    stt: SttConfig
    tts: TtsConfig
    llm: LlmConfig
    memory: MemoryConfig
    audio: AudioConfig = Field(default_factory=AudioConfig)
    session: SessionConfig = Field(default_factory=SessionConfig)

    def get_voice(self, voice_id: str) -> VoiceProfile:
        """Return the matching VoiceProfile or raise ValueError if unknown."""
        profile = self.tts.voices.get(voice_id)
        if profile is None:
            raise ValueError(f"Unknown voice profile: {voice_id}")
        return profile


def load_config(path: Path) -> AppConfig:
    """Load and validate an AppConfig from a YAML file path."""
    if not path.exists():
        raise FileNotFoundError(f"Config file not found: {path}")

    raw = yaml.safe_load(path.read_text(encoding="utf-8"))
    if not isinstance(raw, dict):
        raise ValueError(f"Invalid config YAML root in {path}")
    return AppConfig.model_validate(raw)

