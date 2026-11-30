<!-- SPDX-License-Identifier: Apache-2.0 -->
# ttr-nlp

This Apache-2.0 library provides the Tatrman annotation model, gazetteers,
Czech morphology, pipeline stage discovery and clients for the NLP service.
The Python distribution is `ttr-nlp`, imported as `ttrnlp`.

Each deployment supplies its lists and stage sources. The paid
`ttr-nlp-rules` distribution provides the optional `rules` stage.

## Module map

Full detail in the effort's `architecture.md` §2.

| Module | What it holds |
|---|---|
| `ttrnlp.doc` | Annotation model — engine JSON → gatenlp `Document`; `Document ⇄ proto` (P3) |
| `ttrnlp.gazetteer` | List interchange + `Lookup` annotation (lemma / ci / fold-diacritics / exact) |
| `ttrnlp.packs` | List and stage-source loading, diagnostics and validation |
| `ttrnlp.stages` | The `ttrnlp.stages` entry-point group — the `Stage` protocol a pipeline stage implements |
| `ttrnlp.client` | `NlpClient` (gRPC, `[grpc]`) + the HTTP engine-adapter clients (`[http]`) |
| `ttrnlp.cli` | `ttr-nlp validate` |

## Gazetteer lists

One YAML file is one list, and `matching` is a property of the **list**, not of
an entry — the mode decides what the trie is keyed on, so two modes over one
vocabulary means two files (and a diff that shows which is which).

```yaml
list: dfp-entity-aliases          # id, [a-z0-9-]+
version: 1
matching: lemma                   # exact | ci | lemma | fold-diacritics
annotation: Lookup                # optional; the type emitted
source:                           # provenance, required
  world: dfp
  origin: "glossary@2026-08-01"
entries:
  - term: faktura                 # matched via the token's `lemma` feature
    features: { kind: entity_alias, entity: faktura }
  - term: "obchodní zástupce"     # multi-token: matched as a token sequence
    features: { kind: value_alias, attribute: role, value: obchodni_zastupce }
```

| Mode | Keyed on | Use it for |
|---|---|---|
| `lemma` | the token's `lemma` feature | inflected languages — one entry covers *faktura/faktury/faktuře* |
| `ci` | the token's text, casefolded | names and keywords whose spelling is stable |
| `fold-diacritics` | the text, casefolded and unaccented | text typed without a Czech keyboard (the glossary's `*_ai`) |
| `exact` | the raw character run, no tokens | codes and SKUs (`INV-2026/0042`) |

Every emitted annotation carries the entry's `features` plus `source` (the list
id) and `matching` (the mode that fired). Those two names are **reserved**: an
entry that sets one is rejected at load, because it would erase the provenance of
the annotation it produced.

Matching is deterministic longest-match and nothing else — the longest term wins,
and what it covers is not matched again. **There is no scoring** (NL-17): no
thresholds, no edit distance, no confidence. That line belongs to the world-side
matchers (the glossary service, `lex-matcher-core`, `fuzzy-common`), where a
human can see the thresholds; a test asserts the gazetteer has not grown one.

```python
from ttrnlp.gazetteer import build_gazetteer, load_list

gazetteer = build_gazetteer([load_list("lists/dfp-entity-aliases.list.yaml")])
added = gazetteer.annotate(doc)                      # every list, load order
added = gazetteer.annotate(doc, lists=["dfp-keywords", "dfp-entity-aliases"])
```

## `ttr-nlp validate`

```sh
ttr-nlp validate lists/
ttr-nlp validate lists/ stage-sources/ --json
```

The command and service share the list reader, installed stages and diagnostics.
It accepts directories, individual files and HTTP(S) URLs naming an individual
file. URL sources require `ttr-nlp[http]`. JSON diagnostics keep the wire fields
`source`, `pack`, `severity`, `code` and `message`. Exit codes are 0 for a valid
source, 1 for validation errors and 2 for usage or I/O errors.

```python
from ttrnlp.packs import load_sources, validate_sources

diagnostics = validate_sources(["lists/"])
state = load_sources(["lists/", "stage-sources/"], pipelines=config.pipelines)
state.state_id  # Same source bytes produce the same reload identity.
```

The paid TTR-M model cross-check moved to `ttr-nlp-rules validate --model DIR`
and `ttrnlp_rules.validate.validate_sources(..., model=...)`. The open
`ttr-nlp validate` and `ttrnlp.packs.validate_sources` support lists and
installed stages. Existing PyPI `ttr-nlp==0.10.1` retains the earlier CLI and
Python model option for legacy consumers.

## Pipeline stages — the `ttrnlp.stages` group

A pipeline runs engines → morphology → gazetteer → its **stages**, in the order
written. A stage is whatever an installed distribution registers in the
`ttrnlp.stages` entry-point group; the loader, the CLI and the `nlp` runner reach
stages through that group. An extension registers its own factory, for example

```toml
[project.entry-points."ttrnlp.stages"]
sample = "example_nlp.stage:SampleStage"
```

**What a distribution must provide:** one entry whose value is a zero-argument
factory returning an object with

| Member | What it is |
|---|---|
| `name: str` | the id pipelines use (`stages: [{stage: <name>, …}]`) and the trace `kind` |
| `source_suffixes: tuple[str, ...]` | the source files it owns, e.g. `(".pack.yaml",)`; never `.list.yaml` |
| `load(files) -> (state, diagnostics)` | build an **immutable** state from its files; diagnostics as everywhere else |
| `check_refs(state, refs) -> diagnostics` | judge a pipeline's entries for this stage (the keys besides `stage`) |
| `run(doc, state, ref) -> StageTrace` | run one entry over a document; `LookupError` if the ref no longer resolves |
| `status(state) -> {str: int}` | counters; `packs_loaded` is summed into `GetStatus.pack_state.packs_loaded` |

Two entries naming one stage, two stages owning one suffix, or a stage claiming
`.list.yaml` is a boot error (`StageError`). A pipeline naming a stage that is not
installed fails validation with **`NLS-PACK-006`** — fail-all, the previous
snapshot keeps serving. A source file whose `x.<kind>.yaml` suffix no installed
stage owns is one INFO `NLS-PACK-006` and is not read. `LoadedState.stages` holds
each stage's state; `LoadedState.packs` is a read-only view of the `rules` stage's
packs when an external rules provider is installed.

A stage may also provide `availability() -> StageAvailability` from
`ttrnlp.stages`. Return `StageAvailability(reason=...)` while the stage is
unavailable and `StageAvailability()` when it can load and run. For example, a
stage under maintenance can report `reason="fixture catalogue rebuilding"`.
The loader skips that stage's files and records one **`NLS-PACK-007`** error
without invalidating independent stages or lists. When the stage becomes
available, its sources and references must pass ordinary validation before
it can run. Entitlement-aware stages can set `licence_managed=True` in both
observations to include their result in service health.

## Talking to the `nlp` service

```python
from ttrnlp.client import NlpClient

async with NlpClient("nlp:7271") as client:
    result = await client.run_pipeline(
        "Zobraz všechny faktury od zákazníka Microsoft",
        pipeline="query-patterns",
        language="cs",
    )

    for pattern in result.document.annset("").with_type("QueryPattern"):
        print(pattern.features["query"], dict(pattern.features))

    if degraded := result.diagnostic("NLS-NLP-011"):
        print("degraded:", degraded.message)   # an op the active lane cannot route
```

`run_pipeline` returns a **`Document`**, not a wire message — that is the client's
whole reason to exist. The rpc answers with an `AnnotatedDocument` (nested
`FeatureValue` oneofs, features as dotted keys); the client turns it back into the
same gatenlp `Document` the service was holding, so `annset()`, `with_type()` and
`features` all work as they do in-process.

`.analyze()`, `.batch_lemmatize()`, `.get_status()` and `.reload_packs()` are there
too. Every call carries a deadline (30s by default, per-call overridable) and
**none of them retries** — retry policy belongs to the caller, because a batch job
and an interactive request want opposite answers, and `nlp-mcp` already has a
circuit breaker.

`reload_packs()` returning `applied=False` is an outcome, not an error: the
previous snapshot is still serving and `state_id` names it.

Needs the `[grpc]` extra.

## Install

```bash
pip install ttr-nlp              # PyPI distribution
pip install 'ttr-nlp[grpc]'      # + the org.tatrman.nlp.v1 client
pip install 'ttr-nlp[http]'      # + the HTTP engine-adapter clients
```

`[grpc]` is enough on its own: the wheel **carries the generated
`org.tatrman.*.v1` stubs**, built from `shared/proto` at build time and shipped
under `ttrnlp/_proto`. There is nothing to generate after installing, and the
extra's `grpcio`/`protobuf` do not contain them.

A process that already has `org.tatrman.nlp.v1` importable — `services/nlp` and
its own generated tree — keeps using its own: `ttrnlp.proto` appends the bundled
copy to `sys.path` rather than prepending it, so there is never a second
importable copy of one generated module for protobuf's descriptor pool to
collide over. In a source checkout `generated/` is on `pythonpath` and the
bundled copy is not consulted at all.

The annotation and gazetteer runtime is model-free. The
`gatenlp==1.0.8` annotation-model pin is checked by `ttrnlp.doc.model`.

**Local patches to gatenlp: none.**

## Dev

From the repo root:

```bash
just test-py shared/libs/python/ttr-nlp     # pytest
just lint-py shared/libs/python/ttr-nlp     # ruff
just build-py shared/libs/python/ttr-nlp    # uv sync --frozen
```

`just test-py ttr-nlp` (bare module name) resolves too.

## Publishing

Tag lane **`python-nlp/v<x.y.z>-RELEASE`** → `.github/workflows/publish-python.yml`
→ PyPI via Trusted Publishing. The repo tree keeps `version = "0.0.0"`; the
workflow injects the version from the tag. Bare tags (no `-RELEASE`) build but do
not publish. See the repo's `PUBLISHING.md`.

[python-gatenlp]: https://github.com/GateNLP/python-gatenlp
