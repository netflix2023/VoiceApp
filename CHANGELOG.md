# Changelog

## 2026-12-16
- **Modal Serverless Verification & Cold-Start/Auth Hardening:**
  - Diagnosed Modal `HTTP 403` (`voiceapp-secrets` placeholder `<VOICEAPP_TOKEN>` + pre-accept close), stripped whitespace tokens in `voice/server.py`, added `open_timeout=60` to `tests/loopback_cli.py`, enabled `enable_memory_snapshot=True` in `modal_app.py`, and synced `voiceapp-secrets` from `.env`.
  - Redeployed `modal_app.py` and verified 31/31 `pytest` tests plus live `wss://neftalibautista1415--voiceapp-server-web.us-east.modal.run/ws/voice` loopback (`313,344` PCM bytes returned to `.tmp/out.wav`).
- **Phase 2 Master Sync, Full-Duplex PCM & Modal Serverless (`modal_app.py`):**
  - Merged `origin/master` (Phase 1) into `feat/phase2-voice-pipeline` (`895a8dd`), preserving `shared/protocol.md`, `android-client/`, and `python-server/`.
  - Fixed full-duplex PCM acceptance in `voice/session.py` (`IDLE` silently ignores valid 1,024-byte frames; `LISTENING`, `THINKING`, `EXECUTING`, and `SPEAKING` accept them) and added `shared/protocol.md` client event aliases (`session.start`, `session.stop`, `mode.set`, `barge_in`, `ping`) in `voice/protocol.py`.
  - Added `modal>=0.70.0` (`1.7.0`) to `python-server/pyproject.toml` (`[project.optional-dependencies] deploy`), created `python-server/modal_app.py`, added `tests/test_modal_app.py`, updated `python-server/README.md`, and logged `DEC-011` in `DECISIONS.md`.
- **Phase 2 Task 4 (Gemini Endpoint Switch, Live-Mic Soak Test, Idle Timeout & Tailscale Readiness):**
  - Updated `python-server/pyproject.toml` with `sounddevice>=0.5.0` and synced `.venv`; updated `.env` with `OPENROUTER_API_KEY` (optional) while prioritizing `GEMINI_API_KEY`.
  - Switched `llm` (`gemini-3-flash-preview`, `reasoning_effort: minimal`) and `memory` (`gemini-embedding-2`, `dimensions=1536`) in `config/models.yaml`, `config/loader.py`, and `agent/memory.py` to Google's OpenAI-compatible endpoint.
  - Implemented `live_idle_timeout_secs: 60` auto-idle watchdog (`voice/session.py`, `voice/server.py`) and optional `VOICEAPP_TOKEN` WebSocket auth (`4401` on mismatch).
  - Added `--live-mic` and `--token` to `tests/loopback_cli.py`, created `python-server/README.md`, logged `DEC-010` in `DECISIONS.md`, and verified all 29 `pytest` tests plus live end-to-end Deepgram STT -> Gemini 3 Flash -> Deepgram Aura-2 TTS + Neon `pgvector` recall.
- **Phase 2 Task 3 Pivot (Deepgram Aura-2 TTS + Neon `pgvector` 2-Key Stack):**
  - Replaced Cartesia + Pinecone dependencies in `python-server/pyproject.toml` with `psycopg[binary]`, `pgvector`, `openai`, and `pipecat-ai[deepgram,openai,silero,rnnoise]`; ignored `.env` files in `.gitignore` and configured local + Google Drive `.env` files.
  - Updated `config/models.yaml` and `config/loader.py` for Deepgram `aura-2` TTS (`aura-2-thalia-en`, `aura-2-orion-en`, `aura-2-apollo-en`) and Neon PostgreSQL `pgvector` (`sessions`, `turns`, `memories`, `vector(1536)`).
  - Replaced `HybridMemoryStore` with `NeonMemoryStore` in `agent/memory.py`, swapped `voice/pipeline.py` to `DeepgramTTSService`, and added `tests/conftest.py` to isolate unit tests from `.env`.
  - Logged `DEC-009` in `DECISIONS.md`; verified all 27 `pytest` tests plus live Neon `pgvector`, Deepgram Aura-2 TTS (`HTTP 200`), and Gemini (`HTTP 200`) endpoints.
- **Phase 2 Task 3 (3-Tier Memory: RAM + SQLite + Pinecone Integrated Inference):**
  - Added `pinecone` (`11.0.0`) to `python-server/pyproject.toml` and synced `.venv`; ignored `python-server/.data/` in `.gitignore`.
  - Updated `config/models.yaml` and `config/loader.py` with voice-first `llm.system_prompt` (`max_tokens: 200`), `memory.sqlite_path`, and `memory.resume_window_minutes: 15`.
  - Implemented `agent/memory.py` (`MemoryHit`, `MemoryStore`, `HybridMemoryStore`) with SQLite `sessions`/`turns`, 15-minute mobile-drop resume, Pinecone integrated inference `search`/`upsert_records`, extractive session summary fallback, and offline graceful degradation.
  - Wired `HybridMemoryStore` into `voice/pipeline.py` and `voice/server.py` (turn logging, `truncated=True` on barge-in, memory recall + `THINKING_STATUS`, and archive on disconnect); verified all 27 tests passing (`tests/test_memory.py` included).
- **Phase 2 Task 2 (Pipecat Voice Loop & Local WAV Loopback Harness):**
  - Updated `python-server/pyproject.toml` with `pipecat-ai[deepgram,cartesia,openai,silero,rnnoise]` (`1.18.0`, `pyrnnoise==0.4.6`) and `websockets`, synced into local `.venv`.
  - Updated `config/models.yaml` and `config/loader.py` with Cartesia `sonic-3.6`, approved voice UUIDs (`Skylar`, `Daniel`, `Archie`), and `audio` settings (`noise_suppression`, Silero VAD thresholds).
  - Implemented `voice/pipeline.py` (`VoicePipelineFactory`, `VoiceAppFrameSerializer`, `SessionBridgeProcessor`) with CPU `RNNoiseFilter` (+ graceful fallback), Silero VAD tuning, runtime `SET_VOICE` switching, `THINKING_STATUS`, `CLEAR_AUDIO` barge-in flush, and `AudioCue.DONE`.
  - Updated `voice/protocol.py`, `voice/session.py`, and `voice/server.py` with `SessionState.EXECUTING`, `THINKING_STATUS`, offline fallback, and shared >10 consecutive malformed-frame disconnect guard; logged `DEC-008` in `DECISIONS.md` and isolated Phase 2 tasks in `python-server/todo.md`.
- **Phase 2 Task 1 (Contracts, Config Loader & `/ws/voice` State Skeleton):**
  - Added `python-server/pyproject.toml` and installed FastAPI/Pydantic/PyYAML/pytest dependencies into local `.venv`.
  - Added `config/models.yaml` (Deepgram Nova-3, Cartesia Sonic with 3 voice profiles, OpenRouter Gemini LLM, Pinecone memory) and `config/loader.py`.
  - Implemented `voice/protocol.py` (16 kHz / 32 ms / 1,024-byte constants + Pydantic events), `voice/session.py` (`VoiceSessionManager`), and `voice/server.py` (`/health`, `/ws/voice`).
  - Logged `DEC-007` in `DECISIONS.md` and passed all 13 unit and WebSocket tests (`tests/test_config.py`, `tests/test_session.py`, `tests/test_server_ws.py`).

## 2026-12-15
- **Environment & Repo Setup:** Installed OpenJDK 21 and Android SDK (`platforms;android-35`, `build-tools;35.0.0`, `platform-tools`).
- **Workspace Split:** Configured `~/projects/VoiceApp` for fast local Gradle/Python builds and Google Drive (`/mnt/chromeos/shared/GoogleDrive/.../VoiceApp`) for documentation (`AGENTS.md`, `todo.md`, `project-history/`, `shared/`).
- **Monorepo Structure:** Organized `android-client/` (`com.voice.shell` with `audio`, `wake`, `service`, `network`, `accessibility`, `ui`) and `python-server/` (`config`, `voice`, `agent`, `tools`).

## 2026-12-16 — Phase 1 (`feat/phase1-audio-shell` merged into `master`)
- **Git & Gradle Toolchain:** Configured local Git identity, committed baseline on `master`, branched `feat/phase1-audio-shell`, bootstrapped Gradle 8.9 wrapper (`gradlew`, `gradlew.bat`, `gradle-wrapper.jar`), tuned `android-client/gradle.properties` (`-Xmx1024m`, `org.gradle.daemon=false`), added `kotlinx-coroutines-core` and `kotlinx-coroutines-test` (`1.9.0`), and removed shadowing `AudioManager.kt` stub.
- **Task 1 — Protocol & Audio Interfaces (`shared/`, `audio/`):**
  - Defined `shared/protocol.md` (`16 kHz`, `pcm_s16le`, mono, `32 ms` / `512` samples / `1,024`-byte binary audio framing and JSON control event schemas).
  - Added `AudioCaptureDriver.kt` (`PcmAudioFormat`, `AudioInputPreference`, `AudioInputType`, `AudioInputRoute`, `AudioCaptureDriver`) and `AudioFeedbackDriver.kt` (`AudioCue`, `AudioFeedbackDriver`).
  - Added JVM contract unit tests in `AudioContractsTest.kt` (9/9 passing via `./gradlew testDebugUnitTest --no-daemon`).
- **Task 2 — Capture & Feedback Implementations (`audio/`, `res/raw/`, `AndroidManifest.xml`):**
  - Generated 5 synthesized 16 kHz mono `.wav` earcons (`listening`, `thinking`, `done`, `error`, `confirm_needed`) in `android-client/app/src/main/res/raw/` (`DEC-007`).
  - Added Phase 1 permissions (`FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_MICROPHONE`, `BLUETOOTH_CONNECT`, `POST_NOTIFICATIONS`) to `AndroidManifest.xml`, deferring `<service>` registration to Task 3 (`DEC-008`).
  - Implemented `AndroidAudioCaptureDriver` (`VOICE_COMMUNICATION`, 32 ms / 1,024-byte frame assembly across partial reads, hardware AEC/NS/AGC, Bluetooth BLE/SCO input routing) and `AndroidAudioFeedbackDriver` (`SoundPool` cues, `AudioManager` transient media ducking, `AudioTrack` PCM streaming with immediate `pause()` + `flush()` on `stopPlayback()`).
  - Added `AndroidAudioDriversTest.kt` and verified all 18 JVM unit tests (`AudioContractsTest` 9/9 + `AndroidAudioDriversTest` 9/9) pass via `./gradlew testDebugUnitTest --no-daemon`.
- **Task 3 — Foreground Service & State Machine (`wake/`, `service/`, `AndroidManifest.xml`):**
  - Added `WakeDetector`, `WakeWordEngine` (dependency-free `EnergyOnsetWakeScorer` + pluggable `WakeFrameScorer`), and `ModeStateMachine` (`ShellMode`: `IDLE_WAKE`, `PUSH_TO_TALK`, `LIVE`, `SILENT`; `VoicePhase`, `ModeEvent`, `ModeState`) (`DEC-009`).
  - Defined `VoiceServiceController` + `ShellState` and implemented `VoiceForegroundService` (`microphone` foreground service, ongoing notification with **Stop** and **Silent/Wake** actions, `VibrationEffect` haptics, and `VoiceSessionOrchestrator` wiring audio/wake/haptics across lock-screen `IDLE_WAKE`) (`DEC-010`).
  - Added `android.permission.VIBRATE` and registered `.service.VoiceForegroundService` in `AndroidManifest.xml`, plus notification labels in `strings.xml`.
  - Added `WakeAndModeTests.kt` (5 tests) and `VoiceServiceControllerTest.kt` (5 tests); verified all 28 JVM unit tests pass via `./gradlew testDebugUnitTest --no-daemon`.
- **Task 4 (Subtask 4.1 + Debug APK Build) — Diagnostic UI & Per-Branch Todo Setup:**
  - Added service-owned 3s echo loopback (`runEchoLoopback`, `setLoopbackOnWake` defaulting `true`, `triggerManualWake`, `setPreferredInput`) to `VoiceServiceController` and `VoiceForegroundService` (`DEC-011`).
  - Implemented minimal single-screen Material 3 Compose diagnostic UI in `MainActivity.kt` (permission requests, live `ShellState`, mic route preference, mode switcher, Hold-to-Talk, Manual Wake, Barge-In, and 3s Echo Loopback controls).
  - Split task tracking into root `todo.md` (master phase/branch index) and per-branch `todos/feat-phase1-audio-shell.md` (`DEC-012`, updated `AGENTS.md`).
  - Added 4 loopback/barge-in/route tests in `VoiceServiceControllerTest.kt` (9/9) and verified all 32 JVM unit tests pass plus `app-debug.apk` built cleanly via `./gradlew testDebugUnitTest assembleDebug --no-daemon`.
- **Task 4 (openWakeWord, Audio Levels & S10 Lite Verification):**
  - Integrated offline 3-stage `openWakeWord` v0.5.1 ONNX pipeline (`com.microsoft.onnxruntime:onnxruntime-android:1.20.0`, `melspectrogram.onnx`, `embedding_model.onnx`, `hey_jarvis_v0.1.onnx`) behind `WakeFrameScorer` (`DEC-013`).
  - Switched `AndroidAudioFeedbackDriver` from `USAGE_ASSISTANT` to `USAGE_MEDIA` (fixing Samsung muted Stream 11), added `+9.5 dB` (`3.0f`) clamped capture gain + perceptual dBFS VAD display (`rmsToDisplayLevel`), eliminated 31 Hz notification updates via `shouldUpdateForegroundNotification`, and added `ACTION_MANUAL_WAKE` (`DEC-014`).
  - Added 4 unit tests across `AndroidAudioDriversTest`, `WakeAndModeTests`, and `VoiceServiceControllerTest` (36/36 passing via `./gradlew testDebugUnitTest --no-daemon`).
  - Installed and verified on Galaxy S10 Lite (`SM-G770U1`, Android 13): Bluetooth SCO 16 kHz capture + Qualcomm Fluence AEC/NS, audio playback, and `"Hey Jarvis"` wake-word loopback (`0.72–0.98` ONNX scores).
  - Installed and verified over Wireless ADB on `SM-S731U` (Android 17 / SDK 37): `openWakeWord` `"Hey Jarvis"` locked-screen loopback passed; merged `feat/phase1-audio-shell` into `master`.
