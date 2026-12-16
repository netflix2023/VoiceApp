# Branch Todo — `feat/phase1-2-voice-bridge`

> **Parent Index:** [`todo.md`](../todo.md) | **Branch:** `feat/phase1-2-voice-bridge` | **Scope:** Phase 1/2 End-to-End Integration (Before Phase 3)

## Section: Bridge (`shared/`, `python-server/voice/`, `android-client/`)
- [x] **Task 1 — Harmonize Wire Protocol & Backend Hardening**
  - [x] **Subtask 1.1:** Align `shared/protocol.md`, `python-server/voice/protocol.py`, `session.py`, `pipeline.py`, `server.py`, and Python tests (`state.changed`, `audio.stop`, `cue.play`, `thinking.status`, `voice.changed`, `mode.changed`, `session.ready`, `transcript.*`, `text.input`, `silent` suppression, `asyncio.to_thread` Neon offloading, `IDLE` PCM gating, idempotent `barge_in`, per-connection context isolation; keep legacy uppercase client aliases).
  - [x] **Subtask 1.2:** Update `VoiceTransport.kt`, `OkHttpVoiceTransport.kt` (`authToken` Bearer header, `60s` connect timeout, `"assistant"` default voice, `VoiceSet`/`EndOfUtterance`, `CuePlay`/`ThinkingStatus`/`VoiceChanged`/`ModeChanged`), and `VoiceTransportTest.kt` (TDD).
  - [x] **Break Checkpoint 1:** Verified `./gradlew testDebugUnitTest --no-daemon --console=plain` (44/44 passing) and `py_compile`, updated `DECISIONS.md` (`DEC-017`) / branch todo / `CHANGELOG.md`, committed locally, and stopped for review.

- [ ] **Task 2 — Wire `VoiceTransport` into `VoiceForegroundService` (`VoiceSessionOrchestrator`)**
  - [ ] **Subtask 2.1:** Propose `VoiceServiceController` / `ShellState` updates (`connectionState`, `voiceId`, `thinkingSummary`, `transcripts`, auth connect parameters) and unit tests first.
  - [ ] **Subtask 2.2:** Implement sequential TTS `AudioChunk` playback queue, `barge_in` / `audio.stop` immediate `AudioTrack` flush, mode/turn uplink events, `loopbackOnWake = false` default when connected, and `SILENT` text-in / transcript-out flow.
  - [ ] **Break Checkpoint 2:** Verify all unit tests pass, update logs, commit locally, and stop for review.

- [ ] **Task 3 — Connection / Transcript UI & Live Phone + Modal End-to-End Verification**
  - [ ] **Subtask 3.1:** Add Server URL + masked `VOICEAPP_TOKEN` (`SharedPreferences` + optional untracked `local.properties` -> `BuildConfig` prefill), Connect/Disconnect controls, voice selector, live transcripts, and `TextInput` bar in `MainActivity.kt`.
  - [ ] **Subtask 3.2:** Run local Android unit tests + debug APK build; wait for Neftali's `pytest` + `modal deploy modal_app.py` check and execute live phone + Modal voice, lock-screen Bluetooth, and barge-in E2E verification.
  - [ ] **Break Checkpoint 3:** Final integration sign-off before Phase 3.
