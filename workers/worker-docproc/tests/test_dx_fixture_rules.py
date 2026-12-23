# SPDX-License-Identifier: Apache-2.0
"""The DX fixtures' own rules, on the one source `shared/proto/fixtures/dx` (`dx_fixture_rules`).

Each rule runs on the source and must find nothing; each is also shown to catch a planted fault in a copy.
"""

from __future__ import annotations

import json
import shutil
from pathlib import Path

import pytest

from tests import dx_fixture_rules as rules
from tests.conftest import DX

PACKS = rules.packs(DX)


def test_there_is_a_pack() -> None:
    assert [p.name for p in PACKS] == ["hartland-mini"]


def test_fixtures_are_canonical_json() -> None:
    assert rules.canonical(DX) == []


def test_engine_registry_and_wire_payloads_are_valid() -> None:
    assert rules.engine_registry(DX) == []


@pytest.mark.parametrize("pack", PACKS, ids=lambda p: p.name)
def test_pack_files_are_valid_against_their_schemas(pack: Path) -> None:
    assert rules.pack_schemas(DX, pack) == []


@pytest.mark.parametrize("pack", PACKS, ids=lambda p: p.name)
def test_pack_content_hash_and_generated_files(pack: Path) -> None:
    assert rules.pack_hashes(pack) == []


@pytest.mark.parametrize("pack", PACKS, ids=lambda p: p.name)
def test_pack_golden_spans_and_statements(pack: Path) -> None:
    assert rules.pack_golden(DX, pack) == []


# --- each rule catches a planted fault, in a copy -------------------------------------------------------------------


@pytest.fixture
def dx(tmp_path: Path) -> Path:
    copy = tmp_path / "dx"
    shutil.copytree(DX, copy)
    return copy


def test_a_non_canonical_file_is_found(dx: Path) -> None:
    f = dx / "workItem.json"
    f.write_text(json.dumps(json.loads(f.read_text(encoding="utf-8")), indent=4) + "\n", encoding="utf-8")
    assert [p.split(":")[0] for p in rules.canonical(dx)] == [str(f)]


def test_a_manifest_against_its_schema_is_found_in_each_manifest(dx: Path) -> None:
    pack = dx / "packs/hartland-mini"
    changed = []
    for name, valid, invalid in (
        ("llm-mentions", "profile: reasoning-low", "profile: 7"),
        ("review-extract", "profile: reasoning-low", "profile: 7"),
    ):
        f = pack / "processors" / f"{name}.yaml"
        text = f.read_text(encoding="utf-8")
        assert text.count(valid) == 1
        f.write_text(text.replace(valid, invalid), encoding="utf-8")
        changed.append(str(f))
    found = {p.split(":")[0] for p in rules.pack_schemas(dx, pack)}
    assert found == set(changed)


def test_a_wire_payload_against_its_engine_type_is_found(dx: Path) -> None:
    f = dx / "annotation.mention.json"
    sample = json.loads(f.read_text(encoding="utf-8"))
    found = next(rules._payloads(sample))
    assert rules._engine_key(rules.engine_types(dx)[0], found["type"]) is not None
    found["payloadJson"] = "{}"
    f.write_text(rules.canon(sample), encoding="utf-8")
    problems = rules.engine_registry(dx)
    assert problems != []
    assert all(p.startswith(f"{f}: ") for p in problems)


def test_a_wrong_content_hash_is_found(dx: Path) -> None:
    pack = dx / "packs/hartland-mini"
    model = pack / "model/er.ttrm"
    model.write_text(model.read_text(encoding="utf-8") + "\n", encoding="utf-8")
    assert any("snapshotHash is not the content hash" in p for p in rules.pack_hashes(pack))


@pytest.mark.parametrize("golden", ["claim-001.cs.txt", "review-002.cs.json"])
def test_a_moved_golden_span_is_found(dx: Path, golden: str) -> None:
    pack = dx / "packs/hartland-mini"
    g = pack / "golden/mini-gold-v1" / f"{golden}.expected.json"
    e = json.loads(g.read_text(encoding="utf-8"))
    m = e["mentions"][0]
    m["span"] = {"start": m["span"]["start"] + 1, "end": m["span"]["end"] + 1}
    g.write_text(rules.canon(e), encoding="utf-8")
    assert [p for p in rules.pack_golden(dx, pack) if p.startswith(f"{g}: {m['id']} slices to")] != []
    assert all(p.startswith(str(g)) for p in rules.pack_golden(dx, pack))
