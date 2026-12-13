# money

The money grounding service: it grounds a money expression (`over 5 000 EUR`, `faktury nad 100 000`, `kolem 100k`,
`2 mil. Kč`) to a normalised amount and a filter-and-join recipe, through `grounding.v1`. A rule-based Czech and
English recognizer reads the comparator, a tolerance flag (`kolem`, `around`), an "at today's rate" flag, the
currency (ISO code, symbol or name; none means the domestic currency) and the magnitude with scale words. The recipe
compares the amount column directly, joins an `fx_rate` table for a foreign currency, or filters on a `currency_code`
column. It sits in the [understanding layer](../../overview/understanding.md#grounding) and shares its contract with
[chrono](chrono.md).

## Interfaces

| Interface | Port | What |
|---|---|---|
| HTTP | 7122 | `/health`, `/ready`, `/status`, `/refresh` |
| gRPC | 7222 | `org.tatrman.grounding.v1.GroundingService`: `Ground` (kind `MONEY`), `GetStatus`; `Scan` answers `UNIMPLEMENTED` ([gRPC services](../apis.md#grpc-services)) |

Image `ghcr.io/collite/money`, umbrella chart key `money`. Consumer: [grounding-mcp](grounding-mcp.md)
(`ground_money`). It calls metadata (`meta.v1`) for amount columns and fx tables.

`GetStatus.capabilities`: `metadata` (`ok` / `down`), `llm_fallback`, `lexicon_slice` and `lexicon_slice_terms`.

Metrics: `money_ground_total` (counter) and `money_ground_latency_ms` (histogram), labels `outcome` and `source`.

## HTTP routes

| Method | Path | Purpose |
|---|---|---|
| `GET` | `/health` | liveness |
| `GET` | `/ready` | readiness |
| `GET` | `/status` | `{service, grpc_port, llm_fallback, lexicon_slice, lexicon_slice_terms}` |
| `POST` | `/refresh` | re-read the lexicon archive's trigger slice; admin only (`MONEY_ADMIN_API_KEYS`) |

## Configuration

| Variable | Default | Meaning |
|---|---|---|
| `MONEY_SERVER_PORT` | `7122` | HTTP port |
| `MONEY_SERVER_GRPC_PORT` | `7222` | gRPC port |
| `GRPC_REFLECTION_ENABLED` | `false` | gRPC reflection |
| `MONEY_ADMIN_API_KEYS` | empty | API keys allowed on `/refresh` |
| `METADATA_HOST` (or `METADATA_SERVER`) | `metadata` | metadata gRPC host |
| `METADATA_GRPC_PORT` (or `METADATA_SERVER_GRPC_PORT`) | `7212` | metadata gRPC port (the chart sets 7261) |
| `METADATA_GRPC_DEADLINE_SECONDS` | `30` | |
| `MONEY_LEXICON_ARCHIVE_PATH` | empty | lexicon archive carrying the `ground:money` trigger slice |
| `MONEY_CONFIDENCE_THRESHOLD` | `0.6` | a rule result below it goes to the LLM fallback, or is ungroundable without one |
| `MONEY_DEFAULT_CURRENCY` | `CZK` | the domestic currency |
| `MONEY_DEFAULT_TOLERANCE_PCT` | `10.0` | the band for `kolem` / `around` |
| `MONEY_LLM_FALLBACK_ENABLED` | `false` | ask an LLM gateway when the rules cannot read a span |
| `MONEY_LLM_FALLBACK_GATEWAY_URL` | empty | gateway base URL; the client posts to `/api/v1/chat/responses` |
| `MONEY_LLM_FALLBACK_MODEL`, `_TIMEOUT_MS`, `_API_KEY` | `claude-haiku-4-5`, `10000`, empty | |
| `MONEY_USE_FIXTURE_MODEL` | `false` | boot without a metadata client (smoke and test only) |
| `OTEL_ENABLED_MONEY`, `OTEL_EXPORTER_OTLP_ENDPOINT` | `false`, `http://localhost:4317` | tracing |

## Build and test

```bash
just build-kt money
just test-kt money
```

The golden corpus under `src/test/resources/corpus` feeds the [grounding eval](../../how-to/run-the-evals.md#grounding).
Tag lane `money/v<x.y.z>` (`release-image.yml`). See [build and test](../../how-to/build-and-test.md) and
[release](../../how-to/release.md).
