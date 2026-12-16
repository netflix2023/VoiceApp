# Branch Todo — `feat/phase1-audio-shell`

> **Parent Index:** [`todo.md`](../todo.md) | **Branch:** `feat/phase1-audio-shell` | **Folders:** `shared/`, `android-client/app/src/main/java/com/voice/shell/`

- [x] Initialize Kotlin Android project (`com.voice.shell`, `compileSdk 35`, `minSdk 26`, Jetpack Compose)
- [x] Set up Android SDK (`platform-tools`, `platforms;android-35`, `build-tools;35.0.0`) locally

## Section: Protocol & Audio (`shared/`, `audio/`)
- [x] **Task 1 — Protocol & Audio Interfaces**
  - [x] **Subtask 1.1:** Define `shared/protocol.md` (16kHz PCM chunk size/format + JSON control events)
  - [x] **Subtask 1.2:** Write `AudioCaptureDriver` and `AudioFeedbackDriver` interfaces + unit tests first
  - *Break Checkpoint 1:* Completed — stopped after `AudioContractsTest` passed (9/9) on `feat/phase1-audio-shell`
- [x] **Task 2 — Capture & Feedback Implementations (`audio/`)**
  - [x] **Subtask 2.1:** Implement `AndroidAudioCaptureDriver` (16kHz mono PCM, hardware AEC/NS/AGC, Bluetooth SCO/BLE input selection)
  - [x] **Subtask 2.2:** Implement `AndroidAudioFeedbackDriver` (SoundPool cues, media ducking, AudioTrack + barge-in flush)
  - *Break Checkpoint 2:* Completed — stopped after `AudioContractsTest` (9/9) + `AndroidAudioDriversTest` (9/9) passed on `feat/phase1-audio-shell`

## Section: Service & Wake State (`service/`, `wake/`)
- [x] **Task 3 — Foreground Service & State Machine**
  - [x] **Subtask 3.1:** Define `VoiceServiceController` + `WakeDetector` interfaces and unit tests
  - [x] **Subtask 3.2:** Implement `VoiceForegroundService` (`foregroundServiceType="microphone"`, notification, haptics) and `WakeWordEngine` + `ModeStateMachine`
  - *Break Checkpoint 3:* Completed — stopped after 28/28 unit tests passed on `feat/phase1-audio-shell`

## Section: Diagnostic UI & Device Verification (`ui/`, Galaxy S25)
- [/] **Task 4 — Diagnostic UI & Lock-Screen Loopback Test** *(verified on Galaxy S10 Lite Android 13; Galaxy S25 final device check optional/pending)*
  - [x] **Subtask 4.1:** Wire minimal Compose controls in `MainActivity` (mic route status, VAD indicator, 3s echo loopback)
  - [/] **Subtask 4.2:** Build APK on local Linux path (`~/projects/VoiceApp/android-client`), install and verify locked-screen Bluetooth + openWakeWord loopback *(verified on Galaxy S10 Lite `SM-G770U1`; Galaxy S25 Android 14–16 check pending)*
  - *Break Checkpoint 4:* Ready to wrap `feat/phase1-audio-shell` after S25 check (or sign-off) before starting `feat/phase1-network-transport`
