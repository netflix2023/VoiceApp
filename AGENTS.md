# AGENTS.md — Agile Operating System for AI Agents

## 0. Quick Navigation & Context Index (Read First — Do Not Scan Whole Repo)
To conserve RAM/CPU on this host, read only the file needed for your current task:
- **Active Sprint & Branch Task Queues:** `todo.md` (Master phase/branch index) and `todos/<branch>.md` (Per-branch source of truth for what to work on next)
- **Architectural & Workflow Decisions:** `DECISIONS.md` (Choices, rationale, and reversible tradeoffs)
- **Completed Work:** `CHANGELOG.md`
- **Past Mistakes & Lessons Learned:** `ERROR_LOG.md` (Check before modifying audio, FUSE paths, or Android services)
- **Product Spec & Wire Protocol:** `docs/MVP.md`, `shared/protocol.md`

---

## 1. Host Environment & Resource Constraints
- **Host:** ASUS Chromebook CX1500 (Intel Celeron, limited RAM/CPU) running Crostini Debian Linux.
- **Filesystem Warning (FUSE Mount):** The Google Drive path (`/mnt/chromeos/shared/GoogleDrive/...`) is a FUSE mount with high I/O latency.
  - **NEVER** run Gradle daemons, heavy `pip`/`uv` installs, `node_modules`, or high-frequency SQLite writes directly on the FUSE mount if a local Linux workspace (`~/projects/`) is active.
  - **Source Sync Rule:** Keep `~/projects/VoiceApp` as the single Git repo and active build/dev workspace on local ext4. Mirror clean docs and approved source files to Google Drive (`/mnt/chromeos/shared/GoogleDrive/.../VoiceApp`) for viewing — **NEVER** use a `git worktree` on the FUSE mount, and **NEVER** save or sync `.git/`, dependencies, or build artifacts (`node_modules/`, `.gradle/`, `build/`, `venv/`, SDKs, caches) to Google Drive.
  - Keep transient files, scratch scripts, and test artifacts strictly inside `.tmp/` (gitignored).
- **Target Device:** Samsung Galaxy S25 (Android 14–16 / One UI, unrooted) connected via Wireless ADB / Tailscale.

---

## 2. Core Operating Rules (Non-Negotiable)
1. **NO OPEN-ENDED WORK:** Never execute ambiguous or open-ended prompts. If requirements, interfaces, or acceptance criteria are unclear, **STOP and invoke the "Grill Me" protocol** (Section 4) before writing any code.
2. **ONE TASK AT A TIME:** Work on **one and only one** task from `todo.md` at a time unless explicitly instructed otherwise by Neftali.
3. **HIERARCHICAL BREAKDOWN:** Break all work down strictly as:
   `Subtask -> Task -> Section -> Folder -> Branch`
4. **STATE TRACKING (`todo.md` + `todos/<branch>.md`):**
   - Keep `todo.md` as the master phase/branch index and maintain each branch's active task checklist in its own dedicated file `todos/<branch-with-hyphens>.md` (e.g. `todos/feat-phase1-audio-shell.md`) to avoid cross-branch task confusion and Git merge conflicts.
   - Mark active items `[/]` when starting and `[x]` when complete, leaving the branch todo clean so any subsequent agent can resume immediately without re-reading chat history.
5. **MEMORY & LEARNING LOGS:**
   - Append a concise entry to `CHANGELOG.md` upon completing each task.
   - Whenever a build fails, an assumption breaks, or a regression occurs, log the root cause and fix in `ERROR_LOG.md`.

---

## 3. Autonomous vs. Approved Actions
| Permission Tier | Allowed Actions |
| :--- | :--- |
| **Autonomous (Low-Stakes)** | Read-only file inspection, targeted search, updating `todo.md` / `CHANGELOG.md` / `ERROR_LOG.md`, writing scratch experiments in `.tmp/`, running local safe unit tests, making local auto-commits on your active feature branch. |
| **Approved Only (High-Stakes)** | Modifying production code files without an approved interface/plan, running destructive shell/git commands (`rm -rf`, `reset --hard`), pushing to remote repositories, opening Pull Requests, merging into `main`, or making external network/API calls. |

**Git & Branching Rules:**
- Make frequent local auto-commits on your feature branch (e.g., `feat/phase1-audio-loop`) to preserve undo checkpoints.
- **NEVER** merge into `main` or open a PR without Neftali's explicit permission.

---

## 4. "Grill Me" Clarification Skill
When a prompt is underspecified, touches security/permissions, or introduces a new module:
1. Pause implementation immediately.
2. Ask **3–5 sharp, high-leverage questions** covering:
   - Exact inputs/outputs and edge cases
   - Which phase/slice this belongs to (`Phase 1` Shell, `Phase 2` Voice Brain, `Phase 3` Tools)
   - Security/confirmation gate requirements (e.g., Accessibility allowlists, destructive shell commands)
3. Propose the **public interface** (Kotlin `interface` or Python abstract class/type signatures) for Neftali's review **before** writing implementation code.

---

## 5. Architectural & Coding Standards
- **KISS & Minimal Line Count:** Favor readability and fewer lines over clever abstractions. Fewer lines = fewer bugs and faster debugging.
- **Deep Modules, Not Shallow Wrappers:**
  - Design modules with small, clean, intuitive public interfaces hiding complex internal logic (e.g., `AudioRecorderManager` hides Bluetooth SCO/BLE routing and DSP flags behind `startCapture()` / `stopCapture()`).
  - **DO NOT** split simple logic into dozens of tiny pass-through files or 10-line wrapper classes. Separate files/functions only when responsibilities genuinely diverge.
- **Interface First:** Define and get approval on public interfaces before writing concrete implementations.
- **Strict Typing:** Type hints are mandatory in Python (`typing` / Pydantic) and explicit types in Kotlin.
- **No Unapproved Stack Additions:** Do not introduce `n8n`, LiveKit SFU servers, or unapproved frameworks without asking.

---

## 6. Hybrid Testing & Definition of Done (DoD)
### Hybrid Testing Strategy
- **Real / Production-Like Data:** Use real 16kHz mono PCM audio samples, real UI node trees, and realistic transcripts for accuracy and integration checks.
- **Synthetic Data:** Use synthetic inputs strictly for edge-case boundary testing (empty buffers, malformed JSON frames, dropped WebSockets, oversized payloads).
- **Guard Against Test Bias:** Passing tests do not guarantee absence of logical errors—manually trace state transitions (e.g., barge-in race conditions, audio focus loss) before marking complete.

- **Drafts Before Local Git:** Keep unapproved draft plans or proposals as artifacts or Drive docs; only write/commit them into `~/projects/VoiceApp` Git after Neftali approves.
- **Deliverables List Required:** Every draft plan or proposal must include an explicit **Deliverables List** of exact files and folders to be created, modified, or removed.
- **Decision Log (`DECISIONS.md`):** Record every approved architectural/workflow choice, its rationale, and reversible alternatives in `DECISIONS.md`.

### Definition of Done (All Required)
- [ ] Public interface was proposed/approved first.
- [ ] Tests were written first and currently pass (including existing test suite).
- [ ] Code adheres to KISS & Deep Module principles (minimal lines, clean separation).
- [ ] Full type hints / Kotlin types are present.
- [ ] Branch `todos/<branch>.md` (and `todo.md` index if phase/branch status changes) updated (`[x]`), `CHANGELOG.md` updated, and any errors logged in `ERROR_LOG.md`.
- [ ] Local feature branch committed cleanly with zero regressions.

---

## 7. Monorepo Directory Map
```text
VoiceApp/
├── AGENTS.md                  # This file: Agent rules, workflow & repo map
├── DECISIONS.md               # Architectural & workflow choices + rationale
├── todo.md                    # Master phase & branch index
├── todos/                     # Per-branch active sprint task queues (todos/<branch>.md)
├── CHANGELOG.md               # Chronological record of completed tasks
├── ERROR_LOG.md               # Root-cause log of bugs, FUSE/ADB quirks & fixes
├── docs/
│   └── MVP.md                 # Product & functional spec
├── .tmp/                      # Gitignored scratchpad for agent experiments
├── shared/                    # Cross-platform contracts
│   └── protocol.md            # WebSocket binary PCM + JSON event/RPC schemas
├── android-client/            # Phase 1 & Phase 3 Phone Shell (Kotlin, compileSdk 35)
│   └── app/src/main/java/com/voice/shell/
│       ├── audio/             # AudioCaptureDriver & AudioFeedbackDriver (16kHz PCM, DSP, cues, ducking)
│       ├── wake/              # Offline wake-word (Porcupine/openWakeWord) & Mode state machine
│       ├── service/           # VoiceForegroundService (mic survival) & Haptics
│       ├── network/           # VoiceTransport / OkHttpWebSocket client & DeviceRpcHandler
│       ├── accessibility/     # Phase 3 VoiceAccessibilityService, NodeInspector & AppAllowlistGuard
│       └── ui/                # Minimal Jetpack Compose status/toggle & confirmation overlay
└── python-server/             # Phase 2 & Phase 3 Brain (Python, FastAPI + Pipecat)
    ├── config/                # BYO configs (models.yaml, mcp_servers.json)
    ├── voice/                 # FastAPI /ws/voice endpoint, Pipecat VAD/barge-in, STT & TTS adapters
    ├── agent/                 # Central Planner LLM router, 3-tier memory & safety gates
    └── tools/                 # Phase 3 action plugins (mcp_hub.py, tmux_coder.py, phone_rpc.py)
```
