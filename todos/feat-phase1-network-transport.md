# Branch Todo — `feat/phase1-network-transport`

> **Parent Index:** [`todo.md`](../todo.md) | **Branch:** `feat/phase1-network-transport` | **Folder:** `android-client/app/src/main/java/com/voice/shell/network/`

## Section: Transport (`network/` — Phase 1/2 Bridge)
- [x] **Task 1 — `VoiceTransport` Contract & Protocol Serialization**
  - [x] **Subtask 1.1:** Add `okhttp` + `kotlinx-serialization-json` deps and remove `VoiceNetworkClient.kt` stub
  - [x] **Subtask 1.2:** Define `VoiceTransport`, `ConnectionState`, `ClientEvent`, `ServerMessage` + unit tests first (`VoiceTransportTest`)
- [x] **Task 2 — `OkHttpVoiceTransport` Implementation & Verification**
  - [x] **Subtask 2.1:** Implement `OkHttpVoiceTransport` (Modal `wss://` / local `ws://`, 20s ping keepalive, binary PCM + JSON envelope framing, exponential backoff auto-reconnect, clean `disconnect()`/`release()`)
  - [x] **Subtask 2.2:** Write `VoiceTransportTest` (against `MockWebServer`), run `./gradlew testDebugUnitTest --no-daemon` (43/43 passing), update docs, and commit locally
  - *Break Checkpoint:* Completed — stopped after `VoiceTransportTest` (7/7) + full suite (43/43) passed on `feat/phase1-network-transport`
