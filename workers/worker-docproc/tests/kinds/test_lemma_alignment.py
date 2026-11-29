# SPDX-License-Identifier: Apache-2.0
"""Invented inputs at the lemmatize kind's real gRPC and HTTP boundaries."""

from __future__ import annotations

import json
from hashlib import sha256
from typing import Any

import httpx

from docproc._generated.org.tatrman.nlp.v1 import nlp_pb2 as pb
from docproc._generated.org.tatrman.nlp.v1 import nlp_pb2_grpc as rpc
from docproc.kinds.lemmatize import Lemmatize
from docproc.runtime.registry import KindResult, RunContext
from docproc.sdk.models import InputSelector, MetadataValue, RunVisibility, Unit, UnitKind, WorkItem
from docproc.sdk.store import StoreClient
from tests.fakes_nlp import recorded_nlp


def content_hash(text: str) -> str:
    return f"sha256:{sha256(text.encode()).hexdigest()}"


def unit(unit_id: int, text: str, lang: str = "cs") -> Unit:
    return Unit(
        id=unit_id,
        kind=UnitKind.SECTION,
        content_text=text,
        content_hash=content_hash(text),
        metadata={"lang": MetadataValue(single=lang)},
    )


class FixtureNlp(rpc.NlpServiceServicer):
    def __init__(self, raw: dict[str, list[str]]) -> None:
        self.raw = raw
        self.calls: list[pb.BatchLemmatizeRequest] = []

    def BatchLemmatize(  # noqa: N802
        self,
        request: pb.BatchLemmatizeRequest,
        context: Any,
    ) -> pb.BatchLemmatizeResponse:
        self.calls.append(request)
        return pb.BatchLemmatizeResponse(
            results=[pb.LemmaList(lemmas=self.raw[text]) for text in request.texts],
            used=[pb.EngineVersion(op="LEMMATIZE", engine="test-engine", model="test-model", model_version="1")],
        )


def run_lemmas(
    units: list[Unit],
    visibility: RunVisibility,
    servicer: FixtureNlp,
    *,
    batch: int = 64,
) -> tuple[KindResult, list[dict[str, Any]]]:
    item = WorkItem(
        step_id="invented-lemmas",
        attempt=1,
        run_id="invented-lemmas/1",
        family="lemmatize",
        version_hash="test",
        kind="lemmatize",
        document_id="invented",
        version="1",
        plan_id="test",
        generation="test",
        unit_ids=[u.id for u in units],
        consume=InputSelector(types=[], visibility="active"),
        visibility=visibility,
        priority="lo",
        deadline_at="2099-01-01T00:00:00Z",
    )
    ctx = RunContext(item, None, {"engine": {"batch": batch}}, {u.id: u for u in units}, [])
    writes = []

    def capture(request: httpx.Request) -> httpx.Response:
        assert request.method == "POST" and request.url.path == "/load/lemmas"
        writes.append(json.loads(request.content))
        return httpx.Response(200, json={})

    with (
        httpx.Client(base_url="http://store.test", transport=httpx.MockTransport(capture)) as http,
        recorded_nlp(servicer) as nlp,
    ):
        result = Lemmatize(nlp, StoreClient("http://store.test", client=http)).run(ctx)
    return result, writes


def test_legacy_nlp_returns_raw_active_write_and_shadow_hash() -> None:
    units = [unit(17, "Lišky, 4,2."), unit(18, "Sovy.")]
    server = FixtureNlp({"Lišky, 4,2.": ["liška", ",", "4,2", "."], "Sovy.": ["sova", "."]})

    active, writes = run_lemmas(units, RunVisibility.ACTIVE, server)
    shadow, shadow_writes = run_lemmas(units, RunVisibility.SHADOW, server)

    assert [list(call.texts) for call in server.calls] == [["Lišky, 4,2.", "Sovy."]] * 2
    assert [call.include_word_alignment for call in server.calls] == [False, False]
    assert active.usage.nlp_calls == shadow.usage.nlp_calls == 1
    assert active.sections["nlp-calls"] == shadow.sections["nlp-calls"]
    assert shadow_writes == []
    common = {"lang": "cs", "lemmatizer": "test-engine:test-model@1"}
    assert writes == [
        {
            "runId": "invented-lemmas/1",
            "lemmas": [
                {"unitId": 17, "contentLemmas": "liška , 4,2 .", **common},
                {"unitId": 18, "contentLemmas": "sova .", **common},
            ],
        }
    ]
    assert shadow.sections["outputs"]["lemmas"] == [
        {"unitId": 17, "lemmasSha256": content_hash("liška , 4,2 ."), **common},
        {"unitId": 18, "lemmasSha256": content_hash("sova ."), **common},
    ]
