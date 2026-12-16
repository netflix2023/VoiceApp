import modal
from fastapi import FastAPI
from fastapi.testclient import TestClient

import modal_app


def test_modal_app_defines_expected_app_and_asgi_factory() -> None:
    assert isinstance(modal_app.app, modal.App)
    assert modal_app.app.name == "voiceapp-server"

    asgi = modal_app.web.local()
    assert isinstance(asgi, FastAPI)

    client = TestClient(asgi)
    resp = client.get("/health")
    assert resp.status_code == 200
    assert resp.json()["status"] == "ok"
