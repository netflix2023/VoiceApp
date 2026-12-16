# VoiceApp — Master Phase & Branch Index

> **Rule (`DEC-012`):** This root `todo.md` tracks only the high-level Phase/Branch roadmap. Each active Git branch maintains its own detailed task file under `todos/<branch-with-hyphens>.md` so branches stay isolated and conflict-free.

## Phase 1: Android Phone Shell ("Ears & Mouth")
- [x] **Branch `feat/phase1-audio-shell`** — Audio I/O, Foreground Service, Wake/Mode State & Diagnostic Loopback
  - **Branch Todo:** [`todos/feat-phase1-audio-shell.md`](todos/feat-phase1-audio-shell.md) *(Completed & merged into `master`)*
- [x] **Branch `feat/phase1-network-transport`** — Phase 1/2 WebSocket Bridge (`network/`)
  - **Branch Todo:** [`todos/feat-phase1-network-transport.md`](todos/feat-phase1-network-transport.md) *(Completed on branch — ready for review/merge before wiring into service or Phase 2)*

## Phase 2: Python Voice Brain (`python-server/`)
- [ ] **Branch `feat/phase2-voice-brain`** *(create `todos/feat-phase2-voice-brain.md` when starting)*
  - Set up Python `venv` and FastAPI `/ws/voice` endpoint
  - Integrate Pipecat VAD/barge-in, STT & TTS adapters
  - Implement `agent/` (Central Planner LLM router, 3-tier memory & safety gates)

## Phase 3: Tools & Accessibility
- [ ] **Branch `feat/phase3-tools-accessibility`** *(create `todos/feat-phase3-tools-accessibility.md` when starting)*
  - Implement `accessibility/` (`VoiceAccessibilityService`, `NodeInspector`, `AppAllowlistGuard`)
  - Implement `tools/` (`mcp_hub.py`, `tmux_coder.py`, `phone_rpc.py`)
