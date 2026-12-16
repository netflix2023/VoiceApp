import json
import logging
import os
from collections.abc import Callable
from dataclasses import dataclass
from datetime import datetime, timedelta, timezone
from typing import Any, Protocol

from config.loader import MemoryConfig

logger = logging.getLogger(__name__)

ConnectFn = Callable[[str], Any]
EmbedFn = Callable[[str], list[float] | None]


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


class NeonMemoryStore:
    """Neon PostgreSQL + pgvector memory store for turns, sessions, and semantic recall."""

    def __init__(
        self,
        config: MemoryConfig,
        database_url: str | None = None,
        connect_fn: ConnectFn | None = None,
        embed_fn: EmbedFn | None = None,
    ) -> None:
        self.config = config
        self._database_url = database_url
        self._connect_fn = connect_fn or self._default_connect
        self._embed_fn = embed_fn or self._default_embed
        self._schema_initialized = False

        if self._resolve_database_url():
            self._ensure_schema()

    def _resolve_database_url(self) -> str:
        return self._database_url or os.getenv(self.config.database_url_env, "")

    @staticmethod
    def _default_connect(url: str) -> Any:
        import psycopg

        return psycopg.connect(url)

    def _get_connection(self) -> Any | None:
        url = self._resolve_database_url()
        if not url:
            return None
        try:
            conn = self._connect_fn(url)
            if not self._schema_initialized:
                self._init_schema(conn)
            return conn
        except Exception as exc:
            logger.warning("Neon connection failed (%s); running offline.", exc)
            return None

    def _ensure_schema(self) -> None:
        url = self._resolve_database_url()
        if not url:
            return
        try:
            with self._connect_fn(url) as conn:
                self._init_schema(conn)
        except Exception as exc:
            logger.warning("Neon schema initialization failed (%s); running offline.", exc)

    def _init_schema(self, conn: Any) -> None:
        dims = self.config.embedding_dimensions
        with conn.cursor() as cur:
            cur.execute("CREATE EXTENSION IF NOT EXISTS vector")
            cur.execute(
                """
                CREATE TABLE IF NOT EXISTS sessions (
                    id TEXT PRIMARY KEY,
                    created_at TIMESTAMPTZ NOT NULL,
                    updated_at TIMESTAMPTZ NOT NULL,
                    summary TEXT
                )
                """
            )
            cur.execute(
                """
                CREATE TABLE IF NOT EXISTS turns (
                    id BIGSERIAL PRIMARY KEY,
                    session_id TEXT NOT NULL REFERENCES sessions(id),
                    role TEXT NOT NULL,
                    text TEXT NOT NULL,
                    truncated BOOLEAN NOT NULL DEFAULT FALSE,
                    created_at TIMESTAMPTZ NOT NULL
                )
                """
            )
            cur.execute(
                f"""
                CREATE TABLE IF NOT EXISTS memories (
                    id BIGSERIAL PRIMARY KEY,
                    session_id TEXT,
                    text TEXT NOT NULL,
                    metadata JSONB NOT NULL DEFAULT '{{}}'::jsonb,
                    embedding vector({dims}),
                    created_at TIMESTAMPTZ NOT NULL
                )
                """
            )
        conn.commit()
        self._schema_initialized = True

    def _default_embed(self, text: str) -> list[float] | None:
        api_key = os.getenv(self.config.embedding_api_key_env, "")
        if not api_key or not text.strip():
            return None
        try:
            from openai import OpenAI

            client = OpenAI(api_key=api_key, base_url=self.config.embedding_base_url)
            resp = client.embeddings.create(
                model=self.config.embedding_model,
                input=text,
                dimensions=self.config.embedding_dimensions,
            )
            return list(resp.data[0].embedding)
        except Exception as exc:
            logger.warning("Embedding generation failed (%s); skipping vector write/search.", exc)
            return None

    def append_turn(
        self, session_id: str, role: str, text: str, truncated: bool = False
    ) -> None:
        """Persist one user or assistant turn to Neon turns and touch session updated_at."""
        conn = self._get_connection()
        if conn is None:
            return
        now = datetime.now(timezone.utc)
        try:
            with conn:
                with conn.cursor() as cur:
                    cur.execute(
                        """
                        INSERT INTO sessions (id, created_at, updated_at, summary)
                        VALUES (%s, %s, %s, NULL)
                        ON CONFLICT (id) DO UPDATE SET updated_at = EXCLUDED.updated_at
                        """,
                        (session_id, now, now),
                    )
                    cur.execute(
                        """
                        INSERT INTO turns (session_id, role, text, truncated, created_at)
                        VALUES (%s, %s, %s, %s, %s)
                        """,
                        (session_id, role, text, truncated, now),
                    )
                conn.commit()
        except Exception as exc:
            logger.warning("Neon append_turn failed (%s).", exc)

    def get_recent_turns(
        self, session_id: str, limit: int = 10, max_age_minutes: int | None = 15
    ) -> list[dict[str, str]]:
        """Reload recent turns for session_id if updated within max_age_minutes."""
        conn = self._get_connection()
        if conn is None:
            return []
        try:
            with conn:
                with conn.cursor() as cur:
                    cur.execute(
                        "SELECT updated_at FROM sessions WHERE id = %s",
                        (session_id,),
                    )
                    row = cur.fetchone()
                    if row is None:
                        return []

                    if max_age_minutes is not None:
                        updated_at = _coerce_utc(row[0])
                        cutoff = datetime.now(timezone.utc) - timedelta(
                            minutes=max_age_minutes
                        )
                        if updated_at < cutoff:
                            return []

                    cur.execute(
                        """
                        SELECT role, text FROM (
                            SELECT id, role, text FROM turns
                            WHERE session_id = %s
                            ORDER BY id DESC
                            LIMIT %s
                        ) AS recent
                        ORDER BY id ASC
                        """,
                        (session_id, limit),
                    )
                    rows = cur.fetchall()
            return [{"role": str(r[0]), "content": str(r[1])} for r in rows]
        except Exception as exc:
            logger.warning("Neon get_recent_turns failed (%s).", exc)
            return []

    def recall(self, query: str, top_k: int = 5) -> list[MemoryHit]:
        """Semantic pgvector cosine similarity search over Neon memories."""
        if not query.strip():
            return []
        conn = self._get_connection()
        if conn is None:
            return []
        vector = self._embed_fn(query)
        if vector is None:
            return []
        vec_literal = _format_vector(vector)
        try:
            with conn:
                with conn.cursor() as cur:
                    cur.execute(
                        """
                        SELECT text,
                               1.0 - (embedding <=> %s::vector) AS score,
                               created_at
                        FROM memories
                        WHERE embedding IS NOT NULL
                        ORDER BY embedding <=> %s::vector ASC
                        LIMIT %s
                        """,
                        (vec_literal, vec_literal, top_k),
                    )
                    rows = cur.fetchall()
            hits = [
                MemoryHit(
                    text=str(r[0]),
                    score=float(r[1] or 0.0),
                    timestamp=str(r[2]),
                )
                for r in rows
                if str(r[0]).strip()
            ]
            hits.sort(key=lambda h: h.score, reverse=True)
            return hits[:top_k]
        except Exception as exc:
            logger.warning("Neon recall failed (%s); returning empty hits.", exc)
            return []

    def save_fact(
        self, text: str, metadata: dict[str, str] | None = None
    ) -> None:
        """Store an explicit text fact + embedding in Neon memories."""
        clean_text = text.strip()
        if not clean_text:
            return
        self._insert_memory(
            session_id=None,
            text=clean_text,
            metadata={"kind": "fact", **(metadata or {})},
        )

    def summarize_and_archive(
        self, session_id: str, summary_text: str | None = None
    ) -> None:
        """Update sessions.summary and write a semantic memory entry on session close."""
        conn = self._get_connection()
        if conn is None:
            return
        now = datetime.now(timezone.utc)
        try:
            with conn:
                with conn.cursor() as cur:
                    cur.execute(
                        "SELECT role, text FROM turns WHERE session_id = %s ORDER BY id ASC",
                        (session_id,),
                    )
                    turns = cur.fetchall()

                    if summary_text is not None:
                        final_summary = summary_text.strip()
                    else:
                        snippets = [
                            f"{r[0]}: {str(r[1]).strip()}"
                            for r in turns[-6:]
                            if str(r[1]).strip()
                        ]
                        if not snippets:
                            return
                        final_summary = "Session summary: " + " | ".join(snippets)

                    cur.execute(
                        """
                        INSERT INTO sessions (id, created_at, updated_at, summary)
                        VALUES (%s, %s, %s, %s)
                        ON CONFLICT (id) DO UPDATE SET
                            updated_at = EXCLUDED.updated_at,
                            summary = EXCLUDED.summary
                        """,
                        (session_id, now, now, final_summary),
                    )
                conn.commit()
        except Exception as exc:
            logger.warning("Neon summarize_and_archive failed (%s).", exc)
            return

        if final_summary:
            self._insert_memory(
                session_id=session_id,
                text=final_summary,
                metadata={"kind": "session_summary", "session_id": session_id},
            )

    def _insert_memory(
        self,
        session_id: str | None,
        text: str,
        metadata: dict[str, str],
    ) -> None:
        conn = self._get_connection()
        if conn is None:
            return
        vector = self._embed_fn(text)
        vec_literal = _format_vector(vector) if vector is not None else None
        now = datetime.now(timezone.utc)
        try:
            with conn:
                with conn.cursor() as cur:
                    cur.execute(
                        """
                        INSERT INTO memories (session_id, text, metadata, embedding, created_at)
                        VALUES (%s, %s, %s::jsonb, %s::vector, %s)
                        """,
                        (
                            session_id,
                            text,
                            json.dumps(metadata),
                            vec_literal,
                            now,
                        ),
                    )
                conn.commit()
        except Exception as exc:
            logger.warning("Neon _insert_memory failed (%s).", exc)


def _format_vector(vec: list[float]) -> str:
    return "[" + ",".join(f"{v:.8f}" for v in vec) + "]"


def _coerce_utc(value: Any) -> datetime:
    dt = datetime.fromisoformat(value) if isinstance(value, str) else value
    if dt.tzinfo is None:
        return dt.replace(tzinfo=timezone.utc)
    return dt.astimezone(timezone.utc)
