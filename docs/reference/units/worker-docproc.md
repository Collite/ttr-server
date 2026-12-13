# worker-docproc

A stateless Python worker for deterministic document processing. It takes work items from a queue, runs one
processor kind on a document's units (import, lemmatize, classify, NLP extraction, diff, chunk, link, rules,
record ETL), validates the outputs and loads them back as annotations. It is not on the
[governed query path](../../overview/query-path.md): it serves an external document-warehouse pipeline, which owns
the queue, the document store and the processor registry. This page describes the interface the worker expects from
those services.

## Interfaces

| Interface | Port | Notes |
|---|---|---|
| HTTP | 7310 (`DOCPROC_HTTP_PORT`) | probes only |

What the worker consumes:

| Dependency | Setting | Protocol | Used for |
|---|---|---|---|
| Pipeline database | `PIPELINE_DB_URL` | PostgreSQL with `pgmq` | work queues `work_<family>` and `work_<family>_hi` (the `_hi` queue is polled first), run artefacts, staged run sections (`pipeline.run_sections`) and completions |
| Document store | `DOCWH_STORE_URL` | HTTP | `GET /units/{id}`, `GET /annotations`, `GET /sources`, `GET /sources/{id}/units`, `GET /pages/{id}`, `POST /findSimilar`, `POST /load/annotations`, `POST /load/lemmas` |
| Pipeline manager | `DOCWH_PIPELINE_URL` | HTTP | `GET /v1/processors`, `GET /v1/processors/{family}`, `GET /v1/registry/{version}`, `GET /v1/bundles/{ref}`, `GET /v1/plans/{planId}/graph` |
| NLP | `NLP_GRPC` | gRPC `nlp.v1` (normally `nlp:7271`) | NLP kinds; see [nlp](nlp.md) |
| Lexicon matcher | `LEXMATCHER_GRPC` | gRPC `fuzzy.v1` (normally `fuzzy:7266`) | `link`; see [lex-matcher](lex-matcher.md) |
| World database | `TTR_CONN_EXTRACT_RECORDS` | PostgreSQL | `record-etl` writes |
| Domain pack | `DOCPROC_PACK_PATH` | mounted directory | classify gazetteers, `pack:` chunkers, rules |

Calls to the store and manager carry a service token (`DOCPROC_SERVICE_TOKEN` or the file in
`DOCPROC_SERVICE_TOKEN_FILE`); there are no on-behalf-of credentials. The NLP, lexicon-matcher and common gRPC stubs
are generated from this repository's protos into the private `docproc._generated` package.

Image `ghcr.io/collite/worker-docproc`. It has its own chart, `workers/worker-docproc/k8s`, built on the shared
`tatrman-service` library; it is not a subchart of the umbrella. The chart reads the pipeline database URL from a
Secret and can mount the domain pack from an image (`pack.image`, copied into an emptyDir by an init container).

## Processing

For each message the worker leases it, fetches the units and annotations by id, runs the processor version pinned in
the item's plan under the manifest's timeout, validates the outputs (JSON Schema Draft 2020-12 and the kind's
postconditions) and loads one annotation batch through the store. An output that fails a postcondition is dropped and
recorded as a `Verdict` annotation. Before the load, the run's protocol sections and completion are staged in
`pipeline.run_sections`, so a redelivery after the load reuses the same ids instead of loading twice. The artefact, the
completion, the staged row's deletion and the queue acknowledgement commit in one transaction.

- Manifests must declare `budget.timeout_s` and `budget.retries`. Transport errors, store 401, 429 and 5xx, and
  PostgreSQL operational failures stay leased for retry; `DOCPROC_MAX_DELIVERIES` caps redelivery. A kind's
  `KindRefused` is a permanent failure.
- Kinds run synchronously on the main thread; a POSIX interval timer interrupts a timed-out kind. SIGTERM stops
  fetching and finishes the current run.
- `CANDIDATE` and `SHADOW` runs never write live lemmas or world rows; only `ACTIVE` runs do.

**Kinds.** `import`, `lemmatize`, `classify`, `nlp-pipeline`, `diff`, `chunk`, `link`, `rule`, `normalize` and
`consolidate` (rule functions), `record-etl`. Built-in chunkers: `paragraph`, `fixed-tokens`, `sentence-window`,
`recursive`, `structural`, `page`, `table-aware`; plugins come from the `docproc.chunkers` entry point or
`pack:chunkers/<module>.py#<Class>`. The tokenizer data (`tiktoken:cl100k_base`) is vendored and checksummed; the
worker never downloads it.

## HTTP routes

| Method | Path | Purpose |
|---|---|---|
| GET | `/health` | liveness |
| GET | `/ready` | 200 after a successful bootstrap (hosted manifests, mounted-pack integrity) and a pipeline-database `SELECT 1` |
| GET | `/status` | worker state |
| GET | `/metrics` | Prometheus exposition |

## Configuration

HOCON in `conf/application.conf`; `DOCPROC_CONFIG` selects another file. Connection strings are left out of the
configuration's repr.

| Env | Default | Meaning |
|---|---|---|
| `PIPELINE_DB_URL` | required | pipeline database (`postgresql://…`) |
| `DOCWH_STORE_URL` | required | document store base URL |
| `DOCWH_PIPELINE_URL` | required | pipeline manager base URL |
| `DOCPROC_POOL` | `cpu` | the pool this worker serves |
| `DOCPROC_FAMILIES` | all hosted | comma-separated families to host |
| `DOCPROC_PACK_PATH` | empty | mounted domain pack |
| `NLP_GRPC` | empty | NLP service, required when an NLP kind runs |
| `LEXMATCHER_GRPC` | empty | lexicon matcher, required for `link` |
| `GATEWAY_URL` | empty | LLM gateway URL (no deterministic kind uses it) |
| `TTR_CONN_EXTRACT_RECORDS` | empty | world database for `record-etl` |
| `DOCPROC_SERVICE_TOKEN`, `DOCPROC_SERVICE_TOKEN_FILE` | empty | service token for the store and manager |
| `DOCPROC_HTTP_PORT` | `7310` | HTTP port |
| `DOCPROC_VT_SLACK_S` | `30` | slack added to a kind's timeout for the queue visibility lease |
| `DOCPROC_POLL_IDLE_MS` | `500` | pause between empty polls |
| `DOCPROC_MAX_DELIVERIES` | `10` | redelivery cap, even when the manager is unreachable |
| `DOCPROC_POLL_BATCH` | `1` | messages per family per poll, each leased just before it runs |
| `DOCPROC_TELEMETRY_ENABLED` | `false` | export the per-item `docproc.run` span |
| `OTEL_EXPORTER_OTLP_ENDPOINT` | `http://localhost:4317` | OTLP endpoint |

## Build and test

```bash
just build worker-docproc
just test-py worker-docproc                   # unit tests and local Docker/Postgres component tests
just test-py worker-docproc -m 'not component'
just lint-py worker-docproc
cd workers/worker-docproc && uv run --locked mypy && uv run --locked python scripts/gen_proto.py
```

CI regenerates the gRPC stubs with the locked compiler and checks for drift. Run it locally with `uv sync --locked`
and `uv run python -m docproc.main`, with the three required URLs set. General commands:
[build and test](../../how-to/build-and-test.md). Tag lane `worker-docproc/v*` ([release](../../how-to/release.md)).
