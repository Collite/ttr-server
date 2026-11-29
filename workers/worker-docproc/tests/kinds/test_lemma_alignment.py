# SPDX-License-Identifier: Apache-2.0
"""Invented inputs at the lemmatize kind's real gRPC and HTTP boundaries."""

from __future__ import annotations

import json
from hashlib import sha256
from typing import Any

import httpx
import pytest

from docproc._generated.org.tatrman.nlp.v1 import nlp_pb2 as pb
from docproc._generated.org.tatrman.nlp.v1 import nlp_pb2_grpc as rpc
from docproc.kinds.lemmatize import Lemmatize
from docproc.runtime.registry import KindResult, RunContext
from docproc.sdk.models import InputSelector, MetadataValue, RunVisibility, Unit, UnitKind, WorkItem
from docproc.sdk.store import StoreClient, StoreError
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
    def __init__(
        self,
        raw: dict[str, list[str]],
        alignments: dict[str, pb.WordLemmaAlignment] | None = None,
    ) -> None:
        self.raw = raw
        self.alignments = alignments or {}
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
            word_alignments=[self.alignments[text] for text in request.texts if text in self.alignments],
        )


def companion(
    text: str,
    *slots: tuple[int, int, str | None],
    version: int = 1,
) -> pb.WordLemmaAlignment:
    return pb.WordLemmaAlignment(
        version=version,
        content_hash=content_hash(text),
        slots=[pb.WordLemmaSlot(start=start, end=end, lemma=lemma) for start, end, lemma in slots],
    )


def run_lemmas(
    units: list[Unit],
    visibility: RunVisibility,
    servicer: FixtureNlp,
    *,
    batch: int = 64,
    first_response: httpx.Response | None = None,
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
        if len(writes) == 1 and first_response is not None:
            return first_response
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
    assert [call.include_word_alignment for call in server.calls] == [True, False]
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


def test_active_word_alignments_keep_batching_raw_lemmas_and_shadow_receipts() -> None:
    foxes, owls, wordless, hens = "🪁 Lišky, 4,2.", "Sovy.", "?!", "Hens."
    units = [unit(17, foxes), unit(18, owls), unit(19, wordless), unit(20, hens, "en")]
    server = FixtureNlp(
        {foxes: ["🪁", "liška", ",", "4,2", "."], owls: ["sova", "."], wordless: ["?", "!"], hens: ["hen", "."]},
        {
            foxes: companion(foxes, (2, 7, "liška"), (9, 10, None), (11, 12, None)),
            owls: companion(owls, (0, 4, None)),
            wordless: companion(wordless),
            hens: companion(hens, (0, 4, "hen")),
        },
    )

    active, writes = run_lemmas(units, RunVisibility.ACTIVE, server, batch=2)
    shadow, shadow_writes = run_lemmas(units, RunVisibility.SHADOW, server, batch=2)

    expected_calls = [("cs", [foxes, owls]), ("cs", [wordless]), ("en", [hens])]
    assert [(call.language, list(call.texts)) for call in server.calls] == expected_calls * 2
    assert [call.include_word_alignment for call in server.calls] == [True] * 3 + [False] * 3
    assert active.usage.nlp_calls == shadow.usage.nlp_calls == 3
    assert active.sections["nlp-calls"] == shadow.sections["nlp-calls"]
    assert shadow_writes == []
    assert len(writes) == 1
    rows = writes[0]["lemmas"]
    assert [row["unitId"] for row in rows] == [17, 18, 19, 20]
    assert [row["contentLemmas"] for row in rows] == ["🪁 liška , 4,2 .", "sova .", "? !", "hen ."]
    assert rows[0]["wordLemmaAlignment"] == {
        "version": 1,
        "contentHash": content_hash(foxes),
        "slots": [
            {"start": 2, "end": 7, "lemma": "liška"},
            {"start": 9, "end": 10, "lemma": None},
            {"start": 11, "end": 12, "lemma": None},
        ],
    }
    assert rows[1]["wordLemmaAlignment"]["slots"] == [{"start": 0, "end": 4, "lemma": None}]
    assert rows[2]["wordLemmaAlignment"]["slots"] == []
    assert rows[3]["wordLemmaAlignment"]["slots"] == [{"start": 0, "end": 4, "lemma": "hen"}]
    assert shadow.sections["outputs"]["lemmas"] == [
        {
            **{key: row[key] for key in ("unitId", "lang", "lemmatizer")},
            "lemmasSha256": content_hash(row["contentLemmas"]),
        }
        for row in rows
    ]


@pytest.mark.parametrize(
    ("text", "bad", "stale_unit_hash"),
    [
        ("Lišky.", companion("Lišky.", (0, 5, "liška"), version=2), False),
        ("Lišky.", companion("Sovy.", (0, 5, "liška")), False),
        ("Lišky.", companion("Lišky.", (0, 5, "liška")), True),
        ("Lišky.", companion("Lišky.", (0, 4, "liška")), False),
        ("Lišky.", companion("Lišky."), False),
        ("Lišky.", companion("Lišky.", (0, 5, "")), False),
        ("Lišky.", companion("Lišky.", (0, 5, "liš ka")), False),
        ("Lišky.", companion("Lišky.", (0, 5, "lis\u030cka")), False),
        ("Lis\u030cky.", companion("Lišky.", (0, 5, "liška")), False),
    ],
    ids=["future", "bad-hash", "stale-unit", "bounds", "missing-word", "empty-lemma", "space", "lemma-nfd", "text-nfd"],
)
def test_unusable_alignment_falls_back_per_unit(
    text: str,
    bad: pb.WordLemmaAlignment,
    stale_unit_hash: bool,
) -> None:
    first = unit(17, text)
    if stale_unit_hash:
        first = first.model_copy(update={"content_hash": content_hash("Sovy.")})
    units = [first, unit(18, "Sovy.")]
    server = FixtureNlp(
        {text: ["liška", "."], "Sovy.": ["sova", "."]},
        {text: bad, "Sovy.": companion("Sovy.", (0, 4, "sova"))},
    )

    _, writes = run_lemmas(units, RunVisibility.ACTIVE, server)
    (first_write, second_write) = writes[0]["lemmas"]
    assert first_write["contentLemmas"] == "liška ." and "wordLemmaAlignment" not in first_write
    assert second_write["wordLemmaAlignment"]["slots"] == [{"start": 0, "end": 4, "lemma": "sova"}]


def test_short_companion_batch_cannot_shift_alignment_to_a_different_input() -> None:
    # Identical input text gives the same hash. Cardinality still has to match
    # before there is evidence that a companion belongs to each input.
    units = [unit(17, "Sovy."), unit(18, "Sovy.")]

    class ShortReply(FixtureNlp):
        def BatchLemmatize(  # noqa: N802
            self,
            request: pb.BatchLemmatizeRequest,
            context: Any,
        ) -> pb.BatchLemmatizeResponse:
            response = super().BatchLemmatize(request, context)
            del response.word_alignments[0]
            return response

    server = ShortReply({"Sovy.": ["sova", "."]}, {"Sovy.": companion("Sovy.", (0, 4, "sova"))})
    _, writes = run_lemmas(units, RunVisibility.ACTIVE, server)
    assert len(server.calls) == len(writes) == 1
    assert [row["contentLemmas"] for row in writes[0]["lemmas"]] == ["sova .", "sova ."]
    assert all("wordLemmaAlignment" not in row for row in writes[0]["lemmas"])


def test_store_alignment_rejection_retries_the_same_raw_batch_once() -> None:
    text = "Sovy."
    server = FixtureNlp({text: ["sova", "."]}, {text: companion(text, (0, 4, "sova"))})
    result, writes = run_lemmas(
        [unit(17, text)],
        RunVisibility.ACTIVE,
        server,
        first_response=httpx.Response(422, json={"error": "lemmas/alignment"}),
    )

    assert result.usage.nlp_calls == len(server.calls) == 1
    assert len(writes) == 2
    first, retry = writes
    assert first["runId"] == retry["runId"]
    assert first["lemmas"][0]["wordLemmaAlignment"]["slots"] == [{"start": 0, "end": 4, "lemma": "sova"}]
    assert retry["lemmas"] == [
        {
            "unitId": 17,
            "contentLemmas": "sova .",
            "lang": "cs",
            "lemmatizer": "test-engine:test-model@1",
        }
    ]


@pytest.mark.parametrize(
    ("status", "code", "with_alignment"),
    [(403, "lemmas/alignment", True), (422, "lemmas/other", True), (422, "lemmas/alignment", False)],
)
def test_only_an_atomic_companion_rejection_permits_a_raw_retry(
    status: int,
    code: str,
    with_alignment: bool,
) -> None:
    text = "Sovy."
    server = FixtureNlp(
        {text: ["sova", "."]},
        {text: companion(text, (0, 4, "sova"))} if with_alignment else None,
    )
    with pytest.raises(StoreError) as refused:
        run_lemmas(
            [unit(17, text)],
            RunVisibility.ACTIVE,
            server,
            first_response=httpx.Response(status, json={"error": code}),
        )
    assert (refused.value.status, refused.value.code) == (status, code)
