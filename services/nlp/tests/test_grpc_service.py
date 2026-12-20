# SPDX-License-Identifier: Apache-2.0
"""RG-P1.S1 — the gRPC service binding, driven in-process.

Boots `NlpService` on an ephemeral port and exercises Analyze / GetStatus /
BatchLemmatize over a real grpc.aio channel — the automated form of the S1
verify ("grpcurl against a locally-run front returns an Analyze response with a
populated used[]; GetStatus returns the capability matrix"). Engines are stubbed
(no network).
"""

from __future__ import annotations

from hashlib import sha256
from unicodedata import normalize

import grpc
import httpx
import pytest
from google.protobuf import descriptor_pb2, descriptor_pool, message_factory
from ttrnlp.client.backends import BackendError

from org.tatrman.nlp.v1 import nlp_pb2, nlp_pb2_grpc

from nlp_service.config import (
    AppConfig,
    BackendConfig,
    EnginesConfig,
    LangidEngineConfig,
)
from nlp_service.api.grpc_server import NlpServicer
from nlp_service.engines import EngineRegistry
from nlp_service.engines.base import EngineResult, Token

_BATCH_TEXTS = ["Veverky, 12.", "?!", "žáby žáby a běží", "🪁 c\u030cap 4,2 Ω Ⅷ ٢"]
_BATCH_VERTICAL = """Veverky\tveverka\tNNFP1
,\t,
12\t12
.\t.

ttrnlpbatchbreak\tttrnlpbatchbreak
?\t?
!\t!

ttrnlpbatchbreak\tttrnlpbatchbreak
žáby\tžába
a
běží\tběžet

ttrnlpbatchbreak\tttrnlpbatchbreak
🪁\t🪁
c\u030cap\tča\u0301p
4,2\t4,2
Ω\tomega
Ⅷ\tosm
٢\t٢
"""
_RAW_BATCH_RESULTS = [
    ["veverka", ",", "12", "."], ["?", "!"], ["žába", "a", "běžet"],
    ["🪁", "ča\u0301p", "4,2", "omega", "osm", "٢"],
]


def _config() -> AppConfig:
    return AppConfig(
        engines=EnginesConfig(
            morphodita=BackendConfig(
                url="http://morphodita:8080/tag",
                model="czech-morfflex2.0-pdtc1.0-220710",
                model_version="czech-morfflex2.0-pdtc1.0-220710",
            ),
            nametag3=BackendConfig(
                url="http://nametag3:8001/recognize",
                model="nametag3-czech-cnec2.0-240830",
                model_version="nametag3-czech-cnec2.0-240830",
            ),
            stanza=BackendConfig(url="http://stanza:8090", model="stanza-cs-en", model_version="1.10.0"),
            spacy=BackendConfig(url="http://spacy:8091", model="en_core_web_md", model_version="3.8.0"),
            langid=LangidEngineConfig(model_version="lingua-2.0"),
        ),
        op_routing={
            "TOKENIZE.cs": "morphodita",
            "LEMMATIZE.cs": "morphodita",
            "NER.cs": "nametag3",
            "TOKENIZE.en": "stanza",
            "DETECT_LANGUAGE": "langid",
        },
        default_language="cs",
    )


async def _boot(registry: EngineRegistry) -> tuple[grpc.aio.Server, int]:
    server = grpc.aio.server()
    nlp_pb2_grpc.add_NlpServiceServicer_to_server(NlpServicer(registry._config, registry), server)
    port = server.add_insecure_port("localhost:0")
    await server.start()
    return server, port


def _hash(text: str) -> str:
    return f"sha256:{sha256(normalize('NFC', text).encode()).hexdigest()}"


def _slots(alignment) -> list[tuple[int, int, str | None]]:
    return [
        (slot.start, slot.end, slot.lemma if slot.HasField("lemma") else None)
        for slot in alignment.slots
    ]


def _parse_with_legacy_response_descriptor(wire):
    # Old binaries know only the results and used fields. Use a separate pool
    # so they parse the opted-in bytes without a compiled companion field.
    file = descriptor_pb2.FileDescriptorProto.FromString(nlp_pb2.DESCRIPTOR.serialized_pb)
    response = next(message for message in file.message_type if message.name == "BatchLemmatizeResponse")
    del response.field[2:]
    pool = descriptor_pool.DescriptorPool()
    for dependency in nlp_pb2.DESCRIPTOR.dependencies:
        pool.AddSerializedFile(dependency.serialized_pb)
    pool.Add(file)
    shape = pool.FindMessageTypeByName(f"{file.package}.BatchLemmatizeResponse")
    legacy = message_factory.GetMessageClass(shape).FromString(wire)
    legacy.DiscardUnknownFields()
    return legacy.SerializeToString()


@pytest.mark.asyncio
async def test_analyze_over_grpc_populates_used():
    registry = EngineRegistry(_config())
    registry.get_engine("morphodita").analyze = lambda text, lang, ops: EngineResult(
        tokens=[Token(text="Octavie", char_start=0, char_end=7, lemma="Octavia", upos="PROPN")]
    )
    server, port = await _boot(registry)
    try:
        async with grpc.aio.insecure_channel(f"localhost:{port}") as ch:
            stub = nlp_pb2_grpc.NlpServiceStub(ch)
            resp = await stub.Analyze(
                nlp_pb2.AnalyzeRequest(text="Octavie", language="cs", ops=[nlp_pb2.LEMMATIZE])
            )
    finally:
        await server.stop(None)

    assert resp.tokens[0].lemma == "Octavia"
    assert resp.detected_language == "cs"
    assert len(resp.used) == 1
    assert resp.used[0].engine == "morphodita"
    assert resp.used[0].model  # S-1: never blank on the wire


@pytest.mark.asyncio
async def test_getstatus_returns_capability_matrix():
    registry = EngineRegistry(_config())
    server, port = await _boot(registry)
    try:
        async with grpc.aio.insecure_channel(f"localhost:{port}") as ch:
            stub = nlp_pb2_grpc.NlpServiceStub(ch)
            status = await stub.GetStatus(nlp_pb2.StatusRequest())
    finally:
        await server.stop(None)

    assert status.ready is True
    caps = {(c.language, nlp_pb2.NlpOp.Name(c.op)): c for c in status.capabilities}
    lemma_cs = caps[("cs", "LEMMATIZE")]
    assert lemma_cs.engine == "morphodita"
    assert lemma_cs.tier == nlp_pb2.SELF_HOSTED_PINNED
    assert lemma_cs.model_version


@pytest.mark.asyncio
async def test_batch_lemmatize_over_grpc():
    registry = EngineRegistry(_config())
    registry.get_engine("morphodita").batch_lemmatize = lambda texts, lang: [
        ["Octavia"], ["pobočka"]
    ]
    server, port = await _boot(registry)
    try:
        async with grpc.aio.insecure_channel(f"localhost:{port}") as ch:
            stub = nlp_pb2_grpc.NlpServiceStub(ch)
            resp = await stub.BatchLemmatize(
                nlp_pb2.BatchLemmatizeRequest(texts=["Octavie", "pobočkách"], language="cs")
            )
    finally:
        await server.stop(None)

    assert [list(r.lemmas) for r in resp.results] == [["Octavia"], ["pobočka"]]
    assert resp.used[0].engine == "morphodita"
    assert resp.used[0].model


@pytest.mark.asyncio
@pytest.mark.parametrize("engine", ["morphodita", "stanza"])
async def test_batch_lemmatize_of_a_failed_engine_is_unavailable(monkeypatch, caplog, engine):
    """Both engines fail the call alike; the log line names the engine, never the texts."""
    config = _config()
    config.op_routing["LEMMATIZE.cs"] = engine
    registry = EngineRegistry(config)

    def down(*args, **kwargs):
        raise BackendError(f"{engine} request failed: HTTP 500")

    client = registry.get_engine(engine)._client
    monkeypatch.setattr(client, "result_text", down)
    monkeypatch.setattr(client, "post_json", down)
    server, port = await _boot(registry)
    try:
        async with grpc.aio.insecure_channel(f"localhost:{port}") as ch:
            with pytest.raises(grpc.aio.AioRpcError) as failed:
                await nlp_pb2_grpc.NlpServiceStub(ch).BatchLemmatize(
                    nlp_pb2.BatchLemmatizeRequest(texts=["tajemství", "faktury"], language="cs")
                )
    finally:
        await server.stop(None)

    assert failed.value.code() == grpc.StatusCode.UNAVAILABLE
    assert failed.value.details() == f"{engine} failed: {engine} request failed: HTTP 500"
    lines = [r.getMessage() for r in caplog.records if r.name == "nlp_service.api.grpc_server"]
    assert lines == [f"BatchLemmatize of 2 text(s) refused: {engine} failed: {engine} request failed: HTTP 500"]
    assert "tajemství" not in caplog.text


@pytest.mark.asyncio
@pytest.mark.parametrize(
    ("answer", "says"),
    [
        (httpx.RemoteProtocolError("peer closed connection"), "broke off"),
        (httpx.Response(200, text="<html>tajemství</html>"), "not with JSON"),
    ],
    ids=["cut off", "not JSON"],
)
async def test_batch_lemmatize_of_a_broken_answer_is_unavailable(monkeypatch, caplog, answer, says):
    """MorphoDiTa's answer breaks off, or is not JSON: the same failure as its HTTP 500."""

    def post(*args, **kwargs):
        if isinstance(answer, Exception):
            raise answer
        return answer

    monkeypatch.setattr(httpx.Client, "post", post)
    config = _config()
    config.engines.morphodita.max_retries = 0
    server, port = await _boot(EngineRegistry(config))
    try:
        async with grpc.aio.insecure_channel(f"localhost:{port}") as ch:
            with pytest.raises(grpc.aio.AioRpcError) as failed:
                await nlp_pb2_grpc.NlpServiceStub(ch).BatchLemmatize(
                    nlp_pb2.BatchLemmatizeRequest(texts=["tajemství"], language="cs")
                )
    finally:
        await server.stop(None)

    assert failed.value.code() == grpc.StatusCode.UNAVAILABLE
    assert failed.value.details().startswith("morphodita failed: morphodita ")
    assert says in failed.value.details()
    assert "tajemství" not in failed.value.details() + caplog.text


@pytest.mark.asyncio
async def test_normal_batch_wire_retains_raw_sequence_and_backend_identity(monkeypatch):
    registry = EngineRegistry(_config())
    calls = []

    def read_vertical(form):
        calls.append(form)
        return _BATCH_VERTICAL

    monkeypatch.setattr(registry.get_engine("morphodita")._client, "result_text", read_vertical)
    server, port = await _boot(registry)
    try:
        async with grpc.aio.insecure_channel(f"localhost:{port}") as ch:
            stub = nlp_pb2_grpc.NlpServiceStub(ch)
            response = await stub.BatchLemmatize(
                nlp_pb2.BatchLemmatizeRequest(texts=_BATCH_TEXTS, language="cs"),
            )
            opted_out = await stub.BatchLemmatize(
                nlp_pb2.BatchLemmatizeRequest(
                    texts=_BATCH_TEXTS, language="cs", include_word_alignment=False,
                ),
            )
            opted_in = await stub.BatchLemmatize(
                nlp_pb2.BatchLemmatizeRequest(
                    texts=_BATCH_TEXTS, language="cs", include_word_alignment=True,
                ),
            )
            empty = await stub.BatchLemmatize(nlp_pb2.BatchLemmatizeRequest(include_word_alignment=True))
    finally:
        await server.stop(None)

    expected = nlp_pb2.BatchLemmatizeResponse(
        results=[nlp_pb2.LemmaList(lemmas=lemmas) for lemmas in _RAW_BATCH_RESULTS],
        used=[nlp_pb2.EngineVersion(
            op="LEMMATIZE", engine="morphodita", model="czech-morfflex2.0-pdtc1.0-220710",
            model_version="czech-morfflex2.0-pdtc1.0-220710",
        )],
    )
    assert response.SerializeToString() == opted_out.SerializeToString() == expected.SerializeToString()
    assert not response.word_alignments
    assert len(calls) == 3 and calls[0] == calls[1] == calls[2]
    assert calls[0]["data"] == "\n\nttrnlpbatchbreak\n\n".join(_BATCH_TEXTS)
    assert _parse_with_legacy_response_descriptor(opted_in.SerializeToString()) == expected.SerializeToString()
    assert [item.version for item in opted_in.word_alignments] == [1] * len(_BATCH_TEXTS)
    assert [item.content_hash for item in opted_in.word_alignments] == list(map(_hash, _BATCH_TEXTS))
    assert list(map(_slots, opted_in.word_alignments)) == [
        [(0, 7, "veverka"), (9, 11, "12")],
        [],
        [(0, 4, None), (5, 9, None), (10, 11, None), (12, 16, "běžet")],
        [(2, 5, "čáp"), (6, 7, None), (8, 9, None), (10, 11, "omega"), (14, 15, "٢")],
    ]
    assert not empty.results and not empty.used and not empty.word_alignments


@pytest.mark.asyncio
async def test_batch_alignment_reuses_positioned_backend_tokens_before_legacy_dedup(monkeypatch):
    config = _config()
    config.op_routing["LEMMATIZE.cs"] = "stanza"
    registry = EngineRegistry(config)
    data = "🪁 Z\u030cáby 7 psi psi hod"
    texts = [data, "?!"]
    calls = []
    tokens = [
        {"text": "Z\u030cáby", "charStart": 2, "charEnd": 7, "lemma": "ža\u0301ba"},
        {"text": "7", "charStart": 8, "charEnd": 9, "lemma": "7"},
        {"text": "7", "charStart": 8, "charEnd": 9, "lemma": "7"},
        {"text": "psi", "charStart": 10, "charEnd": 13, "lemma": "pes"},
        {"text": "psi", "charStart": 10, "charEnd": 13, "lemma": "psát"},
        {"text": "psí", "charStart": 14, "charEnd": 17, "lemma": "pes"},
        {"text": "hod", "charStart": 18, "charEnd": 21, "lemma": None},
    ]

    def analyze(*, path, json):
        assert path == "/analyze" and json["ops"] == ["LEMMATIZE"]
        calls.append(json["text"])
        return {"tokens": tokens if json["text"] == data else []}

    monkeypatch.setattr(registry.get_engine("stanza")._client, "post_json", analyze)
    server, port = await _boot(registry)
    try:
        async with grpc.aio.insecure_channel(f"localhost:{port}") as ch:
            stub = nlp_pb2_grpc.NlpServiceStub(ch)
            request = nlp_pb2.BatchLemmatizeRequest(texts=texts, language="cs")
            legacy = await stub.BatchLemmatize(request)
            request.include_word_alignment = True
            aligned = await stub.BatchLemmatize(request)
    finally:
        await server.stop(None)

    assert calls == texts + texts
    assert list(map(lambda group: list(group.lemmas), legacy.results)) == [
        ["ža\u0301ba", "7", "psát", "pes", "hod"], [],
    ]
    assert legacy.results == aligned.results
    assert legacy.used == aligned.used
    assert [(entry.engine, entry.model, entry.model_version) for entry in aligned.used] == [
        ("stanza", "stanza-cs-en", "1.10.0"),
    ]
    assert [item.content_hash for item in aligned.word_alignments] == list(map(_hash, texts))
    assert list(map(_slots, aligned.word_alignments)) == [
        [(2, 6, "žába"), (7, 8, "7"), (9, 12, None), (13, 16, None), (17, 20, None)],
        [],
    ]
