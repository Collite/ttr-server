# Shared libraries and protos

The code the units of this repository share: the Kotlin libraries under `shared/libs/kotlin/`, the
Python `otel-config` under `shared/libs/python/`, and the three proto modules `shared/proto`,
`shared/proto-docwh` and `shared/proto-llm`. Twenty-one of them are published as `org.tatrman:*` artifacts under one tag lane,
`server-libs/v<x.y.z>` (see [release lanes](release-lanes.md)). Which unit depends on which library
is listed in the generated [unit catalog](../catalog/units.md).

| Library | Artifact | What it is |
|---|---|---|
| [capabilities-client](#capabilities-client) | not published | Registers a service with a capabilities registry over HTTP and reads it back. |
| [component-testkit](#component-testkit) | not published | Support for the component test tier: pinned Testcontainers, a WireMock admin client, SQL seed scripts. |
| [data-formatter](#data-formatter) | `org.tatrman:data-formatter` | Turns Arrow IPC or JSON rows into JSON, CSV, TSV, Markdown, XLSX or Parquet. |
| [db-common](#db-common) | `org.tatrman:db-common` | HikariCP and Exposed bootstrap for Postgres and MSSQL from a HOCON block. |
| [diagnostics](#diagnostics) | not published | The registry of `RG-*` diagnostics shared by the understanding services. |
| [doc-parser](#doc-parser) | `org.tatrman:doc-parser` | Parses Markdown, HTML, PDF, plain text and JSON sections into a document node tree. |
| [docwh-operator-auth](#docwh-operator-auth) | `org.tatrman:docwh-operator-auth` | Resolves operator bearer identities and realm roles for the document warehouse Pipeline. |
| [dx-fixtures](#dx-fixtures) | `org.tatrman:dx-fixtures` | The document extraction fixtures as resources, with a sha256 index. |
| [dx-protocol](#dx-protocol) | `org.tatrman:dx-protocol` | Document extraction work items and completions, the structural type registry, the pack YAML parser. |
| [execution-receipt](#execution-receipt) | not published | The one builder of a `worker.v1.ExecutionReceipt`. |
| [fuzzy-common](#fuzzy-common) | `org.tatrman:fuzzy-common` | The serializable result types of a fuzzy match (the lex-matcher REST shape). |
| [grounding-core](#grounding-core) | `org.tatrman:grounding-core` | `plan.v1` expression builders and the SQL preview renderer of the grounding kernels. |
| [grounding-lexicon](#grounding-lexicon) | `org.tatrman:grounding-lexicon` | Reads one kernel's `ground:<kind>` trigger slice from a compiled lexicon archive. |
| [integration-harness](#integration-harness) | not published | Support for the integration test tier: the `@RequiresContext` readiness gate over a live namespace. |
| [keycloak-auth](#keycloak-auth) | `org.tatrman:keycloak-auth` | A Keycloak `client_credentials` token provider with a caching decorator. |
| [ktor-configurator](#ktor-configurator) | `org.tatrman:ktor-configurator` | Ktor server and MCP server bootstrap: CORS, JSON, call logging, health, admin gate. |
| [lex-matcher-core](#lex-matcher-core) | `org.tatrman:lex-matcher-core` | The embedded fuzzy-matching engine: token index, vocabulary, index-first retrieval, cascade. |
| [lexicon-transport](#lexicon-transport) | not published | Reads compiled lexicon archives from local paths or HTTP(S) URLs. |
| [llm-client](#llm-client) | `org.tatrman:llm-client` | HTTP client for the LLM gateway's `/v1/chat/completions`, and a Koog `PromptExecutor` over it. |
| [logging-config](#logging-config) | `org.tatrman:logging-config` | Logback JSON and OTel logging, gRPC call logging and trace-context interceptors. |
| [mcp-identity](#mcp-identity) | not published | Caller identity for an MCP door: bearer verification, identity sources, the fail-closed gate. |
| [meta-client](#meta-client) | `org.tatrman:meta-client` | Suspend gRPC client for the metadata service (`meta.v1`). |
| [otel-config](#otel-config) | `org.tatrman:otel-config` | Builds the OpenTelemetry SDK (OTLP traces, metrics, logs) and coroutine-safe span helpers. |
| [pgmq-client](#pgmq-client) | `org.tatrman:pgmq-client` | A plain JDBC client for pgmq queues, with the vendored pgmq SQL install as a Flyway location. |
| [text](#text) | `org.tatrman:text` | The one text fold (lowercase, NFD, strip marks) every matcher shares. |
| [transfer-core](#transfer-core) | `org.tatrman:transfer-core` | The Charon transfer seam: `MoveExecutor`, `Plan`, `CharonError` over `transfer.v1`. |
| [translate-snapshot](#translate-snapshot) | not published | The adapter from a metadata `ModelSnapshot` to the translator's `ModelHandle`. |
| [whois-common](#whois-common) | `org.tatrman:whois-common` | The serializable user and role records of the identity directory. |
| [otel-config (Python)](#otel-config-python) | not published | OpenTelemetry setup, logging and FastAPI middleware for the Python units. |
| [proto](#proto) | `org.tatrman:server-proto` | The gRPC and protobuf wire contracts of the server, with the wire-compatibility gate. |
| [proto-docwh](#proto-docwh) | `org.tatrman:proto-docwh` | The document warehouse Store and Pipeline wire contracts. |
| [proto-llm](#proto-llm) | not published | The `llm.v1` wire contract (`LlmGatewayService`). |

Build or test one Kotlin library with its directory name: `just build-kt text`, `just test-kt text`.
`otel-config` exists twice: `just test-kt otel-config` resolves to the Kotlin one; name the Python
one by path. The general commands are in [build and test](../how-to/build-and-test.md), the
release steps in [release](../how-to/release.md).

## capabilities-client

Package `org.tatrman.capabilities.client`. A service announces its tools or agents to a capabilities
registry, which is an external service not in this repository.

- `CapabilitiesClient.startupRegister(capability, endpoint, …)` posts the
  `org.tatrman.capabilities.v1.Capability` to `<endpoint>/v1/capabilities/register` and then sends a
  heartbeat to `<endpoint>/v1/capabilities/<id>/heartbeat` (default every 30 s). It never blocks
  start-up: a failed registration retries in the background with backoff up to 60 s. The returned
  `CapabilitiesClientHandle` exposes `registrationId`, `lastHeartbeatStatus` and `shutdown()`.
- `CapabilitiesReadClient` reads `/v1/capabilities`, `/v1/capabilities/agents` and
  `/v1/capabilities/<id>` with a TTL cache; it throws `CapabilitiesUnreachableException` on a cache
  miss with the registry down.

The MCP tools and `services/grounding-mcp` use it and register only when `CAPABILITIES_MCP_URL` is
set.

## component-testkit

Package `org.tatrman.testkit`. Add it to a module's `componentTest` source set
(`"componentTestImplementation"(project(":shared:libs:kotlin:component-testkit"))`); it brings
Testcontainers and the Kotest runner as `api`.

- `Containers.postgres()`, `.mssql()`, `.wiremock()`: factories with pinned images
  (`postgres:16-alpine`, `mcr.microsoft.com/mssql/server:2022-latest`, `wiremock/wiremock:3.13.2`).
- `WireMockAdmin(baseUrl)`: `reset()`, `importMappings(json)`, `importMappingsFromResource(path)`,
  `requestCount()` over WireMock's `/__admin` API. The integration tier uses the same client
  against an in-cluster WireMock.
- `SqlScripts.run(connection, script)` / `runResource(...)`: runs a seed script split on `GO`
  batch separators, with any JDBC driver.
- `CiOnly`: a Kotest condition (`@EnabledIf(CiOnly::class)`) that runs a spec only when `CI` is
  set or `-DmssqlLocal` is given. It keeps the amd64-only MSSQL spec off Apple Silicon laptops.

The tier runs with `just test-component`.

## data-formatter

Package `shared.formatter`. Stateless entry points on `DataFormatter`:

- `fromArrow(arrowIpc, output, options)`: one Arrow IPC stream.
- `fromArrowBatches(batches, output, options)`: several IPC streams (one per worker message) with
  the same schema, concatenated; `options.rowLimit` caps the total and marks the result truncated.
- `fromJsonRows(bytes, output, options)`: a JSON array of row objects; column types are inferred.

`OutputFormat` is `JSON`, `CSV` (RFC 4180), `TSV`, `MARKDOWN` (GFM table), `XLSX` (streaming POI)
and `PARQUET` (Avro schema, Snappy); each carries its media type and a `binary` flag for XLSX and
Parquet. `FormatOptions` sets the row limit, timestamp zone, hidden columns (regex), a `#`
row-number column, per-column display labels and value labels (`columnMetadata`,
`preferredLanguage`, `substituteValueLabels`) and the JSON `__columnLabels` side-car. The result is
a `FormattedResult` with the bytes and the visible columns. An Arrow type outside the supported set
throws `UnsupportedArrowType`.

## db-common

Package `shared.libs.db.common`. `DatabaseConnection.fromConfig(config, path)` reads a HOCON block
with `type` (`POSTGRES` or `MSSQL`), `host`, `port`, `database`, `user` and `password`; `init()`
opens a HikariCP pool (3 connections, auto-commit off, repeatable read) and connects Exposed to
it. `query { … }` runs a block in an Exposed transaction; `getDataSource()`, `getConnection()` and
`close()` give the pool to other code. MSSQL connections use `encrypt=true;trustServerCertificate=true`.

The jar also carries `logback-base.xml`, an includable Logback fragment with the `JSON_CONSOLE`
appender.

## diagnostics

Package `org.tatrman.diagnostics`. `RgDiagnostics` holds the named diagnostics of the
understanding services (ids `RG-NLP-*`, `RG-FUZ-*`, `RG-GND-*`, `RG-RES-*`), each with a stable id,
a `Severity`, a message template and a suggestion. `RgDiagnostics[id]` looks one up,
`render(id, "name" to value)` fills its `{name}` placeholders, and `RgDiagnosticException` carries
one so a caller can branch on the id. `RgDiagnosticsSpec` pins the table. Used by
`services/lex-matcher`, `services/metadata` and `services/resolver`.

## doc-parser

Package `org.tatrman.docparser`. `DocumentParser.parse` returns a tree of `DocNode`s for Markdown
(flexmark), HTML (jsoup), PDF (PDFBox) and plain text; `parseJsonSections` returns one section per
object of a JSON object or array, with raw code-point offsets. The paragraph splitter prepares the
tree for ingestion. The parser opens no network connections.

## docwh-operator-auth

Package `org.tatrman.docwh.pipeline.auth`. `BearerAuthenticator` resolves a bearer to a
`CallerIdentity` with its realm roles. Signed mode is the default: an RS256 signature checked
against the keys of an `HttpJwksProvider`, a future expiry, and the configured issuer and audience.
Fixture mode (`verifySignature = false`) decodes local test bearers and is for tests only.
`CallerIdentity.toString()` redacts the bearer. The Pipeline owns role checks and visibility.

## dx-fixtures

No code: the document extraction fixtures of `shared/proto/fixtures/dx` (their one source) as resources under
`dx-fixtures/`, unchanged. The work-item, completion and Store wire samples, the structural type registry and
schemas and the `hartland-mini` pack. `dx-fixtures/INDEX.sha256` lists every file with its
sha256. A repository that tests against the fixtures unpacks this artefact instead of keeping a copy.

## dx-protocol

Package `org.tatrman.dx.protocol`. The JSON work items and completions exchanged with document
extraction workers (`WorkItem`, `Completion`, `CanonicalJson`), the structural type registry
(`dx/types`, `dx/schemas` resources) and the parser for pack YAML (`PackYaml`), which keeps the
PyYAML-compatible scalar types and refuses duplicate keys and unsafe values. `PackYaml.kt` adapts
PyYAML resolver patterns under the MIT licence, as `NOTICE` records: the text ships in the JAR as
`META-INF/LICENSE-PyYAML`, and the POM lists it after Apache-2.0.

## execution-receipt

Package `org.tatrman.worker.receipt`. `ExecutionReceiptBuilder` builds the `worker.v1.ExecutionReceipt`
attached to a result batch: `statementHalf(...)` in the JVM workers, `planHalf(...)` in the query
service, `merged(...)` to join them. Four rules hold for every caller:

- a statement over `MAX_STATEMENT_CHARS` (65 536) is omitted and replaced by a reference, never
  truncated; a dispatched plan over `MAX_PLAN_BYTES` (262 144) is marked `over_cap`;
- bound parameters carry names, types and count; values are always `<masked>`;
- a dispatched plan that writes rows which stand in the plan itself (a row write, a procedure call's
  arguments, a store over literal rows) is omitted and marked `values_in_plan`; a store whose rows come
  from a read is kept;
- `guarded { … }` turns any failure into an absent receipt and one WARN, so a receipt never fails
  a run.

`workers/worker-polars` is Python and carries its own copy of these rules.

## fuzzy-common

Package `org.fuzzy.common`. The `@Serializable` types of a fuzzy match result: `FuzzyMatchResponse`
(matches, error, the matched algorithm, the vocabulary version), `FuzzyMatch` (candidate, score,
category, source `MEMBER` or `VOCABULARY`, target ref), and its `Provenance` and `TokenHit`
details. They are the JSON shape of lex-matcher's REST surface and mirror the `fuzzy.v1` gRPC
messages.

## grounding-core

Package `org.tatrman.grounding.core`. The shared kernel of the grounding services
(`services/chrono`, `services/geo`, `services/money`):

- `PlanExpr`: builders for the `plan.v1` `Expression` fragments a grounding recipe is made of:
  `col`, `param`, `fn`, comparisons (`ge`, `gt`, `lt`, `le`, `eq`), `and`, `mul`, and the
  catalog functions `periodStart`, `periodEnd`, `geoDistanceM`. A `decimal` value binds as an exact
  string.
- `SqlRenderer.render(expression)` / `renderJoin(...)`: renders an `Expression` to Calcite-parsable
  SQL with `{name}` parameters, the `sql_preview` of every grounding result. Column names are
  double-quoted.

## grounding-lexicon

Package `org.tatrman.grounding.lexicon`. `GroundingSliceSource(kind, archivePath)` reads one
kernel's `ground:<kind>` entries (`chrono`, `money`, `geo`) from a compiled lexicon archive.
`refresh()` reloads it when the archive changed; `current()` returns the loaded `GroundingSlice`
without touching the disk. A missing or unreadable archive is never fatal: the slice is empty and
the kernel grounds with its own rules. `GroundingSlice.matches(span)` / `matched(span)` and
`forLang(locale)` answer "is this span mine?"; each `GroundingTerm` carries its match method
(`Exact`, `Tokens`, `Typos`).

The services' charts mount the archive through the [library chart](library-chart.md#optional-mounts).

## integration-harness

Package `org.tatrman.testkit.integration`. Support for the integration tier: specs that run against
services already deployed in a Kubernetes namespace. The harness only reads cluster state; it never
deploys.

- `@RequiresContext("<name>")` with `@ApplyExtension(RequiresContextExtension::class)` on a Kotest
  spec: before the spec, the extension finds the namespace of context `<name>` (system property
  `namespace`, or the namespace labelled with the context name, see
  `Fabric8ClusterReader.CONTEXT_LABEL`), checks that every Deployment, StatefulSet and Job there is
  Ready, and fails fast if not.
- `spec.contextHandle()` returns a `ContextHandle`: `url("<service>")` opens a port-forward through
  the API server and returns a `http://localhost:<port>` URL; `wireMockAdmin` is the URL of the
  context's WireMock, for `WireMockAdmin` from [component-testkit](#component-testkit).
- `ClusterReader` / `Fabric8ClusterReader`: the read-only cluster port (system property
  `kubeContext` selects a kube context).

Add it to a module's `integrationTest` source set
(`"integrationTestImplementation"(project(":shared:libs:kotlin:integration-harness"))`) and put specs
under `src/integrationTest/kotlin`. The `integrationTest` task is skipped unless a context is named:

```sh
./gradlew :tools:query-mcp:integrationTest -Pcontext=<name> -Pnamespace=<namespace>
```

`ContextNameRegistrySpec` (component tier) checks that every `@RequiresContext` name has a
`test-contexts/<name>/context.yaml` in a checkout of the deployment repository. It runs only when
the test JVM gets the checkout path as system property `olympDir`, and skips otherwise.

## keycloak-auth

Package `org.tatrman.keycloak.auth`. A service-account token for calls to other services:

- `TokenProvider`: `suspend fun getToken(): String`.
- `KeycloakTokenProvider.create(tokenUrl, clientId, clientSecret, …)` posts the
  `client_credentials` grant to the token URL. Options: timeout, `strictEndpoint` (no redirects),
  `redactFailureDetails`, an own `SSLContext`. An answer that is not a success throws
  `TokenEndpointStatusException` with its HTTP `status`. `fromConfig(config, path)` builds the URL from
  `host`, `port`, `protocol` and `realm` and reads `client-id` and `client-secret`.
- `CachingTokenProvider.create(...)` wraps a provider in a Caffeine cache that renews the token
  before it expires.

Used by `infra/identity` and `services/automation`.

## ktor-configurator

Package `shared.ktor` (MCP parts in `shared.ktor.mcp`). The HTTP entry point of the Kotlin services
and MCP tools.

- `KtorConfigFactory.fromConfig(config, serviceName, defaultPort)` builds a `KtorServerConfig` from
  `server.port` (or `ktor.deployment.port`), `telemetry.enabled`, `callLogging` and
  `forwardedHeader`; `KtorServerBootstrap.createServer(config) { … }` creates the CIO or Netty
  embedded server and
  `Application.installKtorServerBase(config)` installs JSON content negotiation, CORS, call logging
  and forwarded headers.
- `serveUntilStopped()` starts such a server and waits until the process is stopped. Every Kotlin service and MCP tool of this
  repository starts with it. When the server is lost while the process goes on, the process ends itself with
  [a code of its own](#exit-codes). `ports` names the ports to watch when a process has a second server, `within` the longest time
  for its shutdown hooks, and `beforeTheEnd` waits for an end that the process has begun in its own way.
- `KtorConfigFactory.mcpFromConfig(...)`, `McpKtorServerBootstrap` and
  `Application.installMcpKtorBase(...)` do the same for an MCP server, with `/health` and `/ready`;
  `McpKtorConfig.timeoutFor(tool)` gives a tool's timeout. `mountMcpStreamableHttp(path = "/mcp", …)` and
  `mcpStreamableHttpWithSessionExpiry(...)` mount the MCP SDK's Streamable HTTP transport with an
  idle-session timeout and a session cap. `safeMcpTool(name, timeoutMs) { … }` wraps a tool handler in its
  timeout and logs each call's outcome and duration, and answers [what the handler throws](#tool-errors);
  `installMcpRequestHeaders()` makes the caller's `Authorization` and
  `X-User-Id` headers readable in tool handlers (`McpRequestHeaders`).
- `Route.adminOnly(config) { … }` refuses (403) callers without an `admin` role in `X-Roles` or a key
  from `security.admin-api-keys` in `X-API-Key`, whatever `security.enabled` says.

| Setting | Default | Meaning |
|---|---|---|
| `KTOR_CORS_ALLOWED_HOSTS` (env) | `localhost:5173,localhost:7010` | CORS hosts, comma-separated. |
| `KTOR_LOG_PROBE_PATHS` (env) | `/health,/ready,/healthz,/readyz,/livez,/metrics` | Paths left out of the call log; empty logs all. |
| `MCP_DNS_REBINDING_PROTECTION` (env) or `mcp.dns-rebinding-protection` | `true` | The MCP SDK's Host and Origin checks. |
| `server.response-write-timeout-s` | `180` | Netty response write timeout. |
| `mcp.connection-idle-timeout-seconds`, `mcp.request-timeout-seconds` | `120`, `90` | MCP server timeouts. |
| `mcp.default-tool-timeout-ms`, `mcp.tool-timeouts.<tool>` | `60000` | Tool timeouts. |
| `security.admin-api-keys` | none | Comma-separated admin keys for `adminOnly`. |

<a id="tool-errors"></a>
**What a caller reads when a tool throws**

| The handler throws | `errorCode` | `error` | More |
|---|---|---|---|
| `ToolArgumentException` | `INVALID_ARGUMENT` | its own words, which say what to send instead | `message` with the same words |
| anything else | `EXECUTION_ERROR` | `An unexpected error.`, the same each time | `number`, and `message` with the sentence and the number |
| nothing within the timeout | `TIMEOUT` | the tool's name and the limit | |

- **The number** leads to the log of the server: its line has the same number, the exception's class, its words and its stack. Callers are
  told none of these.
- **For the arguments** there are `singleArg`, `wholeNumberArg`, `objectArg` and `listArg`, which throw the first kind.
  `UnexpectedError.logged(log, what, cause)` gives a tool the sentence and the number for an answer of its own.
- **An error outside of a tool,** in `/ready` for example, is a 500 with `{"error": "An unexpected error.", "type": "InternalServerError", "number": "…"}`.

<a id="exit-codes"></a>
**The exit codes of the Kotlin services**

| Code | What happened |
|---|---|
| 143 | the process was told to stop (`SIGTERM`), by Kubernetes or by hand |
| 1 | the start failed; the log has the error |
| 3 | `automation` only: [its memory ran out](units/automation.md#when-memory-runs-out) |
| 4 | an HTTP server of the process was lost; the log has one line at `ERROR` that begins with `The server is lost` |
| 137 | the process was killed from outside. With `OOMKilled` the container met its memory limit |

- **A server is lost** when its own wait ends although nobody stops the process, or when its port was open and then refuses three
  knocks in a row, 5 seconds apart. The process then ends within 30 seconds, in `automation` after the steps in flight
  ([a replica that stops](units/automation.md#a-replica-that-stops)). Kubernetes starts it again.
- **What is not noticed:** a server that takes connections and answers none. The liveness probe is for that, so it stays needed.

## lex-matcher-core

Package `org.tatrman.fuzzy.core`. The matching engine of `services/lex-matcher`, also embedded by
`services/resolver`. `FuzzyMatcher` offers `match`, `matchCascade` (algorithm steps with a minimum
score), `batchMatch` (several spans, one vocabulary version) and `lookup` (category-scoped). It
reads candidates through `MatchRepository`, which the service implements; the engine itself has no
loaders, refresh loop or configuration. Inside: `TokenIndex` and `TokenVocabulary` (IDF-weighted
tokens), `VocabularyResolver` and `IndexFirstRetriever` (a query token is resolved once against the
vocabulary, not per candidate), `TokenBasedMatcher` and `TokenBasedMatcherV2` (the v1 and v2
scorers), `MatchProfile` (a lexicon row's declared profile), `OverlayStore` (estate-learned
entries) and `Lemmatizer` (`NoopLemmatizer` when no NLP backend is available). Text folding comes
from [text](#text).

## lexicon-transport

Package `org.tatrman.lexicon.transport`. `ArchiveInputs(localPaths, urls)` gives the lexicon
readers of `services/lex-matcher` and `services/resolver` one way to read compiled archives. With no
URLs it reads the local paths (a mounted ConfigMap). With URLs (HTTP or HTTPS, no credentials, no
fragment) they replace the local list in the same order; each is fetched with `If-None-Match` and a
30 s download deadline. `paths`, `location(path)` and `read(path)` are the reader's view.

## llm-client

Package `org.tatrman.llm.client`. A client of the [LLM gateway](units/llm-gateway.md)'s HTTP API;
no unit in this repository uses it.

- `LlmGatewayClient(LlmGatewayEndpoint(host, port, timeoutMs, apiKey, maxTokens, reasoningEffort))`
  posts to `http://<host>:<port>/v1/chat/completions`. `complete(...)` returns a `Result` and
  never throws: an unreachable gateway, a non-2xx answer or an undecodable body is a failure.
  `completeWithMeta(...)` also returns an `LlmCompletion` with the gateway's prompt-log id
  (`X-Prompt-Log-Id`), the provider and model that served the call, the cache flag, tokens and cost.
  `model` is a tier key (`haiku`, `sonnet`, `opus`) the gateway maps.
- `LlmCallContext` is a coroutine context element; a call made inside it sends `X-Turn-Ref`,
  `X-Call-Purpose`, `X-End-User-Subject` and `X-Agent-Id`. With `propagateTrace` the current span
  goes out as a W3C `traceparent`.
- `LlmGatewayPromptExecutor` is a Koog `PromptExecutor` over the client: `execute` works,
  streaming and moderation throw `UnsupportedOperationException`, tools are ignored, and an
  `onCompletion` callback receives every successful `LlmCompletion`.

## logging-config

Package `shared.logging`. The jar's `logback.xml` sends the root logger at INFO to two appenders:
`JSON_CONSOLE` (Logstash JSON with the MDC keys `traceId`, `spanId`, `userId`, `requestId`, see
`MdcKeys`) and `OTEL` (the OpenTelemetry Logback appender, which [otel-config](#otel-config)
installs).

- `IncomingCallLoggingInterceptor` / `OutgoingCallLoggingInterceptor`: gRPC server and client
  interceptors that log each call and its close status, on loggers `grpc.in.<method>` and
  `grpc.out.<method>`; at DEBUG also the request and the answer. See [the call log](#the-call-log).
- `OtelPropagatingClientInterceptor` / `OtelContextServerInterceptor`: carry the W3C trace context
  across a gRPC hop. Install both halves for one trace across services.
- `HttpClient.installLoggingInterceptor(...)`: request and response logging for a Ktor client.
- `LogLevelDefiner`: `LOG_LEVEL` for a `logback.xml`, INFO where it is not set or is no level.
- `LoggingUtils`, `StackTraceUtil`: error logging helpers.

### The call log

The services take the level of the call log from `LOG_LEVEL`: `TRACE`, `DEBUG`, `INFO`, `WARN`, `ERROR` or `OFF`.
Where it is not set, or is none of these, it is INFO. `LOG_LEVEL` is also the level of the service's own log, so its
DEBUG lines need `LOG_LEVEL=DEBUG` too; so do the DEBUG lines of the libraries in it.
`LOG_LEVEL=WARN` quiets the INFO lines of both. In `resolver` the libraries stay at INFO whatever the variable says.

At DEBUG a request and an answer are one line of protobuf text each. The rendering stops at the cut, and the end of a
cut line says how many bytes the message has.

| Env var | Default | Meaning |
|---|---|---|
| `GRPC_LOG_PAYLOAD_MAX_CHARS` | `4000` | Where a line is cut. |
| `GRPC_LOG_SHOW_VALUES` | off | `true`, and nothing else, shows what the second list below masks. |

Always masked: the text of a field named `token`, `resume_token`, `authorization`, `api_key`, `apikey`, `secret` or
`password`, and a `ttrk-` key in any text.

Masked unless values are shown:

- the value of a parameter and of a literal in a plan (the `Value` and `Literal` of `org.tatrman.plan.v1`); the
  name, the type and the plan's shape stay readable;
- a `source` whose `source_language` is not SQL;
- what the translator wrote: the `output` of its answers, the `statement` of an execution receipt and a stage's
  `canonical_form` in `Explain`;
- the `sql_preview` of a grounding result;
- a bytes field, such as the rows of an answer: its length is shown;
- a field that the service's version of the message does not have: its number is shown.

At DEBUG the call log therefore shows no generated statement unless `GRPC_LOG_SHOW_VALUES=true`. Only the log is masked:
the caller gets the answer and its receipt whole.

Not masked: a value that the caller wrote into a SQL `source` or a question; what a service read from a question or
found for it in the data, such as the resolver's labels, which can be the names of members; and the text of an error.
The masking is the call log's alone. At DEBUG the SQL workers' own lines for a failed statement can hold values, see
[worker-postgres](units/worker-postgres.md) and [worker-mssql](units/worker-mssql.md).
At INFO neither a request nor an answer is logged; the description of a failed call is, as a warning.

## mcp-identity

Package `org.tatrman.mcp.identity`. Who is calling an MCP door or a gRPC edge:

- `IdentityResolver.resolve(...)` takes the identity from, in order, `Authorization: Bearer <jwt>`
  (`preferred_username`, else `sub`; roles from `realm_access.roles`), the `X-User-Id` header, or
  the `user_id` tool argument. It only decodes the JWT.
- `TokenHolder.of(token)` says whose a verified token is. `Client(id)`: it carries the client's id (`client_id`, also written
  `clientId`) and the user name of that client's service account, exactly `service-account-<client id>` with A to Z in lower
  case. `Unclear`: a user name of the service account's form without the matching client id, no user name, or two client ids
  that differ; a door refuses it. `Person(name)`: every other token, by the whole user name. A blank claim counts as absent,
  and `azp` and `sub` decide nothing. Used by `automation` and `metadata`.
- `JwksBearerVerifier(keys, issuer, audience)` verifies an RS256 token: algorithm, `kid`, signature,
  `exp`, `iss` and `aud`. `HttpJwksKeySource(jwksUri)` fetches and caches the realm's keys and
  re-fetches on an unknown `kid` at most every 30 s.
- `IdentityGate.decide(authorization, userIdHeader, argUserId, requireIdentity, policy, verifier)`
  returns `Allow(identity)` or `Reject(code)`: `invalid_token` when a verifier refuses the bearer,
  `identity_conflict` when the token and `user_id` disagree, `missing_user_identity` when identity
  is required and none resolves.
- `IdentityPolicy.PERMISSIVE` (the default) trusts all three sources and the `admin:` user-id
  prefix; `IdentityPolicy.TOKEN_ONLY` trusts the bearer token only, for a door exposed beyond a
  trusted network.

## meta-client

Package `org.tatrman.metadata.client`. `MetadataGrpcClient` is a suspend interface over the
[metadata](units/metadata.md) service's `org.tatrman.meta.v1.MetadataService`: `listRoles`,
`getRolesForEntity`, `getModel`, `listObjects`, `listQueries`, `getObject`, `getQuery`,
`resolveArea`. `GrpcMetadataGrpcClient(host, port, deadlineSeconds = 10)` implements it over a
plaintext channel with keep-alive. The client keeps no cache; callers cache on the model's
`content_hash`. Used by `tools/meta-mcp`.

## otel-config

Package `shared.otel`. `createOpenTelemetrySdk(OtelEndpointConfig(serviceName, protocol), enabled)`
returns `OpenTelemetry.noop()` when disabled (wire it to the service's `telemetry.enabled`).
Enabled, it builds one SDK with OTLP gRPC exporters for traces, metrics and logs, the W3C trace
context propagator, a `service.name` resource, and installs the Logback `OpenTelemetryAppender`
so logs from [logging-config](#logging-config) are exported.

| Env var | Default | Meaning |
|---|---|---|
| `OTEL_EXPORTER_OTLP_HOST` (name set by `hostEnvVar`) | `localhost` | Collector host. |
| `OTEL_EXPORTER_OTLP_GRPC_PORT` | `4317` | Port for `protocol = "grpc"`. |
| `OTEL_EXPORTER_OTLP_HTTP_PORT`, `OTEL_EXPORTER_OTLP_HTTPS_PORT` | `4318`, `4319` | Ports for `http` and `https`. |

`Tracer.withSpan(name) { … }` runs a suspend block in a child span that survives coroutine
dispatch; `Flow.tracedFlow(tracer, name)` does the same for a cold flow. Both record an exception
and set `ERROR` status.

## pgmq-client

Package `org.tatrman.pgmq`. `Pgmq` sends, reads, archives and deletes messages of pgmq queues over
plain JDBC; consumers supply the driver. `PgmqMigrations.LOCATION` is a Flyway location holding the
pgmq 1.13.0 SQL-only install, vendored unchanged. That SQL is under the PostgreSQL License: the
text ships in the JAR as `META-INF/LICENSE-pgmq`, and the POM lists it after Apache-2.0.

## text

Package `org.tatrman.text`. `Normalization.fold(text)` is lowercase, then NFD, then strip combining
marks. Every matcher (lex-matcher, the grounding kernels, metadata search) folds through it, so
their results agree byte for byte; the golden vectors in `NormalizationSpec` are the fixture. It has
no dependencies.

## transfer-core

Package `org.tatrman.charon.core`. The contract of the [charon](units/charon.md) transfer service,
published so a consumer can embed the transfer in-process:

- `MoveExecutor`: `materialize`, `stage`, `copy`, `evict`, `describe`, each taking a validated
  `Plan` and returning `Either<CharonError, …>` with the `transfer.v1` result types.
- `CharonError`: the sealed failure set; `toStatus()` maps each to a gRPC status and each carries
  a `ResponseMessage` for the caller. Never retry on `commit_outcome_unknown`: the rows may
  be stored.
- `MoveRpc` and `LocationKind` (`SEAWEED`, `REDIS`, `WORKER_DF`, `DB_TABLE`).
- `ConnectionSecretResolver`: resolves the `${VAR}` credential tokens of a connection. The default
  reads environment variables; a deployment can register another resolver through `ServiceLoader`,
  also from jars in a plugin directory.
- `ImmutableBlobStore`: compare-and-create storage for immutable snapshots.

Used by `services/charon` and `services/automation`.

## translate-snapshot

Package `org.tatrman.translate.snapshot`. `SnapshotModelHandle.from(...)` turns a metadata
`ModelSnapshot` into the ttr-core translator's `ModelHandle`: DB tables and views, foreign keys,
entities, relations, entity mappings and saved queries. `BindingNames` resolves binding references,
and `withPlanNamespaces(...)` adds the DB namespaces a plan names for one request. One adapter
serves both `services/translate` (query time) and `services/metadata` (member vocabularies, index
time), so the index and the query see the same model. `services/automation` uses it too.

## whois-common

Package `org.tatrman.identity.domain`. The `@Serializable` records of the
[identity](units/identity.md) directory: `UserRecord` (internal id, e-mail, names, and one
`UserIdRecord` per `UserSource`: `KEYCLOAK`, `ERP`, `ENTRAID`) with the helpers `keycloakId`, `erpId`
and `allRoles`. Used by `infra/identity` and by `services/validate` to read the directory's JSON.

## otel-config (Python)

Module `otel_config` (`shared/libs/python/otel-config`). The Python units (`services/nlp`,
`workers/worker-polars`, `workers/worker-docproc`) take it as a path dependency.

- `setup_opentelemetry(service_name, otel_endpoint, protocol="grpc", insecure=True)` sets the global
  tracer, meter and logger providers with OTLP exporters (gRPC or HTTP), attaches an OTel handler to
  the root logger at INFO, and returns the tracer, meter and logger provider.
- `instrument_fastapi(app)` applies the FastAPI instrumentation.
- `LoggingMiddleware` (request and response logging with trace and user ids),
  `HttpClientLoggingInterceptor` (httpx), `OTELLoggingHandler`.

## proto

`shared/proto`, artifact `org.tatrman:server-proto`. The `.proto` files under
`src/main/proto/org/tatrman/<pkg>/v1/` and the Java, Kotlin and gRPC code generated from them. The
build also assembles a Python package (`shared-proto`) for the Python units. The `plan.v1`,
`transdsl.v1` and `dfdsl.v1` messages come from the ttr-core artifact `org.tatrman:ttr-plan-proto`
and are not generated here; a check fails the build if the jar ever contains them.

One package per service (`meta.v1`, `query.v1`, `translate.v1`, `validate.v1`, `dispatch.v1`,
`worker.v1`, `fuzzy.v1`, `nlp.v1`, `resolver.v1`, `grounding.v1`, `transfer.v1`, `metis.v1`) plus the
shared messages in `common.v1`, `security.v1` and `capabilities.v1`. Which unit serves each service
is listed in [APIs](apis.md#grpc-services).

**Wire-compatibility gate.** Every `generateProto` run writes a descriptor set.
`ProtoCompatSpec` (part of `:shared:proto:test`, so every build and the CI build job run it)
compares it with the committed baseline `shared/proto/compat/wire-baseline.desc` and fails on any
change that is not purely additive: a removed or renamed message, field, enum value, service or
RPC, or a changed field number, type, label, or RPC signature. To accept a deliberate wire change,
run `just proto-baseline` and commit the new baseline with the proto change; see
[change a wire contract](../how-to/change-a-wire-contract.md). The other two files in `compat/` are
frozen older shapes for the old-client tests of `resolver.v1` and `fuzzy.v1`.

## proto-docwh

`shared/proto-docwh`, artifact `org.tatrman:proto-docwh`. The `docwh.store.v1` and
`docwh.pipeline.v1` contracts of the document warehouse Store and Pipeline, with the generated Java,
Kotlin and gRPC code. Every response carries the common `ResponseMessage` from `server-proto`, its
one project dependency. A test compares the generated descriptors with the committed public surface.

## proto-llm

`shared/proto-llm`, not published. The `org.tatrman.llm.v1` contract (`LlmGatewayService`), kept in
its own module so the generated LLM stub stays off the classpath of every service that depends on
`shared/proto`. Only `services/llm-gateway` depends on it. No server implements
`LlmGatewayService`: the LLM gateway serves HTTP only (see [llm-gateway](units/llm-gateway.md)).
