# Changelog

## 2026-12-15
- **Environment & Repo Setup:** Installed OpenJDK 21 and Android SDK (`platforms;android-35`, `build-tools;35.0.0`, `platform-tools`).
- **Workspace Split:** Configured `~/projects/VoiceApp` for fast local Gradle/Python builds and Google Drive (`/mnt/chromeos/shared/GoogleDrive/.../VoiceApp`) for documentation (`AGENTS.md`, `todo.md`, `project-history/`, `shared/`).
- **Monorepo Structure:** Organized `android-client/` (`com.voice.shell` with `audio`, `wake`, `service`, `network`, `accessibility`, `ui`) and `python-server/` (`config`, `voice`, `agent`, `tools`).

## 2026-12-16
- **Git & Gradle Toolchain:** Configured local Git identity, committed baseline on `master`, branched `feat/phase1-audio-shell`, bootstrapped Gradle 8.9 wrapper (`gradlew`, `gradlew.bat`, `gradle-wrapper.jar`), tuned `android-client/gradle.properties` (`-Xmx1024m`, `org.gradle.daemon=false`), added `kotlinx-coroutines-core` and `kotlinx-coroutines-test` (`1.9.0`), and removed shadowing `AudioManager.kt` stub.
- **Task 1 — Protocol & Audio Interfaces (`shared/`, `audio/`):**
  - Defined `shared/protocol.md` (`16 kHz`, `pcm_s16le`, mono, `32 ms` / `512` samples / `1,024`-byte binary audio framing and JSON control event schemas).
  - Added `AudioCaptureDriver.kt` (`PcmAudioFormat`, `AudioInputPreference`, `AudioInputType`, `AudioInputRoute`, `AudioCaptureDriver`) and `AudioFeedbackDriver.kt` (`AudioCue`, `AudioFeedbackDriver`).
  - Added JVM contract unit tests in `AudioContractsTest.kt` (9/9 passing via `./gradlew testDebugUnitTest --no-daemon`).
- **Task 2 — Capture & Feedback Implementations (`audio/`, `res/raw/`, `AndroidManifest.xml`):**
  - Generated 5 synthesized 16 kHz mono `.wav` earcons (`listening`, `thinking`, `done`, `error`, `confirm_needed`) in `android-client/app/src/main/res/raw/` (`DEC-007`).
  - Added Phase 1 permissions (`FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_MICROPHONE`, `BLUETOOTH_CONNECT`, `POST_NOTIFICATIONS`) to `AndroidManifest.xml`, deferring `<service>` registration to Task 3 (`DEC-008`).
  - Implemented `AndroidAudioCaptureDriver` (`VOICE_COMMUNICATION`, 32 ms / 1,024-byte frame assembly across partial reads, hardware AEC/NS/AGC, Bluetooth BLE/SCO input routing) and `AndroidAudioFeedbackDriver` (`SoundPool` cues, `AudioManager` transient media ducking, `AudioTrack` PCM streaming with immediate `pause()` + `flush()` on `stopPlayback()`).
  - Added `AndroidAudioDriversTest.kt` and verified all 18 JVM unit tests (`AudioContractsTest` 9/9 + `AndroidAudioDriversTest` 9/9) pass via `./gradlew testDebugUnitTest --no-daemon`.
- **Task 3 — Foreground Service & State Machine (`wake/`, `service/`, `AndroidManifest.xml`):**
  - Added `WakeDetector`, `WakeWordEngine` (dependency-free `EnergyOnsetWakeScorer` + pluggable `WakeFrameScorer`), and `ModeStateMachine` (`ShellMode`: `IDLE_WAKE`, `PUSH_TO_TALK`, `LIVE`, `SILENT`; `VoicePhase`, `ModeEvent`, `ModeState`) (`DEC-009`).
  - Defined `VoiceServiceController` + `ShellState` and implemented `VoiceForegroundService` (`microphone` foreground service, ongoing notification with **Stop** and **Silent/Wake** actions, `VibrationEffect` haptics, and `VoiceSessionOrchestrator` wiring audio/wake/haptics across lock-screen `IDLE_WAKE`) (`DEC-010`).
  - Added `android.permission.VIBRATE` and registered `.service.VoiceForegroundService` in `AndroidManifest.xml`, plus notification labels in `strings.xml`.
  - Added `WakeAndModeTests.kt` (5 tests) and `VoiceServiceControllerTest.kt` (5 tests); verified all 28 JVM unit tests pass via `./gradlew testDebugUnitTest --no-daemon`.
- **Task 4 (Subtask 4.1 + Debug APK Build) — Diagnostic UI & Per-Branch Todo Setup:**
  - Added service-owned 3s echo loopback (`runEchoLoopback`, `setLoopbackOnWake` defaulting `true`, `triggerManualWake`, `setPreferredInput`) to `VoiceServiceController` and `VoiceForegroundService` (`DEC-011`).
  - Implemented minimal single-screen Material 3 Compose diagnostic UI in `MainActivity.kt` (permission requests, live `ShellState`, mic route preference, mode switcher, Hold-to-Talk, Manual Wake, Barge-In, and 3s Echo Loopback controls).
  - Split task tracking into root `todo.md` (master phase/branch index) and per-branch `todos/feat-phase1-audio-shell.md` (`DEC-012`, updated `AGENTS.md`).
  - Added 4 loopback/barge-in/route tests in `VoiceServiceControllerTest.kt` (9/9) and verified all 32 JVM unit tests pass plus `app-debug.apk` built cleanly via `./gradlew testDebugUnitTest assembleDebug --no-daemon`.
- **Task 4 (openWakeWord, Audio Levels & S10 Lite Verification):**
  - Integrated offline 3-stage `openWakeWord` v0.5.1 ONNX pipeline (`com.microsoft.onnxruntime:onnxruntime-android:1.20.0`, `melspectrogram.onnx`, `embedding_model.onnx`, `hey_jarvis_v0.1.onnx`) behind `WakeFrameScorer` (`DEC-013`).
  - Switched `AndroidAudioFeedbackDriver` from `USAGE_ASSISTANT` to `USAGE_MEDIA` (fixing Samsung muted Stream 11), added `+9.5 dB` (`3.0f`) clamped capture gain + perceptual dBFS VAD display (`rmsToDisplayLevel`), eliminated 31 Hz notification updates via `shouldUpdateForegroundNotification`, and added `ACTION_MANUAL_WAKE` (`DEC-014`).
  - Added 4 unit tests across `AndroidAudioDriversTest`, `WakeAndModeTests`, and `VoiceServiceControllerTest` (36/36 passing via `./gradlew testDebugUnitTest --no-daemon`).
  - Installed and verified on Galaxy S10 Lite (`SM-G770U1`, Android 13): Bluetooth SCO 16 kHz capture + Qualcomm Fluence AEC/NS, audio playback, and `"Hey Jarvis"` wake-word loopback (`0.72–0.98` ONNX scores).
  - Installed and verified over Wireless ADB on `SM-S731U` (Android 17 / SDK 37): `openWakeWord` `"Hey Jarvis"` locked-screen loopback passed; merged `feat/phase1-audio-shell` into `master`.
- **Network Transport (`feat/phase1-network-transport`, `network/`):**
  - Added `okhttp:4.12.0`, `mockwebserver:4.12.0` (`testImplementation`), and `kotlinx-serialization-json:1.7.3`; removed unused `VoiceNetworkClient.kt` stub (`DEC-016`).
  - Defined `VoiceTransport`, `ConnectionState`, `ClientEvent`, and `ServerMessage` aligned with `shared/protocol.md` exact wire event strings and Modal `wss://` primary hosting (`DEC-015`).
  - Implemented `OkHttpVoiceTransport` with `ProtocolJsonCodec`, 20s OkHttp keepalive ping, generation-stamped WebSocket ownership, capped exponential backoff reconnect (`1s..30s`), and idempotent `disconnect()`/`release()`.
  - Added `VoiceTransportTest.kt` (JSON codec + `MockWebServer` roundtrip, boundary checks, backoff recovery, disconnect/release) and verified all 43 JVM unit tests (`VoiceTransportTest` 7/7 + 36 existing) pass via `./gradlew testDebugUnitTest --no-daemon`.
