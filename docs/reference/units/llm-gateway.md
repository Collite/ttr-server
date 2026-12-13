# llm-gateway

The LLM gateway: an OpenAI-wire HTTP front for the platform's calls to language model providers (Azure OpenAI,
OpenAI, Gemini, Anthropic), with gateway keys, rate limits, budgets, retries and fallback, an exact-match response
cache and a prompt log. A Kotlin Ktor service, package `org.tatrman.llmgateway`. How it works:
[LLM gateway overview](../../overview/llm-gateway.md).

## Interfaces

| | |
|---|---|
| HTTP | port `7280` (`LLM_GATEWAY_SERVER_PORT`): data, inspect, admin and ops planes, below |
| gRPC | none. The `LlmGatewayService` contract in `shared/proto-llm` has no server; the gateway serves HTTP only. |
| HTTP (consumed) | the providers' APIs (base URLs and key env vars in `providers.conf`) |
| Storage | PostgreSQL (keys, teams, budgets, prompt logs; Flyway at start) and Redis (rate-limit windows, response cache), both optional |
| Image | `ghcr.io/collite/llm-gateway` |
| Helm value key | `llm-gateway` |

`services/llm-gateway/docs/openapi/openapi.json` describes the routes below; `OpenApiDriftSpec` fails when the file
and the routes the application registers disagree.

## HTTP routes

Read from `services/llm-gateway/src/main/kotlin/org/tatrman/llmgateway/Application.kt`.

**Data plane** (gateway key: `Authorization: Bearer ttrk-…`; missing or unknown key is `401`)

| Method | Path | Purpose |
|---|---|---|
| POST | `/v1/chat/completions` | OpenAI chat completion, streaming (`"stream": true`, server-sent events) or not. Model by name, alias or the gateway-only `model_tags` hint. Response headers `X-Gateway-Provider`, `X-Gateway-Model`, `X-Prompt-Log-Id`, `X-Gateway-Cache: hit` on a cache hit. |
| POST | `/v1/embeddings` | OpenAI embeddings; `input` is a string or an array. Model by name or alias only. |
| GET | `/v1/models` | The catalog: one entry per model (`id`, `owned_by` = provider, `tags`); aliases are not listed. |

Request headers on the data plane: `X-Cost-Center` (must start with the key's team prefix, else `400`),
`X-Gateway-Cache: bypass | refresh` (chat), `X-Turn-Ref`, `X-Call-Purpose`, `X-End-User-Subject`, `X-Agent-Id`
(recorded for tracing), `traceparent`. Errors use the OpenAI error envelope; a rate limit is `429` with
`Retry-After`, an exhausted budget `429` with `x-gateway-reason: budget_exceeded`, an unknown model `404`.

**Inspect plane** (mounted when the admin block is configured and the database is enabled)

| Method | Path | Purpose |
|---|---|---|
| GET | `/v1/prompt-logs` | Prompt-log rows by `turn_ref` and/or `trace_id` (one is required); `limit` default 50, at most 200. A realm JWT with the admin or inspect role reads every row with prompt and response text (`"access": "all"`); any other realm JWT reads only rows whose end-user subject is its own `sub`, without bodies (`"access": "own"`). No or invalid token, or a gateway key: `401`. |

**Admin plane** (mounted when the admin block is configured and the database is enabled; a realm JWT with the
`admin.role` role, else `401`/`403`)

| Method | Path | Purpose |
|---|---|---|
| POST | `/admin/keys` | Issue a key: body `{"team", "name"}`. `201 {id, key, team, name, created_at}`; the plaintext `key` is returned only here. Unknown team `400`. |
| GET | `/admin/keys` | List keys (`?team=` for one team): `id`, `team`, `name`, `created_at`, `revoked_at`, `last_used_at`. Never the plaintext or hash. |
| DELETE | `/admin/keys/{id}` | Revoke a key. `204`, idempotent; effective within 30 seconds. |

**Ops plane** (no authentication)

| Method | Path | Purpose |
|---|---|---|
| GET | `/health`, `/health/live` | Liveness: `{"status":"UP"}`. |
| GET | `/health/ready` | `200 UP` only when PostgreSQL and Redis both answer, else `503 NOT_READY` with per-check status. A storeless boot is never ready. |
| GET | `/health/providers` | Per provider this instance has called: circuit state, consecutive failures, last error class. |
| GET | `/metrics` | Prometheus scrape: `llm_gateway_tokens_total`, `llm_gateway_cost_usd_total`, `llm_gateway_retries_total`, `llm_gateway_fallbacks_total`, `llm_gateway_cache_hits_total`, `llm_gateway_cache_misses_total`, `llm_gateway_circuit_state`. |

## Configuration

Server settings are in
[`application.conf`](https://github.com/Collite/ttr-server/blob/master/services/llm-gateway/src/main/resources/application.conf);
the model catalog, providers and teams are three files baked into the image and validated at start (every error
found stops the start):
[`catalog.yaml`](https://github.com/Collite/ttr-server/blob/master/services/llm-gateway/src/main/resources/catalog.yaml)
(models, aliases, tags, provider, upstream name, pricing per 1M tokens, cache TTL, fallback chain),
[`providers.conf`](https://github.com/Collite/ttr-server/blob/master/services/llm-gateway/src/main/resources/providers.conf)
(provider endpoints and auth, retry, circuit, SSE heartbeat, cache) and
[`governance.yaml`](https://github.com/Collite/ttr-server/blob/master/services/llm-gateway/src/main/resources/governance.yaml)
(teams with cost-centre prefix, budget and rate limit; a key validates only while its team is listed).

| Env var | Default | Meaning |
|---|---|---|
| `LLM_GATEWAY_SERVER_PORT` | `7280` | HTTP port. |
| `LLM_GATEWAY_DB_ENABLED` | `false` | Use PostgreSQL (keys, budgets, prompt logs). Must be reachable at start (Flyway). |
| `LLM_GATEWAY_DB_HOST` / `_PORT` / `_NAME` / `_USER` / `_PASSWORD` | `localhost` / `5432` / `llmgateway` / `tatrman` / `tatrman` | The database. |
| `LLM_GATEWAY_REDIS_ENABLED` | `false` | Use Redis (rate limits, response cache). Connects lazily; an outage never fails the start. |
| `LLM_GATEWAY_REDIS_HOST` / `_PORT` | `localhost` / `6379` | Redis. |
| `LLM_GATEWAY_REDIS_USERNAME` / `_PASSWORD` | unset | Redis AUTH: password alone, or an ACL user and password. |
| `LLM_GATEWAY_ADMIN_ENABLED` | `false` | Mount the admin and inspect planes (also needs the realm public key and the database). |
| `LLM_GATEWAY_ADMIN_REALM_PUBLIC_KEY` | unset | The realm's RS256 public key, base64 X.509. |
| `LLM_GATEWAY_ADMIN_ISSUER` / `_AUDIENCE` | unset | `iss` and `aud` that admin and inspect tokens must carry, checked when set. |
| `LLM_GATEWAY_ADMIN_ROLE` | `llm-gateway-admin` | Realm role for the admin plane (and all prompt-log rows). |
| `LLM_GATEWAY_ADMIN_INSPECT_ROLE` | `llm-gateway-inspect` | Realm role that reads every prompt-log row without being admin. |
| `LLM_GATEWAY_RETRY_WALL_CLOCK_BUDGET_MS` | `15000` | One call's retry and fallback budget, also the upstream request timeout. Raise it for slow reasoning models. |
| `AZURE_OPENAI_ENDPOINT` / `AZURE_OPENAI_KEY` | placeholder / unset | Azure OpenAI v1 endpoint (ends in `/openai/v1`) and key. |
| `AZURE_OPENAI_CHAT_DEPLOYMENT`, `AZURE_OPENAI_EMBEDDING_DEPLOYMENT`, `AZURE_OPENAI_REASONING` | per `catalog.yaml` | Azure deployment names substituted into the catalog; `AZURE_OPENAI_REASONING=true` marks a reasoning deployment (temperature and `top_p` stripped, `max_tokens` mapped to `max_completion_tokens`). |
| `OPENAI_BASE_URL` / `OPENAI_API_KEY` | `https://api.openai.com` / unset | OpenAI. |
| `GEMINI_BASE_URL` / `GEMINI_API_KEY` | Google's OpenAI-compatible endpoint / unset | Gemini. |
| `ANTHROPIC_BASE_URL` / `ANTHROPIC_API_KEY` | `https://api.anthropic.com` / unset | Anthropic. |
| `OTEL_ENABLED_LLM_GATEWAY` | `false` | OpenTelemetry export; `LLM_GATEWAY_OTEL_PROTOCOL` (default `grpc`). |

## Build and test

```bash
just build-kt llm-gateway
just test-kt llm-gateway                         # mocked unit tier, incl. wire round-trip and SSE fixtures
./gradlew :services:llm-gateway:componentTest    # real PostgreSQL, Redis and stubbed providers (needs Docker)
```

General commands: [build and test](../../how-to/build-and-test.md). Images publish from tags
`llm-gateway/v<x.y.z>`: [release](../../how-to/release.md).

## The contract-diff corpus

`services/llm-gateway/contract-diff/corpus/` holds one JSON file per consumer and call shape: what a consumer sends
to the gateway and which response fields it reads. It backs the check that a gateway change keeps every consumer's
response shape. A clean diff over a thin corpus is a false pass, so the corpus must carry every consumer and shape.

Each file is a `CorpusEntry` (`src/test/kotlin/.../conformance/ContractCorpus.kt`):

| Field | Meaning |
|---|---|
| `consumer`, `shape` | who calls, and which distinct call shape |
| `method`, `path` | the endpoint on the wire |
| `headers` | the headers sent, secrets redacted |
| `requestBody` | the request shape |
| `readsResponseFields` | the response fields the consumer depends on; they rank the diff's hits |
| `origin` | `reconstructed-from-source` until a real response is stored, then `captured` |
| `sources` | `file:line` provenance in the consumer's code |

`ContractDiff` (`src/test/kotlin/.../conformance/ContractDiff.kt`) compares two response envelopes and reports
field-level deltas: keys added or removed, values or types changed, array sizes changed. It ignores volatile identity
(`id`, `created`, `created_at`, `createdAt`, `system_fingerprint`) and the value of model-generated text (any
`.content`); presence and type are still checked, so a dropped field is always a hit. `ContractDiffSpec` and
`ContractCorpusSpec` run in `just test-kt llm-gateway`.

A live capture is manual and needs a running gateway and the real caller secrets:

1. For each `corpus/*.json`, send its `requestBody` to `<base>` + `path` with its `headers`, filling the
   `__REDACTED_*__` and `__…__` placeholders from the caller's secret at run time.
2. Save the response beside the request as `corpus/<name>.response-<version>.json`, redacting any echoed key.
3. Repeat against the other gateway version.
4. Compare each pair with `ContractDiff.diff` and render the per-consumer markdown with `ContractDiff.report`.

Before every commit to the corpus: no bearer tokens, API keys, `ttrk-` or `gw-` secrets, instance ids, real trace
ids or personal data. Use `__REDACTED_*__` for secrets and `__…__` for caller-specific values.
