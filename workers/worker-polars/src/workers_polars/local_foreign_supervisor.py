# SPDX-License-Identifier: Apache-2.0
"""Local-only HTTP supervisor for a single disposable, confined Polars child per request."""

import argparse
import asyncio
import json
import logging
import os
import re
import secrets
import signal
import socket
from contextlib import suppress
from pathlib import Path
from urllib.parse import urlsplit
from uuid import uuid4

import uvicorn
from fastapi import FastAPI, Request, Response
from starlette.requests import ClientDisconnect

from workers_polars.local_foreign import MAX_FRAME, MAX_REQUEST, validate_request

OWNER_LABEL = "org.tatrman.au.local-foreign"
ARROW = "application/vnd.apache.arrow.stream"
LOGGER = logging.getLogger(__name__)


class ConfinedChild:
    def __init__(self, podman: Path, connection: str | None, image: str, owner: str):
        if not podman.is_absolute() or re.fullmatch(r"sha256:[0-9a-f]{64}", image) is None:
            raise ValueError("absolute launcher and immutable image ID required")
        if re.fullmatch(r"[a-f0-9]{32}", owner) is None:
            raise ValueError("invalid local ownership marker")
        self.podman = str(podman)
        self.connection = connection
        self.cli = [self.podman, "--connection", connection] if connection else [self.podman, "--remote=false"]
        self.image = image
        self.owner = owner

    async def command(
        self, *args, deadline: float, limit: int, payload: bytes = b"", connection_config: bool = False,
    ) -> bytes:
        async def stdout():
            try:
                await process.stdout.readexactly(limit + 1)
            except asyncio.IncompleteReadError as eof:
                return eof.partial
            raise ValueError("worker output limit")

        async def stdin():
            try:
                process.stdin.write(payload)
                await process.stdin.drain()
            finally:
                process.stdin.close()

        if asyncio.get_running_loop().time() >= deadline:
            raise TimeoutError
        ignored = {"CONTAINER_HOST", "CONTAINER_CONNECTION", "CONTAINER_SSHKEY"}
        env = {key: value for key, value in os.environ.items() if key not in ignored and key != "AU_D324_LOOPBACK_TOKEN"}
        command = [self.podman] if connection_config else self.cli
        process = await asyncio.create_subprocess_exec(
            *command, *args, env=env, stdin=asyncio.subprocess.PIPE,
            stdout=asyncio.subprocess.PIPE, stderr=asyncio.subprocess.DEVNULL, start_new_session=True,
        )
        try:
            async with asyncio.timeout_at(deadline), asyncio.TaskGroup() as group:
                read = group.create_task(stdout())
                group.create_task(stdin())
                group.create_task(process.wait())
            if process.returncode:
                raise RuntimeError("local worker command failed")
            return read.result()
        finally:
            if process.returncode is None:
                with suppress(ProcessLookupError):
                    os.killpg(process.pid, signal.SIGKILL)
                async with asyncio.timeout(2):
                    # A paused pipe can keep asyncio waiting for a killed process to finish.
                    while await process.stdout.read(65_536):
                        pass
                    await process.wait()

    async def require_isolation(self, deadline: float):
        if self.connection:
            entries = json.loads(await self.command(
                "system", "connection", "list", "--format", "json",
                deadline=deadline, limit=262_144, connection_config=True,
            ))
            selected = [entry for entry in entries if entry["Name"] == self.connection]
            if len(selected) != 1:
                raise RuntimeError("local worker connection is unavailable")
            uri = urlsplit(selected[0]["URI"])
            local_socket = uri.scheme == "unix" and not uri.netloc and uri.path.startswith("/")
            local_machine = uri.scheme == "ssh" and uri.hostname in {"127.0.0.1", "::1"}
            if not (local_socket or local_machine):
                raise RuntimeError("the worker backend must be local")
        info = json.loads(await self.command("info", "--format", "json", deadline=deadline, limit=262_144))
        host = info["host"]
        security = host["security"]
        if not (host["os"] == "linux" and host["cgroupVersion"] == "v2" and security["rootless"] and security["seccompEnabled"]):
            raise RuntimeError("local runtime requires rootless Linux, seccomp and cgroup v2")
        image = await self.command("image", "inspect", "--format", "{{.Id}}", self.image, deadline=deadline, limit=256)
        if image.decode().strip().removeprefix("sha256:") != self.image.removeprefix("sha256:"):
            raise RuntimeError("local worker image is unavailable")

    async def dispose(self, create: asyncio.Task[bytes], name: str) -> None:
        async def remove() -> None:
            await asyncio.gather(create, return_exceptions=True)
            loop = asyncio.get_running_loop()
            deadline = loop.time() + 5
            for attempt in range(3):
                try:
                    # The exact per-call name makes removal safe to retry after an ambiguous failure.
                    await self.command(
                        "rm", "--force", "--ignore", "--time=0", name,
                        deadline=min(deadline, loop.time() + 2), limit=1024,
                    )
                    return
                except Exception:
                    if attempt == 2 or loop.time() >= deadline:
                        raise
                    await asyncio.sleep(0.1)

        removal = asyncio.create_task(remove())
        cancelled = None
        while not removal.done():
            try:
                # Waiting this way keeps cleanup alive if the caller disconnects during removal.
                await asyncio.wait((removal,))
            except asyncio.CancelledError as error:
                cancelled = error
        try:
            removal.result()
        except (Exception, asyncio.CancelledError):
            LOGGER.error("Could not remove local worker %s", name)
            if cancelled is None:
                raise
        if cancelled is not None:
            raise cancelled

    async def run(self, payload: bytes, deadline: float, *, probe: bool = False) -> bytes:
        await self.require_isolation(deadline)
        loop = asyncio.get_running_loop()
        name = f"au-d324-{uuid4().hex}"
        timeout_seconds = max(1, min(30, int(deadline - loop.time()) + 1))
        # Wait for the create request to finish even if the HTTP caller disconnects during it.
        create = asyncio.create_task(self.command(
            "create", "--interactive", "--name", name, "--label", f"{OWNER_LABEL}={self.owner}",
            "--pull=never", "--read-only", "--read-only-tmpfs=false", "--image-volume=ignore",
            "--tmpfs=/run/secrets:ro,noexec,nosuid,nodev,size=64k", "--network=none", "--http-proxy=false",
            "--unsetenv-all", "--user=65532:65532", "--env=POLARS_MAX_THREADS=1", "--env=OMP_NUM_THREADS=1",
            "--pid=private", "--ipc=private", "--cap-drop=ALL", "--security-opt=no-new-privileges",
            "--cgroupns=private", "--memory=256m", "--memory-swap=256m", "--cpus=1", "--pids-limit=32",
            "--ulimit=nofile=64:64", "--ulimit=core=0:0", "--log-driver=none", "--stop-timeout=0",
            f"--timeout={timeout_seconds}", self.image, *(["--probe"] if probe else []),
            deadline=loop.time() + 5, limit=1024,
        ))
        try:
            async with asyncio.timeout_at(deadline):
                await asyncio.shield(create)
            result = await self.command(
                "start", "--attach", "--interactive", name, deadline=deadline, limit=MAX_FRAME, payload=payload,
            )
        except BaseException:
            with suppress(Exception, asyncio.CancelledError):
                await self.dispose(create, name)
            raise
        await self.dispose(create, name)
        return result


async def wait_disconnect(request: Request):
    while (await request.receive())["type"] != "http.disconnect":
        pass


def app_for(child: ConfinedChild, token: str) -> FastAPI:
    app = FastAPI(docs_url=None, redoc_url=None, openapi_url=None)
    slot = asyncio.Lock()

    @app.post("/v1/foreign-dry/evaluate")
    async def evaluate(request: Request):
        offered = request.headers.get("authorization", "").encode("latin-1")
        if not secrets.compare_digest(offered, f"Bearer {token}".encode()):
            return Response(status_code=403)
        if request.headers.get("content-type") != "application/json":
            return Response(status_code=415)
        if slot.locked():
            return Response(status_code=503)
        async with slot:
            started = asyncio.get_running_loop().time()
            try:
                payload = bytearray()
                async with asyncio.timeout(3):
                    async for chunk in request.stream():
                        if len(chunk) > MAX_REQUEST - len(payload):
                            return Response(status_code=413)
                        payload.extend(chunk)
                envelope = json.loads(payload)
                validate_request(envelope)
            except ClientDisconnect:
                return Response(status_code=408)
            except TimeoutError:
                return Response(status_code=504)
            except (TypeError, ValueError, AttributeError, KeyError):
                return Response(status_code=400)

            deadline = started + envelope["budgetMillis"] / 1000
            work = asyncio.create_task(child.run(bytes(payload), deadline))
            disconnected = asyncio.create_task(wait_disconnect(request))
            try:
                done, _ = await asyncio.wait((work, disconnected), return_when=asyncio.FIRST_COMPLETED)
                if disconnected in done:
                    return Response(status_code=408)
                return Response(work.result(), media_type=ARROW)
            except TimeoutError:
                return Response(status_code=504)
            except Exception:
                return Response(status_code=422)
            finally:
                if not work.done():
                    work.cancel()
                disconnected.cancel()
                await asyncio.gather(work, disconnected, return_exceptions=True)

    return app


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--podman", type=Path, required=True)
    parser.add_argument("--connection")
    parser.add_argument("--image", required=True)
    parser.add_argument("--owner", required=True)
    parser.add_argument("--probe", action="store_true")
    args = parser.parse_args()
    child = ConfinedChild(args.podman, args.connection, args.image, args.owner)
    if args.probe:
        async def probe():
            return await child.run(b"", asyncio.get_running_loop().time() + 15, probe=True)
        if asyncio.run(probe()) != b"confined\n":
            raise RuntimeError("local confinement probe failed")
        print("confined", flush=True)
        return

    token = os.environ.get("AU_D324_LOOPBACK_TOKEN", "")
    if re.fullmatch(r"[A-Za-z0-9_-]{32,128}", token) is None:
        raise ValueError("local loopback token required")
    with socket.socket() as listener:
        listener.bind(("127.0.0.1", 0))
        listener.listen()
        print(listener.getsockname()[1], flush=True)
        uvicorn.Server(uvicorn.Config(
            app_for(child, token), access_log=False, log_level="warning",
            lifespan="off", proxy_headers=False, timeout_graceful_shutdown=12,
        )).run(sockets=[listener])


if __name__ == "__main__":
    main()
