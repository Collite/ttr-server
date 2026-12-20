# SPDX-License-Identifier: Apache-2.0
"""The Stanza backend serves from the models in its image and asks the internet for nothing.

The server runs here against a stand-in `stanza` module (the real one is gigabytes), so what
is held is the argument: Stanza's own default fetches an index when a pipeline is built.
"""

from __future__ import annotations

import importlib.util
import sys
from pathlib import Path
from types import ModuleType, SimpleNamespace

import pytest

_SERVER = Path(__file__).parents[2] / "backends" / "stanza" / "server.py"


@pytest.fixture
def backend(monkeypatch):
    built = []
    stanza = ModuleType("stanza")
    stanza.__version__ = "0.0.0"

    def pipeline(**kwargs):
        built.append(kwargs)
        return lambda text: SimpleNamespace(sentences=[], ents=[], entities=[])

    stanza.Pipeline = pipeline
    monkeypatch.setitem(sys.modules, "stanza", stanza)
    monkeypatch.setenv("STANZA_KEEP_THP", "1")  # leave this process's memory setting alone
    spec = importlib.util.spec_from_file_location("stanza_backend_server", _SERVER)
    module = importlib.util.module_from_spec(spec)
    # Registered for pydantic, which resolves the string annotations through it.
    monkeypatch.setitem(sys.modules, spec.name, module)
    spec.loader.exec_module(module)
    return module, built


@pytest.mark.parametrize("language", ["cs", "en"])
def test_a_pipeline_is_built_without_any_download(backend, language):
    module, built = backend
    for _ in range(2):
        answer = module.analyze(module.AnalyzeRequest(text="faktury", language=language))
        assert answer["modelVersion"] == "stanza-0.0.0"
    assert len(built) == 1
    assert built[0]["lang"] == language
    assert built[0]["model_dir"] == module.MODEL_DIR
    assert "download_method" in built[0] and built[0]["download_method"] is None
