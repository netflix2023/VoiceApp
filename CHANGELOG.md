# Changelog

## 2026-12-16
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
