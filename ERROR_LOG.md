# Error Log & Lessons Learned

_Log build failures, FUSE/ADB quirks, audio focus bugs, and root-cause fixes here._

## 2026-12-16 — Phase 2 (Pipecat, Neon, Gemini, `.env`)
- **Pipecat `PipelineParams` / VAD Wiring:** `pipecat-ai==1.18.0` configures Silero VAD on `LLMUserAggregatorParams(vad_analyzer=SileroVADAnalyzer(...))` rather than `PipelineParams(allow_interruptions=...)` or `FastAPIWebsocketParams`.
- **Pipecat Deprecations:** `PipelineTask` and `PipelineRunner.run(task)` emit deprecation warnings in 1.18.0 (in favor of `PipelineWorker` / `add_workers()`), kept for Task 2 `build_task(...) -> PipelineTask` contract compatibility.
- **TestClient Asyncio Loop Scope:** Added `asyncio_default_fixture_loop_scope = "function"` in `pyproject.toml` to eliminate `pytest-asyncio` deprecation warnings.
- **Unit Test `.env` Isolation:** Added `tests/conftest.py` autouse fixture so `pytest` stays deterministic offline even when `python-server/.env` contains live Neon/API credentials.
- **OpenRouter Key Format Check:** Live check on initial `.env` `OPENROUTER_API_KEY` returned `401 User not found.` (key ended in trailing `m`, 74 chars); `NeonMemoryStore` degraded gracefully without crashing.
- **Gemini Model Availability (`2026-12-16`):** `gemini-2.5-flash` and `gemini-2.5-flash-lite` returned `404` ("no longer available to new users") on Google's OpenAI-compatible endpoint; switched `models.yaml` `llm.model` to active `gemini-3-flash-preview` (`reasoning_effort: minimal`) and verified `gemini-embedding-2` (`dimensions=1536`) returns `HTTP 200`.
- **Modal `/ws/voice` `HTTP 403` & Cold-Start Timeout (`2026-12-16`):**
  - **Root Cause:** `voiceapp-secrets` in Modal was initially created with literal placeholder values (`<DATABASE_URL>`, `<VOICEAPP_TOKEN>`). Because `VOICEAPP_TOKEN` was non-empty (`"<VOICEAPP_TOKEN>"`), `_is_authorized()` rejected unauthenticated `/ws/voice` handshakes via `websocket.close(code=4401)` before `websocket.accept()`, which `modal-http` returns as `HTTP 403` (`modal-http: websocket closed before connection was accepted`), while `websockets.connect` default `open_timeout=10`s timed out on cold start.
  - **Fix:** Treated whitespace-only `VOICEAPP_TOKEN` as unset via `.strip()` in `voice/server.py`, set `open_timeout=60` in `tests/loopback_cli.py`, enabled `enable_memory_snapshot=True` in `modal_app.py`, synced `voiceapp-secrets` from `python-server/.env` (`--force`), drained the stale container, and verified `wss://` loopback (`313,344` TTS bytes).

## 2026-12-16 — Phase 1 (Crostini FUSE, ADB & Tests)
- **Crostini Google Drive FUSE `transport endpoint is not connected` (`ENOTCONN`):** Re-mount/re-share Google Drive in ChromeOS Files or open `~/projects/VoiceApp` on native ext4.
- **`VoiceServiceControllerTest` `stopPlaybackCalls` on loopback barge-in:** Assert before/after delta (`stopCallsBeforeBargeIn + 1`) because `runEchoLoopback` flushes stale playback first.
- **Crostini USB ADB `no permissions (not in plugdev group)`:** Added `plugdev` group, `/etc/udev/rules.d/51-android.rules` (`04e8`), and restarted ADB.
