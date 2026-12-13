# Run the evals

The understanding layer has three eval families: grounding (chrono, geo, money), NLP emulation quality, and the
morphology snapshot. Each section says what the recipe needs and how to read the result. The gating service-level
conformance tier (`just conformance-service-level`) is separate; see
[run the conformance suite](run-conformance.md).

| Recipe | Needs | Gating in CI |
|---|---|---|
| `just eval-grounding-test` | Python 3.11+, network once for the pinned test deps | yes, inside `just conformance-service-level` |
| `just eval-grounding-build` | Python 3 | no |
| `just eval-grounding` | a deployed grounding stack | no |
| `just eval-nlp-emulation-quality` | an nlp front with the LLM-emulated engine on, and an LLM gateway | no |
| `just morph-validate`, `just morph-compile`, `just morph-eval` | uv | in the `morph/v*` release lane |

## Grounding

The corpus is in `eval/grounding/corpus/`: `grounding-cases.json` (the bulk tier, one case per span, asserted at the
`GroundingResult` level), `e2e-cases.json` (asserted on the final SQL condition) and `supplemental.json`. The case
format is in [`eval/grounding/SCHEMA.md`](https://github.com/Collite/ttr-server/blob/master/eval/grounding/SCHEMA.md).

### 1. Check the corpus and the scoring logic (no services)

```bash
just eval-grounding-test
```

It creates `eval/grounding/.venv` on the first run, installs the pinned `requirements-test.txt` once, and runs
`eval/grounding/tests/`: corpus validity and the pure report logic. Green means the corpus is well-formed and the
scoring is unchanged.

### 2. Regenerate the bulk corpus after editing a service corpus

The bulk corpus is consolidated from `services/{chrono,geo,money}/src/test/resources/corpus` plus `supplemental.json`.
After editing either:

```bash
just eval-grounding-build
just eval-grounding-test
```

Commit the regenerated `grounding-cases.json`; the runner reads the committed file.

### 3. Run the live eval against a deployed stack

The bulk tier calls [grounding-mcp](../reference/units/grounding-mcp.md) (`ground_time`, `ground_geo`,
`ground_money`), one call per span. The e2e tier posts each case to an agent chat endpoint (`POST /v2/session`, then
`POST /v2/chat`); this repo ships no such endpoint, so skip it unless you have one.

1. Install the runner's own dependencies into the venv from step 1 (the recipe does not install them):

    ```bash
    eval/grounding/.venv/bin/pip install 'httpx>=0.27' 'mcp>=1.2'
    ```

2. Make grounding-mcp reachable on `localhost:7153` (for example with a port-forward to its Service).

3. Run the bulk tier. `just eval-grounding` runs the runner with its defaults (grounding-mcp at
   `http://localhost:7153/mcp`, the agent at `http://localhost:7999`, both tiers). To pass options, call the runner
   directly:

    ```bash
    cd eval/grounding
    .venv/bin/python run_eval.py --skip-e2e \
        --grounding-url http://localhost:7153/mcp \
        --models accounting-period,calendar,money-domestic,money-fx,money-native,geo-brno-praha
    ```

    `--models` lists the model fixtures the deployed metadata can serve; cases for other fixtures are reported as
    `skipped:model-unavailable` instead of failing. `--only <substring>` filters by case id. `--pass-gate` and
    `--llm-gate` change the thresholds.

### Read the result

The runner prints the report and writes `eval/grounding/reports/metrics.json` and `report.md`. The report gives, for
the bulk tier, the pass rate, the outcome distribution, the rules rate against the LLM-fallback rate, and latency
p50/p95/p99; for the e2e tier, the pass rate. The command exits 1 when the bulk pass rate is below 80% or the
LLM-fallback rate is above 10%, and 0 otherwise.

`eval/grounding/dashboards/` holds a Grafana dashboard and an alert rule over the services' grounding metrics; see
its [README](https://github.com/Collite/ttr-server/blob/master/eval/grounding/dashboards/README.md).

## NLP emulation quality

This measures the LLM-emulated engine against the golden corpus (`services/nlp/eval/corpus/seed.jsonl`, 50 Czech
questions) and against the real engine it stands in for. It needs a running nlp front with the emulated engine enabled
and routed (see [nlp](../reference/units/nlp.md#llm-emulated-engine)) and a reachable LLM gateway, so it never gates.

1. Make the front's HTTP port reachable, for example on `localhost:7270`.
2. Run the recipe; the arguments are positional (URL, then the Markdown output path relative to `services/nlp`):

    ```bash
    just eval-nlp-emulation-quality http://localhost:7270
    ```

3. Read `services/nlp/eval/reports/emulation-quality.md` (and `.json`). Agreement with the incumbent engine decides
   whether an estate can turn emulation on; agreement with the golden says whether either engine is good.

The same harness without `--emulation-quality` scores every engine on the corpus in `COMPARE` mode; there is no recipe
for it. Run it from `services/nlp`:

```bash
cd services/nlp
uv run python eval/run_eval.py --url http://localhost:7270 \
    --output-json eval/reports/metrics.json --output-md eval/reports/report.md
```

The metrics are token F1, lemma accuracy, UPOS F1, NER span F1 and the alignment ambiguity rate; see
[`services/nlp/eval/README.md`](https://github.com/Collite/ttr-server/blob/master/services/nlp/eval/README.md).

## Morphology

The layer files are in `shared/libs/python/ttr-morph/lexicon/cs/`, compiled in the order of
`lexicon/cs/LAYERS`. These are the recipes the release lane runs too.

1. Validate the layer files (schema, licence boundary, whether each declared pattern regenerates its forms):

    ```bash
    just morph-validate                        # every layer in LAYERS
    just morph-validate 'path/to/*.yaml'       # a subset
    ```

2. Compile the snapshot into `dist/morph/` (`cs.morph.snap`, the `*.morph.part` member files, `NOTICE-morph.md`).
   The version is the `morph/v*` tag being rehearsed:

    ```bash
    just morph-compile 0.1.0
    ```

3. Measure the compiled snapshot:

    ```bash
    just morph-eval                  # named acceptance cases + target coverage
    just morph-eval <UD-CAC-dir>     # + the corpus metrics on the frozen test side
    just morph-eval "" gate          # the release gate: cases, coverage, baseline
    ```

    `morph-eval` refuses with exit 2 when nothing is compiled.

### Read the result

Every `ttr-morph` command exits 0 when the files are valid or the check passed, 1 when it found errors or the gate
failed, 2 when it could not run as asked. The corpus run prints coverage over every token and lemma-in-set,
head-of-list and fold-collision rates over answered tokens; see [ttr-morph: eval](../reference/units/ttr-morph.md#eval).
