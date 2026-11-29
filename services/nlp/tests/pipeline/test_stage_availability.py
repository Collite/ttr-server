# SPDX-License-Identifier: Apache-2.0
"""Exercise availability through the service and library with invented stages."""

from __future__ import annotations

from dataclasses import dataclass
from pathlib import Path

import grpc
import httpx
import pytest
from pydantic import ValidationError
from org.tatrman.nlp.v1 import nlp_pb2, nlp_pb2_grpc
from ttrnlp.doc.serialize import doc_from_proto
from ttrnlp.packs.diag import NLS_PACK_001, NLS_PACK_004, error
from ttrnlp.packs.validate import validate_sources
from ttrnlp.stages import Stage, StageAvailability, StageTrace

from nlp_service.api.grpc_server import NlpServicer
from nlp_service.api.routes import create_app
from nlp_service.config import (
    AppConfig,
    BackendConfig,
    EnginesConfig,
    PipelineConfig,
    SourcesConfig,
    StageRef,
)
from nlp_service.engines import EngineRegistry
from nlp_service.engines.base import EngineResult, Token
from nlp_service.packs_state import PackState

TEXT = "Aster"


class FreeStage:
    name = "free"
    source_suffixes = (".free.yaml",)

    def load(self, files):
        entries = tuple(file.text.strip() for file in files)
        if "malformed" in entries:
            return (), [error(NLS_PACK_001, "malformed stage source")]
        return entries, []

    def check_refs(self, state, refs):
        return [
            error(NLS_PACK_004, "unknown entry")
            for ref in refs
            if ref.get("entry") not in state
        ]

    def status(self, state):
        return {"packs_loaded": len(state)}

    def run(self, doc, state, ref):
        doc.annset("").add(0, 1, f"marker_{self.name}")
        return StageTrace(ref["entry"], 1, 0)


class OptionalStage(FreeStage):
    name = "optional"
    source_suffixes = (".optional.yaml",)

    def __init__(self):
        self.reason: str | None = "entitlement missing"
        self.licence_managed = True
        self.loads = 0

    def availability(self) -> StageAvailability:
        return StageAvailability(self.reason, self.licence_managed)

    def load(self, files):
        self.loads += 1
        assert self.reason is None, "an unavailable stage cannot load"
        return super().load(files)


@dataclass
class Fixture:
    config: AppConfig
    plugin: OptionalStage
    free_file: Path
    optional_file: Path

    @property
    def stages(self) -> dict[str, Stage]:
        return {"free": FreeStage(), "optional": self.plugin}


@pytest.fixture
def sources(tmp_path: Path) -> Fixture:
    free = tmp_path / "entry.free.yaml"
    free.write_text("open", encoding="utf-8")
    optional = tmp_path / "entry.optional.yaml"
    optional.write_text("closed", encoding="utf-8")
    aliases = tmp_path / "aliases.list.yaml"
    aliases.write_text(
        "list: aliases\nversion: 1\nmatching: exact\n"
        "source: {world: invented, origin: fixture}\nentries:\n  - term: Aster\n",
        encoding="utf-8",
    )
    disabled = BackendConfig(enabled=False)
    config = AppConfig(
        engines=EnginesConfig(
            morphodita=disabled,
            nametag3=disabled,
            spacy=disabled,
            stanza=BackendConfig(
                url="http://example.invalid", model="fixture", model_version="fixture"
            ),
        ),
        op_routing={"TOKENIZE.en": "stanza"},
        default_language="en",
        packs=SourcesConfig(sources=[str(free), str(optional)]),
        lists=SourcesConfig(sources=[str(aliases)]),
        pipelines={
            name: PipelineConfig(
                ops=["TOKENIZE"],
                gazetteer=["aliases"],
                stages=[StageRef(stage=name, entry=entry)],
            )
            for name, entry in (("free", "open"), ("optional", "closed"))
        },
    )
    return Fixture(config, OptionalStage(), free, optional)


def test_boot_scopes_the_availability_error(sources):
    packs = PackState(sources.config, stages=sources.stages)
    assert packs.ready
    assert packs.state.lists_loaded == 1
    assert set(packs.state.stages) == {"free"}
    assert packs.serving_packs_loaded == 1
    assert sources.plugin.loads == 0
    (status,) = packs.diagnostics
    (validation,) = validate_sources(
        packs.sources(),
        pipelines={
            name: spec.model_dump() for name, spec in sources.config.pipelines.items()
        },
        stages=packs.stages,
    )
    assert status == validation == packs.state.diagnostics[0]
    assert status.severity == "ERROR"
    assert status.code == "NLS-PACK-007"
    assert status.message == "stage 'optional' unavailable: entitlement missing"


@pytest.mark.parametrize(
    ("bad", "expected"),
    [
        ("missing stage", "NLS-PACK-006"),
        ("bad ref", "NLS-PACK-004"),
        ("bad source", "NLS-PACK-001"),
    ],
)
def test_ordinary_errors_keep_fail_all_at_boot(sources, bad, expected):
    pipelines = sources.config.pipelines
    if bad == "missing stage":
        pipelines["bad"] = PipelineConfig(stages=[StageRef(stage="absent")])
    elif bad == "bad ref":
        pipelines["bad"] = PipelineConfig(
            stages=[StageRef(stage="free", entry="absent")]
        )
    else:
        sources.free_file.write_text("malformed", encoding="utf-8")
    packs = PackState(sources.config, stages=sources.stages)
    assert not packs.ready and packs.state is None
    assert expected in {item.code for item in packs.diagnostics}
    assert sources.plugin.loads == 0


def test_malformed_stage_step_still_rejected_by_config():
    with pytest.raises(ValidationError):
        PipelineConfig.model_validate({"stages": [{"entry": "absent"}]})


@pytest.mark.parametrize("kind", ["directory", "file", "url"])
def test_owned_unavailable_sources_are_never_read(sources, kind, monkeypatch):
    sources.optional_file.write_bytes(bytes([255]))
    if kind == "directory":
        sources.config.packs.sources = [str(sources.free_file.parent)]
        sources.config.lists.sources = []
    elif kind == "url":
        sources.config.packs.sources = [
            str(sources.free_file),
            "https://example.invalid/entry.optional.yaml",
        ]

        def unexpected_fetch(*args, **kwargs):
            pytest.fail("unavailable stage source was fetched")

        monkeypatch.setattr(httpx, "get", unexpected_fetch)

    packs = PackState(sources.config, stages=sources.stages)
    assert packs.ready and packs.state.lists_loaded == 1
    assert set(packs.state.stages) == {"free"}
    assert [d.code for d in packs.diagnostics] == ["NLS-PACK-007"]
    assert sources.plugin.loads == 0


async def annotations(stub, pipeline):
    response = await stub.RunPipeline(
        nlp_pb2.RunPipelineRequest(text=TEXT, language="en", pipeline=pipeline)
    )
    return {item.type for item in doc_from_proto(response.document).annset("")}


async def assert_refused(stub, reason):
    with pytest.raises(grpc.aio.AioRpcError) as failure:
        await annotations(stub, "optional")
    assert failure.value.code() == grpc.StatusCode.FAILED_PRECONDITION
    assert reason in failure.value.details()


@pytest.mark.asyncio
async def test_loopback_service_paths_and_entitlement_transitions(sources, monkeypatch):
    packs = PackState(sources.config, stages=sources.stages)
    app = create_app(config=sources.config, packs=packs)
    registry = EngineRegistry(sources.config)
    engine_calls = []

    def tokenize(text, language, ops):
        engine_calls.append(text)
        return EngineResult(tokens=[Token(text=text, char_start=0, char_end=len(text))])

    monkeypatch.setattr(registry.get_engine("stanza"), "analyze", tokenize)
    server = grpc.aio.server()
    nlp_pb2_grpc.add_NlpServiceServicer_to_server(
        NlpServicer(sources.config, registry, packs), server
    )
    port = server.add_insecure_port("localhost:0")
    await server.start()
    try:
        async with (
            grpc.aio.insecure_channel(f"localhost:{port}") as channel,
            httpx.AsyncClient(
                transport=httpx.ASGITransport(app=app), base_url="http://test"
            ) as client,
        ):
            stub = nlp_pb2_grpc.NlpServiceStub(channel)
            before = await stub.GetStatus(nlp_pb2.StatusRequest())
            assert before.ready and before.pack_state.lists_loaded == 1
            assert [d.code for d in before.pack_state.diagnostics] == ["NLS-PACK-007"]
            await assert_refused(stub, "entitlement missing")
            assert engine_calls == []
            assert {"Lookup", "marker_free"} <= await annotations(stub, "free")
            assert (await client.get("/readyz")).json() == {"status": "ready"}
            expected = {
                "status": "ok",
                "licensed": False,
                "reason": "entitlement missing",
            }
            assert (await client.get("/health")).json() == expected
            assert (await client.get("/healthz")).json() == expected

            sources.plugin.reason = None
            assert "marker_optional" in await annotations(stub, "optional")
            assert sources.plugin.loads == 1
            assert (await client.get("/health")).json() == {
                "status": "ok",
                "licensed": True,
                "reason": None,
            }
            granted = await stub.GetStatus(nlp_pb2.StatusRequest())
            assert granted.ready and not granted.pack_state.diagnostics

            sources.free_file.write_text("malformed", encoding="utf-8")
            response = await stub.ReloadPacks(nlp_pb2.ReloadPacksRequest())
            assert (
                not response.applied
                and response.state_id == granted.pack_state.state_id
            )
            assert [d.code for d in response.diagnostics] == [
                "NLS-PACK-010",
                "NLS-PACK-001",
                "NLS-PACK-004",
            ]
            assert "marker_optional" in await annotations(stub, "optional")

            sources.plugin.reason = "entitlement expired"
            await assert_refused(stub, "entitlement expired")
            assert {"Lookup", "marker_free"} <= await annotations(stub, "free")
            after = await stub.GetStatus(nlp_pb2.StatusRequest())
            assert (
                after.ready and after.pack_state.state_id == granted.pack_state.state_id
            )
            assert after.pack_state.lists_loaded == 1
            assert after.pack_state.packs_loaded == 1
            assert [d.code for d in after.pack_state.diagnostics] == [
                "NLS-PACK-001",
                "NLS-PACK-004",
                "NLS-PACK-007",
            ]
            assert "entitlement expired" in after.pack_state.diagnostics[-1].message
            assert (await client.get("/health")).json()[
                "reason"
            ] == "entitlement expired"
    finally:
        await server.stop(None)


@pytest.mark.asyncio
async def test_ordinary_maintenance_keeps_the_legacy_health_response(sources):
    sources.plugin.reason = "maintenance"
    sources.plugin.licence_managed = False
    packs = PackState(sources.config, stages=sources.stages)
    app = create_app(config=sources.config, packs=packs)
    async with httpx.AsyncClient(
        transport=httpx.ASGITransport(app=app), base_url="http://test"
    ) as client:
        assert (await client.get("/healthz")).json() == {"status": "ok"}
        assert (await client.get("/health")).status_code == 404
    assert packs.ready
    assert packs.pipeline_unavailability(sources.config.pipelines["optional"]) == (
        "stage 'optional' unavailable: maintenance"
    )


@pytest.mark.asyncio
async def test_grant_waits_for_valid_stage_references(sources):
    sources.config.pipelines["optional"].stages[0] = StageRef(
        stage="optional", entry="wrong"
    )
    packs = PackState(sources.config, stages=sources.stages)
    original = packs.state
    sources.plugin.reason = None
    await packs.refresh_stage_availability()
    assert packs.state is original
    assert [d.code for d in packs.diagnostics] == ["NLS-PACK-004"]
    assert "has no valid snapshot" in packs.pipeline_unavailability(
        sources.config.pipelines["optional"]
    )
