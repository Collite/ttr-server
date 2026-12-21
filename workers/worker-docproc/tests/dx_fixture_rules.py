# SPDX-License-Identifier: Apache-2.0
"""The rules the DX fixtures hold to, read from `shared/proto/fixtures/dx` (the one source).

Each function answers the problems it finds in a fixtures tree [dx], as readable lines; none is a pass.
- canonical JSON: `sort_keys`, `indent=2`, `ensure_ascii=False`, one trailing newline;
- the engine type registry: valid against `type-registry.schema.json`, structural only, each schema a valid
  2020-12 schema and named, and the wire samples' payloads valid against their engine type;
- each pack: manifests, type registry and rules valid against their schemas, the family as the file stem, every
  feed member a manifest;
- each pack's content hash: `model/`'s hash in `types/generated/index.json`, each generated file's sha256;
- each pack's golden: NFC texts, section hashes, mention and import spans that slice to what they claim, chunks
  inside and covering their sections, statements valid against their generated schema and matching their span,
  the initial bundle's raw-text spans re-anchored to the golden imports, query units that exist.
"""

from __future__ import annotations

import hashlib
import json
import unicodedata
from collections.abc import Iterator
from pathlib import Path
from typing import Any

import jsonschema
import yaml


def canon(value: Any) -> str:
    return json.dumps(value, sort_keys=True, indent=2, ensure_ascii=False) + "\n"


def canonical(dx: Path) -> list[str]:
    files = [
        *dx.glob("*.json"),
        *dx.glob("schemas/*.json"),
        *dx.glob("types/schemas/*.json"),
        *dx.glob("packs/**/*.json"),
    ]
    bad = []
    for f in sorted(files):
        text = f.read_text(encoding="utf-8")
        if canon(json.loads(text)) != text:
            bad.append(f"{f}: not canonical (re-dump with sort_keys=True, indent=2, ensure_ascii=False)")
    return bad


def _validator(path: Path) -> jsonschema.Draft202012Validator:
    return jsonschema.Draft202012Validator(json.loads(path.read_text(encoding="utf-8")))


def _load(f: Path) -> Any:
    return yaml.safe_load(f.read_text(encoding="utf-8"))


def _schemas(dx: Path) -> dict[str, jsonschema.Draft202012Validator]:
    return {
        n: _validator(dx / "schemas" / f"{n}.schema.json") for n in ("processor-manifest", "type-registry", "rules")
    }


def engine_types(dx: Path) -> tuple[dict[str, jsonschema.Draft202012Validator], list[str]]:
    """The engine registry's types by key, and its problems."""
    problems: list[str] = []
    engine_dir = dx / "types"
    engine = _load(engine_dir / "engine.yaml")
    problems += [
        f"{engine_dir}/engine.yaml: {e.json_path}: {e.message}"
        for e in _schemas(dx)["type-registry"].iter_errors(engine)
    ]
    types: dict[str, jsonschema.Draft202012Validator] = {}
    for t in engine["types"]:
        if t["tier"] != "structural":
            problems.append(f"{engine_dir}/engine.yaml: {t['key']} is not structural")
        sf = engine_dir / t["schema"]
        try:
            jsonschema.Draft202012Validator.check_schema(json.loads(sf.read_text(encoding="utf-8")))
            types[t["key"]] = _validator(sf)
        except (OSError, jsonschema.SchemaError) as e:
            problems.append(f"{sf}: {e}")
    named = {(engine_dir / t["schema"]).name for t in engine["types"]}
    problems += [
        f"{f}: not named in engine.yaml" for f in sorted((engine_dir / "schemas").glob("*.json")) if f.name not in named
    ]
    return types, problems


def _engine_key(types: dict[str, Any], key: str) -> str | None:
    return key if key in types else ("Import" if key.startswith("Import.") else None)


def _payloads(d: Any) -> Iterator[dict[str, Any]]:
    if isinstance(d, dict):
        if "type" in d and "payloadJson" in d:
            yield d
        for v in d.values():
            yield from _payloads(v)
    elif isinstance(d, list):
        for v in d:
            yield from _payloads(v)


def engine_registry(dx: Path) -> list[str]:
    types, problems = engine_types(dx)
    for f in sorted(dx.glob("*.json")):
        for a in _payloads(json.loads(f.read_text(encoding="utf-8"))):
            key = _engine_key(types, a["type"])
            if key:
                problems += [
                    f"{f}: {a['type']}: {e.json_path}: {e.message}"
                    for e in types[key].iter_errors(json.loads(a["payloadJson"]))
                ]
    return problems


def packs(dx: Path) -> list[Path]:
    return sorted(p for p in (dx / "packs").iterdir() if p.is_dir())


def pack_schemas(dx: Path, pack: Path) -> list[str]:
    schemas = _schemas(dx)
    problems: list[str] = []
    manifests = sorted(pack.glob("processors/*.yaml"))
    for name, files in (
        ("processor-manifest", manifests),
        ("type-registry", [pack / "types/registry.yaml"]),
        ("rules", sorted(pack.glob("rules/*.yaml"))),
    ):
        for f in files:
            problems += [f"{f}: {e.json_path}: {e.message}" for e in schemas[name].iter_errors(_load(f))]
    families = {}
    for f in manifests:
        m = _load(f)
        if m["family"] != f.stem:
            problems.append(f"{f}: family {m['family']!r} is not the file stem")
        families[m["family"]] = m
    for feed, members in _load(pack / "pack.yaml")["feeds"].items():
        problems += [f"{pack}/pack.yaml: feed {feed} names no manifest {x!r}" for x in members if x not in families]
    return problems


def pack_hashes(pack: Path) -> list[str]:
    """The content hash ttr-concept's ModelContentHash.of(model/) writes, and each generated file's sha256."""
    problems: list[str] = []
    model = pack / "model"
    h = hashlib.sha256()
    for f in sorted(
        (f for f in model.rglob("*") if f.is_file() and f.suffix in (".ttr", ".ttrm")),
        key=lambda f: f.relative_to(model).as_posix(),
    ):
        h.update(f.relative_to(model).as_posix().encode("utf-8") + b"\0" + f.read_bytes() + b"\0")
    generated = pack / "types/generated"
    index = json.loads((generated / "index.json").read_text(encoding="utf-8"))
    if index["snapshotHash"] != "sha256:" + h.hexdigest():
        problems.append(
            f"{generated}/index.json: snapshotHash is not the content hash of {model} (re-run render-types)"
        )
    listed = {t["file"] for t in index["types"]}
    for t in index["types"]:
        if hashlib.sha256((generated / t["file"]).read_bytes()).hexdigest() != t["sha256"]:
            problems.append(f"{generated}/{t['file']}: sha256 differs from index.json")
    problems += [
        f"{f}: not listed in index.json" for f in sorted(generated.glob("*.schema.json")) if f.name not in listed
    ]
    return problems


def pack_golden(dx: Path, pack: Path) -> list[str]:
    """Every span slices to what it claims; chunks cover their section; statements fit their schema."""
    types, _ = engine_types(dx)
    problems: list[str] = []
    for f in sorted(pack.glob("documents/*")):
        if not unicodedata.is_normalized("NFC", f.read_text(encoding="utf-8")):
            problems.append(f"{f}: not NFC")
    gold = pack / "golden"
    for g in sorted(gold.glob("*/*.expected.json")):
        e = json.loads(g.read_text(encoding="utf-8"))
        sections = {s["id"]: s for s in e["sections"]}
        by_idx = {s["idx"]: s for s in e["sections"]}
        for s in e["sections"]:
            if not unicodedata.is_normalized("NFC", s["text"]):
                problems.append(f"{g}: {s['id']} text is not NFC")
            if s["contentHash"] != "sha256:" + hashlib.sha256(s["text"].encode("utf-8")).hexdigest():
                problems.append(f"{g}: {s['id']} contentHash")

        def slice_of(sid: str, sp: dict[str, int], sections: dict[str, Any] = sections) -> str:
            return str(sections[sid]["text"][sp["start"] : sp["end"]])

        for m in e.get("mentions", []):
            if "Mention" in types:
                p = {k: m[k] for k in ("surface", "concept", "kind", "member") if k in m}
                problems += [f"{g}: {m['id']}: {x.json_path}: {x.message}" for x in types["Mention"].iter_errors(p)]
            if slice_of(m["section"], m["span"]) != m["surface"]:
                problems.append(f"{g}: {m['id']} slices to {slice_of(m['section'], m['span'])!r}, not {m['surface']!r}")
        chunks = e.get("chunks", {}).get("items", [])
        for c in chunks:
            if not 0 <= c["span"]["start"] < c["span"]["end"] <= len(sections[c["section"]]["text"]):
                problems.append(f"{g}: {c['id']} lies outside its section")
        for sid, s in sections.items():
            spans = sorted((c["span"]["start"], c["span"]["end"]) for c in chunks if c["section"] == sid)
            if "chunks" in e and any(b[0] < a[1] for a, b in zip(spans, spans[1:], strict=False)):
                problems.append(f"{g}: chunks of {sid} overlap")
            if "chunks" in e and any(
                not ch.isspace() and not any(a <= i < b for a, b in spans) for i, ch in enumerate(s["text"])
            ):
                problems.append(f"{g}: chunks of {sid} leave text uncovered")
        for st in e.get("statements", []):
            schema = _validator(pack / "types/generated" / (st["type"].replace("[", ".").rstrip("]") + ".schema.json"))
            problems += [f"{g}: {st['id']}: {x.json_path}: {x.message}" for x in schema.iter_errors(st["payload"])]
            for sp in st["payload"]["spans"]:
                if by_idx[sp["unitId"]]["text"][sp["start"] : sp["end"]] != st["payload"]["verbatim"]:
                    problems.append(f"{g}: {st['id']} verbatim is not its span's text")
        # the initial bundle's raw-text spans re-anchor to the golden import spans (the split must agree)
        doc = e["document"]
        reg = json.loads((pack / "registrations" / (doc.rsplit(".", 1)[0] + ".json")).read_text(encoding="utf-8"))
        raw = (pack / reg["contentRef"]).read_text(encoding="utf-8")
        for imp in e.get("imports", []):
            key = _engine_key(types, imp["type"])
            if key:
                problems += [
                    f"{g}: {imp['id']}: {x.json_path}: {x.message}" for x in types[key].iter_errors(imp["payload"])
                ]
        for b, imp in zip(reg.get("initialBundle", []), e.get("imports", []), strict=False):
            rs = b["spans"][0]
            if raw[rs["start"] : rs["end"]] != slice_of(imp["section"], imp["span"]):
                problems.append(f"{g}: {imp['id']} does not slice to its bundle span's raw text")
    ids = {
        s["id"] for g in gold.glob("*/*.expected.json") for s in json.loads(g.read_text(encoding="utf-8"))["sections"]
    }
    for q in sorted(gold.glob("*/queries.yaml")):
        for x in _load(q)["queries"]:
            problems += [f"{q}: {x['id']} names no golden unit {u}" for u in x["expect"]["units"] if u not in ids]
    return problems
