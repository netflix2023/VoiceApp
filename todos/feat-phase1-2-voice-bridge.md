# Branch Todo — `feat/phase1-2-voice-bridge`

> **Parent Index:** [`todo.md`](../todo.md) | **Branch:** `feat/phase1-2-voice-bridge` | **Scope:** Phase 1/2 End-to-End Integration (Before Phase 3)

## Section: Bridge (`shared/`, `python-server/voice/`, `android-client/`)
- [x] **Task 1 — Harmonize Wire Protocol & Backend Hardening**
  - [x] **Subtask 1.1:** Align `shared/protocol.md`, `python-server/voice/protocol.py`, `session.py`, `pipeline.py`, `server.py`, and Python tests (`state.changed`, `audio.stop`, `cue.play`, `thinking.status`, `voice.changed`, `mode.changed`, `session.ready`, `transcript.*`, `text.input`, `silent` suppression, `asyncio.to_thread` Neon offloading, `IDLE` PCM gating, idempotent `barge_in`, per-connection context isolation; keep legacy uppercase client aliases).
  - [x] **Subtask 1.2:** Update `VoiceTransport.kt`, `OkHttpVoiceTransport.kt` (`authToken` Bearer header, `60s` connect timeout, `"assistant"` default voice, `VoiceSet`/`EndOfUtterance`, `CuePlay`/`ThinkingStatus`/`VoiceChanged`/`ModeChanged`), and `VoiceTransportTest.kt` (TDD).
  - [x] **Break Checkpoint 1:** Verified `./gradlew testDebugUnitTest --no-daemon --console=plain` (44/44 passing) and `py_compile`, updated `DECISIONS.md` (`DEC-017`) / branch todo / `CHANGELOG.md`, committed locally, and stopped for review.

- [x] **Task 2 — Wire `VoiceTransport` into `VoiceForegroundService` (`VoiceSessionOrchestrator`)**
  - [x] **Subtask 2.1:** Proposed and locked `TranscriptEntry`, `ShellState` fields, and `connectServer`/`disconnectServer`/`setVoice`/`sendTextInput` on `VoiceServiceController`, plus wrote 5 unit tests first in `VoiceServiceControllerTest.kt`.
  - [x] **Subtask 2.2:** Implemented `VoiceSessionOrchestrator` transport wiring (uplink PCM gating, sequential interruptible TTS `Channel` queue with turn-end drain barrier, immediate `AudioStop`/barge-in flush, `loopbackOnWake = false` auto-default when connected, `SILENT` text-in/out suppression, and 30-entry capped rolling transcripts) and wired `OkHttpVoiceTransport()` in `VoiceForegroundService`.
  - [x] **Break Checkpoint 2:** Verified `./gradlew testDebugUnitTest --no-daemon --console=plain` (49/49 passing), updated logs, committed locally, and stopped for review.

- [/] **Task 3 — Connection / Transcript UI & Live Phone + Modal End-to-End Verification**
  - [x] **Subtask 3.1:** Proposed `app/build.gradle.kts` (`local.properties` → `BuildConfig`), `SharedPreferences` persistence, minimal Material 3 UI in `MainActivity.kt`, and Deliverables List.
  - [x] **Subtask 3.2:** Implemented `BuildConfig` (`VOICEAPP_SERVER_URL`, `VOICEAPP_TOKEN` defaulting to `""`), `SharedPreferences` persistence with trimmed `serverUrl`/`authToken`, Server Connection / Voice Profile / Text Input / Live Transcript UI in `MainActivity.kt`, and verified 49/49 unit tests + `app-debug.apk` (`84M`).
  - [ ] **Subtask 3.3:** Deploy updated `python-server/` to Modal, install `app-debug.apk` onto Galaxy S25, and run live phone ↔ Modal voice, lock-screen Bluetooth, Silent text, and barge-in E2E verification.
  - [ ] **Break Checkpoint 3:** Final integration sign-off before Phase 3.
