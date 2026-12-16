import sqlite3
from datetime import datetime, timedelta, timezone
from pathlib import Path
from typing import Any
from unittest.mock import MagicMock

import pytest
from pipecat.frames.frames import Frame
from pipecat.processors.frame_processor import FrameDirection, FrameProcessor

from agent.memory import HybridMemoryStore, MemoryHit
from config.loader import AppConfig, load_config
from voice.pipeline import VoicePipelineFactory
from voice.protocol import ClientEvent, ClientEventType, ServerEventType
from voice.session import VoiceSessionManager

CONFIG_PATH = Path(__file__).resolve().parent.parent / "config" / "models.yaml"


class PassthroughProcessor(FrameProcessor):
    async def process_frame(self, frame: Frame, direction: FrameDirection) -> None:
        await super().process_frame(frame, direction)
        await self.push_frame(frame, direction)


@pytest.fixture
def app_config() -> AppConfig:
    return load_config(CONFIG_PATH)


def test_sqlite_turns_and_15min_resume_window(
    app_config: AppConfig, tmp_path: Path
) -> None:
    db_path = tmp_path / "voiceapp.db"
    store = HybridMemoryStore(app_config.memory, sqlite_path=db_path)

    store.append_turn("sess-1", "user", "What is my coffee order?")
    store.append_turn("sess-1", "assistant", "Black oat latte.", truncated=True)

    recent = store.get_recent_turns("sess-1", limit=10, max_age_minutes=15)
    assert len(recent) == 2
    assert recent[0] == {"role": "user", "content": "What is my coffee order?"}
    assert recent[1]["role"] == "assistant"
    assert recent[1]["content"] == "Black oat latte."

    # Verify truncated flag persisted in SQLite
    with sqlite3.connect(db_path) as conn:
        row = conn.execute(
            "SELECT truncated FROM turns WHERE session_id = ? AND role = 'assistant'",
            ("sess-1",),
        ).fetchone()
    assert row is not None and row[0] == 1

    # Simulate expired session updated 20 minutes ago -> returns empty
    expired_ts = (datetime.now(timezone.utc) - timedelta(minutes=20)).isoformat()
    with sqlite3.connect(db_path) as conn:
        conn.execute(
            "UPDATE sessions SET updated_at = ? WHERE id = ?", (expired_ts, "sess-1")
        )
        conn.commit()

    assert store.get_recent_turns("sess-1", limit=10, max_age_minutes=15) == []


def test_pinecone_recall_save_fact_and_archive(
    app_config: AppConfig, tmp_path: Path
) -> None:
    mock_index = MagicMock()
    mock_index.search.return_value = {
        "result": {
            "hits": [
                {
                    "_score": 0.92,
                    "fields": {
                        "text": "User prefers Cartesia Skylar voice.",
                        "timestamp": "2026-12-16T08:00:00+00:00",
                    },
                },
                {
                    "_score": 0.78,
                    "fields": {
                        "text": "User lives in Austin.",
                        "timestamp": "2026-12-15T10:00:00+00:00",
                    },
                },
            ]
        }
    }

    store = HybridMemoryStore(
        app_config.memory, sqlite_path=tmp_path / "m.db", pinecone_index=mock_index
    )

    store.save_fact("User prefers Cartesia Skylar voice.", metadata={"source": "explicit"})
    mock_index.upsert_records.assert_called_once()
    call_kwargs = mock_index.upsert_records.call_args.kwargs
    assert call_kwargs["namespace"] == app_config.memory.namespace
    assert call_kwargs["records"][0]["text"] == "User prefers Cartesia Skylar voice."
    assert call_kwargs["records"][0]["source"] == "explicit"

    hits = store.recall("voice preference", top_k=2)
    assert len(hits) == 2
    assert isinstance(hits[0], MemoryHit)
    assert hits[0].score == 0.92
    assert "Skylar" in hits[0].text

    # Extractive summary archive when summary_text is None
    mock_index.upsert_records.reset_mock()
    store.append_turn("sess-2", "user", "Remind me to buy filters.")
    store.append_turn("sess-2", "assistant", "Got it, buy filters.")
    store.summarize_and_archive("sess-2")

    mock_index.upsert_records.assert_called_once()
    archived_rec = mock_index.upsert_records.call_args.kwargs["records"][0]
    assert "buy filters" in archived_rec["text"]


def test_pinecone_offline_graceful_fallback(
    app_config: AppConfig, tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    monkeypatch.delenv(app_config.memory.api_key_env, raising=False)
    store_no_key = HybridMemoryStore(app_config.memory, sqlite_path=tmp_path / "nokey.db")
    assert store_no_key.recall("anything") == []
    store_no_key.save_fact("Should not crash offline.")
    store_no_key.append_turn("sess-off", "user", "Hello")
    store_no_key.summarize_and_archive("sess-off")

    # Even if Pinecone SDK raises an exception, methods degrade cleanly
    broken_index = MagicMock()
    broken_index.search.side_effect = RuntimeError("network down")
    broken_index.upsert_records.side_effect = RuntimeError("network down")
    store_err = HybridMemoryStore(
        app_config.memory, sqlite_path=tmp_path / "err.db", pinecone_index=broken_index
    )
    assert store_err.recall("anything") == []
    store_err.save_fact("Still safe.")


@pytest.mark.asyncio
async def test_two_session_recall_and_resume_in_pipeline(
    app_config: AppConfig, tmp_path: Path
) -> None:
    # Shared in-memory fake Pinecone index across Session 1 and Session 2
    stored_records: list[dict[str, Any]] = []

    class FakePineconeIndex:
        def upsert_records(self, *, namespace: str, records: list[dict[str, Any]]) -> None:
            stored_records.extend(records)

        def search(self, *, namespace: str, inputs: dict[str, str], top_k: int) -> dict[str, Any]:
            hits = [
                {
                    "_score": 0.95,
                    "fields": {"text": rec["text"], "timestamp": rec.get("timestamp", "")},
                }
                for rec in stored_records[:top_k]
            ]
            return {"result": {"hits": hits}}

    db_path = tmp_path / "two_session.db"
    fake_index = FakePineconeIndex()
    store = HybridMemoryStore(
        app_config.memory, sqlite_path=db_path, pinecone_index=fake_index
    )

    # Session 1 saves a fact and closes with summary
    store.save_fact("My dog's name is Taco.")
    store.append_turn("sess-resume", "user", "Can we check my notes?")
    store.append_turn("sess-resume", "assistant", "Sure, checking notes now.")
    store.summarize_and_archive("sess-resume", summary_text="Checked user notes.")

    # Session 2 starts and resumes + recalls memories
    factory = VoicePipelineFactory(
        config=app_config,
        stt_factory=lambda _cfg: PassthroughProcessor(),
        llm_factory=lambda _cfg: PassthroughProcessor(),
        tts_factory=lambda _cfg, _voice: PassthroughProcessor(),
        memory_store=store,
    )

    emitted_events: list[dict[str, Any]] = []

    class FakeWs:
        async def send_text(self, text: str) -> None:
            import json
            emitted_events.append(json.loads(text))

        async def close(self, code: int = 1000) -> None:
            pass

    session2 = VoiceSessionManager(app_config)
    session2.handle_client_event(
        ClientEvent(
            type=ClientEventType.SESSION_START,
            payload={"session_id": "sess-resume"},
        )
    )
    factory.build_task(FakeWs(), session2)  # type: ignore[arg-type]

    messages = factory.active_context.get_messages()  # type: ignore[union-attr]
    system_text = messages[0]["content"]
    assert "Taco" in system_text
    assert any(m["content"] == "Can we check my notes?" for m in messages[1:])

    # Hydrate emits THINKING_STATUS notification for recalled memories
    status_events = await factory.hydrate_session_memory(session2, recall_query="notes")
    assert any(e.type == ServerEventType.THINKING_STATUS for e in status_events)
    assert any("Recalled" in e.payload["summary"] for e in status_events)
