# SPDX-License-Identifier: Apache-2.0

import asyncio
import base64
import hashlib
from pathlib import Path

import pytest
from fastapi.testclient import TestClient

from workers_polars.local_foreign import MAX_REQUEST
from workers_polars.local_foreign_supervisor import ARROW, OWNER_LABEL, ConfinedChild, app_for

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


@pytest.mark.parametrize("outcome", ["completed", "deadline", "disconnect"])
@pytest.mark.parametrize("removal_failures", [0, 1, 3])
async def test_worker_removal_preserves_execution_outcome(monkeypatch, outcome, removal_failures):
    owner = "0" * 32
    worker = ConfinedChild(Path("/local/podman"), None, "sha256:" + "0" * 64, owner)
    running = asyncio.Event()
    removing = asyncio.Event()
    resume_removal = asyncio.Event()
    inventory = {"unrelated-worker"}
    removal_attempts = []
    owned_name = None

    async def command(*args, **_):
        nonlocal owned_name
        match args[0]:
            case "info":
                return b'{"host":{"os":"linux","cgroupVersion":"v2","security":{"rootless":true,"seccompEnabled":true}}}'
            case "image":
                return worker.image.encode()
            case "create":
                assert args[args.index("--label") + 1] == f"{OWNER_LABEL}={owner}"
                owned_name = args[args.index("--name") + 1]
                inventory.add(owned_name)
                return b"fixture-child"
            case "start":
                assert args[-1] == owned_name
                running.set()
                if outcome == "deadline":
                    raise TimeoutError("fixture deadline")
                if outcome == "disconnect":
                    await asyncio.Event().wait()
                return b"fixture-ipc"
            case "rm":
                assert args == ("rm", "--force", "--ignore", "--time=0", owned_name)
                removal_attempts.append(args[-1])
                if outcome == "disconnect" and len(removal_attempts) == 1:
                    removing.set()
                    await resume_removal.wait()
                if len(removal_attempts) <= removal_failures:
                    raise RuntimeError("fixture removal failure")
                inventory.remove(owned_name)
                return b""
            case _:
                pytest.fail(f"unexpected worker command {args[0]}")

    monkeypatch.setattr(worker, "command", command)
    async with asyncio.timeout(2):
        execution = asyncio.create_task(worker.run(b"fixture", asyncio.get_running_loop().time() + 1))
        if outcome == "disconnect":
            await running.wait()
            execution.cancel("fixture disconnect")
            await removing.wait()
            execution.cancel("cancellation during removal")
            resume_removal.set()
            with pytest.raises(asyncio.CancelledError, match="fixture disconnect"):
                await execution
        elif outcome == "deadline":
            with pytest.raises(TimeoutError, match="fixture deadline"):
                await execution
        elif removal_failures == 3:
            with pytest.raises(RuntimeError, match="fixture removal failure"):
                await execution
        else:
            assert await execution == b"fixture-ipc"

    assert removal_attempts == [owned_name] * min(removal_failures + 1, 3)
    assert inventory == ({"unrelated-worker", owned_name} if removal_failures == 3 else {"unrelated-worker"})
