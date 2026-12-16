# Error Log & Lessons Learned

_Log build failures, FUSE/ADB quirks, audio focus bugs, and root-cause fixes here._

## 2026-12-16 — Pipecat 1.18.0 API & Test Client Notes
- **Pipecat `PipelineParams` / VAD Wiring:** `pipecat-ai==1.18.0` configures Silero VAD on `LLMUserAggregatorParams(vad_analyzer=SileroVADAnalyzer(...))` rather than `PipelineParams(allow_interruptions=...)` or `FastAPIWebsocketParams`.
- **Pipecat Deprecations:** `PipelineTask` and `PipelineRunner.run(task)` emit deprecation warnings in 1.18.0 (in favor of `PipelineWorker` / `add_workers()`), kept for Task 2 `build_task(...) -> PipelineTask` contract compatibility.
- **TestClient Asyncio Loop Scope:** Added `asyncio_default_fixture_loop_scope = "function"` in `pyproject.toml` to eliminate `pytest-asyncio` deprecation warnings.
- **Unit Test `.env` Isolation:** Added `tests/conftest.py` autouse fixture so `pytest` stays deterministic offline even when `python-server/.env` contains live Neon/API credentials.
- **OpenRouter Key Format Check:** Live check on `.env` `OPENROUTER_API_KEY` returned `401 User not found.` (key ends in trailing `m`, 74 chars); `NeonMemoryStore` degraded gracefully without crashing.
- **Gemini Model Availability (`2026-12-16`):** `gemini-2.5-flash` and `gemini-2.5-flash-lite` returned `404` ("no longer available to new users") on Google's OpenAI-compatible endpoint; switched `models.yaml` `llm.model` to active `gemini-3-flash-preview` (`reasoning_effort: minimal`) and verified `gemini-embedding-2` (`dimensions=1536`) returns `HTTP 200`.
