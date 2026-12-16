# VoiceApp — Active Sprint & Task Queue

## Phase 1: Android Phone Shell ("Ears & Mouth")
> **Branch:** `feat/phase1-audio-shell` | **Folders:** `shared/`, `android-client/app/src/main/java/com/voice/shell/`

- [x] Initialize Kotlin Android project (`com.voice.shell`, `compileSdk 35`, `minSdk 26`, Jetpack Compose)
- [x] Set up Android SDK (`platform-tools`, `platforms;android-35`, `build-tools;35.0.0`) locally

### Section: Protocol & Audio (`shared/`, `audio/`)
- [/] **Task 1 — Protocol & Audio Interfaces** *(awaiting interface/protocol approval)*
  - [ ] **Subtask 1.1:** Define `shared/protocol.md` (16kHz PCM chunk size/format + JSON control events)
  - [ ] **Subtask 1.2:** Write `AudioCaptureDriver` and `AudioFeedbackDriver` interfaces + unit tests first
  - *Break Checkpoint 1:* Stop after Task 1 passes tests; update `todo.md` and `CHANGELOG.md`
- [ ] **Task 2 — Capture & Feedback Implementations (`audio/`)**
  - [ ] **Subtask 2.1:** Implement `AndroidAudioCaptureDriver` (16kHz mono PCM, hardware AEC/NS/AGC, Bluetooth SCO/BLE input selection)
  - [ ] **Subtask 2.2:** Implement `AndroidAudioFeedbackDriver` (SoundPool cues, media ducking, AudioTrack + barge-in flush)
  - *Break Checkpoint 2:* Stop after Task 2 passes tests; take a break before service/OS wiring

### Section: Service & Wake State (`service/`, `wake/`)
- [ ] **Task 3 — Foreground Service & State Machine**
  - [ ] **Subtask 3.1:** Define `VoiceServiceController` + `WakeDetector` interfaces and unit tests
  - [ ] **Subtask 3.2:** Implement `VoiceForegroundService` (`foregroundServiceType="microphone"`, notification, haptics) and `WakeWordEngine` + `ModeStateMachine`
  - *Break Checkpoint 3:* Stop after Task 3 passes tests

### Section: Transport (`network/` — Phase 1/2 Bridge)
- [ ] Define `VoiceTransport` interface and implement `OkHttpVoiceTransport` (WebSocket over Tailscale, auto-reconnect backoff, binary/JSON framing)

### Section: Diagnostic UI & Device Verification (`ui/`, Galaxy S25)
- [ ] **Task 4 — Diagnostic UI & Lock-Screen Loopback Test**
  - [ ] **Subtask 4.1:** Wire minimal Compose controls in `MainActivity` (mic route status, VAD indicator, 3s echo loopback)
  - [ ] **Subtask 4.2:** Build APK on local Linux path (`~/projects/VoiceApp/android-client`), install on Galaxy S25, and verify screen-locked Bluetooth loopback
  - *Break Checkpoint 4:* Phase 1 complete — pause before starting Phase 2

## Phase 2: Voice Pipeline & Brain (`feat/phase2-voice-pipeline`)
> **Branch:** `feat/phase2-voice-pipeline` | **Folder:** `python-server/`

### Task 1: Contracts, Config Loader & `/ws/voice` State Skeleton
- [x] **1.1** Create `python-server/pyproject.toml` and local `.venv` (never on FUSE/Drive) with `fastapi`, `uvicorn`, `pydantic`, `pyyaml`, `python-dotenv`, `pytest`, `httpx`, `pytest-asyncio`.
- [x] **1.2** Log proposed Phase 2 control events (`WAKE_TRIGGERED`, `SESSION_START`, `SET_VOICE`, `SET_MODE`) in `DECISIONS.md` (keep `shared/protocol.md` read-only).
- [x] **1.3** Implement `config/models.yaml` (Deepgram Nova-3, Cartesia Sonic with 3 voice profiles, Gemini/OpenRouter OpenAI-compatible LLM, Pinecone index) and `config/loader.py`.
- [x] **1.4** Implement `voice/protocol.py` (16 kHz / 32 ms / 1,024-byte constants + Pydantic event models) and `voice/session.py` (`VoiceSessionManager` state machine).
- [x] **1.5** Implement `voice/server.py` (`/health` + `/ws/voice` skeleton handling JSON control events and validating 1,024-byte PCM frames).
- [x] **1.6** Write & pass unit + FastAPI WebSocket tests (`tests/test_config.py`, `tests/test_session.py`, `tests/test_server_ws.py`) covering valid/malformed JSON, oversized/empty PCM frames, and barge-in `CLEAR_AUDIO` emission.
- [x] **Break Checkpoint 1:** Stop, update `todo.md` / `CHANGELOG.md` / `DECISIONS.md`, commit locally, and present test results to Neftali before starting Task 2.

### Task 2: Pipecat Voice Loop & Local WAV Loopback Harness
- [x] **2.1** Add `pipecat-ai` (with Silero VAD, Deepgram, Cartesia, OpenAI extras) to `pyproject.toml` and local `.venv`.
- [x] **2.2** Implement `voice/pipeline.py` (`VoicePipelineFactory`) with `allow_interruptions=True`, `CLEAR_AUDIO` barge-in flush, and runtime `SET_VOICE` switching.
- [x] **2.3** Wire `VoicePipelineFactory` into `voice/server.py` `/ws/voice`.
- [x] **2.4** Implement `tests/loopback_cli.py` (deterministic 16 kHz / 32 ms `.wav` fixture streamer, synthetic barge-in injector, TTS PCM recorder to `.tmp/`).
- [x] **2.5** Verify end-to-end local loop (WAV -> STT -> LLM -> TTS -> `.tmp/out.wav`) and mid-sentence barge-in cutoff.
- [/] **Break Checkpoint 2:** Stop, update logs, commit locally, and review audio loopback & barge-in results with Neftali.

### Task 3: 3-Tier Memory (RAM + SQLite + Pinecone Integrated Inference)
- [ ] **3.1** Implement `agent/memory.py` (`HybridMemoryStore`) with local SQLite (`sessions`, `turns`) and Pinecone integrated inference (`upsert` on session close summary + explicit `save_fact`).
- [ ] **3.2** Wire memory recall into `VoicePipelineFactory` system context on `SESSION_START` / `WAKE_TRIGGERED` and archive on session close.
- [ ] **3.3** Write & pass hybrid tests (`tests/test_memory.py`: mocked Pinecone edge cases + live 2-session recall check).
- [ ] **Break Checkpoint 3:** Stop, update logs, commit locally, and verify cross-session recall with Neftali.

### Task 4: Live-Mic Soak Test & Galaxy S25 Tailscale Integration
- [ ] **4.1** Add optional `--live-mic` mode to `tests/loopback_cli.py` for local voice soak testing.
- [ ] **4.2** Verify server binding over Tailscale and run end-to-end locked-phone test with Phase 1 Android client (wake word -> ducking -> STT -> LLM -> TTS -> barge-in).
- [ ] **Break Checkpoint 4:** Phase 2 Definition of Done sign-off with Neftali.

## Phase 3: Tools & Accessibility
- [ ] Implement `accessibility/` (`VoiceAccessibilityService`, `NodeInspector`, `AppAllowlistGuard`)
- [ ] Implement `tools/` (`mcp_hub.py`, `tmux_coder.py`, `phone_rpc.py`)
