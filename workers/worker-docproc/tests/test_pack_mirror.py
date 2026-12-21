# SPDX-License-Identifier: Apache-2.0
"""The frozen Kotlin/Python seam: the one fixture source, the packaged copies held to it, and canonical content."""

import json
import unicodedata
from pathlib import Path

from docproc.sdk.models import Processor, ProcessorRole, canonical
from tests.conftest import DX, WORKER

FIXTURES = DX


def files(root: Path) -> dict[str, bytes]:
    return {p.relative_to(root).as_posix(): p.read_bytes() for p in root.rglob("*") if p.is_file()}


def test_packaged_engine_registry_identical() -> None:
    """The worker packages the structural registry (`_data/types`): it is the source's `types`, byte for byte."""
    assert files(FIXTURES / "types") == files(WORKER / "src/docproc/_data/types"), "packaged engine registry drift"


def test_pack_canonical_and_nfc() -> None:
    pack = FIXTURES / "packs/hartland-mini"
    for path in pack.rglob("*.json"):
        assert path.read_text() == canonical(json.loads(path.read_text())), path
    for path in (pack / "documents").iterdir():
        assert unicodedata.is_normalized("NFC", path.read_text()), path


def test_packaged_schemas_identical() -> None:
    assert files(FIXTURES / "schemas") == files(WORKER / "src/docproc/_data/schemas")


def test_processor_strict_roundtrip() -> None:
    import yaml

    text = (FIXTURES / "packs/hartland-mini/processors/chunk-recursive.yaml").read_text()
    manifest = yaml.safe_load(text)
    p = Processor(
        family=manifest["family"],
        version=str(manifest["version"]),
        version_hash="sha256:test",
        kind=manifest["kind"],
        host=manifest["host"],
        role=ProcessorRole.ROLE_PRIMARY,
        manifest_yaml=text,
    )
    assert Processor.strict(p.dump()) == p
