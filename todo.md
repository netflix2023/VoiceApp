# VoiceApp — Master Phase & Branch Index

> **Rule (`DEC-012`):** This root `todo.md` tracks only the high-level Phase/Branch roadmap. Each active Git branch maintains its own detailed task file under `todos/<branch-with-hyphens>.md` so branches stay isolated and conflict-free.

## Phase 1: Android Phone Shell ("Ears & Mouth")
- [x] **Branch `feat/phase1-audio-shell`** — Audio I/O, Foreground Service, Wake/Mode State & Diagnostic Loopback
  - **Branch Todo:** [`todos/feat-phase1-audio-shell.md`](todos/feat-phase1-audio-shell.md) *(Completed & merged into `master`)*
- [x] **Branch `feat/phase1-network-transport`** — Phase 1/2 WebSocket Bridge (`network/`)
  - **Branch Todo:** [`todos/feat-phase1-network-transport.md`](todos/feat-phase1-network-transport.md) *(Completed on branch — ready for review/merge before wiring into service or Phase 2)*

## Phase 2: Python Voice Brain (`python-server/`)
- [x] **Branch `feat/phase2-voice-pipeline`** *(Merged to `master`; detailed tracker in [`python-server/todo.md`](python-server/todo.md))*
  - FastAPI `/ws/voice` + `VOICEAPP_TOKEN` auth + Modal `wss://` serverless deployment (`modal_app.py`)
  - Pipecat pipeline (`RNNoise`, Silero VAD, Deepgram Nova-3 STT, Gemini 3 Flash, Deepgram Aura-2 TTS) + Neon `pgvector` memory

## Phase 1–2 Bridge: End-to-End Phone ↔ Modal Voice Integration
- [/] **Branch `feat/phase1-2-voice-bridge`**
  - **Branch Todo:** [`todos/feat-phase1-2-voice-bridge.md`](todos/feat-phase1-2-voice-bridge.md)
  - Harmonize `shared/protocol.md` events & harden backend; wire `VoiceTransport` into `VoiceForegroundService` & `MainActivity`; verify live phone ↔ Modal voice loop

## Phase 3: Tools & Accessibility
- [ ] **Branch `feat/phase3-tools-accessibility`** *(create `todos/feat-phase3-tools-accessibility.md` when starting)*
  - Implement `accessibility/` (`VoiceAccessibilityService`, `NodeInspector`, `AppAllowlistGuard`)
  - Implement `tools/` (`mcp_hub.py`, `tmux_coder.py`, `phone_rpc.py`)
