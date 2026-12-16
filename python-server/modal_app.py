from pathlib import Path
from typing import TYPE_CHECKING

import modal

if TYPE_CHECKING:
    from fastapi import FastAPI

ROOT_DIR = Path(__file__).resolve().parent

app = modal.App("voiceapp-server")

image = (
    modal.Image.debian_slim(python_version="3.12")
    .pip_install(
        "fastapi>=0.115.0",
        "uvicorn[standard]>=0.32.0",
        "pydantic>=2.9.0",
        "pyyaml>=6.0.2",
        "python-dotenv>=1.0.1",
        "pipecat-ai[deepgram,openai,silero,rnnoise]>=0.0.50",
        "psycopg[binary]>=3.2.0",
        "pgvector>=0.3.6",
        "openai>=1.50.0",
    )
    .env({"PYTHONPATH": "/root"})
    .add_local_dir(
        ROOT_DIR / "config",
        remote_path="/root/config",
        ignore=["__pycache__", "*.pyc"],
    )
    .add_local_dir(
        ROOT_DIR / "voice",
        remote_path="/root/voice",
        ignore=["__pycache__", "*.pyc"],
    )
    .add_local_dir(
        ROOT_DIR / "agent",
        remote_path="/root/agent",
        ignore=["__pycache__", "*.pyc"],
    )
)


@app.function(
    image=image,
    secrets=[modal.Secret.from_name("voiceapp-secrets")],
    scaledown_window=120,
    timeout=3600,
    enable_memory_snapshot=True,
)
@modal.concurrent(max_inputs=10)
@modal.asgi_app()
def web() -> "FastAPI":
    from voice.server import create_app

    return create_app()

