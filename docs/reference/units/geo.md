# geo

The location grounding service: it grounds a location expression (`in Brno`, `within 20 km of Dallas DC`,
`do 20 km od Brna`) to a point or shape and a filter-and-join recipe, through `grounding.v1`. A rule-based Czech and
English parser tells a distance query from a containment one; places resolve against the model's points of interest
first and then through a Nominatim geocoder, with an optional durable boundary cache. It sits in the
[understanding layer](../../overview/understanding.md#grounding) and shares its contract with [chrono](chrono.md).

## Interfaces

| Interface | Port | What |
|---|---|---|
| HTTP | 7121 | `/health`, `/ready`, `/status`, `/refresh` |
| gRPC | 7221 | `org.tatrman.grounding.v1.GroundingService`: `Ground` (kind `LOCATION`), `GetStatus`; `Scan` answers `UNIMPLEMENTED` ([gRPC services](../apis.md#grpc-services)) |

Image `ghcr.io/collite/geo`, umbrella chart key `geo`. Consumer: [grounding-mcp](grounding-mcp.md) (`ground_geo`). It
calls metadata (`meta.v1`) for location columns and points of interest, and a Nominatim endpoint over HTTP.

**Geocoding is dark until you point it at a Nominatim.** The umbrella chart sets no endpoint (`geo.nominatim.baseUrl`
is empty), and with none geo reports `nominatim: dark` and fails such a request instead of guessing. The public OSM
Nominatim is not a production endpoint; self-host one. The service's own `application.conf` default is the public
endpoint, for local runs.

`GetStatus.capabilities`: `metadata` (`ok` / `down`), `llm_fallback`, `nominatim` (`ok` / `dark`), `postgis` (`ok` /
`absent`), `lexicon_slice` and `lexicon_slice_terms`.

With `GEO_DB_ENABLED=true` resolved boundaries are cached in Postgres for `GEO_BOUNDARY_CACHE_TTL_DAYS`; otherwise in
memory. The chart's `geo.boundaryPrime` runs a post-install Job (`org.tatrman.geo.cache.PrimingRunner`) that warms the
cache for a list of place names; a Nominatim outage during priming is counted, not fatal.

Metrics: `geo_ground_total` (counter) and `geo_ground_latency_ms` (histogram), labels `outcome` and `source`.

## HTTP routes

| Method | Path | Purpose |
|---|---|---|
| `GET` | `/health` | liveness |
| `GET` | `/ready` | readiness |
| `GET` | `/status` | `{service, grpc_port, llm_fallback, lexicon_slice, lexicon_slice_terms}` |
| `POST` | `/refresh` | re-read the lexicon archive's trigger slice; admin only (`GEO_ADMIN_API_KEYS`) |

## Configuration

| Variable | Default | Meaning |
|---|---|---|
| `GEO_SERVER_PORT` | `7121` | HTTP port |
| `GEO_SERVER_GRPC_PORT` | `7221` | gRPC port |
| `GRPC_REFLECTION_ENABLED` | `false` | gRPC reflection |
| `GEO_ADMIN_API_KEYS` | empty | API keys allowed on `/refresh` |
| `METADATA_HOST` (or `METADATA_SERVER`) | `metadata` | metadata gRPC host |
| `METADATA_GRPC_PORT` (or `METADATA_SERVER_GRPC_PORT`) | `7212` | metadata gRPC port (the chart sets 7261) |
| `METADATA_GRPC_DEADLINE_SECONDS` | `30` | |
| `GEO_LEXICON_ARCHIVE_PATH` | empty | lexicon archive carrying the `ground:geo` trigger slice |
| `GEO_CONFIDENCE_THRESHOLD` | `0.6` | present in `application.conf`; the service does not read it |
| `GEO_NOMINATIM_BASE_URL` | `https://nominatim.openstreetmap.org` | Nominatim endpoint; blank is dark (the chart's default) |
| `GEO_NOMINATIM_USER_AGENT` | `tatrman-geo/1.0 (+https://github.com/Collite/ttr-server)` | |
| `GEO_BOUNDARY_CACHE_TTL_DAYS` | `90` | boundary cache lifetime |
| `GEO_DB_ENABLED` | `false` | Postgres boundary cache |
| `GEO_DB_HOST`, `_PORT`, `_NAME`, `_USER`, `_PASSWORD` | empty, `5432`, `geo`, `geo`, empty | the cache database; password from a Secret (chart `geo.secretEnv`) |
| `GEO_LLM_FALLBACK_ENABLED` | `false` | ask an LLM gateway when the rules cannot read a span |
| `GEO_LLM_FALLBACK_GATEWAY_URL` | empty | gateway base URL; the client posts to `/api/v1/chat/responses` |
| `GEO_LLM_FALLBACK_MODEL`, `_TIMEOUT_MS`, `_API_KEY` | `claude-haiku-4-5`, `10000`, empty | |
| `GEO_USE_FIXTURE_MODEL` | `false` | boot without a metadata client (smoke and test only) |
| `OTEL_ENABLED_GEO`, `OTEL_EXPORTER_OTLP_ENDPOINT` | `false`, `http://localhost:4317` | tracing |

## Build and test

```bash
just build-kt geo
just test-kt geo
```

The golden corpus under `src/test/resources/corpus` feeds the [grounding eval](../../how-to/run-the-evals.md#grounding).
Tag lane `geo/v<x.y.z>` (`release-image.yml`). See [build and test](../../how-to/build-and-test.md) and
[release](../../how-to/release.md).
