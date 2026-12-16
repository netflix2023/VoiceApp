# Phase 2: Voice Pipeline & Brain — Sprint Queue
> **Branch:** `feat/phase2-voice-pipeline` | **Folder:** `python-server/`

## Task 1: Contracts, Config Loader & `/ws/voice` State Skeleton
- [x] **1.1** Create `python-server/pyproject.toml` and local `.venv` (never on FUSE/Drive) with `fastapi`, `uvicorn`, `pydantic`, `pyyaml`, `python-dotenv`, `pytest`, `httpx`, `pytest-asyncio`.
- [x] **1.2** Log proposed Phase 2 control events (`WAKE_TRIGGERED`, `SESSION_START`, `SET_VOICE`, `SET_MODE`) in `DECISIONS.md` (keep `shared/protocol.md` read-only).
- [x] **1.3** Implement `config/models.yaml` (Deepgram Nova-3, Cartesia Sonic with 3 voice profiles, Gemini/OpenRouter OpenAI-compatible LLM, Pinecone index) and `config/loader.py`.
- [x] **1.4** Implement `voice/protocol.py` (16 kHz / 32 ms / 1,024-byte constants + Pydantic event models) and `voice/session.py` (`VoiceSessionManager` state machine).
- [x] **1.5** Implement `voice/server.py` (`/health` + `/ws/voice` skeleton handling JSON control events and validating 1,024-byte PCM frames).
- [x] **1.6** Write & pass unit + FastAPI WebSocket tests (`tests/test_config.py`, `tests/test_session.py`, `tests/test_server_ws.py`) covering valid/malformed JSON, oversized/empty PCM frames, and barge-in `CLEAR_AUDIO` emission.
- [x] **Break Checkpoint 1:** Stop, update `todo.md` / `CHANGELOG.md` / `DECISIONS.md`, commit locally, and present test results to Neftali before starting Task 2.

## Task 2: Pipecat Voice Loop & Local WAV Loopback Harness
- [x] **2.1** Add `pipecat-ai` (with Silero VAD, Deepgram, Cartesia, OpenAI, RNNoise extras) to `pyproject.toml` and local `.venv`.
- [x] **2.2** Implement `voice/pipeline.py` (`VoicePipelineFactory`) with CPU `RNNoiseFilter` (`audio_in_filter`), configurable Silero VAD, `allow_interruptions=True`, `THINKING_STATUS`, `EXECUTING`, `CLEAR_AUDIO` barge-in flush, and runtime `SET_VOICE` switching.
- [x] **2.3** Wire `VoicePipelineFactory` into `voice/server.py` `/ws/voice`.
- [x] **2.4** Implement `tests/loopback_cli.py` (deterministic 16 kHz / 32 ms `.wav` fixture streamer, synthetic barge-in injector, TTS PCM recorder to `.tmp/`).
- [x] **2.5** Verify end-to-end local loop (WAV -> STT -> LLM -> TTS -> `.tmp/out.wav`) and mid-sentence barge-in cutoff.
- [x] **Break Checkpoint 2:** Stop, update logs, commit locally, and review audio loopback & barge-in results with Neftali.

## Task 3: Deepgram Aura-2 TTS & Neon `pgvector` Memory
- [x] **3.1** Swap TTS to `DeepgramTTSService` (`aura-2-thalia-en`, `aura-2-orion-en`, `aura-2-apollo-en`) and implement `agent/memory.py` (`NeonMemoryStore` on Neon `pgvector`: `sessions`, `turns`, `memories`).
- [x] **3.2** Wire `NeonMemoryStore` recall, turn logging (`truncated=True` on barge-in), 15-minute session resume, and archive into `VoicePipelineFactory` and `voice/server.py`.
- [x] **3.3** Write & pass hybrid tests (`tests/test_memory.py` mocked Neon unit tests + live Neon `pgvector`, Deepgram Aura-2 TTS, and `.env` credential verification).
- [x] **Break Checkpoint 3:** Stop, update logs, commit locally, and review Neon + Aura-2 verification with Neftali.

## Task 4: Live-Mic Soak Test, Tailscale & Modal Serverless Deployment
- [x] **4.1** Add optional `--live-mic` mode to `tests/loopback_cli.py` for local voice soak testing.
- [x] **4.2** Verify server binding over Tailscale (`VOICEAPP_TOKEN`, `live_idle_timeout_secs`, `README.md`) and live end-to-end Deepgram + Gemini + Neon `pgvector` smoke test.
- [x] **4.3** Sync `origin/master` (Phase 1) into `feat/phase2-voice-pipeline`, verify full-duplex PCM acceptance (`IDLE` ignored, `LISTENING`/`THINKING`/`EXECUTING`/`SPEAKING` accepted), and add `modal_app.py` + `tests/test_modal_app.py`.
- [x] **4.4** Verify Modal `wss://` deployment end-to-end (`enable_memory_snapshot=True`, `open_timeout=60`, `voiceapp-secrets` synced from `.env`, live loopback returning TTS audio).
- [/] **Break Checkpoint 4:** Phase 2 Definition of Done sign-off with Neftali (awaiting merge-to-master approval).

