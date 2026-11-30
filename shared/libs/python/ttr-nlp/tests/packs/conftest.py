# SPDX-License-Identifier: Apache-2.0

import pytest

from .probe_stage import probe_stages


@pytest.fixture
def installed_probe_stage(monkeypatch):
    monkeypatch.setattr("ttrnlp.packs.loader.installed_stages", probe_stages)
