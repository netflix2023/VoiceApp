import pytest


@pytest.fixture(autouse=True)
def _isolate_unit_tests_from_dotenv(monkeypatch: pytest.MonkeyPatch) -> None:
    """Prevent unit tests from loading live .env credentials or hitting Neon/APIs."""
    monkeypatch.setattr("voice.server.load_dotenv", lambda *_args, **_kwargs: False)
    for var in (
        "DATABASE_URL",
        "DEEPGRAM_API_KEY",
        "OPENROUTER_API_KEY",
        "GEMINI_API_KEY",
    ):
        monkeypatch.delenv(var, raising=False)

