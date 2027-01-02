# resolver

The deterministic resolver: it turns the NLP parse of a question and the declared vocabulary into a resolution
lattice of bindings, gaps and clarifications, with no LLM anywhere in the service. An ambiguous or below-threshold
span returns a clarification, never a guessed binding. It sits in the
[understanding layer](../../overview/understanding.md#resolver); how the Binder decides between readings is on
[resolver slots and equivalence](../../overview/resolver-slots-and-equivalence.md).

## Interfaces

| Interface | Port | What |
|---|---|---|
| HTTP | 7275 | `/health`, `/ready`, `/status` |
| gRPC | 7276 | `org.tatrman.resolver.v1.ResolverService`: `Resolve` (text → lattice) and `Gate` (stateless re-gate: hypotheses in, gated bindings out; capability `resolve.gate:v1`) ([gRPC services](../apis.md#grpc-services)) |
| MCP | 7277, path `/mcp` | the doors listed below ([MCP tools](../apis.md#mcp-tools)) |

Image `ghcr.io/collite/resolver`, umbrella chart key `resolver`. It calls [nlp](nlp.md) (`Analyze`, `GetStatus`),
[lex-matcher](lex-matcher.md) (`BatchMatch`, `Lookup`, `GetStatus`) and, when the grounding rung is on,
[chrono](chrono.md) (`GetStatus`, `Scan`, `Ground`).

### MCP tools

| Tool | What |
|---|---|
| `resolve.bind:v1` | resolve a question: `text` (+ `locale`, `conversation_id`, `reference_datetime`, `tenant`), or resume a clarification with the opaque `resume_token` and `selected_option_id`. The `ResolveResponse` is mirrored into `structuredContent`. |
| `statement.validate:v1`, `statement.lower:v1`, `statement.explain:v1` | conceptual statements against the served model |
| `assertion.validate:v1`, `assertion.lower:v1`, `assertion.explain:v1` | conceptual assertions against the served model |
| `concept.search:v1` | search concepts in the vocabulary; answers without a model |
| `definition.render:v1` | render a concept's definition from the served model |

The statement, assertion and definition tools answer `CN_MODEL_UNAVAILABLE` unless `RESOLVER_CONCEPT_MODEL_PATH`
names the model the lexicon archive was compiled from. The MCP server binds to loopback and requires an identity by
default: it decodes the on-behalf-of token without verifying its signature, so expose it only behind an
auth-terminating ingress (`resolver.mcp.host` in the chart). With `RESOLVER_MCP_TRUST_NETWORK=false` only a bearer
token is an identity; the `X-User-Id` header, the `user_id` argument and the `admin:` role convention are ignored.

## Behaviour

- **Pipeline.** Mention layer and span proposal over the parse, slot hints, one `BatchMatch` to lex-matcher, the
  Binder's gate, then the lookup rung: deterministic, anchored, category-scoped narrowing rounds bounded by
  `RESOLVER_LOOKUP_BUDGET_MS` (250 ms; `0` turns it off).
- **Declared vocabulary.** With a lexicon archive configured (`RESOLVER_LEXICON_ARCHIVE_PATH(S)` or `_URLS`, the same
  archives lex-matcher mounts), the registry feeds anchored span proposal and narrows what the gate asks lex-matcher.
  Blank keeps the registry empty. Several archives load as one layer; the first is the primary.
  The service is not ready until the primary has loaded once, since its vocabulary is empty before. It reads the archive
  again by itself every `RESOLVER_LEXICON_ARCHIVE_CHECK_INTERVAL_SECONDS`, so no restart is needed. A later failed read
  keeps the last good copy and the service stays ready. A further archive that is missing costs its own words only.
- **Named members.** A place or person name nothing in the question governs is offered only to the member
  vocabularies whose lex-matcher entity profile holds such names, and binds only to a member whose value is the name.
- **Value labels.** A word that hangs from a bound entity, attribute or measure is asked among the value labels of that
  entity, as written and in its base form, and the whole phrase as written. Under a negated verb, in an exclusion
  (`bez`, `kromě`) and after `podle` no label is bound.
  More in [how a label is found](../../overview/resolver-slots-and-equivalence.md#a-word-is-looked-up-among-the-value-labels-of-its-entity).
- **Grounding rung** (off by default). With `RESOLVER_GROUNDING_ENABLED=true` and a package (per request, or
  `RESOLVER_PACKAGE`), a dated span is grounded through chrono's `Ground`, so the interval and its column reach the
  lattice. An unreachable chrono logs one WARN and leaves the value ungrounded.
- **Time scan.** On the fresh-question path, with NER available and grounding on, the resolver calls chrono `Scan`
  once before span proposal, only while chrono's `GetStatus` declares `capabilities["scan"] = "true"` (re-read every
  `RESOLVER_GROUNDING_STATUS_TTL_SECONDS`). Quoted literals are blanked without changing length; Scan's UTF-16
  offsets are mapped to the parse's code-point offsets. NER DATE, numeric and MONEY entities keep ownership: any
  overlap drops the Scan candidate. Other scanned spans become DATE entities with source `chrono.scan` and go through
  grounding once. If Scan fails, the turn keeps NER's entities, logs a warning and adds `scan_failed` to the rung log.
  Without the capability the resolver does not call Scan and logs nothing per turn.
- **Resume tokens.** A clarification carries an HMAC-signed resume token bound to the caller. Keys are the config
  map `resolver.resume-token.keys` (key id → base64url secret, ≥ 32 bytes); `RESOLVER_RESUME_ACTIVE_KEY_ID` signs,
  every listed key verifies. The shipped `application.conf` maps no key from the environment. With no key the
  service refuses to boot unless `RESOLVER_RESUME_ALLOW_EPHEMERAL_KEY=true` (local and test only; it breaks resume
  across replicas and restarts).
- **Frame roles.** The per-language preposition and count-head tables ship in
  [`frame-roles.conf`](https://github.com/Collite/ttr-server/blob/master/services/resolver/src/main/resources/frame-roles.conf);
  `RESOLVER_FRAME_ROLES_PATH` replaces them whole. An unreadable file warns and falls back.

## HTTP routes

| Method | Path | Purpose |
|---|---|---|
| `GET` | `/health` | liveness |
| `GET` | `/ready` | 200 when the primary lexicon archive has loaded once, or none is configured; 503 with the reason otherwise |
| `GET` | `/status` | `{service, grpc_port, llm: false, lexicon}`; see below |

`lexicon` in `/status`: `state` (`not_configured`, `not_loaded`, `partial` when a further archive is not served, `loaded`),
`loaded_at`, `archives_configured`, `archives_served`, `entity_types` (objects with declared words or facts), `served`,
`skipped` and `failing`. `skipped` names each archive whose words are not served, `failing` each one that the last read could not read
(the primary, or a further one served from its last good copy), both with the reason and `since`. Mounted archives are read when a
question comes, so there it is the state at the last question.

## Configuration

| Variable | Default | Meaning |
|---|---|---|
| `RESOLVER_SERVER_PORT` | `7275` | HTTP port |
| `RESOLVER_SERVER_GRPC_PORT` | `7276` | gRPC port |
| `GRPC_REFLECTION_ENABLED` | `false` | gRPC reflection |
| `RESOLVER_MCP_PORT` | `7277` | MCP port |
| `RESOLVER_MCP_HOST` | `127.0.0.1` | MCP bind host |
| `RESOLVER_MCP_REQUIRE_IDENTITY` | `true` | refuse a call with no resolvable identity |
| `RESOLVER_MCP_TRUST_NETWORK` | `false` | accept the `X-User-Id` / `user_id` shortcuts |
| `NLP_HOST`, `NLP_GRPC_PORT` | `nlp`, `7226` | nlp gRPC target (the chart sets the port to nlp's 7271) |
| `NLP_GRPC_DEADLINE_SECONDS` | `30` | |
| `FUZZY_HOST`, `FUZZY_GRPC_PORT` | `fuzzy`, `7266` | lex-matcher gRPC target |
| `FUZZY_GRPC_DEADLINE_SECONDS` | `30` | |
| `RESOLVER_LEXICON_ARCHIVE_PATH` | empty | one lexicon archive |
| `RESOLVER_LEXICON_ARCHIVE_PATHS` | empty | comma-separated archives, primary first |
| `RESOLVER_LEXICON_ARCHIVE_URLS` | empty | archive URLs on metadata, polled in the background |
| `RESOLVER_LEXICON_ARCHIVE_CHECK_INTERVAL_SECONDS` | `30` | URL polling interval; for mounted archives, how often the primary is tried until it has loaded once |
| `RESOLVER_CONCEPT_MODEL_PATH` | empty | model source tree or `*.tar.zst` snapshot for the conceptual doors |
| `RESOLVER_LOOKUP_BUDGET_MS` | `250` | lookup rung and operator-word budget; `0` is off |
| `RESOLVER_GROUNDING_ENABLED` | `false` | the grounding rung |
| `RESOLVER_GROUNDING_CHRONO_HOST`, `_PORT` | `chrono`, `7220` | chrono gRPC target |
| `RESOLVER_GROUNDING_DEADLINE_SECONDS` | `10` | |
| `RESOLVER_GROUNDING_STATUS_TTL_SECONDS` | `60` | how long chrono's `GetStatus` answer is kept |
| `RESOLVER_NAMED_MEMBERS_ENABLED` | `true` | named-member readings |
| `RESOLVER_NAMED_MEMBERS_STATUS_TTL_SECONDS`, `_STATUS_TIMEOUT_MS` | `60`, `1000` | entity-profile reads |
| `RESOLVER_PACKAGE` | empty | default package when the request has none |
| `RESOLVER_FRAME_ROLES_PATH` | empty | replacement frame-role tables |
| `RESOLVER_RESUME_ACTIVE_KEY_ID` | none | signing key id |
| `resolver.resume-token.keys.<id>` (config key) | none | key material; the chart passes Secret refs through `resolver.secretEnv` |
| `RESOLVER_RESUME_MAX_AGE_SECONDS` | `3600` | resume-token replay window |
| `RESOLVER_RESUME_ALLOW_EPHEMERAL_KEY` | `false` | boot with a per-process key |
| `OTEL_ENABLED_RESOLVER`, `OTEL_EXPORTER_OTLP_ENDPOINT` | `false`, `http://localhost:4317` | tracing |

Thresholds (`resolver.threshold-bind` 0.5, `threshold-ambiguity-gap` 0.05, `threshold-exact` 0.9999,
`threshold-strong` 0.70, `max-options` 20) are set in `application.conf`; a per-request registry override may only
move them in the conservative direction.

## Build and test

```bash
just build-kt resolver
just test-kt resolver
```

`./gradlew :services:resolver:check` also runs the build guards: no LLM client artifact on the runtime classpath
(`verifyNoLlmDependency`), no kind derivation from `org.tatrman.ttr.semantics`, and no database client. The
replay tests (`ScanSeamTest`, `MistypedYearAttributionTest`) replay recorded chrono responses and need no live
service. The resolver's gating conformance corpora run in `just conformance-service-level`. Tag lane
`resolver/v<x.y.z>` (`release-image.yml`). See [build and test](../../how-to/build-and-test.md) and
[release](../../how-to/release.md).
