# LLM gateway

The `llm-gateway` service is the one door from the platform's services and agents to large language model providers.
Callers speak the OpenAI wire format (`/v1/chat/completions`, `/v1/embeddings`, `/v1/models`) with a gateway key;
the gateway picks the provider and model, applies rate limits and budgets, retries and falls back, caches exact
repeats, and records every call. It is a Kotlin Ktor service on one HTTP port (7280). It serves HTTP only: the
`LlmGatewayService` gRPC contract in `shared/proto-llm` has no server. The route reference and configuration are on
the [unit page](../reference/units/llm-gateway.md).

## Where it sits

```mermaid
flowchart LR
    callers["Services and agents<br/>(Bearer ttrk-… key)"]
    admin["Operator<br/>(realm JWT)"]

    subgraph gw["llm-gateway :7280"]
        data["Data plane<br/>/v1/chat/completions · /v1/embeddings · /v1/models"]
        inspect["Inspect plane<br/>/v1/prompt-logs"]
        adm["Admin plane<br/>/admin/keys"]
        ops["Ops plane<br/>/health* · /metrics"]
    end

    pg[("PostgreSQL<br/>keys, budgets, prompt logs")]
    redis[("Redis<br/>rate limits, response cache")]
    providers["Providers<br/>Azure OpenAI · OpenAI · Gemini · Anthropic"]

    callers --> data
    admin --> adm
    admin --> inspect
    data --> providers
    data --> pg
    data --> redis
    adm --> pg
    inspect --> pg
```

## A chat call

1. **Key.** The caller sends `Authorization: Bearer ttrk-…`. The gateway validates the key itself: it hashes it
   (SHA-256) and looks the hash up in `virtual_keys` (with a cache of up to 30 seconds), which resolves the caller's
   **team**. Without a database it accepts only the seeded keys of `governance.yaml`.
2. **Admission.** The team's (or key's) requests-per-minute limit is checked in Redis, then its monthly money budget
   in PostgreSQL. Either refuses with `429` before anything goes upstream. A Redis outage lets requests through.
3. **Model.** The request's `model` is resolved against the catalog: an alias, then a model name, then the
   gateway-only `model_tags` hint (a tier such as `smart` or `fast`). The hint is stripped before the request goes
   upstream. An unknown name is `404`; a chat request naming an embedding model is `400`.
4. **Cache.** If the model's catalog row has a cache TTL, an exact repeat of the request is answered from the Redis
   cache (`X-Gateway-Cache: hit`), still rate-limited and logged, but not charged to the budget. `X-Gateway-Cache:
   bypass` or `refresh` skips the read.
5. **Upstream.** The request goes to the model's provider. OpenAI-wire providers (Azure OpenAI v1, OpenAI, Gemini's
   OpenAI endpoint) get the body byte-faithfully; Anthropic requests are converted both ways, streaming included.
   Retryable failures are retried with backoff inside one wall-clock budget, then the catalog's fallback chain is
   tried; a per-provider circuit breaker skips a provider that keeps failing.
6. **Settle.** The answer carries `usage` with cost, and the headers `X-Gateway-Provider`, `X-Gateway-Model` and
   `X-Prompt-Log-Id`. The cost goes to the team's budget and metrics; the prompt and completion go to the prompt log,
   written asynchronously.

Streaming (`"stream": true`) is relayed as server-sent events with heartbeats; usage from the final chunk settles the
call when the stream ends.

## Attribution

A key belongs to one team; the team is the budget and the attribution bucket. `X-Cost-Center` refines the cost
centre inside the team and must start with the team's prefix (`400` otherwise). `X-Turn-Ref`, `X-Call-Purpose`,
`X-End-User-Subject` and `X-Agent-Id` are recorded on the prompt-log row for tracing; they are caller-supplied and
never decide routing or budgets. A W3C `traceparent` is continued.

## Keys and teams

Teams, their budgets and rate limits are static configuration (`governance.yaml` in the image). Keys are issued,
listed and revoked through the admin plane, gated by a realm JWT with the `llm-gateway-admin` role; a key's plaintext
is shown once and only its hash is stored. A revoked key stops working within 30 seconds. Steps:
[issue LLM gateway keys](../how-to/issue-llm-gateway-keys.md).

## Prompt logs

With a database configured, every call is a row in the prompt log (PostgreSQL, full-text indexed). `GET /v1/prompt-logs` reads rows by
`turn_ref` or `trace_id` only; there is no listing. Holders of the admin or inspect role read every row with bodies;
any other realm JWT reads only rows whose end-user subject is its own, without bodies. A gateway key cannot read them.

## Design rules

- **One wire format.** Callers always speak OpenAI wire; provider differences stay inside the gateway.
- **Fail the request, not the service.** The config is validated at start and every error found stops the start; at
  runtime, a Redis outage degrades rate limiting and caching instead of failing calls.
- **Deterministic routing.** Model resolution and fallback order come from the catalog, never from chance.
- **Truthful health.** `/health/ready` is ready only when PostgreSQL and Redis answer; `/health/providers` shows each
  provider's circuit state as this instance observed it.
