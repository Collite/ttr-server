# SPDX-License-Identifier: Apache-2.0
"""However a backend fails, the caller sees one kind of failure.

A status other than 200 always became a `BackendError`. An answer that broke off,
or a 200 that was not a JSON object, raised httpx's or the JSON parser's own
exception instead. The nlp front turns a `BackendError` into `UNAVAILABLE` with the
engine's name and reason; anything else left `BatchLemmatize` as `UNKNOWN`.

The server here is a real socket: only a socket can break an answer off.
"""

from __future__ import annotations

import socket
import threading
from contextlib import contextmanager

import pytest

from ttrnlp.client import backends
from ttrnlp.client.backends import (
    BackendClient,
    BackendError,
    BackendSpec,
    NlpOp,
    analyze_morphodita,
    analyze_uniform_json,
    batch_lemmatize_morphodita,
)

TEXT = "tajemstvi"
_OK = "HTTP/1.1 200 OK\r\n"
BROKEN = "the answer broke off or is not valid HTTP"


def _answer(body: bytes, headers: str = "") -> bytes:
    return f"{_OK}{headers}Content-Length: {len(body)}\r\n\r\n".encode() + body


#: What the backend sends, what the reason says about it, and how often it is asked
#: with two retries allowed: a complete answer is not asked for again.
FAILURES = {
    "status": (b"HTTP/1.1 500 Oops\r\nContent-Length: 0\r\n\r\n", "HTTP 500", 3),
    "cut off": (
        f'{_OK}Content-Length: 500\r\n\r\n{{"result": "{TEXT}'.encode(),
        BROKEN,
        3,
    ),
    "no answer": (b"", BROKEN, 3),
    "not HTTP": (f"{TEXT}\r\n\r\n".encode(), BROKEN, 3),
    "wrong encoding": (
        _answer(TEXT.encode(), "Content-Encoding: gzip\r\n"),
        BROKEN,
        3,
    ),
    "not JSON": (_answer(f"<html>{TEXT}</html>".encode()), "not with JSON", 1),
    "not UTF-8": (_answer(b'{"result": "\xff\xfe\xfa"}'), "not with JSON", 1),
    "not an object": (_answer(f'["{TEXT}"]'.encode()), "not a JSON object", 1),
}


@contextmanager
def _backend(answer: bytes):
    """Reads each request to its end, sends `answer`, closes. Yields (url, calls)."""
    calls: list[int] = []

    def serve() -> None:
        while True:
            try:
                peer, _ = server.accept()
            except OSError:
                return
            with peer, peer.makefile("rb") as request:
                length = 0
                while (line := request.readline()).strip():
                    if line.lower().startswith(b"content-length:"):
                        length = int(line.split(b":")[1])
                request.read(length)
                calls.append(1)
                peer.sendall(answer)

    with socket.create_server(("127.0.0.1", 0)) as server:
        threading.Thread(target=serve, daemon=True).start()
        yield f"http://127.0.0.1:{server.getsockname()[1]}", calls


@pytest.fixture(autouse=True)
def _no_backoff(monkeypatch):
    monkeypatch.setattr(backends.time, "sleep", lambda _s: None)


def _client(url: str) -> BackendClient:
    spec = BackendSpec(url=url, model="m", timeout_seconds=5, max_retries=2)
    return BackendClient(spec, name="engine")


@pytest.mark.parametrize("failure", FAILURES)
def test_a_batch_fails_as_a_backend_error(failure):
    answer, says, asked = FAILURES[failure]
    with _backend(answer) as (url, calls):
        with pytest.raises(BackendError) as failed:
            batch_lemmatize_morphodita(_client(url), [TEXT])
    assert says in str(failed.value)
    assert str(failed.value).startswith("engine ")
    assert TEXT not in str(failed.value)
    assert len(calls) == asked


@pytest.mark.parametrize("failure", FAILURES)
@pytest.mark.parametrize("call", ["morphodita", "uniform JSON"])
def test_an_analysis_says_why_and_logs_no_text(failure, call, caplog):
    answer, says, _asked = FAILURES[failure]
    with _backend(answer) as (url, _calls):
        if call == "morphodita":
            result = analyze_morphodita(_client(url), TEXT)
        else:
            result = analyze_uniform_json(_client(url), TEXT, "cs", {NlpOp.LEMMATIZE})
    assert says in result.error
    assert not result.tokens
    assert TEXT not in result.error + caplog.text
