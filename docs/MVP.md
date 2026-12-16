# MVP.md — Voice Control System (Product & Functional Spec)

## 1. Core Goal
A hands-free, voice-first mobile assistant on Android (**Samsung Galaxy S25**) to research, take notes, steer remote coding sessions, and control phone apps—built with a swappable, Bring-Your-Own (BYO) stack.

---

## 2. System Boundaries & Swappable Stack Decisions
Everything outside the core contracts is hot-swappable via configuration or adapter interfaces:

| Layer | What It Is (Fixed Contract) | Default Choice | Swappable Alternatives |
| :--- | :--- | :--- | :--- |
| **Phone Shell** | Native Android APK (audio I/O, wake trigger, UI actions) | Native Kotlin (`compileSdk 35`) | Any thin client speaking the `shared/protocol.md` contract |
| **Network Bridge** | Private, encrypted tunnel between phone and host | Tailscale | Local Wi-Fi / LAN, WireGuard, or cloud VPS |
| **Transport** | Real-time bidirectional audio + JSON control stream | WebSockets (`OkHttp` ↔ `FastAPI`) | WebRTC / LiveKit |
| **Voice Pipeline** | VAD, turn detection, interruption handling, STT/TTS routing | Pipecat (`pipecat-ai`) | Custom asyncio loop or native Speech-to-Speech API |
| **Speech-to-Text (STT)** | Streaming audio-to-text adapter | Deepgram Nova-3 / Groq Whisper | Local `faster-whisper` |
| **Text-to-Speech (TTS)** | Streaming text-to-audio adapter with selectable voices | Cartesia Sonic / Deepgram Aura | Local Kokoro-82M or Piper |
| **Central Planner LLM** | Single intent-routing & reasoning model (BYO API/local) | Gemini / Claude (OpenAI-compatible) | Local Ollama / Gemma / OpenAI / OpenRouter |
| **Memory Store** | Active session context + persistent history + semantic recall | RAM + SQLite + `sqlite-vec` | ChromaDB or Pinecone |
| **Tier 1: Productivity** | External app & workspace connectors | MCP Servers (stdio / SSE) | Custom REST / Webhook tools |
| **Tier 2: Remote Coding** | Terminal session bridge on host PC | `tmux` + CLI Agent (Claude Code / Gemini CLI) | Aider, OpenCode, or ACP |
| **Tier 3: Phone Control** | On-device app launch & screen interaction | Android Intents + `AccessibilityService` | Wireless ADB / Shizuku |

---

## 3. Core Capabilities (What the System Must Do)

### Input, Audio & Modes
- **Triggers:** Wake word (hands-free), push-to-talk button, or text input.
- **Operating Modes:**
  - *Command Mode:* Idle wake-word listening -> single command -> reply -> return to idle.
  - *Live Mode:* Continuous back-and-forth conversation until stopped.
  - *Silent Mode:* Text-in / visual-card-out without spoken audio.
- **Audio Behavior:**
  - Captures mic audio cleanly from phone or Bluetooth earbuds.
  - Automatically lowers (ducks) playing music/media while active.
  - Plays distinct non-verbal audio cues (earcons) + haptic vibration for states: *Listening*, *Thinking*, *Done*, and *Error/Confirmation Needed*.
  - Supports **barge-in**: speaking immediately cuts off the assistant's current voice output.
- **Voice Control:** User can switch TTS voice profiles and toggle a *Private Mode* (routes strictly to local models/storage).

### Functional Domains (Central Planner Roles)
A single Central Planner routes requests across four functional roles:
1. **Assist:** Web research, Q&A, conversation summaries, and semantic recall of past sessions.
2. **Task Manager:** Create/update notes (Google Keep/Docs), manage tasks, calendar events, alarms, reminders, and email read/send.
3. **Coder:** Send prompts to a remote PC coding session, inspect terminal output/diffs, and approve or reject code changes by voice.
4. **Phone Agent:** Open apps, read current screen text, tap/scroll/type inside allowed apps, and toggle routines/modes (e.g., DND).

### Safety & Governance
- **Confirmation Gate:** High-stakes actions (sending emails/messages, deleting files, running destructive shell commands, touching sensitive apps) pause for explicit spoken or on-screen confirmation.
- **App Allowlist / Blocklist:** Banking, password managers, and restricted apps are blocked from automated UI control.

---

## 4. Phased Milestones (Build Order & Done Criteria)

### Phase 1: Phone Audio Shell ("Ears & Mouth")
- **What is built:** Background Android service, Bluetooth/phone mic capture (16kHz mono PCM), earcon chimes, media ducking, wake-word trigger, and minimal diagnostic screen.
- **Done when:** With the Galaxy S25 screen locked and Bluetooth earbuds connected, saying the wake word ducks playing audio, plays a chime, records speech, and plays back clean audio—with instant stop on interruption.

### Phase 2: Voice Pipeline & Brain ("Thinking")
- **What is built:** Bidirectional WebSocket connection over Tailscale to the Python backend, real-time STT -> Central Planner LLM -> TTS loop, voice selection, and 3-tier memory (RAM, SQLite, Vector).
- **Done when:** Multi-turn hands-free conversation works from the locked phone with selectable TTS voices, persistent session recall, and clean mid-sentence barge-in.

### Phase 3: Tool Execution ("Hands")
- **What is built:** Tool dispatcher wired to Tier 1 (MCP productivity tools), Tier 2 (`tmux` remote coding bridge), and Tier 3 (Android Intents + `AccessibilityService` UI actions) with confirmation gates and app allowlists.
- **Done when:** Each of the 4 roles (Assist, Task Manager, Coder, Phone Agent) executes at least one end-to-end voice command safely with confirmation gates enforced.

---

## 5. Deferred to v2 (Out of Scope for MVP)
- Default Digital Assistant system role (`VoiceInteractionService` / power-button override)
- Speaker verification (voiceprint lock)
- Live camera / screen-vision streaming
- Cross-platform desktop/web companion shells
