# VoiceApp Python Brain (`python-server`)

Phase 2 voice server built with FastAPI, Pipecat (`Silero VAD`, `RNNoise`, `Deepgram Nova-3`, `Gemini`, `Deepgram Aura-2`), and Neon PostgreSQL (`pgvector`).

## 1. Environment Setup (`.env`)

Create `python-server/.env` (gitignored):

```env
DEEPGRAM_API_KEY=...
GEMINI_API_KEY=...
DATABASE_URL=postgresql://...
VOICEAPP_TOKEN=optional-shared-secret-for-tailscale
```

Install dependencies into the local `.venv`:

```powershell
cd C:\Users\neftali\projects\VoiceApp\python-server
uv pip install --python .venv\Scripts\python.exe -e ".[dev]"
```

## 2. Local Testing

Run unit and WebSocket tests:

```powershell
.venv\Scripts\python.exe -m pytest -v
```

Start the server locally:

```powershell
.venv\Scripts\python.exe -m uvicorn voice.server:create_app --factory --host 127.0.0.1 --port 8000
```

Run deterministic WAV loopback:

```powershell
.venv\Scripts\python.exe -m tests.loopback_cli --wav ..\.tmp\smoke_in.wav --url ws://127.0.0.1:8000/ws/voice --out ..\.tmp\out.wav
```

Run live PC microphone soak test:

```powershell
.venv\Scripts\python.exe -m tests.loopback_cli --live-mic --url ws://127.0.0.1:8000/ws/voice
```

## 3. Galaxy S25 over Tailscale

Set `VOICEAPP_TOKEN` in `.env`, then bind Uvicorn to your Tailscale IP:

```powershell
.venv\Scripts\python.exe -m uvicorn voice.server:create_app --factory --host <TAILSCALE_IP> --port 8000
```

Connect the Phase 1 Android client to `ws://<TAILSCALE_IP>:8000/ws/voice` with `Authorization: Bearer <VOICEAPP_TOKEN>` (or `?token=<VOICEAPP_TOKEN>`).

