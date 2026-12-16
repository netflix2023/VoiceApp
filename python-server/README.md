# VoiceApp Python Brain (`python-server`)

Phase 2 voice server built with FastAPI, Pipecat (`Silero VAD`, `RNNoise`, `Deepgram Nova-3`, `Gemini`, `Deepgram Aura-2`), and Neon PostgreSQL (`pgvector`).

## 1. Environment Setup (`.env`)

Create `python-server/.env` (gitignored):

```env
DEEPGRAM_API_KEY=...
GEMINI_API_KEY=...
DATABASE_URL=postgresql://...
VOICEAPP_TOKEN=optional-shared-secret-for-remote-auth
```

Install dependencies into the local `.venv`:

```powershell
cd C:\Users\neftali\projects\VoiceApp\python-server
uv pip install --python .venv\Scripts\python.exe -e ".[dev,deploy]"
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

## 3. Modal Serverless Deployment (`wss://`)

1. Authenticate Modal once:

```powershell
.venv\Scripts\modal.exe setup
```

2. Create the Modal secret bundle:

```powershell
.venv\Scripts\modal.exe secret create voiceapp-secrets DEEPGRAM_API_KEY=... GEMINI_API_KEY=... DATABASE_URL=... VOICEAPP_TOKEN=...
```

3. Run a dev tunnel or deploy persistently:

```powershell
.venv\Scripts\modal.exe serve modal_app.py
.venv\Scripts\modal.exe deploy modal_app.py
```

Once deployed, test against `wss://<workspace>--voiceapp-server-web.modal.run/ws/voice`:

```powershell
.venv\Scripts\python.exe -m tests.loopback_cli --wav ..\.tmp\smoke_in.wav --url wss://<workspace>--voiceapp-server-web.modal.run/ws/voice --token <VOICEAPP_TOKEN>
```

## 4. Galaxy S25 over Tailscale (Alternative Self-Hosted Bind)

Set `VOICEAPP_TOKEN` in `.env`, then bind Uvicorn to your Tailscale IP:

```powershell
.venv\Scripts\python.exe -m uvicorn voice.server:create_app --factory --host <TAILSCALE_IP> --port 8000
```

Connect the Phase 1 Android client to `ws://<TAILSCALE_IP>:8000/ws/voice` with `Authorization: Bearer <VOICEAPP_TOKEN>` (or `?token=<VOICEAPP_TOKEN>`).

## 5. Auto-Deploy via GitHub Actions

Pushes to `main` or `master` affecting `python-server/**` (or manual runs from the **Actions** tab via `workflow_dispatch`) run [`.github/workflows/deploy-modal.yml`](../.github/workflows/deploy-modal.yml). Configure these two repository secrets in **Settings → Secrets and variables → Actions**:

- `MODAL_TOKEN_ID`
- `MODAL_TOKEN_SECRET`
