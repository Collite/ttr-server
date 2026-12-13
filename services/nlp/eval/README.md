# nlp evaluation

The evaluation harness of the nlp service: a hand-curated Czech corpus and a runner that scores every engine on it.
How to run it, and the emulation-quality recipe, are in
[run the evals](../../../docs/how-to/run-the-evals.md#nlp-emulation-quality).

## Corpus

`corpus/seed.jsonl` holds 50 Czech questions with expected tokens, lemmas, POS and entities. The line format is in
[`SCHEMA.md`](SCHEMA.md).

To add a case:

1. Add a JSON line to `corpus/seed.jsonl`.
2. Check that `charStart`/`charEnd` are correct.
3. Include at least tokens and entities.

## Running

From `services/nlp`, against a running front:

```bash
uv run python eval/run_eval.py --url http://localhost:7270 \
    --output-json eval/reports/metrics.json \
    --output-md eval/reports/report.md
```

`--emulation-quality` scores the LLM-emulated engine against the golden and against the incumbent engine; the recipe
`just eval-nlp-emulation-quality` wraps it. Reports land in `reports/`.

## Metrics

- **Token F1**: tokenization, with character-offset alignment
- **Lemma accuracy**: exact lemma match rate
- **POS F1**: Universal Dependencies POS tag F1
- **NER F1**: named entity span F1
- **Alignment ambiguity rate**: how often engines tokenize the same input differently

## Files

- `run_eval.py`: reads the corpus, calls the service in `COMPARE` mode, computes per-engine metrics. A case whose
  asserted ops are routed to the LLM-emulated engine is reported as skipped in the default run.
- `corpus/`: JSONL corpus files.
- `offline-config.yaml`: the front's config for `docker-compose.offline.yml`.
- `reports/`: generated reports.
