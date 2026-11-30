# SPDX-License-Identifier: Apache-2.0
"""The author and service validate lists and installed stages the same way."""

from pathlib import Path

import pytest

from ttrnlp.packs.diag import NLS_PACK_004
from ttrnlp.packs.loader import LoadError, load_sources
from ttrnlp.packs.validate import validate_sources

from .test_loader import BAD_PACK, three_good, tree

LISTS = Path(__file__).parent.parent / "fixtures" / "lists"


@pytest.mark.parametrize("kind", ["stage", "list", "both", "missing"])
def test_the_cli_path_and_the_loader_report_the_same_diagnostics(
    tmp_path, kind, installed_probe_stage
):
    bad_stage = tree(tmp_path, {"broken.sample.yaml": BAD_PACK}) / "broken.sample.yaml"
    bad_lists = str(LISTS / "invalid")
    sources = {
        "stage": [str(bad_stage)],
        "list": [bad_lists],
        "both": [str(bad_stage), bad_lists],
        "missing": ["/definitely/not/here"],
    }[kind]
    collected = validate_sources(sources)
    with pytest.raises(LoadError) as raised:
        load_sources(sources)
    assert collected == raised.value.diagnostics


def test_parity_holds_for_pipeline_references_too(tmp_path, installed_probe_stage):
    root = str(three_good(tmp_path))
    pipelines = {"p": {"gazetteer": ["nope"], "rules": [{"pack": "x", "phase": "y"}]}}
    collected = validate_sources([root], pipelines=pipelines)
    with pytest.raises(LoadError) as raised:
        load_sources([root], pipelines=pipelines)
    assert collected == raised.value.diagnostics
    assert {d.code for d in collected} == {NLS_PACK_004}


def test_valid_sources_produce_no_diagnostics_at_all(tmp_path, installed_probe_stage):
    assert validate_sources([str(three_good(tmp_path)), str(LISTS / "valid")]) == []
