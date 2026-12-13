# chrono

The time grounding service: it grounds a supplied time span (`2025`, `Q2`, `last month`, `minulý rok`) to a
normalised interval and a filter-and-join recipe over the model's date columns, through `grounding.v1`. It reads
explicit calendar years, dates, month and quarter expressions and supported relative expressions, using the request's
`reference_datetime`, timezone and question context, and discovers date columns and period tables from metadata. It
sits in the [understanding layer](../../overview/understanding.md#grounding); [geo](geo.md) and [money](money.md) share
its contract.

## Interfaces

| Interface | Port | What |
|---|---|---|
| HTTP | 7120 | `/health`, `/ready`, `/status`, `/refresh` |
| gRPC | 7220 | `org.tatrman.grounding.v1.GroundingService`: `Ground` (kind `DATE_TIME`), `GetStatus`, `Scan` ([gRPC services](../apis.md#grpc-services)) |

Image `ghcr.io/collite/chrono`, umbrella chart key `chrono`. Consumers: the [resolver](resolver.md) (grounding rung)
and [grounding-mcp](grounding-mcp.md) (`ground_time`, `scan_time`). It calls metadata (`meta.v1`) for date columns
and period tables.

**`Scan` is optional and not implemented here.** `Scan` finds the time phrases in a whole question. This chrono's
`GetStatus` does not declare `capabilities["scan"]`, and its `Scan` answers `UNIMPLEMENTED`. Callers read the
capability first: the resolver and `scan_time` call `Scan` only while `GetStatus` declares
`capabilities["scan"] = "true"`. Without it the resolver grounds only the spans NER already typed; a phrase the parse
leaves as an ordinary noun phrase stays a resolver gap.

`GetStatus.capabilities`: `metadata` (`ok` / `down`), `llm_fallback` (`true` / `false`), `lexicon_slice` (the trigger
vocabulary's version; empty when none is loaded) and `lexicon_slice_terms`.

The estate's `ground:time` trigger slice comes from the lexicon archive (`CHRONO_LEXICON_ARCHIVE_PATH`) and answers one
question: is this span mine. An empty slice leaves recognition as the built-in grammar reads it.

Metrics: `chrono_ground_total` (counter) and `chrono_ground_latency_ms` (histogram), labels `outcome` and `source`.

## HTTP routes

| Method | Path | Purpose |
|---|---|---|
| `GET` | `/health` | liveness |
| `GET` | `/ready` | readiness |
| `GET` | `/status` | `{service, grpc_port, llm_fallback, lexicon_slice, lexicon_slice_terms}` |
| `POST` | `/refresh` | re-read the lexicon archive's trigger slice; admin only (`CHRONO_ADMIN_API_KEYS`) |

## Configuration

| Variable | Default | Meaning |
|---|---|---|
| `CHRONO_SERVER_PORT` | `7120` | HTTP port |
| `CHRONO_SERVER_GRPC_PORT` | `7220` | gRPC port |
| `GRPC_REFLECTION_ENABLED` | `false` | gRPC reflection |
| `CHRONO_ADMIN_API_KEYS` | empty | API keys allowed on `/refresh` |
| `METADATA_HOST` (or `METADATA_SERVER`) | `metadata` | metadata gRPC host |
| `METADATA_GRPC_PORT` (or `METADATA_SERVER_GRPC_PORT`) | `7212` | metadata gRPC port (the chart sets 7261) |
| `METADATA_GRPC_DEADLINE_SECONDS` | `30` | |
| `CHRONO_LEXICON_ARCHIVE_PATH` | empty | lexicon archive carrying the `ground:time` trigger slice |
| `CHRONO_CONFIDENCE_THRESHOLD` | `0.6` | a rule result below it goes to the LLM fallback, or is ungroundable without one |
| `CHRONO_DEFAULT_CODE_FORMAT` | `yyyyMM` | default format of period code columns |
| `CHRONO_LLM_FALLBACK_ENABLED` | `false` | ask an LLM gateway when the rules cannot read a span |
| `CHRONO_LLM_FALLBACK_GATEWAY_URL` | empty | gateway base URL; the client posts to `/api/v1/chat/responses` |
| `CHRONO_LLM_FALLBACK_MODEL`, `_TIMEOUT_MS`, `_API_KEY` | `claude-haiku-4-5`, `10000`, empty | |
| `CHRONO_USE_FIXTURE_MODEL` | `false` | boot without a metadata client (smoke and test only) |
| `OTEL_ENABLED_CHRONO`, `OTEL_EXPORTER_OTLP_ENDPOINT` | `false`, `http://localhost:4317` | tracing |

## Build and test

```bash
just build-kt chrono
just test-kt chrono
```

The golden corpus under `src/test/resources/corpus` feeds the [grounding eval](../../how-to/run-the-evals.md#grounding).
Tag lane `chrono/v<x.y.z>` (`release-image.yml`). See [build and test](../../how-to/build-and-test.md) and
[release](../../how-to/release.md).
