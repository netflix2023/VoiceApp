# Shared WebSocket Protocol (`shared/protocol.md`)

## Transport
- **Endpoint:** `ws://<server-host>:<port>/ws/voice`
- **Binary Frames:** Raw 16kHz, 16-bit, mono PCM audio chunks (client → server mic stream; server → client TTS playback).
- **Text Frames:** UTF-8 JSON control events and Device RPC messages.

## JSON Event Envelope
```json
{
  "type": "event_name",
  "id": "optional-uuid",
  "payload": {}
}
```
