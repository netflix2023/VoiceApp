import logging
import os
import sqlite3
from dataclasses import dataclass
from datetime import datetime, timedelta, timezone
from pathlib import Path
from typing import Any, Protocol
from uuid import uuid4

from config.loader import MemoryConfig

logger = logging.getLogger(__name__)

_DEFAULT_SERVER_ROOT = Path(__file__).resolve().parent.parent


@dataclass(frozen=True)
class MemoryHit:
    """Single semantic memory retrieved from long-term storage."""

    text: str
    score: float
    timestamp: str


class MemoryStore(Protocol):
    """3-tier memory interface for turn persistence, session resume, and semantic recall."""

    def append_turn(
        self, session_id: str, role: str, text: str, truncated: bool = False
    ) -> None: ...

    def get_recent_turns(
        self, session_id: str, limit: int = 10, max_age_minutes: int | None = 15
    ) -> list[dict[str, str]]: ...

    def recall(self, query: str, top_k: int = 5) -> list[MemoryHit]: ...

    def save_fact(
        self, text: str, metadata: dict[str, str] | None = None
    ) -> None: ...

    def summarize_and_archive(
        self, session_id: str, summary_text: str | None = None
    ) -> None: ...


class HybridMemoryStore:
    """Local SQLite session/turn storage paired with Pinecone integrated inference."""

    def __init__(
        self,
        config: MemoryConfig,
        sqlite_path: Path | None = None,
        pinecone_index: Any | None = None,
    ) -> None:
        self.config = config
        raw_path = sqlite_path or Path(config.sqlite_path)
        self.sqlite_path = (
            raw_path if raw_path.is_absolute() else _DEFAULT_SERVER_ROOT / raw_path
        )
        self.sqlite_path.parent.mkdir(parents=True, exist_ok=True)
        self._pinecone_index = pinecone_index
        self._init_schema()

    def _connect(self) -> sqlite3.Connection:
        conn = sqlite3.connect(self.sqlite_path)
        conn.row_factory = sqlite3.Row
        return conn

    def _init_schema(self) -> None:
        with self._connect() as conn:
            conn.executescript(
                """
                CREATE TABLE IF NOT EXISTS sessions (
                    id TEXT PRIMARY KEY,
                    created_at TEXT NOT NULL,
                    updated_at TEXT NOT NULL,
                    summary TEXT
                );
                CREATE TABLE IF NOT EXISTS turns (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    session_id TEXT NOT NULL,
                    role TEXT NOT NULL,
                    text TEXT NOT NULL,
                    truncated INTEGER NOT NULL DEFAULT 0,
                    created_at TEXT NOT NULL,
                    FOREIGN KEY (session_id) REFERENCES sessions(id)
                );
                CREATE INDEX IF NOT EXISTS idx_turns_session_id
                    ON turns (session_id, id);
                """
            )

    def _get_index(self) -> Any | None:
        if self._pinecone_index is not None:
            return self._pinecone_index
        api_key = os.getenv(self.config.api_key_env, "")
        if not api_key:
            return None
        try:
            from pinecone import Pinecone

            pc = Pinecone(api_key=api_key)
            self._pinecone_index = pc.Index(self.config.index_name)
            return self._pinecone_index
        except Exception as exc:
            logger.warning("Pinecone initialization failed (%s); running offline.", exc)
            return None

    def append_turn(
        self, session_id: str, role: str, text: str, truncated: bool = False
    ) -> None:
        """Persist one user or assistant turn to SQLite and touch session updated_at."""
        now = datetime.now(timezone.utc).isoformat()
        with self._connect() as conn:
            conn.execute(
                """
                INSERT INTO sessions (id, created_at, updated_at, summary)
                VALUES (?, ?, ?, NULL)
                ON CONFLICT(id) DO UPDATE SET updated_at = excluded.updated_at
                """,
                (session_id, now, now),
            )
            conn.execute(
                """
                INSERT INTO turns (session_id, role, text, truncated, created_at)
                VALUES (?, ?, ?, ?, ?)
                """,
                (session_id, role, text, int(truncated), now),
            )

    def get_recent_turns(
        self, session_id: str, limit: int = 10, max_age_minutes: int | None = 15
    ) -> list[dict[str, str]]:
        """Reload recent turns for session_id if within max_age_minutes."""
        with self._connect() as conn:
            session_row = conn.execute(
                "SELECT updated_at FROM sessions WHERE id = ?",
                (session_id,),
            ).fetchone()
            if session_row is None:
                return []

            if max_age_minutes is not None:
                updated_at = datetime.fromisoformat(session_row["updated_at"])
                cutoff = datetime.now(timezone.utc) - timedelta(minutes=max_age_minutes)
                if updated_at < cutoff:
                    return []

            rows = conn.execute(
                """
                SELECT role, text FROM (
                    SELECT id, role, text FROM turns
                    WHERE session_id = ?
                    ORDER BY id DESC
                    LIMIT ?
                ) ORDER BY id ASC
                """,
                (session_id, limit),
            ).fetchall()
        return [{"role": str(r["role"]), "content": str(r["text"])} for r in rows]

    def recall(self, query: str, top_k: int = 5) -> list[MemoryHit]:
        """Search Pinecone integrated inference by raw query text."""
        index = self._get_index()
        if index is None or not query.strip():
            return []

        try:
            response = index.search(
                namespace=self.config.namespace,
                inputs={"text": query},
                top_k=top_k,
            )
        except Exception as exc:
            logger.warning("Pinecone recall failed (%s); returning empty hits.", exc)
            return []

        hits = _extract_hits(response)
        results: list[MemoryHit] = []
        for hit in hits:
            fields = _get_field(hit, "fields", {}) or {}
            text = str(_get_field(fields, "text", "")).strip()
            if not text:
                continue
            score = float(_get_field(hit, "_score", 0.0) or 0.0)
            timestamp = str(_get_field(fields, "timestamp", ""))
            results.append(MemoryHit(text=text, score=score, timestamp=timestamp))

        results.sort(key=lambda h: h.score, reverse=True)
        return results[:top_k]

    def save_fact(
        self, text: str, metadata: dict[str, str] | None = None
    ) -> None:
        """Upsert a standalone text fact into Pinecone integrated inference."""
        clean_text = text.strip()
        if not clean_text:
            return
        index = self._get_index()
        if index is None:
            return

        record: dict[str, Any] = {
            "_id": f"fact-{uuid4()}",
            "text": clean_text,
            "timestamp": datetime.now(timezone.utc).isoformat(),
            "kind": "fact",
        }
        if metadata:
            record.update(metadata)

        try:
            index.upsert_records(namespace=self.config.namespace, records=[record])
        except Exception as exc:
            logger.warning("Pinecone save_fact failed (%s).", exc)

    def summarize_and_archive(
        self, session_id: str, summary_text: str | None = None
    ) -> None:
        """Store session summary in SQLite and upsert to Pinecone integrated inference."""
        now = datetime.now(timezone.utc).isoformat()
        with self._connect() as conn:
            turns = conn.execute(
                "SELECT role, text FROM turns WHERE session_id = ? ORDER BY id ASC",
                (session_id,),
            ).fetchall()

            if summary_text is not None:
                final_summary = summary_text.strip()
            else:
                snippets = [
                    f"{row['role']}: {row['text'].strip()}"
                    for row in turns[-6:]
                    if str(row["text"]).strip()
                ]
                if not snippets:
                    return
                final_summary = "Session summary: " + " | ".join(snippets)

            conn.execute(
                """
                INSERT INTO sessions (id, created_at, updated_at, summary)
                VALUES (?, ?, ?, ?)
                ON CONFLICT(id) DO UPDATE SET
                    updated_at = excluded.updated_at,
                    summary = excluded.summary
                """,
                (session_id, now, now, final_summary),
            )

        index = self._get_index()
        if index is None or not final_summary:
            return

        record = {
            "_id": f"session-{session_id}",
            "text": final_summary,
            "timestamp": now,
            "session_id": session_id,
            "kind": "session_summary",
        }
        try:
            index.upsert_records(namespace=self.config.namespace, records=[record])
        except Exception as exc:
            logger.warning("Pinecone archive failed (%s).", exc)


def _get_field(obj: Any, key: str, default: Any = None) -> Any:
    if isinstance(obj, dict):
        return obj.get(key, default)
    return getattr(obj, key, default)


def _extract_hits(response: Any) -> list[Any]:
    result = _get_field(response, "result")
    if result is None:
        return []
    hits = _get_field(result, "hits", [])
    return list(hits) if hits is not None else []
