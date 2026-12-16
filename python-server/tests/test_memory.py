from datetime import datetime, timedelta, timezone
from pathlib import Path
from typing import Any
from unittest.mock import MagicMock

import pytest
from pipecat.frames.frames import Frame
from pipecat.processors.frame_processor import FrameDirection, FrameProcessor

from agent.memory import MemoryHit, NeonMemoryStore
from config.loader import AppConfig, load_config
from voice.pipeline import VoicePipelineFactory
from voice.protocol import ClientEvent, ClientEventType, ServerEventType
from voice.session import VoiceSessionManager

CONFIG_PATH = Path(__file__).resolve().parent.parent / "config" / "models.yaml"


class PassthroughProcessor(FrameProcessor):
    async def process_frame(self, frame: Frame, direction: FrameDirection) -> None:
        await super().process_frame(frame, direction)
        await self.push_frame(frame, direction)


class FakeCursor:
    def __init__(self, db: dict[str, Any]) -> None:
        self.db = db
        self.rows: list[Any] = []

    def execute(self, sql: str, params: tuple[Any, ...] = ()) -> None:
        self.db["queries"].append((sql, params))
        norm = " ".join(sql.split()).lower()

        if norm.startswith("insert into sessions"):
            if "values (%s, %s, %s, null)" in norm:
                sid, created_at, updated_at = params
                existing = self.db["sessions"].get(sid)
                if existing is None:
                    self.db["sessions"][sid] = {
                        "id": sid,
                        "created_at": created_at,
                        "updated_at": updated_at,
                        "summary": None,
                    }
                else:
                    existing["updated_at"] = updated_at
            else:
                sid, created_at, updated_at, summary = params
                self.db["sessions"][sid] = {
                    "id": sid,
                    "created_at": created_at,
                    "updated_at": updated_at,
                    "summary": summary,
                }
        elif norm.startswith("insert into turns"):
            sid, role, text, truncated, created_at = params
            self.db["turns"].append(
                {
                    "id": len(self.db["turns"]) + 1,
                    "session_id": sid,
                    "role": role,
                    "text": text,
                    "truncated": truncated,
                    "created_at": created_at,
                }
            )
        elif norm.startswith("select updated_at from sessions"):
            sid = params[0]
            sess = self.db["sessions"].get(sid)
            self.rows = [(sess["updated_at"],)] if sess else []
        elif "from turns where session_id = ?" in norm or "from ( select id, role, text from turns" in norm:
            sid = params[0]
            limit = params[1]
            matching = [t for t in self.db["turns"] if t["session_id"] == sid]
            self.rows = [(t["role"], t["text"]) for t in matching[-limit:]]
        elif norm.startswith("select role, text from turns"):
            sid = params[0]
            matching = [t for t in self.db["turns"] if t["session_id"] == sid]
            self.rows = [(t["role"], t["text"]) for t in matching]
        elif norm.startswith("insert into memories"):
            sid, text, meta_json, emb, created_at = params
            self.db["memories"].append(
                {
                    "session_id": sid,
                    "text": text,
                    "metadata": meta_json,
                    "embedding": emb,
                    "created_at": created_at,
                }
            )
        elif "from memories" in norm:
            top_k = params[-1]
            self.rows = [
                (m["text"], 0.94, str(m["created_at"]))
                for m in self.db["memories"][:top_k]
            ]

    def fetchone(self) -> Any:
        return self.rows[0] if self.rows else None

    def fetchall(self) -> list[Any]:
        return list(self.rows)

    def __enter__(self) -> "FakeCursor":
        return self

    def __exit__(self, *args: Any) -> None:
        pass


class FakeConnection:
    def __init__(self, db: dict[str, Any]) -> None:
        self.db = db

    def cursor(self) -> FakeCursor:
        return FakeCursor(self.db)

    def commit(self) -> None:
        pass

    def __enter__(self) -> "FakeConnection":
        return self

    def __exit__(self, *args: Any) -> None:
        pass


def make_fake_db() -> dict[str, Any]:
    return {"sessions": {}, "turns": [], "memories": [], "queries": []}


@pytest.fixture
def app_config() -> AppConfig:
    return load_config(CONFIG_PATH)


def test_neon_turns_and_15min_resume_window(app_config: AppConfig) -> None:
    db = make_fake_db()
    store = NeonMemoryStore(
        app_config.memory,
        database_url="postgresql://fake",
        connect_fn=lambda _url: FakeConnection(db),
        embed_fn=lambda _text: [0.01] * 1536,
    )

    assert any(
        "create extension if not exists vector" in " ".join(q[0].split()).lower()
        for q in db["queries"]
    )

    store.append_turn("sess-1", "user", "What is my coffee order?")
    store.append_turn("sess-1", "assistant", "Black oat latte.", truncated=True)

    recent = store.get_recent_turns("sess-1", limit=10, max_age_minutes=15)
    assert len(recent) == 2
    assert recent[0] == {"role": "user", "content": "What is my coffee order?"}
    assert db["turns"][1]["truncated"] is True

    # Expire session -> returns empty
    db["sessions"]["sess-1"]["updated_at"] = datetime.now(timezone.utc) - timedelta(
        minutes=20
    )
    assert store.get_recent_turns("sess-1", limit=10, max_age_minutes=15) == []


def test_neon_save_fact_recall_and_archive(app_config: AppConfig) -> None:
    db = make_fake_db()
    store = NeonMemoryStore(
        app_config.memory,
        database_url="postgresql://fake",
        connect_fn=lambda _url: FakeConnection(db),
        embed_fn=lambda _text: [0.02] * 1536,
    )

    store.save_fact("User prefers Deepgram Thalia voice.", metadata={"source": "explicit"})
    assert len(db["memories"]) == 1
    assert db["memories"][0]["text"] == "User prefers Deepgram Thalia voice."

    hits = store.recall("voice preference", top_k=3)
    assert len(hits) == 1
    assert isinstance(hits[0], MemoryHit)
    assert "Thalia" in hits[0].text
    assert hits[0].score == 0.94

    # Extractive summary archive when summary_text is None
    store.append_turn("sess-2", "user", "Remind me to buy filters.")
    store.append_turn("sess-2", "assistant", "Got it, buy filters.")
    store.summarize_and_archive("sess-2")

    assert db["sessions"]["sess-2"]["summary"] is not None
    assert "buy filters" in db["sessions"]["sess-2"]["summary"]
    assert len(db["memories"]) == 2


def test_neon_offline_graceful_fallback(
    app_config: AppConfig, monkeypatch: pytest.MonkeyPatch
) -> None:
    monkeypatch.delenv(app_config.memory.database_url_env, raising=False)
    monkeypatch.delenv(app_config.memory.embedding_api_key_env, raising=False)

    store_no_db = NeonMemoryStore(app_config.memory)
    assert store_no_db.recall("anything") == []
    assert store_no_db.get_recent_turns("sess-none") == []
    store_no_db.append_turn("sess-off", "user", "Hello")
    store_no_db.save_fact("Should not crash offline.")
    store_no_db.summarize_and_archive("sess-off")

    broken_conn = MagicMock(side_effect=RuntimeError("db unreachable"))
    store_err = NeonMemoryStore(
        app_config.memory,
        database_url="postgresql://fake",
        connect_fn=broken_conn,
        embed_fn=lambda _text: [0.0] * 1536,
    )
    assert store_err.recall("anything") == []
    store_err.save_fact("Safe fallback.")


@pytest.mark.asyncio
async def test_two_session_recall_and_resume_in_pipeline(app_config: AppConfig) -> None:
    db = make_fake_db()
    store = NeonMemoryStore(
        app_config.memory,
        database_url="postgresql://fake",
        connect_fn=lambda _url: FakeConnection(db),
        embed_fn=lambda _text: [0.03] * 1536,
    )

    store.save_fact("My dog's name is Taco.")
    store.append_turn("sess-resume", "user", "Can we check my notes?")
    store.append_turn("sess-resume", "assistant", "Sure, checking notes now.")
    store.summarize_and_archive("sess-resume", summary_text="Checked user notes.")

    factory = VoicePipelineFactory(
        config=app_config,
        stt_factory=lambda _cfg: PassthroughProcessor(),
        llm_factory=lambda _cfg: PassthroughProcessor(),
        tts_factory=lambda _cfg, _voice: PassthroughProcessor(),
        memory_store=store,
    )

    class FakeWs:
        async def send_text(self, text: str) -> None:
            pass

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

    status_events = await factory.hydrate_session_memory(session2, recall_query="notes")
    assert any(e.type == ServerEventType.THINKING_STATUS for e in status_events)
    assert any("Recalled" in e.payload["summary"] for e in status_events)
