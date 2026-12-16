# Shared WebSocket Protocol (`shared/protocol.md`)

## Transport
- **Endpoint:** `ws://<server-host>:<port>/ws/voice` (over Tailscale or private LAN)
- **Binary Frames:** Raw PCM audio chunks (`client → server` mic stream; `server → client` TTS playback)
- **Text Frames:** UTF-8 JSON control events and Device RPC messages

---

## Binary Audio Frames (`DEC-003`)
- **Sample Rate:** `16,000 Hz`
- **Encoding:** Signed 16-bit little-endian (`pcm_s16le`)
- **Channels:** `1` (mono)
- **Byte Rate:** `32,000 bytes/sec` (`256 kbps`)
- **Header:** None (raw PCM samples only; no WAV/RIFF header)
- **Frame / Chunk Size:** **`32 ms` = `512` samples = `1,024` bytes** per WebSocket binary frame (`31.25 frames/sec`)

### Framing & Boundary Invariants
- Standard capture frames emitted by `AudioCaptureDriver.pcmFrames` and sent over WebSocket binary frames are fixed at `1,024` bytes (`PcmAudioFormat.FRAME_BYTES`).
- Any re-framing required by downstream STT/wake engines (e.g., `20 ms` / `640` bytes) happens internally inside the adapter; the wire contract stays fixed at `32 ms` / `1,024` bytes.
- Playback chunks (`AudioFeedbackDriver.playPcm`) must preserve 2-byte (`16-bit`) sample alignment (`size % 2 == 0`); empty frames are ignored and odd trailing bytes are truncated to an even sample boundary.

---

## JSON Event Envelope
All text frames use a single JSON envelope:
```json
{
  "type": "event_name",
  "id": "optional-uuid",
  "payload": {}
}
```
- `type` (`string`, required): Namespaced event identifier.
- `id` (`string`, optional): UUID for message correlation/acknowledgment.
- `payload` (`object`, required): Event-specific payload (`{}` when empty).

---

## Client → Server Events

| `type` | `payload` Schema | Purpose |
| :--- | :--- | :--- |
| `session.start` | `{ "mode": "command" \| "live" \| "silent", "voice_id": "string", "private_mode": false, "audio_format": { "sample_rate": 16000, "channels": 1, "encoding": "pcm_s16le", "chunk_ms": 32, "chunk_bytes": 1024 } }` | Starts a voice/text session and negotiates active mode, voice profile, privacy routing, and wire PCM format. |
| `session.stop` | `{ "reason": "user" \| "timeout" \| "error" }` | Ends the current session cleanly. |
| `mode.set` | `{ "mode": "command" \| "live" \| "silent" }` | Switches operating mode mid-session. |
| `barge_in` | `{ "source": "vad" \| "ptt" \| "wake" }` | Signals local user interruption so the server halts TTS generation/streaming. |
| `text.input` | `{ "text": "string" }` | Sends typed input (used in Silent Mode or diagnostic UI). |
| `confirm.response` | `{ "request_id": "uuid", "approved": true \| false }` | Responds to a high-stakes safety confirmation gate. |
| `rpc.result` | `{ "request_id": "uuid", "ok": true \| false, "result": {}, "error": "string \| null" }` | Returns the outcome of an on-device RPC action *(Phase 3)*. |
| `ping` | `{}` | Application-level keepalive probe. |

---

## Server → Client Events

| `type` | `payload` Schema | Purpose |
| :--- | :--- | :--- |
| `session.ready` | `{ "session_id": "uuid", "active_mode": "command" \| "live" \| "silent", "voice_id": "string" }` | Confirms session initialization and active server configuration. |
| `state.changed` | `{ "state": "listening" \| "thinking" \| "speaking" \| "idle" \| "error" }` | Authoritative assistant pipeline state for earcons, haptics, and UI. |
| `audio.stop` | `{ "reason": "barge_in" \| "cancel" \| "done" }` | Instructs the client to stop and flush `AudioTrack` immediately (`AudioFeedbackDriver.stopPlayback()`). |
| `transcript.partial` | `{ "role": "user" \| "assistant", "text": "string" }` | Streaming partial STT or assistant text update. |
| `transcript.final` | `{ "role": "user" \| "assistant", "text": "string" }` | Finalized utterance or response text. |
| `confirm.request` | `{ "request_id": "uuid", "action": "string", "summary": "string", "risk_level": "low" \| "medium" \| "high" }` | Requests explicit spoken or on-screen approval before a high-stakes action executes. |
| `rpc.request` | `{ "request_id": "uuid", "method": "string", "params": {} }` | Dispatches an on-device action to `DeviceRpcHandler` *(Phase 3)*. |
| `error` | `{ "code": "string", "message": "string", "recoverable": true \| false }` | Reports structured pipeline or transport errors. |
| `pong` | `{}` | Keepalive response to `ping`. |
