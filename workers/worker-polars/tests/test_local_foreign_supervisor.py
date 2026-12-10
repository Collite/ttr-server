# SPDX-License-Identifier: Apache-2.0

import base64
import hashlib
from pathlib import Path

import pytest
from fastapi.testclient import TestClient

from workers_polars.local_foreign import MAX_REQUEST
from workers_polars.local_foreign_supervisor import ARROW, ConfinedChild, app_for

TOKEN = "fixture-only-authority-token"
ENDPOINT = "/v1/foreign-dry/evaluate"
AUTH = {"Authorization": f"Bearer {TOKEN}"}


class RecordingChild:
    def __init__(self):
        self.payloads = []

    async def run(self, payload, _deadline):
        self.payloads.append(payload)
        return b"fixture-ipc"


def request():
    body = "# invented fixture sent to a fake child"
    keys = ["id"]
    fields = [{"name": "id", "type": "integer", "physical": "int64", "required": True, "nullable": False}]
    return {
        "version": 1,
        "inputName": "input",
        "outputName": "output",
        "body": body,
        "bodyHash": "sha256:" + hashlib.sha256(body.encode()).hexdigest(),
        "inputFields": fields,
        "outputFields": fields,
        "keys": keys,
        "input": base64.b64encode(b"fixture-ipc").decode(),
        "budgetMillis": 1_000,
    }


@pytest.mark.parametrize(
    ("updates", "headers", "status"),
    [
        ({}, {}, 403),
        ({"body": "# different bytes"}, AUTH, 400),
        ({"budgetMillis": 0}, AUTH, 400),
        ({"keys": ["other"]}, AUTH, 400),
        ({"input": "not-base64"}, AUTH, 400),
    ],
)
def test_invalid_calls_do_not_reach_child(updates, headers, status):
    child = RecordingChild()
    with TestClient(app_for(child, TOKEN)) as client:
        response = client.post(ENDPOINT, json=request() | updates, headers=headers)
    assert response.status_code == status
    assert not child.payloads


def test_body_limit_applies_before_child():
    child = RecordingChild()
    with TestClient(app_for(child, TOKEN)) as client:
        response = client.post(
            ENDPOINT,
            content=b"x" * (MAX_REQUEST + 1),
            headers=AUTH | {"Content-Type": "application/json"},
        )
    assert response.status_code == 413
    assert not child.payloads


def test_admitted_call_returns_only_arrow():
    child = RecordingChild()
    with TestClient(app_for(child, TOKEN)) as client:
        response = client.post(ENDPOINT, json=request(), headers=AUTH)
    assert response.status_code == 200
    assert response.headers["content-type"] == ARROW
    assert response.content == b"fixture-ipc"
    assert len(child.payloads) == 1


async def test_remote_runtime_refused_before_contacting_backend(monkeypatch):
    worker = ConfinedChild(Path("/local/podman"), "other", "sha256:" + "0" * 64, "0" * 32)

    async def connection_inventory(*args, connection_config, **_):
        assert connection_config
        assert args == ("system", "connection", "list", "--format", "json")
        return b'[{"Name":"other","URI":"ssh://worker@elsewhere.invalid/run/podman.sock"}]'

    monkeypatch.setattr(worker, "command", connection_inventory)
    with pytest.raises(RuntimeError, match="backend must be local"):
        await worker.require_isolation(10)
