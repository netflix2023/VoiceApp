# Changelog

## 2026-12-16
- **Phase 2 Task 2 (Pipecat Voice Loop & Local WAV Loopback Harness):**
  - Updated `python-server/pyproject.toml` with `pipecat-ai[deepgram,cartesia,openai,silero]` (`1.18.0`) and `websockets`, synced into local `.venv`.
  - Updated `config/models.yaml` to Cartesia `sonic-3.6` with approved voice UUIDs (`Skylar`, `Daniel`, `Archie`).
  - Implemented `voice/pipeline.py` (`VoicePipelineFactory`, `VoiceAppFrameSerializer`, `SessionBridgeProcessor`) with Silero VAD, runtime `SET_VOICE` switching, `CLEAR_AUDIO` barge-in flush, and `AudioCue.DONE`.
  - Wired `VoicePipelineFactory` into `voice/server.py` `/ws/voice` with offline state-loop fallback when API keys are unset and >10 consecutive malformed frame disconnect policy.
  - Built `tests/loopback_cli.py` and `tests/test_pipeline.py`; verified 19 passing tests and mocked Pipecat loopback WAV round-trip + barge-in `CLEAR_AUDIO`.
- **Phase 2 Task 1 (Contracts, Config Loader & `/ws/voice` State Skeleton):**
  - Added `python-server/pyproject.toml` and installed FastAPI/Pydantic/PyYAML/pytest dependencies into local `.venv`.
  - Added `config/models.yaml` (Deepgram Nova-3, Cartesia Sonic with 3 voice profiles, OpenRouter Gemini LLM, Pinecone memory) and `config/loader.py`.
  - Implemented `voice/protocol.py` (16 kHz / 32 ms / 1,024-byte constants + Pydantic events), `voice/session.py` (`VoiceSessionManager`), and `voice/server.py` (`/health`, `/ws/voice`).
  - Logged `DEC-007` in `DECISIONS.md` and passed all 13 unit and WebSocket tests (`tests/test_config.py`, `tests/test_session.py`, `tests/test_server_ws.py`).

## 2026-12-15
- **Environment & Repo Setup:** Installed OpenJDK 21 and Android SDK (`platforms;android-35`, `build-tools;35.0.0`, `platform-tools`).
- **Workspace Split:** Configured `~/projects/VoiceApp` for fast local Gradle/Python builds and Google Drive (`/mnt/chromeos/shared/GoogleDrive/.../VoiceApp`) for documentation (`AGENTS.md`, `todo.md`, `project-history/`, `shared/`).
- **Monorepo Structure:** Organized `android-client/` (`com.voice.shell` with `audio`, `wake`, `service`, `network`, `accessibility`, `ui`) and `python-server/` (`config`, `voice`, `agent`, `tools`).
