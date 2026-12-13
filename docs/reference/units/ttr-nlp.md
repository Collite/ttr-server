# ttr-nlp

The open Python library of the NLP layer: the annotation model, gazetteer lists, the Czech morphology runtime,
pipeline stage discovery and clients for the [nlp](nlp.md) service. The distribution is `ttr-nlp`, imported as
`ttrnlp`. The nlp front runs it in-process; it is model-free, which is what lets the engine-free front host it. It sits
in the [understanding layer](../../overview/understanding.md#nlp). Each deployment supplies its own lists and stage
sources; the rule stage is a commercial module.

## Modules

| Module | What it holds |
|---|---|
| `ttrnlp.doc` | the annotation model: engine JSON → gatenlp `Document`; `Document ⇄ proto` |
| `ttrnlp.gazetteer` | list interchange and the `Lookup` annotation |
| `ttrnlp.packs` | list and stage-source loading, diagnostics and validation |
| `ttrnlp.stages` | the `ttrnlp.stages` entry-point group and the `Stage` protocol |
| `ttrnlp.morph` | the Czech morphology runtime: tokenizer, snapshot and overlay loader, annotator, lemma gazetteer; lookups only, no new dependencies |
| `ttrnlp.client` | `NlpClient` (gRPC, `[grpc]` extra) and the HTTP engine-adapter clients (`[http]` extra) |
| `ttrnlp.cli` | the `ttr-nlp` command |

## Gazetteer lists

One YAML file is one list, and `matching` is a property of the list: the mode decides what the trie is keyed on, so
two modes over one vocabulary are two files.

```yaml
list: hartland-entity-aliases     # id, [a-z0-9-]+
version: 1
matching: ci                      # exact | ci | lemma | fold-diacritics
annotation: Lookup                # optional; the type emitted
source:                           # provenance, required
  world: hartland_us
  origin: "glossary export"
entries:
  - term: store                   # matched on the casefolded token text
    features: { kind: entity_alias, entity: store }
  - term: "sales channel"         # multi-token: matched as a token sequence
    features: { kind: entity_alias, entity: channel }
```

| Mode | Keyed on | Use it for |
|---|---|---|
| `lemma` | the token's `lemma` feature | inflected languages: one entry covers every case form |
| `ci` | the token's text, casefolded | names and keywords whose spelling is stable |
| `fold-diacritics` | the text, casefolded and unaccented | text typed without diacritics |
| `exact` | the raw character run, no tokens | codes and SKUs |

Every emitted annotation carries the entry's `features` plus `source` (the list id) and `matching` (the mode that
fired). Those two names are reserved: an entry that sets one is rejected at load. Matching is deterministic
longest-match: the longest term wins, and what it covers is not matched again. There is no scoring (no thresholds, no
edit distance); a test asserts the gazetteer has none.

```python
from ttrnlp.gazetteer import build_gazetteer, load_list

gazetteer = build_gazetteer([load_list("lists/hartland-entity-aliases.list.yaml")])
added = gazetteer.annotate(doc)                                   # every list, load order
added = gazetteer.annotate(doc, lists=["hartland-entity-aliases"])
```

## `ttr-nlp validate`

```sh
ttr-nlp validate lists/
ttr-nlp validate lists/ stage-sources/ --json
```

The command and the service share the list reader, the installed stages and the diagnostics. It accepts directories,
files and HTTP(S) URLs naming one file (URL sources need `ttr-nlp[http]`). JSON diagnostics carry `source`, `pack`,
`severity`, `code` and `message`. Exit codes: 0 valid, 1 validation errors, 2 usage or I/O errors.

```python
from ttrnlp.packs import load_sources, validate_sources

diagnostics = validate_sources(["lists/"])
state = load_sources(["lists/", "stage-sources/"], pipelines=config.pipelines)
state.state_id  # the same source bytes give the same reload identity
```

The open validator checks lists and installed stages; a model cross-check belongs to the commercial rule module.

## Pipeline stages

A pipeline runs engines, morphology, gazetteer, then its **stages**, in the order written. A stage is whatever an
installed distribution registers in the `ttrnlp.stages` entry-point group; the loader, the CLI and the nlp runner
reach stages only through that group:

```toml
[project.entry-points."ttrnlp.stages"]
sample = "example_nlp.stage:SampleStage"
```

The entry's value is a zero-argument factory returning an object with:

| Member | What it is |
|---|---|
| `name: str` | the id pipelines use (`stages: [{stage: <name>, …}]`) and the trace `kind` |
| `source_suffixes: tuple[str, ...]` | the source files it owns, e.g. `(".pack.yaml",)`; never `.list.yaml` |
| `load(files) -> (state, diagnostics)` | build an immutable state from its files |
| `check_refs(state, refs) -> diagnostics` | judge a pipeline's entries for this stage (the keys besides `stage`) |
| `run(doc, state, ref) -> StageTrace` | run one entry over a document; `LookupError` if the ref no longer resolves |
| `status(state) -> {str: int}` | counters; `packs_loaded` is summed into `GetStatus.pack_state.packs_loaded` |

Two entries naming one stage, two stages owning one suffix, or a stage claiming `.list.yaml` is a boot error
(`StageError`). A pipeline naming a stage that is not installed fails validation with `NLS-PACK-006`, and the previous
snapshot keeps serving. A source file whose suffix no installed stage owns is one INFO `NLS-PACK-006` and is not read.
`LoadedState.stages` holds each stage's state; `LoadedState.packs` is a read-only view of the `rules` stage's packs
when a rules provider is installed.

A stage may also provide `availability() -> StageAvailability`. It returns `StageAvailability(reason=...)` while
unavailable and `StageAvailability()` when it can run. The loader then skips that stage's files and records one
`NLS-PACK-007` error without invalidating independent stages or lists; when it becomes available, its sources must
pass ordinary validation before it runs. `licence_managed=True` includes the result in service health.

## Talking to the nlp service

```python
from ttrnlp.client import NlpClient

async with NlpClient("nlp:7271") as client:
    result = await client.run_pipeline(
        "Show all stores in Texas",
        pipeline="mentions",
        language="en",
    )
    for lookup in result.document.annset("").with_type("Lookup"):
        print(lookup.features["source"], dict(lookup.features))

    if degraded := result.diagnostic("NLS-NLP-011"):
        print("degraded:", degraded.message)   # an op the active lane cannot route
```

`run_pipeline` returns a gatenlp `Document`, rebuilt from the wire `AnnotatedDocument`, so `annset()`, `with_type()`
and `features` work as they do in-process. `.analyze()`, `.batch_lemmatize()`, `.get_status()` and `.reload_packs()`
are there too. Every call carries a deadline (30 s by default, overridable per call) and none retries: retry policy
belongs to the caller. `reload_packs()` returning `applied=False` is an outcome, not an error: the previous snapshot
is still serving and `state_id` names it.

## Install

```bash
pip install ttr-nlp              # the library
pip install 'ttr-nlp[grpc]'      # + the org.tatrman.nlp.v1 client
pip install 'ttr-nlp[http]'      # + the HTTP engine-adapter clients
```

The wheel carries the generated `org.tatrman.*.v1` stubs, built from `shared/proto` at build time under
`ttrnlp/_proto`. A process that already has `org.tatrman.nlp.v1` importable keeps its own: `ttrnlp.proto` appends the
bundled copy to `sys.path` rather than prepending it. The `gatenlp==1.0.8` pin is checked by `ttrnlp.doc.model`.

## Configuration

A library: no service configuration. The nlp front's settings are on the [nlp page](nlp.md#configuration).

## Build and test

```bash
just test-py ttr-nlp      # pytest
just lint-py ttr-nlp      # ruff
just build-py ttr-nlp     # uv sync --frozen
```

Tag lane `python-nlp/v<x.y.z>` (`publish-python.yml`): a bare tag builds the wheel, `-RELEASE` also publishes it to
PyPI; the tree keeps `version = "0.0.0"` and the workflow injects the version. See
[release lanes](../release-lanes.md) and [release](../../how-to/release.md).
