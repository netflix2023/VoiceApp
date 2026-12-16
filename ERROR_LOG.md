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

## 2026-12-16 — Galaxy S25 Wireless ADB Port Rotation (`SM-S731U` / `192.168.1.115`)
- **Symptom:** Saved Wireless Debugging port (`33275`) later refused connections (`Connection refused`) and required checking the new randomized port (`35427`) in Developer options; `adb mdns services` also returned empty across Crostini VM NAT.
- **Root Cause:** Android 11+ rotates Wireless Debugging TLS ports whenever Wireless Debugging is toggled/restarted, and ChromeOS Crostini NAT does not forward LAN mDNS broadcasts.
- **Fix / Faster Auto-Connect:** Reconnect via `adb connect 192.168.1.115:<PORT>`, or plug USB once per reboot and run `adb tcpip 5555` to pin ADB to static port `5555` (pairing best with the phone's fixed Tailscale IP for one-command `adb connect <TAILSCALE_IP>:5555`).

## 2026-12-16 — Crostini Google Drive FUSE `transport endpoint is not connected` (`ENOTCONN`)
- **Symptom:** Reading/listing `/mnt/chromeos/shared/GoogleDrive/...` fails with `transport endpoint is not connected` (`ENOTCONN`).
- **Fix / Prevention:** Re-mount/re-share Google Drive in ChromeOS Files or keep active work in `~/projects/VoiceApp` on native ext4.

## 2026-12-16 — `VoiceServiceControllerTest` `stopPlaybackCalls` expectation on loopback barge-in
- **Symptom:** `triggerBargeInCancelsActiveLoopbackPlaybackAndKeepsListeningPhase` failed (`expected:<1> but was:<2>`).
- **Root Cause:** `VoiceSessionOrchestrator.runEchoLoopback` intentionally flushes stale output via `stopPlayback()` before starting capture, so total calls after a mid-loopback `triggerBargeIn()` equal `2` rather than `1`.
- **Fix / Prevention:** Assert the before/after `triggerBargeIn()` call delta (`stopCallsBeforeBargeIn + 1`) instead of an absolute count from session start.

## 2026-12-16 — Crostini USB ADB `no permissions (not in plugdev group)`
- **Symptom:** `adb devices` reported `RF8N704ZWET no permissions (user neftalibautista1415 is not in the plugdev group)` even though `lsusb` saw `04e8:6860` (Samsung MTP+ADB).
- **Root Cause:** Crostini lacked the `plugdev` group and a `udev` rule granting device-node access for Samsung USB vendor `04e8`.
- **Fix / Prevention:** Created `plugdev` group, added user to `plugdev`, wrote `/etc/udev/rules.d/51-android.rules` (`SUBSYSTEM=="usb", ATTR{idVendor}=="04e8", MODE="0666", GROUP="plugdev"`), reloaded/triggered `udevadm`, and restarted ADB (`adb kill-server && adb start-server`).

## 2026-12-16 — `MockWebServer.shutdown()` timeout on WebSocket unit tests
- **Symptom:** `VoiceTransportTest` `MockWebServer` tests failed in `finally { server.shutdown() }` with `java.io.IOException: Gave up waiting for queue to shut down`.
- **Root Cause:** OkHttp 4.12 `RealWebSocket` server queues inside `MockWebServer` stay active until the server-side `WebSocketListener` responds to client close in `onClosing` with `webSocket.close(1000, null)`.
- **Fix / Prevention:** Echo `webSocket.close(1000, null)` in `onClosing` on all `MockWebServer` WebSocket listeners.

## 2026-12-16 — `runBlocking` + `MutableSharedFlow` subscription race in `VoiceTransportTest`
- **Symptom:** `connectSendAndReceiveBinaryPcmAndControlEventsOverWebSocket` and `unexpectedServerCloseTriggersBackoffReconnectAndRecovers` timed out waiting for `transport.incoming` messages sent inside `MockWebServer.onOpen`.
- **Root Cause:** `async { ... }` inside `runBlocking` didn't execute until `runBlocking` suspended at `serverOpened.await()`, so the server emitted messages onto the `replay = 0` `MutableSharedFlow` before the collector subscribed.
- **Fix / Prevention:** Launch hot-flow collectors in `runBlocking` tests with `CoroutineStart.UNDISPATCHED` so subscription registers synchronously before `transport.connect(...)`.
