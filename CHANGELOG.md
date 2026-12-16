# Changelog

## 2026-12-16
- **Phase 2 Task 1 (Contracts, Config Loader & `/ws/voice` State Skeleton):**
  - Added `python-server/pyproject.toml` and installed FastAPI/Pydantic/PyYAML/pytest dependencies into local `.venv`.
  - Added `config/models.yaml` (Deepgram Nova-3, Cartesia Sonic with 3 voice profiles, OpenRouter Gemini LLM, Pinecone memory) and `config/loader.py`.
  - Implemented `voice/protocol.py` (16 kHz / 32 ms / 1,024-byte constants + Pydantic events), `voice/session.py` (`VoiceSessionManager`), and `voice/server.py` (`/health`, `/ws/voice`).
  - Logged `DEC-007` in `DECISIONS.md` and passed all 13 unit and WebSocket tests (`tests/test_config.py`, `tests/test_session.py`, `tests/test_server_ws.py`).

## 2026-12-15
- **Environment & Repo Setup:** Installed OpenJDK 21 and Android SDK (`platforms;android-35`, `build-tools;35.0.0`, `platform-tools`).
- **Workspace Split:** Configured `~/projects/VoiceApp` for fast local Gradle/Python builds and Google Drive (`/mnt/chromeos/shared/GoogleDrive/.../VoiceApp`) for documentation (`AGENTS.md`, `todo.md`, `project-history/`, `shared/`).
- **Monorepo Structure:** Organized `android-client/` (`com.voice.shell` with `audio`, `wake`, `service`, `network`, `accessibility`, `ui`) and `python-server/` (`config`, `voice`, `agent`, `tools`).
