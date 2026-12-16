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

## DEC-007 (Phase 1): Synthesized Earcon `.wav` Resources in `res/raw/` for `SoundPool`
- **Date:** 2026-12-16
- **Status:** Accepted
- **Choice:** Generate 5 lightweight 16 kHz mono 16-bit PCM `.wav` tones (`listening.wav`, `thinking.wav`, `done.wav`, `error.wav`, `confirm_needed.wav`) inside `android-client/app/src/main/res/raw/` and load them via `SoundPool`.
- **Why:** Native `SoundPool` loading avoids runtime synthesis overhead and lets any chime be replaced with custom audio files later with zero Kotlin code changes.
- **Reversible:** Yes — drop replacement `.wav`/`.ogg` assets with the same names into `res/raw/`.

---

## DEC-008 (Phase 1): Phase 1 Manifest Permissions First; `<service>` Deferred to Task 3
- **Date:** 2026-12-16
- **Status:** Accepted
- **Choice:** Add `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_MICROPHONE`, `BLUETOOTH_CONNECT`, and `POST_NOTIFICATIONS` alongside `RECORD_AUDIO`/`INTERNET` in Task 2, while deferring `<service android:name=".service.VoiceForegroundService" ... />` until `VoiceForegroundService` is created in Task 3.
- **Why:** Keeps `AndroidManifest.xml` free of unresolved class references while ensuring audio permission checks and manifest merger remain valid.
- **Reversible:** Yes — Task 3 registers the service entry.

---

## DEC-009 (Phase 1): Dependency-Free Pluggable `WakeWordEngine` for Task 3
- **Date:** 2026-12-16
- **Status:** Accepted
- **Choice:** Implement `WakeDetector` via `WakeWordEngine` using a pluggable `WakeFrameScorer` interface and a lightweight 16 kHz RMS speech-onset scorer fed from the single active `AudioCaptureDriver` stream (`IDLE_WAKE`), rather than bundling Porcupine or openWakeWord yet.
- **Why:** Avoids SDK/AccessKey/ONNX setup friction before Task 4's Galaxy S25 loopback verification and prevents competing `AudioRecord` instances on Android 14–16.
- **Reversible:** Yes — swap in a Porcupine or openWakeWord `WakeFrameScorer` without changing `VoiceForegroundService` or `WakeDetector`.

---

## DEC-010 (Phase 1): `VoiceForegroundService` Notification, Haptics & `VIBRATE` Permission
- **Date:** 2026-12-16
- **Status:** Accepted
- **Choice:** Register `VoiceForegroundService` (`foregroundServiceType="microphone"`), add `android.permission.VIBRATE`, expose **Stop** and **Silent/Wake** notification actions, and trigger `VibrationEffect` haptics on `LISTENING`, `CONFIRM_NEEDED`, and `ERROR` (suppressing `LISTENING` in `SILENT` mode while keeping `CONFIRM_NEEDED` and `ERROR` haptics active).
- **Why:** Required for Android 14–16 background mic survival, quick lock-screen control, and non-audible safety alerts in Silent Mode.
- **Reversible:** Yes — encapsulated inside `VoiceForegroundService`.

---

## DEC-011 (Phase 1): Service-Owned 3-Second Echo Loopback & Single-Screen Diagnostic UI
- **Date:** 2026-12-16
- **Status:** Accepted
- **Choice:** Host `runEchoLoopback`, `setLoopbackOnWake` (default `true` in Phase 1), `triggerManualWake`, and `setPreferredInput` inside `VoiceServiceController` / `VoiceSessionOrchestrator`, and keep the Compose diagnostic UI in `MainActivity.kt` with zero extra ViewModel/navigation files.
- **Why:** Keeping loopback inside `VoiceForegroundService` lets the Galaxy S25 run wake -> duck -> chime -> 3s capture -> playback -> barge-in while the screen is locked without competing `AudioRecord` sessions, and keeps UI minimal.
- **Reversible:** Yes — set `loopbackOnWake` default to `false` once Phase 2 `network/` WebSocket streaming is wired.

---

## DEC-012 (Phase 1): Per-Branch Task Files Under `todos/<branch>.md`
- **Date:** 2026-12-16
- **Status:** Accepted
- **Choice:** Keep root `todo.md` as a high-level master phase/branch index and store each feature branch's detailed tasks in `todos/<branch-with-hyphens>.md` (starting with `todos/feat-phase1-audio-shell.md`).
- **Why:** Prevents confusing tasks across branches and avoids `todo.md` merge conflicts when multiple feature branches advance in parallel.
- **Reversible:** Yes — consolidate back into `todo.md` anytime if desired.

---

## DEC-013 (Phase 1): Offline `openWakeWord` (`onnxruntime-android` + `"Hey Jarvis"` v0.5.1)
- **Date:** 2026-12-16
- **Status:** Accepted
- **Choice:** Add `com.microsoft.onnxruntime:onnxruntime-android:1.20.0` and bundle the 3-stage `openWakeWord` v0.5.1 ONNX pipeline (`melspectrogram.onnx`, `embedding_model.onnx`, `hey_jarvis_v0.1.onnx` in `app/src/main/assets/openwakeword/`) behind `WakeFrameScorer` (`OpenWakeWordWakeScorer`), with `EnergyOnsetWakeScorer` kept as a fallback/test scorer (`rmsThreshold = 0.025f`).
- **Why:** Runs 100% offline with zero API keys/accounts, aligns directly with `WakeWordEngine`'s `WakeFrameScorer` boundary, and converts `32 ms` (`512`-sample) frames cleanly into `openWakeWord`'s `80 ms` (`1,280`-sample) pipeline.
- **Reversible:** Yes — swap the `.onnx` wake model asset or replace `OpenWakeWordWakeScorer` with Porcupine anytime without changing `VoiceForegroundService`.

---

## DEC-014 (Phase 1): Samsung Audio Level & Notification Rate Fixes (`USAGE_MEDIA` + `+9.5 dB` Mic Gain)
- **Date:** 2026-12-16
- **Status:** Accepted
- **Choice:** Use `AudioAttributes.USAGE_MEDIA` for `AudioTrack`/`SoundPool` (instead of `USAGE_ASSISTANT`, which Samsung One UI mapped to muted stream `11` on speaker), apply a `3.0x` (`+9.5 dB`) clamped PCM preamp on hardware mic reads, map `vadLevel` perceptually (`-48..-6 dBFS`), and update the foreground notification only on mode/phase/route transitions (not 31 Hz `vadLevel` updates).
- **Why:** S10 Lite `dumpsys media.audio_flinger` showed `STREAM_ASSISTANT` (`11`) at `-inf dB` on speaker, Bluetooth SCO speech below `8%` linear RMS, and 32 ms `notify()` spam in `logcat`.
- **Reversible:** Yes — adjust `DEFAULT_INPUT_GAIN` or `AudioAttributes` usage in `audio/`.

---

## DEC-007 (Phase 2): Proposed Phase 2 WebSocket Control Events (Keep `shared/protocol.md` Read-Only)
- **Date:** 2026-12-16
- **Status:** Proposed
- **Choice:** Define Phase 2 JSON control events in `python-server/voice/protocol.py` (`ClientEventType`: `WAKE_TRIGGERED`, `SESSION_START`, `SET_VOICE`, `SET_MODE`, `END_OF_UTTERANCE`, `BARGE_IN`, `SESSION_END`; `ServerEventType`: `STATE_CHANGED`, `PLAY_CUE`, `CLEAR_AUDIO`, `VOICE_CHANGED`, `MODE_CHANGED`, `ERROR`) using the existing `{"type", "id", "payload"}` envelope without editing `shared/protocol.md`.
- **Why:** Avoids merge conflicts with Phase 1 work on `feat/phase1-audio-shell` while establishing strict Pydantic schemas for `VoiceSessionManager` and `/ws/voice`.
- **Reversible:** Yes — once Phase 1 and Phase 2 branches align, merge the finalized event table into `shared/protocol.md`.

---

## DEC-008 (Phase 2): Loud-Environment Filtering, `EXECUTING` State, `THINKING_STATUS`, and Phase 3 Deferrals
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

## DEC-009 (Phase 2): 2-Key Stack Pivot (Deepgram Aura-2 TTS + Neon PostgreSQL `pgvector`)
- **Date:** 2026-12-16
- **Status:** Accepted
- **Choice:**
  - Switch TTS from Cartesia Sonic to Pipecat's `DeepgramTTSService` (`aura-2` voices: `aura-2-thalia-en`, `aura-2-orion-en`, `aura-2-apollo-en`), reusing `DEEPGRAM_API_KEY` at 16 kHz `linear16`.
  - Replace local SQLite + Pinecone with `NeonMemoryStore` backed by Neon PostgreSQL + `pgvector` (`sessions`, `turns`, `memories` with `vector(1536)`), connected via `DATABASE_URL` and `psycopg[binary]` + `pgvector`, using OpenAI-compatible embeddings.
- **Why:** Consolidates voice/LLM/memory to just 2 API keys (`DEEPGRAM_API_KEY`, `OPENROUTER_API_KEY`) plus `DATABASE_URL`, eliminates Cartesia/Pinecone key sprawl, and unifies short-term turns and long-term semantic memory in Neon Serverless Postgres.
- **Reversible:** Yes — `MemoryStore` Protocol and `VoicePipelineFactory` factories abstract both providers cleanly.

---

## DEC-010 (Phase 2): Direct `GEMINI_API_KEY`, 60 s Live Mode Idle Timeout, and `VOICEAPP_TOKEN` Tailscale Auth
- **Date:** 2026-12-16
- **Status:** Accepted
- **Choice:**
  - Point `llm` (`gemini-3-flash-preview`, `reasoning_effort: minimal`) and `memory` (`gemini-embedding-2`, `dimensions=1536`) directly at Google's OpenAI-compatible endpoint (`https://generativelanguage.googleapis.com/v1beta/openai/`) using `GEMINI_API_KEY` (keeping `OPENROUTER_API_KEY` optional in `.env`).
  - Add `session.live_idle_timeout_secs: 60` in `config/models.yaml` so silent Conversation Mode sessions automatically emit `PLAY_CUE(done)`, return to `IDLE`, and cancel active STT streaming.
  - Add optional `VOICEAPP_TOKEN` WebSocket auth (`Authorization: Bearer <token>` or `?token=<token>`, closing with `4401` on mismatch when configured; open when unset for local dev).
- **Why:** Eliminates OpenRouter dependency on the critical path, caps idle STT/API spend in Conversation Mode, and secures Tailscale remote access without adding friction to local loopback tests.
- **Reversible:** Yes — update `llm`/`memory`/`session` sections in `config/models.yaml`.

---

## DEC-011 (Phase 2): Modal Serverless Deployment (`modal_app.py`)
- **Date:** 2026-12-16
- **Status:** Accepted
- **Choice:** Expose `voice.server:create_app` on Modal via `python-server/modal_app.py` (`modal.App("voiceapp-server")`, `debian_slim` Python 3.12, `@modal.concurrent(max_inputs=10)`, `scaledown_window=120`, `timeout=3600`, `modal.Secret.from_name("voiceapp-secrets")`).
- **Why:** Provides a persistent `wss://` endpoint for the Android client without requiring local port forwarding or Tailscale server uptime while keeping container scale-down automatic.
- **Reversible:** Yes — run `uvicorn voice.server:create_app --factory` locally/over Tailscale anytime.

---

## DEC-015: Modal (`wss://`) as Primary Python Backend Host
- **Date:** 2026-12-16
- **Status:** Accepted
- **Choice:** Target **Modal** (`wss://`) as the primary Python voice backend host (with local hosting over Tailscale/LAN optional/deferred), keeping `VoiceTransport` URL-agnostic (`wss://` or `ws://`) with a 20s OkHttp WebSocket `pingInterval` and exponential backoff reconnect (`1s..30s`).
- **Why:** Handles Modal cloud proxy idle timeouts and container cold starts cleanly while remaining compatible with local `ws://` servers if needed later.
- **Reversible:** Yes — pass any `ws://` or `wss://` endpoint to `VoiceTransport.connect(serverUrl)`.

---

## DEC-016: `OkHttp` + `kotlinx-serialization-json` + Exact `shared/protocol.md` Wire Strings
- **Date:** 2026-12-16
- **Status:** Accepted
- **Choice:** Add `com.squareup.okhttp3:okhttp:4.12.0`, `com.squareup.okhttp3:mockwebserver:4.12.0` (`testImplementation`), and `org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3`; remove unused `VoiceNetworkClient.kt`; preserve `shared/protocol.md`'s exact wire `"type"` strings (`state.changed`, `audio.stop`, `session.stop`, `barge_in`, etc.); and allow any non-empty 16-bit aligned PCM chunk (`size % 2 == 0`, 1,024 bytes default) in `sendAudio`.
- **Why:** Prevents protocol drift between Android and Phase 2 Python backend, keeps OkHttp types encapsulated inside `com.voice.shell.network`, and enables deterministic JVM WebSocket tests via `MockWebServer`.
- **Reversible:** Yes — encapsulated behind `VoiceTransport`.

---

## DEC-017: Phase 1–2 Voice Bridge Architecture & Canonical Wire Alignment (`feat/phase1-2-voice-bridge`)
- **Date:** 2026-12-16
- **Status:** Accepted
- **Choice:**
  - **Canonical Wire Events:** Standardize `python-server/` outputs on `shared/protocol.md`'s dotted lowercase event names (`state.changed`, `audio.stop`, `cue.play`, `thinking.status`, `voice.changed`, `mode.changed`, `session.ready`, `transcript.partial`, `transcript.final`, `error`, `pong`) while keeping incoming legacy uppercase aliases (`WAKE_TRIGGERED`, `SESSION_START`, `SET_MODE`, `SET_VOICE`, `END_OF_UTTERANCE`, `BARGE_IN`, `SESSION_END`).
  - **Endpoint & `VOICEAPP_TOKEN` Handling:** Make the WebSocket URL and Bearer token editable and persisted locally in Android `SharedPreferences` (empty defaults in Git) with optional untracked `local.properties` → `BuildConfig` prefill; attach `Authorization: Bearer <token>` and use a `60s` connect timeout in `OkHttpVoiceTransport` for Modal cold starts.
  - **Mode & Wake Behavior:** Set `loopbackOnWake = false` once `VoiceTransport` is wired (keeping 3s local loopback strictly via its manual diagnostic button/toggle), and keep `SILENT` mode connected as text-in / transcript-out (`text.input`) with TTS audio suppressed.
  - **Host Test Split:** Keep `python-server/.venv` uninstalled on the low-RAM Chromebook; verify Android tests here via `./gradlew testDebugUnitTest --no-daemon`, and run `pytest` + `modal deploy modal_app.py` on Windows before live phone testing.
- **Why:** Unifies Android and Python event handling without drifting `shared/protocol.md`, prevents Modal auth/cold-start failures, eliminates TTS audio leaks in Silent Mode, and respects Chromebook RAM/disk constraints.
- **Reversible:** Yes — wire names remain isolated in `ProtocolJsonCodec` / `voice/protocol.py`, and loopback fallback stays selectable via `loopbackOnWake`.
