# SPDX-License-Identifier: Apache-2.0
"""What a failed run keeps of an exception. No database and no container: the bus and the completion are stand-ins."""

from __future__ import annotations

import ast
import logging
import re
from datetime import UTC, datetime
from pathlib import Path
from typing import Any, cast

import pytest
from pydantic import BaseModel

from docproc.bus.pgmq import Message, PgmqBus
from docproc.config import Config
from docproc.kinds.noop import Noop
from docproc.runtime.failures import own_code, told
from docproc.runtime.registry import KindRefused, KindRegistry, KindResult, RunContext, TypeRegistryClient
from docproc.runtime.runner import ProcessorRunner
from docproc.sdk.models import Completion, CompletionStatus, Unit, WorkItem
from docproc.sdk.store import PaginationLoop, StoreError
from tests.conftest import CONTRACTS
from tests.fakes import FakeWarehouse, PackManager

WORDS = "the exception's own words"
SENTENCE = re.compile(r"(\w+): An unexpected error\. Number for the operator: ([0-9a-f]{8})\.")


class Raising:
    def __init__(self, exc: Exception) -> None:
        self.exc = exc

    def run(self, ctx: RunContext) -> KindResult:
        raise self.exc


class QuietBus:
    def extend(self, msg: Message, vt: int) -> bool:
        return True


@pytest.fixture
def runtime(monkeypatch: pytest.MonkeyPatch) -> tuple[ProcessorRunner, WorkItem]:
    manager = PackManager()
    processor = next(p for p in manager.processors.values() if p.family == "classify-sections")
    kinds = KindRegistry()
    kinds.register("classify", Noop())
    config = Config("cpu", "postgresql://unused", "http://fake", "http://fake", families=(processor.family,))
    warehouse = FakeWarehouse([Unit(id=101, content_text="text"), Unit(id=102, content_text="more")])
    runner = ProcessorRunner(config, cast(PgmqBus, QuietBus()), warehouse, manager, kinds, TypeRegistryClient(manager))
    monkeypatch.setattr(runner, "_complete", lambda *args, **kwargs: None)
    item = WorkItem.strict((CONTRACTS / "workItem.json").read_text()).model_copy(
        update={"family": processor.family, "version_hash": processor.version_hash, "kind": "classify"}
    )
    return runner, item


def run(runner: ProcessorRunner, item: WorkItem) -> Completion:
    now = datetime.now(UTC)
    message = Message("work", 1, 1, now, now, item.dump())
    return runner._process(message, item, 0.0)


def number_of(error: str | None, code: str) -> str:
    found = SENTENCE.fullmatch(error or "")
    assert found, error
    assert found[1] == code
    return found[2]


def the_line(caplog: pytest.LogCaptureFixture, number: str) -> str:
    [line] = [r.getMessage() for r in caplog.records if number in r.getMessage()]
    return line


def test_an_exception_in_a_kind_keeps_its_class_and_a_number_and_its_words_are_in_the_log(
    runtime: tuple[ProcessorRunner, WorkItem], caplog: pytest.LogCaptureFixture
) -> None:
    runner, item = runtime
    runner.kinds.kinds["classify"] = Raising(LookupError(WORDS))
    with caplog.at_level(logging.WARNING):
        result = run(runner, item)
    assert result.status == CompletionStatus.FAILED and not result.permanent
    line = the_line(caplog, number_of(result.error, "LookupError"))
    assert WORDS in line and item.run_id in line


def test_an_exception_before_the_kind_gets_the_same_sentence(
    runtime: tuple[ProcessorRunner, WorkItem], monkeypatch: pytest.MonkeyPatch, caplog: pytest.LogCaptureFixture
) -> None:
    runner, item = runtime

    def broken(plan_id: str) -> dict[str, Any]:
        raise KeyError(WORDS)

    monkeypatch.setattr(runner.manager, "graph", broken)
    with caplog.at_level(logging.WARNING):
        result = run(runner, item)
    assert result.status == CompletionStatus.FAILED
    line = the_line(caplog, number_of(result.error, "KeyError"))
    assert WORDS in line and item.run_id in line


def test_a_processor_that_cannot_be_read_keeps_its_code_and_a_number(
    runtime: tuple[ProcessorRunner, WorkItem], monkeypatch: pytest.MonkeyPatch, caplog: pytest.LogCaptureFixture
) -> None:
    runner, item = runtime

    def broken(family: str, version_hash: str) -> None:
        raise ValueError("processor identity does not match")

    monkeypatch.setattr(runner.manager, "processor", broken)
    with caplog.at_level(logging.WARNING):
        error = run(runner, item).error or ""
    assert error.startswith("processor/unavailable: ")
    line = the_line(caplog, number_of(error.removeprefix("processor/unavailable: "), "ValueError"))
    assert "processor identity does not match" in line


@pytest.mark.parametrize("place", ["graph", "processor", "load"])
def test_an_answer_without_a_code_gets_the_sentence_and_its_page_stays_out_of_the_log(
    place: str,
    runtime: tuple[ProcessorRunner, WorkItem],
    monkeypatch: pytest.MonkeyPatch,
    caplog: pytest.LogCaptureFixture,
) -> None:
    runner, item = runtime

    def proxy(*args: Any) -> None:
        raise StoreError(404, "", "<html>a page of somebody else</html>")

    target, name = (runner.warehouse, "load_annotations") if place == "load" else (runner.manager, place)
    monkeypatch.setattr(target, name, proxy)
    monkeypatch.setattr(runner, "_stage", lambda *args: None)
    with caplog.at_level(logging.WARNING):
        error = run(runner, item).error or ""
    line = the_line(caplog, number_of(error.removeprefix("processor/unavailable: "), "StoreError"))
    assert "status=404" in line and "<html>" not in caplog.text


def test_a_load_whose_answer_has_another_shape_gets_the_sentence(
    runtime: tuple[ProcessorRunner, WorkItem], monkeypatch: pytest.MonkeyPatch, caplog: pytest.LogCaptureFixture
) -> None:
    runner, item = runtime

    def drifted(*args: Any) -> None:
        raise LookupError("the answer has no ids")

    monkeypatch.setattr(runner.warehouse, "load_annotations", drifted)
    monkeypatch.setattr(runner, "_stage", lambda *args: None)
    with caplog.at_level(logging.WARNING):
        result = run(runner, item)
    assert result.status == CompletionStatus.FAILED
    assert "the answer has no ids" in the_line(caplog, number_of(result.error, "LookupError"))


def test_the_words_in_the_log_have_a_limit(caplog: pytest.LogCaptureFixture) -> None:
    with caplog.at_level(logging.WARNING):
        line = the_line(caplog, number_of(told(ValueError("x" * 117_000), "r1"), "ValueError"))
    assert 500 < len(line) < 1_200


def test_our_own_code_before_the_kind_stays_as_it_is(
    runtime: tuple[ProcessorRunner, WorkItem], monkeypatch: pytest.MonkeyPatch, caplog: pytest.LogCaptureFixture
) -> None:
    runner, item = runtime
    monkeypatch.setattr(runner.manager, "graph", lambda plan_id: {})
    with caplog.at_level(logging.WARNING):
        assert run(runner, item).error == "registry/graph-version-required"
    assert caplog.records == []


def test_a_kinds_own_refusal_stays_permanent_and_keeps_its_words(runtime: tuple[ProcessorRunner, WorkItem]) -> None:
    runner, item = runtime
    refusal = KindRefused("consolidate/single-subject-required", [{"rule": "consolidate/no-members"}])
    runner.kinds.kinds["classify"] = Raising(refusal)
    result = run(runner, item)
    assert result.error == str(refusal) and result.permanent


def test_every_code_that_the_worker_raises_is_known_as_its_own() -> None:
    """A new family of codes must be added to the list, or its refusals lose their words."""
    source = Path(__file__).resolve().parents[1] / "src/docproc"
    codes = []
    for path in source.rglob("*.py"):
        if "_generated" in path.parts:
            continue
        for node in ast.walk(ast.parse(path.read_text(encoding="utf-8"))):
            if not (isinstance(node, ast.Raise) and isinstance(node.exc, ast.Call) and node.exc.args):
                continue
            first = node.exc.args[0]
            if isinstance(first, ast.JoinedStr):
                text = "".join(str(v.value) if isinstance(v, ast.Constant) else "1" for v in first.values)
            else:
                text = str(first.value) if isinstance(first, ast.Constant) else ""
            if re.match(r"[a-z-]+/[a-z]", text):
                codes.append(text)
    assert len(codes) > 60
    assert [c for c in codes if not own_code(ValueError(c))] == []


@pytest.mark.parametrize(
    "exc",
    [
        ValueError("record-etl/open-conflict"),
        ValueError("link/no-mart: source 7 of d1 has no single mart"),
        RuntimeError("record-etl/database-failed"),
        StoreError(400, "bad-request", "nodeKinds must be chunk | page"),
        PaginationLoop(502, "pagination/loop", "repeated annotation page token"),
    ],
)
def test_our_own_refusal_and_an_answer_of_the_store_keep_their_words(exc: Exception) -> None:
    assert told(exc, "r1") == f"{type(exc).__name__}: {exc}"


@pytest.mark.parametrize(
    "exc",
    [
        ValueError(WORDS),
        ValueError("other/refused: not a code of the worker"),
        ValueError("rule/invalid-template\n" + WORDS),
        ValueError("see record-etl/open-conflict"),
        ValueError("date/time without a colon after it"),
        OSError("record-etl/open-conflict"),
        StoreError(0, "unreachable", WORDS),
        StoreError(404, "", "<html>" + WORDS),  # a 404 that is not the store's
        ValueError(""),
    ],
)
def test_everything_else_gets_the_sentence(exc: Exception) -> None:
    number_of(told(exc, "r1"), type(exc).__name__)


def test_each_error_has_a_number_of_its_own() -> None:
    assert told(KeyError("a"), "r1") != told(KeyError("a"), "r1")


def test_the_log_names_the_field_of_a_rejected_model_and_not_the_text_of_the_document(
    caplog: pytest.LogCaptureFixture,
) -> None:
    class Shape(BaseModel):
        page: int

    with caplog.at_level(logging.WARNING), pytest.raises(ValueError) as raised:
        Shape.model_validate({"page": "not a number"})
    with caplog.at_level(logging.WARNING):
        line = the_line(caplog, number_of(told(raised.value, "r1"), "ValidationError"))
    assert "page: int_parsing" in line and "not a number" not in caplog.text
