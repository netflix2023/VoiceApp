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
