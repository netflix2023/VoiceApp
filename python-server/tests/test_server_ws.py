from pathlib import Path

import pytest
from fastapi.testclient import TestClient
from starlette.websockets import WebSocketDisconnect

from config.loader import load_config
from voice.protocol import FRAME_BYTES, SAMPLE_RATE, AudioCue, ServerEventType, SessionState
from voice.server import create_app

CONFIG_PATH = Path(__file__).resolve().parent.parent / "config" / "models.yaml"


def test_health_endpoint() -> None:
    app = create_app(load_config(CONFIG_PATH))
    client = TestClient(app)

    response = client.get("/health")
    assert response.status_code == 200
    body = response.json()
    assert body["status"] == "ok"
    assert body["sample_rate"] == SAMPLE_RATE
    assert body["frame_bytes"] == FRAME_BYTES


def test_ws_voice_valid_events_and_pcm_frames() -> None:
    cfg = load_config(CONFIG_PATH)
    app = create_app(cfg)
    client = TestClient(app)

    with client.websocket_connect("/ws/voice") as ws:
        ws.send_json({"type": "SESSION_START", "id": "req-1", "payload": {"mode": "command"}})
        state_evt = ws.receive_json()
        cue_evt = ws.receive_json()
        ready_evt = ws.receive_json()

        assert state_evt["type"] == "state.changed"
        assert state_evt["payload"]["state"] == SessionState.LISTENING
        assert cue_evt["type"] == "cue.play"
        assert cue_evt["payload"]["cue"] == AudioCue.LISTENING
        assert ready_evt["type"] == "session.ready"
        assert ready_evt["payload"]["active_mode"] == "command"

        # Valid 1,024-byte PCM frame succeeds without error
        ws.send_bytes(b"\x01\x00" * (FRAME_BYTES // 2))

        # Switch voice profile
        alt_voice = next(vid for vid in cfg.tts.voices if vid != cfg.tts.default_voice)
        ws.send_json({"type": "SET_VOICE", "id": "req-2", "payload": {"voice_id": alt_voice}})
        voice_evt = ws.receive_json()
        assert voice_evt["type"] == ServerEventType.VOICE_CHANGED
        assert voice_evt["payload"]["voice_id"] == alt_voice


def test_ws_voice_malformed_json_and_bad_pcm_frames() -> None:
    app = create_app(load_config(CONFIG_PATH))
    client = TestClient(app)

    with client.websocket_connect("/ws/voice") as ws:
        # Malformed JSON
        ws.send_text("{bad-json")
        err = ws.receive_json()
        assert err["type"] == ServerEventType.ERROR

        # Unknown event type
        ws.send_json({"type": "DOES_NOT_EXIST"})
        err = ws.receive_json()
        assert err["type"] == ServerEventType.ERROR

        # Start session then send empty & oversized binary frames
        ws.send_json({"type": "WAKE_TRIGGERED"})
        _ = ws.receive_json()  # state.changed
        _ = ws.receive_json()  # cue.play
        _ = ws.receive_json()  # session.ready

        ws.send_bytes(b"")
        err = ws.receive_json()
        assert err["type"] == ServerEventType.ERROR
        assert "1024" in err["payload"]["message"]

        ws.send_bytes(b"\x00" * 2048)
        err = ws.receive_json()
        assert err["type"] == ServerEventType.ERROR
        assert "1024" in err["payload"]["message"]


def test_ws_voice_barge_in_emits_clear_audio() -> None:
    app = create_app(load_config(CONFIG_PATH))
    client = TestClient(app)

    with client.websocket_connect("/ws/voice") as ws:
        ws.send_json({"type": "SESSION_START"})
        _ = ws.receive_json()  # state.changed -> LISTENING
        _ = ws.receive_json()  # cue.play
        _ = ws.receive_json()  # session.ready

        ws.send_json({"type": "END_OF_UTTERANCE"})
        _ = ws.receive_json()  # state.changed -> THINKING
        _ = ws.receive_json()  # cue.play

        # Simulate server TTS playback transition for Task 1 skeleton
        app.state.active_session.start_speaking()

        ws.send_json({"type": "BARGE_IN", "id": "barge-1"})
        clear_evt = ws.receive_json()
        state_evt = ws.receive_json()
        cue_evt = ws.receive_json()

        assert clear_evt["type"] == "audio.stop"
        assert clear_evt["payload"]["reason"] == "barge_in"
        assert state_evt["type"] == ServerEventType.STATE_CHANGED
        assert state_evt["payload"]["state"] == SessionState.LISTENING
        assert cue_evt["type"] == ServerEventType.PLAY_CUE
        assert cue_evt["payload"]["cue"] == AudioCue.LISTENING


def test_ws_voice_auth_token_enforcement(monkeypatch: pytest.MonkeyPatch) -> None:
    cfg = load_config(CONFIG_PATH)
    monkeypatch.setenv("VOICEAPP_TOKEN", "secret-tailscale-token")
    app = create_app(cfg)
    client = TestClient(app)

    # Missing token rejected with 4401
    with pytest.raises(WebSocketDisconnect) as exc_info:
        with client.websocket_connect("/ws/voice"):
            pass
    assert exc_info.value.code == 4401

    # Wrong token rejected with 4401
    with pytest.raises(WebSocketDisconnect) as exc_info:
        with client.websocket_connect("/ws/voice?token=wrong"):
            pass
    assert exc_info.value.code == 4401

    # Valid query param token accepted
    with client.websocket_connect("/ws/voice?token=secret-tailscale-token") as ws:
        ws.send_json({"type": "SESSION_START"})
        evt = ws.receive_json()
        assert evt["type"] == ServerEventType.STATE_CHANGED

    # Valid Authorization: Bearer header accepted
    with client.websocket_connect(
        "/ws/voice",
        headers={"Authorization": "Bearer secret-tailscale-token"},
    ) as ws:
        ws.send_json({"type": "SESSION_START"})
        evt = ws.receive_json()
        assert evt["type"] == ServerEventType.STATE_CHANGED

    # Whitespace-only VOICEAPP_TOKEN treated as unset
    monkeypatch.setenv("VOICEAPP_TOKEN", "   ")
    with client.websocket_connect("/ws/voice") as ws:
        ws.send_json({"type": "SESSION_START"})
        evt = ws.receive_json()
        assert evt["type"] == ServerEventType.STATE_CHANGED


def test_ws_voice_full_duplex_pcm_accepted_in_idle_and_thinking() -> None:
    app = create_app(load_config(CONFIG_PATH))
    client = TestClient(app)
    pcm = b"\x00" * FRAME_BYTES

    with client.websocket_connect("/ws/voice") as ws:
        # Streaming valid 1,024-byte PCM while IDLE does not error or drop socket
        for _ in range(15):
            ws.send_bytes(pcm)

        # Shared protocol.md dotted aliases also work cleanly
        ws.send_json({"type": "session.start", "payload": {"mode": "live"}})
        state_evt = ws.receive_json()
        cue_evt = ws.receive_json()
        ready_evt = ws.receive_json()
        assert state_evt["type"] == "state.changed"
        assert state_evt["payload"]["state"] == SessionState.LISTENING
        assert cue_evt["type"] == "cue.play"
        assert cue_evt["payload"]["cue"] == AudioCue.LISTENING
        assert ready_evt["type"] == "session.ready"
        assert ready_evt["payload"]["active_mode"] == "conversation"

        ws.send_json({"type": "end_of_utterance"})
        _ = ws.receive_json()  # state.changed -> thinking
        _ = ws.receive_json()  # cue.play
        ws.send_bytes(pcm)  # Valid PCM in THINKING accepted without error

        # Out-of-window barge_in does not error or increment error counters
        ws.send_json({"type": "barge_in", "payload": {"source": "ui"}})

        ws.send_json({"type": "ping", "id": "p-1"})
        pong_evt = ws.receive_json()
        assert pong_evt["type"] == ServerEventType.PONG
        assert pong_evt["id"] == "p-1"


def test_ws_voice_silent_mode_text_input() -> None:
    app = create_app(load_config(CONFIG_PATH))
    client = TestClient(app)

    with client.websocket_connect("/ws/voice") as ws:
        ws.send_json({"type": "session.start", "payload": {"mode": "silent"}})
        state_evt = ws.receive_json()
        ready_evt = ws.receive_json()
        assert state_evt["type"] == "state.changed"
        assert state_evt["payload"]["state"] == SessionState.IDLE
        assert ready_evt["type"] == "session.ready"
        assert ready_evt["payload"]["active_mode"] == "silent"

        ws.send_json({"type": "text.input", "payload": {"text": "Hello in silent mode"}})
        transcript_evt = ws.receive_json()
        thinking_evt = ws.receive_json()
        assert transcript_evt["type"] == "transcript.final"
        assert transcript_evt["payload"] == {"role": "user", "text": "Hello in silent mode"}
        assert thinking_evt["type"] == "state.changed"
        assert thinking_evt["payload"]["state"] == SessionState.THINKING

