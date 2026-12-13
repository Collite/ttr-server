# ttr-morph

The editorial side of the morphology layer: the Czech paradigm engine, the lexicon importers, the snapshot compiler,
the gazetteer exporters and the eval harness. Its runtime counterpart is `ttrnlp.morph` in [ttr-nlp](ttr-nlp.md): the
wheel looks forms up; this package decides what the forms are. Nothing here runs at query time. It sits in the
[understanding layer](../../overview/understanding.md#morphology).

## Interfaces

The package is not published to PyPI; it stays at version `0.0.0`. Its outputs are:

- **the snapshot**, released on the tag lane `morph/v<x.y.z>` by `publish-morph.yml`: `cs.morph.snap` (the body), one
  `*.morph.part` member file per share-alike layer, and `NOTICE-morph.md`, as GitHub release assets on a `-RELEASE`
  tag. The nlp front loads them from a mounted volume ([nlp: Czech morphology](nlp.md#czech-morphology));
- **the image `ghcr.io/collite/nlp-morph-tools`** (`:<version>` and `:latest`), the CLI in a container, so a world
  repository can validate its own layer files without a Python checkout:

```bash
docker run --rm -v "$PWD:/work" ghcr.io/collite/nlp-morph-tools:latest \
    validate /work/entities.morph.yaml
```

[morph-studio](morph-studio.md) imports the enrichment cascade (`ttrmorph.enrich.guesser`, `ttrmorph.enrich.llm`,
`ttrmorph.enrich.cascade`), which runs with no database, app or network.

### Python API

```python
from ttrmorph.engine import generate, classify, fold

generate("tržba", "žena")            # -> {("tržby", "Case=Gen|Gender=Fem|Number=Sing"), ...}
classify({"Case=Nom|Gender=Fem|Number=Sing": "tržba", ...})   # -> ("žena", ())
```

`generate` expands a lemma through a pattern (*vzor*). `classify` is its inverse: an importer asks which (vzor, flags)
reproduces a scraped table exactly, and a table no pattern reproduces becomes a full-form entry with a diagnostic. The
enrichment loop uses the same inverse to auto-validate a proposal. `fold` is re-exported from the wheel, so the
compiler and the runtime fold identically.

All the Czech is in the tables: `src/ttrmorph/seed/data/cs/vzory.yaml` holds the patterns, flags, sub-vzor inventory
and spelling rules, and a test asserts the driver in `src/ttrmorph/engine/` contains no Czech letter. The driver
implements six flag kinds:

| kind | flag | what it covers |
|---|---|---|
| `stem-allomorph` | `fleeting-e` | pes/psa, píseň/písně, matka/matek |
| `stem-vowel-map` | `shorten` | dům/domu, sníh/sněhu |
| `stem-final-map` | `palatal` | matka/matce, Praha/Praze, vlk/vlci |
| `stem-strip` | `foreign-stem` | cyklus/cyklu |
| `invariant` | `indeclinable` | atašé |
| `add-lemma` | `acronym` | ČEZ/ČEZu and "od ČEZ" |

## Layer files

A **layer** is a YAML file of entries: the editorial truth the snapshot is compiled from.

```yaml
layer: core-hand            # id, [a-z0-9-]+
version: 1
language: cs
license: suite              # suite | CC-BY-SA-4.0 | world:<id>
attribution: null           # required (and complete) for share-alike layers
entries:
  - lemma: tržba            # compact form: a pattern, expanded by the engine
    upos: NOUN
    vzor: žena
    flags: []               # fleeting-e | shorten | palatal | foreign-stem |
                            #   indeclinable | acronym | subvzor:<name>
    rank: 3                 # optional; the frequency table fills it otherwise
    provenance: manual      # wiktionary | cac | manual | llm

  - lemma: být              # explicit form: irregulars, importer misses
    upos: AUX
    provenance: manual
    forms:
      - { form: jsem, feats: "Mood=Ind|Number=Sing|Person=1|Tense=Pres" }

  - lemma: abych
    upos: SCONJ
    provenance: manual
    parts: [aby, bych]      # decomposition
    forms: [{ form: abych, feats: "Mood=Cnd|Number=Sing|Person=1" }]

  - lemma: nemoc
    upos: NOUN
    vzor: kost
    ne_exception: true      # the runtime's ne-/nej- strip must not touch it
    provenance: manual
```

- **Entry identity is `(lemma, upos)`**, and a later layer replaces an earlier one whole. Unknown keys are refused.
  `provenance` is required on every entry.
- **`vzor` and `forms` together**: if the pattern regenerates the forms, the pattern expands; if not, the forms win,
  the pattern is dropped, and `LM-MORPH-005` is reported.
- **`provisional`** marks an unverified generated entity name: legal only in a world overlay, refused in a core
  compile with `LM-MORPH-003`.
- **Share-alike layers** (`CC-BY-SA-4.0`) may hold only `wiktionary` and `cac` entries and must carry a complete
  `attribution:` block (source, url, license, license_url, extracted, transformation); both are `LM-MORPH-004` errors.
  Such a layer compiles into its own member file (e.g. `core-kaikki.morph.part`) with its own section in
  `NOTICE-morph.md`. The runtime takes the leading run of snapshot files as one core and the rest as world overlays.

The repository lexicon is in `lexicon/cs/`. **The compile order is the precedence order**, and it lives in
`lexicon/cs/LAYERS` (`core-cac`, `core-kaikki`, `core-hand`); the recipes and the release lane read that file. Never
compile a glob.

## CLI

```bash
uv run ttr-morph generate tržba žena
uv run ttr-morph generate matka žena --flag palatal --flag fleeting-e
uv run ttr-morph classify some-table.yaml
uv run ttr-morph vzory

uv run ttr-morph validate <layer files>
uv run ttr-morph compile <layer files in LAYERS order> -o dist/cs.morph.snap \
    --snapshot-version 0.1.0 --freq lexicon/cs/cac-freq.tsv
uv run ttr-morph compile world.morph.yaml -o hartland_us.morph.overlay --overlay --world hartland_us

uv run ttr-morph eval --snapshot dist/cs.morph.snap                 # named cases + target coverage
uv run ttr-morph eval --snapshot dist/cs.morph.snap --cac <UD-dir>  # + the corpus metrics
uv run ttr-morph expand-lists <lists-dir> --config export-morph.yaml --snapshot dist/cs.morph.snap
```

Other subcommands: `split` (freeze the corpus partition, see below), `import-kaikki` (a layer from a kaikki.org
Wiktionary extract), `import-cac` (attested forms and the frequency table, train side only), `bootstrap` (the
enrichment cascade in bulk over target word lists).

Exit codes: `0` the question had an answer or the files are valid, `1` the answer is no or the files carry errors, `2`
the command could not run as asked. `--json` emits diagnostics in the same five-field shape as `ttr-nlp validate`.

From the repo root, the recipes wrap validate, compile and eval over `LAYERS`; see
[run the evals](../../how-to/run-the-evals.md#morphology).

## Eval

**The frozen split.** UD_Czech-CAC (CC BY-SA 4.0) is the sole eval oracle. `ttr-morph split` partitioned its sentence
ids once into train, dev and test (80/10/10); the manifest is `eval/cac-split.json` (UD_Czech-CAC r2.18, seed
20260811, 19,767 / 2,471 / 2,471 sentences), and `tests/eval/test_frozen_manifest.py` pins its sha256. If that test
fails, restore the file; never write a new literal. The reader enforces the rule: `split` refuses to overwrite the
manifest, `importers.cac.sentences` refuses a sentence outside the side asked for, refuses to run without the
manifest, and refuses the test side unless the caller passes `allow_test=True` in its own source, which only the eval
harness does (`tests/test_test_side_guard.py`).

**The metrics:**

| metric | denominator |
|---|---|
| coverage | every token |
| lemma-in-set accuracy | answered tokens: the gold lemma is somewhere in the set |
| head-of-list accuracy | answered tokens: the gold lemma is first |
| fold-collision rate | answered tokens: the fold index produced two lemmas |

Both denominators are printed. `--cac` produces the full measurement; `--gate` (what the `morph/v*` lane runs) checks
the named acceptance cases in `eval/cases/`, the target-vocabulary coverage and the artifact against
`eval/baseline.json`, and reads no corpus. A case may expect a token to be absent: world vocabulary must not be in the
core artifact. The scorer carries one declared equivalence on the gold side (CAC collapses number in personal and
possessive pronoun lemmas) in `eval/metrics.py`, and every run prints how many tokens it scored that way.

## Known gaps

- Colloquial verb forms (`kupuju`, `kupujou`) are absent from the tables; they belong in the enrichment loop as
  full-form entries.
- `kuře`-type soft-stem neuters whose softness is carried by the citation `ě` need it spelled in the layer file.
- `město`-type locatives after a velar (`v jablku`) need an entry-level narrowing that does not exist.
- The short adjectival plural of `-ová` surnames is not generated.
- Cell-scoped alternations (the `-ec` vocative *otče*; the imperative of `-it` verbs, *koupit* → *kup*) are not
  expressible: `palatal` is stem-level.
- Verb classes `nést`, `brát`, `mazat`, `sázet`, `umřít` have no pattern.
- Adverbs derived from adjectives often rank under the adjective; CAC lemmatizes them to themselves.
- Suppletive plurals: CAC lemmatizes *let* to `rok`; the lexicon says `léto`.

## Configuration

A library and CLI: no service configuration. The classifier leg reads `MORPH_LLM_URL`, `MORPH_LLM_MODEL`,
`MORPH_LLM_API_KEY` and `MORPH_LLM_TIMEOUT_SECONDS` (see [morph-studio](morph-studio.md#configuration)).

## Build and test

```bash
just lint-py ttr-morph
just test-py ttr-morph
```

`ttr-nlp` is an editable path dependency. See [build and test](../../how-to/build-and-test.md) and
[release lanes](../release-lanes.md).
