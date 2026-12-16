# DECISIONS.md — Architectural & Workflow Decision Log

_Record every non-trivial choice, why it was made, and how to reverse it later._

---

## DEC-001: Single Local Git Repo + Drive Mirror (No Git Worktree on FUSE)
- **Date:** 2026-12-15
- **Status:** Accepted
- **Choice:** Keep `~/projects/VoiceApp` as the single Git repository and build workspace on local ext4. Mirror clean docs and approved source snapshots to Google Drive (`/mnt/chromeos/shared/GoogleDrive/.../VoiceApp`) without `.git/`, `.gradle/`, `build/`, or `.venv/`.
- **Why:** Google Drive in Crostini is a FUSE mount with high metadata/stat latency and weak POSIX lock/link semantics. A `git worktree` on Google Drive would risk `.git` pointer/index corruption, slow git operations, and Drive sync conflicts on `.git` lock files.
- **Reversible:** Yes — if moving off Chromebook/Crostini to a standard local drive or GitHub remote, normal `git clone` / `git push` replaces the manual/scripted Drive mirror.

---

## DEC-002: Drafts, Deliverables Lists, and Pre-Git Approval Workflow
- **Date:** 2026-12-15
- **Status:** Accepted
- **Choice:** Present draft plans and interfaces as artifacts or Drive docs first, always accompanied by an explicit **Deliverables List** of files/folders to create, edit, or delete. Only write and commit changes into `~/projects/VoiceApp` after Neftali approves.
- **Why:** Prevents unapproved code churn in Git and keeps every proposed step easy to inspect at a glance.
- **Reversible:** Yes — workflow rule in `AGENTS.md`.

---

## DEC-003: Fixed 32 ms PCM Frame Size (512 Samples / 1,024 Bytes)
- **Date:** 2026-12-15
- **Status:** Accepted
- **Choice:** Standardize WebSocket binary audio chunks and `PcmAudioFormat` on `16,000 Hz`, signed 16-bit LE (`pcm_s16le`), mono (`1` channel), **`32 ms` = `512` samples = `1,024` bytes** per frame.
- **Why:** Silero VAD at 16 kHz operates natively on 512-sample (32 ms) windows, and 32 ms lowers per-frame callback/IPC overhead on the Chromebook + Android loop while keeping barge-in responsive.
- **Reversible:** Yes — change `FRAME_DURATION_MS` in `PcmAudioFormat` and `shared/protocol.md`, or re-chunk in `AndroidAudioCaptureDriver` / Pipecat transport if a downstream STT/wake engine prefers 20 ms (`640` bytes).

---

## DEC-004: Audio Interface Extensions & Removal of `AudioManager.kt` Stub
- **Date:** 2026-12-15
- **Status:** Accepted
- **Choice:**
  - Extend `AudioCaptureDriver` with `activeInput: StateFlow<AudioInputRoute>`, `isCapturing: StateFlow<Boolean>`, `release()`, and `Result<Unit>` return on `startCapture()`.
  - Include `AudioCue.CONFIRM_NEEDED` (aligned with `docs/MVP.md`) and `release()` on `AudioFeedbackDriver`.
  - Remove unused placeholder `com.voice.shell.audio.AudioManager` in Step 3.
- **Why:** Exposes observable mic-route/capture state to `VoiceForegroundService` and Compose UI without leaking Android SDK types (`AudioDeviceInfo`), forces explicit handling of permission/hardware init failures, and avoids shadowing `android.media.AudioManager`.
- **Reversible:** Yes — interfaces are pre-implementation (`Task 1`).

---

## DEC-005: Explicit Kotlin Coroutines & Test Dependencies
- **Date:** 2026-12-15
- **Status:** Accepted
- **Choice:** Add `kotlinx-coroutines-core` and `kotlinx-coroutines-test` to `android-client/gradle/libs.versions.toml` and `android-client/app/build.gradle.kts`.
- **Why:** `AudioCaptureDriver` and `AudioFeedbackDriver` expose `Flow` / `StateFlow` and `suspend` methods; pure JVM unit tests need `runTest` and coroutines APIs explicitly declared.
- **Reversible:** Yes — standard Gradle dependency entries.

---

## DEC-006: Root History Logs (`CHANGELOG.md` / `ERROR_LOG.md`)
- **Date:** 2026-12-15
- **Status:** Accepted
- **Choice:** Keep `CHANGELOG.md` and `ERROR_LOG.md` at the repository root alongside `AGENTS.md`, `DECISIONS.md`, and `todo.md` (rather than creating a `project-history/` subdirectory).
- **Why:** Both files already exist at root and match `AGENTS.md` Section 0 & Section 7.
- **Reversible:** Yes — move into `project-history/` anytime if desired.

---

## DEC-007: Proposed Phase 2 WebSocket Control Events (Keep `shared/protocol.md` Read-Only)
- **Date:** 2026-12-16
- **Status:** Proposed
- **Choice:** Define Phase 2 JSON control events in `python-server/voice/protocol.py` (`ClientEventType`: `WAKE_TRIGGERED`, `SESSION_START`, `SET_VOICE`, `SET_MODE`, `END_OF_UTTERANCE`, `BARGE_IN`, `SESSION_END`; `ServerEventType`: `STATE_CHANGED`, `PLAY_CUE`, `CLEAR_AUDIO`, `VOICE_CHANGED`, `MODE_CHANGED`, `ERROR`) using the existing `{"type", "id", "payload"}` envelope without editing `shared/protocol.md`.
- **Why:** Avoids merge conflicts with Phase 1 work on `feat/phase1-audio-shell` while establishing strict Pydantic schemas for `VoiceSessionManager` and `/ws/voice`.
- **Reversible:** Yes — once Phase 1 and Phase 2 branches align, merge the finalized event table into `shared/protocol.md`.

---

## DEC-008: Loud-Environment Filtering, `EXECUTING` State, `THINKING_STATUS`, and Phase 3 Deferrals
- **Date:** 2026-12-16
- **Status:** Accepted
- **Choice:**
  - Add CPU `RNNoiseFilter` (`pipecat-ai[rnnoise]`) as `audio_in_filter` before Silero VAD when `audio.noise_suppression: true` in `config/models.yaml`, with a warning log + no-op `None` fallback if native `pyrnnoise` is unavailable, plus configurable Silero VAD thresholds (`confidence`, `start_secs`, `stop_secs`).
  - Add `SessionState.EXECUTING` (`IDLE -> LISTENING -> THINKING -> EXECUTING -> SPEAKING -> IDLE`) and `ServerEventType.THINKING_STATUS` (`{"summary": str}`) while keeping `shared/protocol.md` read-only. Never stream raw LLM chain-of-thought to TTS.
  - Use a voice-first `llm.system_prompt` (`max_tokens: 200`) and a 15-minute session resume window.
  - Defer multi-agent `SpeechQueue` and Android notification TTS to Phase 3.
- **Why:** Suppresses background noise before VAD to prevent false barge-ins, prepares the state machine for Phase 3 tool calls without refactors, and avoids exposing raw reasoning tokens to speech output.
- **Reversible:** Yes — toggle `audio.noise_suppression: false` or adjust `audio.vad` in `config/models.yaml`.

---

## DEC-009: 2-Key Stack Pivot (Deepgram Aura-2 TTS + Neon PostgreSQL `pgvector`)
- **Date:** 2026-12-16
- **Status:** Accepted
- **Choice:**
  - Switch TTS from Cartesia Sonic to Pipecat's `DeepgramTTSService` (`aura-2` voices: `aura-2-thalia-en`, `aura-2-orion-en`, `aura-2-apollo-en`), reusing `DEEPGRAM_API_KEY` at 16 kHz `linear16`.
  - Replace local SQLite + Pinecone with `NeonMemoryStore` backed by Neon PostgreSQL + `pgvector` (`sessions`, `turns`, `memories` with `vector(1536)`), connected via `DATABASE_URL` and `psycopg[binary]` + `pgvector`, using OpenAI-compatible embeddings.
- **Why:** Consolidates voice/LLM/memory to just 2 API keys (`DEEPGRAM_API_KEY`, `OPENROUTER_API_KEY`) plus `DATABASE_URL`, eliminates Cartesia/Pinecone key sprawl, and unifies short-term turns and long-term semantic memory in Neon Serverless Postgres.
- **Reversible:** Yes — `MemoryStore` Protocol and `VoicePipelineFactory` factories abstract both providers cleanly.

---

## DEC-010: Direct `GEMINI_API_KEY`, 60 s Live Mode Idle Timeout, and `VOICEAPP_TOKEN` Tailscale Auth
- **Date:** 2026-12-16
- **Status:** Accepted
- **Choice:**
  - Point `llm` (`gemini-3-flash-preview`, `reasoning_effort: minimal`) and `memory` (`gemini-embedding-2`, `dimensions=1536`) directly at Google's OpenAI-compatible endpoint (`https://generativelanguage.googleapis.com/v1beta/openai/`) using `GEMINI_API_KEY` (keeping `OPENROUTER_API_KEY` optional in `.env`).
  - Add `session.live_idle_timeout_secs: 60` in `config/models.yaml` so silent Conversation Mode sessions automatically emit `PLAY_CUE(done)`, return to `IDLE`, and cancel active STT streaming.
  - Add optional `VOICEAPP_TOKEN` WebSocket auth (`Authorization: Bearer <token>` or `?token=<token>`, closing with `4401` on mismatch when configured; open when unset for local dev).
- **Why:** Eliminates OpenRouter dependency on the critical path, caps idle STT/API spend in Conversation Mode, and secures Tailscale remote access without adding friction to local loopback tests.
- **Reversible:** Yes — update `llm`/`memory`/`session` sections in `config/models.yaml`.
