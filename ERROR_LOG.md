# Error Log & Lessons Learned

_Log build failures, FUSE/ADB quirks, audio focus bugs, and root-cause fixes here._

## 2026-12-16 — Crostini Google Drive FUSE `transport endpoint is not connected` (`ENOTCONN`)
- **Symptom:** Accessing `/mnt/chromeos/shared/GoogleDrive/MyDrive/AntigravityProjects/Projects/VoiceApp` failed with `transport endpoint is not connected`, and `run_command` failed immediately because its working directory is set to that Drive path (`no such directory`).
- **Root Cause:** Chromebook sleep/resume disconnected the ChromeOS 9p/FUSE Google Drive mount inside Crostini.
- **Fix / Prevention:** Re-mount/re-share Google Drive in ChromeOS Files (or restart Linux container), or open the workspace directly from `~/projects/VoiceApp` on native Linux ext4 and sync clean snapshots to Drive only when mounted.
