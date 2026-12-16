# Error Log & Lessons Learned

_Log build failures, FUSE/ADB quirks, audio focus bugs, and root-cause fixes here._

## 2026-12-16 — Crostini Google Drive FUSE `transport endpoint is not connected` (`ENOTCONN`)
- **Symptom:** Accessing `/mnt/chromeos/shared/GoogleDrive/MyDrive/AntigravityProjects/Projects/VoiceApp` failed with `transport endpoint is not connected`, and `run_command` failed immediately because its working directory is set to that Drive path (`no such directory`).
- **Root Cause:** Chromebook sleep/resume disconnected the ChromeOS 9p/FUSE Google Drive mount inside Crostini.
- **Fix / Prevention:** Re-mount/re-share Google Drive in ChromeOS Files (or restart Linux container), or open the workspace directly from `~/projects/VoiceApp` on native Linux ext4 and sync clean snapshots to Drive only when mounted.

## 2026-12-16 — `VoiceServiceControllerTest` `stopPlaybackCalls` expectation on loopback barge-in
- **Symptom:** `triggerBargeInCancelsActiveLoopbackPlaybackAndKeepsListeningPhase` failed (`expected:<1> but was:<2>`).
- **Root Cause:** `VoiceSessionOrchestrator.runEchoLoopback` intentionally flushes stale output via `stopPlayback()` before starting capture, so total calls after a mid-loopback `triggerBargeIn()` equal `2` rather than `1`.
- **Fix / Prevention:** Assert the before/after `triggerBargeIn()` call delta (`stopCallsBeforeBargeIn + 1`) instead of an absolute count from session start.

## 2026-12-16 — Crostini USB ADB `no permissions (not in plugdev group)`
- **Symptom:** `adb devices` reported `RF8N704ZWET no permissions (user neftalibautista1415 is not in the plugdev group)` even though `lsusb` saw `04e8:6860` (Samsung MTP+ADB).
- **Root Cause:** Crostini lacked the `plugdev` group and a `udev` rule granting device-node access for Samsung USB vendor `04e8`.
- **Fix / Prevention:** Created `plugdev` group, added user to `plugdev`, wrote `/etc/udev/rules.d/51-android.rules` (`SUBSYSTEM=="usb", ATTR{idVendor}=="04e8", MODE="0666", GROUP="plugdev"`), reloaded/triggered `udevadm`, and restarted ADB (`adb kill-server && adb start-server`).

## 2026-12-16 — `MockWebServer.shutdown()` timeout on WebSocket unit tests
- **Symptom:** `VoiceTransportTest` `MockWebServer` tests failed in `finally { server.shutdown() }` with `java.io.IOException: Gave up waiting for queue to shut down`.
- **Root Cause:** OkHttp 4.12 `RealWebSocket` server queues inside `MockWebServer` stay active until the server-side `WebSocketListener` responds to client close in `onClosing` with `webSocket.close(1000, null)`.
- **Fix / Prevention:** Echo `webSocket.close(1000, null)` in `onClosing` on all `MockWebServer` WebSocket listeners.

## 2026-12-16 — `runBlocking` + `MutableSharedFlow` subscription race in `VoiceTransportTest`
- **Symptom:** `connectSendAndReceiveBinaryPcmAndControlEventsOverWebSocket` and `unexpectedServerCloseTriggersBackoffReconnectAndRecovers` timed out waiting for `transport.incoming` messages sent inside `MockWebServer.onOpen`.
- **Root Cause:** `async { ... }` inside `runBlocking` didn't execute until `runBlocking` suspended at `serverOpened.await()`, so the server emitted messages onto the `replay = 0` `MutableSharedFlow` before the collector subscribed.
- **Fix / Prevention:** Launch hot-flow collectors in `runBlocking` tests with `CoroutineStart.UNDISPATCHED` so subscription registers synchronously before `transport.connect(...)`.
