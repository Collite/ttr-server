# SPDX-License-Identifier: Apache-2.0
"""Shared infrastructure failure classification; diagnostics never include bodies."""

import logging
import re
from uuid import uuid4

import httpx
import jsonschema
import psycopg
import pydantic

from docproc.sdk.store import PaginationLoop, StoreError

log = logging.getLogger(__name__)

# The worker's own codes, `family/what-is-wrong`, alone or followed by a colon and words of its own on the same line.
_OWN_CODE = re.compile(
    r"(chunk|classify|consolidate|date|diff|import|kind|lemmatize|link|manifest|nlp|predicate|record|record-etl"
    r"|registry|rule|store)/[a-z0-9-]+(: [^\n]*| at \d+)?"
)

_LOGGED_WORDS = 1_000


def transient(exc: Exception) -> bool:
    """A failure a redelivery may not meet again: transport, the database, a store 401/429/5xx. Not the client's own
    `PaginationLoop`: its 502 is a label, and the loop is deterministic (review-244 R3)."""
    if isinstance(exc, PaginationLoop):
        return False
    return (
        isinstance(exc, httpx.TransportError | psycopg.OperationalError)
        or isinstance(exc, StoreError)
        and (exc.status >= 500 or exc.status in (401, 429))
    )


def own_code(exc: Exception) -> bool:
    """A refusal raised by the worker itself, known by its code."""
    return isinstance(exc, ValueError | RuntimeError) and _OWN_CODE.fullmatch(str(exc)) is not None


def answered(exc: Exception) -> bool:
    """An answer of docwh-store or docwh-pipeline itself: a proxy's page or a wrong address has no code."""
    return isinstance(exc, StoreError) and exc.status != 0 and exc.code != ""


def told(exc: Exception, run_id: str) -> str:
    """What a run keeps of `exc`: a refusal of our own and an answer docwh-store really gave keep their words. The words
    of any other exception go to the log, and the run keeps the class, a fixed sentence and the number that finds the log
    line."""
    name = type(exc).__name__
    if answered(exc) or own_code(exc):
        return f"{name}: {str(exc).partition(chr(10))[0]}"
    number = uuid4().hex[:8]
    log.warning("run %s failed, number %s: %s: %s", run_id, number, name, _words(exc))
    return f"{name}: An unexpected error. Number for the operator: {number}."


def told_outside_kind(exc: Exception, run_id: str) -> str:
    """`told` for an exception around the kind, where a code stands alone, without the class."""
    if isinstance(exc, StoreError) and answered(exc):
        return f"store/{exc.code}"
    return str(exc) if own_code(exc) else told(exc, run_id)


def _words(exc: Exception) -> str:
    """The exception's words for the log, on one line and not without end. An answer without a code carries its whole
    body, and a validation error the value it rejected: the log gets neither."""
    if isinstance(exc, StoreError) and exc.status != 0:
        return diagnostic(exc)
    if isinstance(exc, pydantic.ValidationError):
        errors = exc.errors(include_url=False, include_context=False, include_input=False)
        return "; ".join(f"{'.'.join(map(str, e['loc'])) or '<root>'}: {e['type']}" for e in errors)
    if isinstance(exc, jsonschema.ValidationError):
        return f"{exc.validator} at {exc.json_path}"
    return " ".join(str(exc).split())[:_LOGGED_WORDS]


def diagnostic(exc: Exception) -> str:
    if isinstance(exc, StoreError):
        return f"{type(exc).__name__} status={exc.status} code={exc.code}"
    return type(exc).__name__
