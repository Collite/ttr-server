# query

The door of the [governed query path](../../overview/query-path.md). It takes a query in any supported language, chains
translate → validate → dispatch → a worker, and streams the worker's Arrow IPC batches back. It keeps an LRU cache of
compiled plans, maps worlds to connections, and hosts the opt-in Arrow Flight SQL edge for BI clients.

## Interfaces

| Interface | Port | Notes |
|---|---|---|
| HTTP | 7305 (`QUERY_SERVER_PORT`) | probes, cache refresh, receipts |
| gRPC | 7306 (`QUERY_SERVER_GRPC_PORT`) | `org.tatrman.query.v1.QueryService`, see [gRPC services](../apis.md#grpc-services); no authentication of its own |
| Flight SQL | 7308 (`QUERY_FLIGHT_PORT`) | opt-in BI edge, see [Flight SQL](../apis.md#flight-sql) |

`QueryService` RPCs:

- `Run`: run a query (SQL, transformation DSL, DataFrame DSL or RelNode) and stream `worker.v1.ResultBatch`.
- `Compile`: translate and validate only; returns the validated plan, the parameters it references and the predicted
  schema fingerprint. A successful entity-level compile also returns `er_reads`, the entities the plan reads.
- `RunSavedQuery`: read a saved query's stored plan from metadata and run it the same way.
- `Translate`: passthrough to translate's any-to-any `Translate`.
- `GetStatus`: readiness and cache statistics.

It calls translate (gRPC 7276), validate (7286), dispatch (7291) and, for saved queries and the Flight SQL catalog,
metadata (7261). Image `ghcr.io/collite/query`; Helm value key `query`. Agents reach it through
[query-mcp](query-mcp.md); BI tools through the Flight SQL edge.

## Behaviour

**Parameters.** SQL parameters are written `{name}` and bound by name in `context.parameters`. Each execution checks
the named references of its executable plan, cached plans included: a reference with no value is refused
`parameter_unbound` before dispatch. Explicit NULL (`is_null = true`), zero and false are values; an omitted optional
parameter must be sent as explicit NULL. Bind the bare name (`id`, not `{id}`). For SQL text, give the parameter names
and types so translate can parse `{name}`. `Compile` reports an unbound reference instead of refusing it.

**The type of an empty value.** A worker sends an empty value with a type, and PostgreSQL decides by it whether the value
can stand beside a column. For an empty value without a type, query takes that of what stands beside the parameter in the
plan:

| Beside the parameter | The empty value is sent as |
|---|---|
| a text | `text` |
| a whole number | `int` |
| any other number | `decimal`, which cuts no digits |
| a yes/no value | `bool` |
| a date, a time or a timestamp | `timestamp`, which PostgreSQL takes for each of them |
| two types, also two kinds of number, or nothing with a type | without a type, so as text |

Give the type yourself in three kinds of question:

- **An optional filter on a date,** `{p} IS NULL OR sold_on = {p}`. PostgreSQL ends with "could not determine data type"
  otherwise.
- **`COALESCE({p}, amount)`.** Nothing in it names a type, and the amounts come back as texts otherwise.
- **One parameter beside two kinds of number,** `quantity = {p} OR amount = {p}`. PostgreSQL ends with "operator does not
  exist" otherwise; `decimal` stands beside both.

A type that the caller gives stays as it is. SQL Server gets `decimal` and `timestamp` as text and takes the type of the
column. This holds for questions; the values of row writes and of procedure calls go on as they came.

**Read scope.** `RunRequest.allowed_er_reads` limits `Run` and `Compile` to the listed entity qnames. Query checks the
validated entity-level plan on every request, cache hits included; an undeclared read, or a plan that cannot be
inspected, is refused `out-of-scope-read`. An empty list permits no model reads.

**Row caps.** When the row cap cut an answer, the last batch carries `top_n_applied` as a WARNING and as a typed
notice (`requested`, `applied`). The cap itself is validate's ([row caps](validate.md#row-caps)).

**One model per question.** A question can take several calls to translate, and each answer names the model it was made
from. When the names within one question differ, query asks the question again from the start, once. If the model
changes again, it refuses with `translator_unavailable` and "The model changed while the question was translated; ask
again." This holds for `Run`, `Compile` and row writes, and always before anything is dispatched. The counter
`query_model_changed_total` has the attribute `outcome`: `asked_again` or `refused`. A translate that names no model is
not compared. Each call after the first one tells translate the model's name, so metadata is asked once for them all.

The plan goes to dispatch with the name of the model that validate checked it with. When the model changes after that and
translate no longer has the named one, the worker answers `translator_unavailable`. Nothing has been sent to the database, and query
does not ask again by itself: the caller may ([a new model](translate.md#a-new-model)).

**A message that is too large.** When translate or validate refuses a message for its size, or their answer is over query's own limit,
the message of `detector_unavailable`, `translator_unavailable` or `validator_unavailable` is the gRPC library's own, as
`RESOURCE_EXHAUSTED: gRPC message exceeds maximum size 33554432: 40000123`: the limit, then the size. The same question meets it
again, so do not repeat it. Any other failure of these calls may pass.

**When query itself runs out of memory.** Before anything has gone on to dispatch, the answer of `Run` and `Compile` is the message
`query_unavailable`, "the query service ran out of memory": nothing has run, and a later try may pass. After that it is
`query_failed`, which does not say whether anything has run, and for a procedure call a gRPC status, as for any unknown outcome.

<a id="room-for-large-requests"></a>
**Large requests have a share of the heap.** A `Run` or a `Compile` whose message has 256 KiB or more is counted before it is read,
with 30 times its size: about what a write with many small columns takes. All of them that are under way may have
`QUERY_LARGE_REQUESTS_HEAP_PERCENT` of the heap together, which with the chart's values is about 12 MiB of messages. The next one is not
read and is answered at once with the message `query_unavailable`, "the query service is busy with other large requests and has no room
for this one now; nothing has run". Send it again a little later.

- **The room is free again when the work is done,** also where the caller has gone before that.
- **A request that needs more than the whole share** is taken when no other large one is under way. When smaller large ones follow each
  other without a gap, it can be refused each time: then send the largest at a time of its own, or give the service more memory.
- **What is not counted:** a smaller request, the rows of an answer, and a large question that goes to `translate` directly.

<a id="large-calls-at-the-same-time"></a>
**Large calls at the same time.** Send at most four large reads at once, and send a large write again when it is
[refused for want of room](#room-for-large-requests). **More than four large reads at once can use up the memory of a pod** of
`worker-postgres`, `query` or `dispatch` and end it, and every call that is under way there fails with it. A later release changes the
memory shares. Four large reads at once were all answered in the runs of the table below. A single one can still fail: in a later run one
did, because `dispatch` had no room left for its buffers. Send such a read again. Of eight at once
most fail, and mostly together: in eight tries seven of the eight were answered twice, six once, and one or none five times. After such
a failure send fewer at a time. Of writes of 14 MB one is taken at a time, and the others are refused until it is done. Measured in two
runs on a laptop, with one pod each of `query`, `dispatch` and `worker-postgres`, 1 GiB of memory and one CPU for each, and 33 percent
of it for the heap of `dispatch`. A read had 9,999 rows and 33 MB, a write 9,999 rows, about 14 MB sent and 10 MB answered. A refused
write was sent again for up to 120 seconds, after 0.2 seconds and then after twice as long each time without an end, as `automation` did
it before. Now it waits [7.5 seconds at most](automation.md#the-verdict-table); with these waits the table was not measured:

| At the same time | Answered |
|---|---|
| four reads, half of the tries beside one write | 32 of 32 |
| eight reads, half of the tries beside one write | 24 of 64 |
| one write beside four or eight reads | 8 of 8 |
| four writes, with some reads beside them | 8 of 8, the last after 64 seconds |
| eight writes, with some reads beside them | 10 of 16, the last after 115 seconds; the other six were refused each time |
| the reads beside these four or eight writes | 36 of 36 |

Five to seven reads at once, more pods and more memory were not measured. The failed reads had `worker_stream_failed` or `query_failed`.
A write took 12 to 18 seconds once it was taken. None of the refused writes left a row.

**The chart of `dispatch` gives its heap 40 percent, not the 33 of these runs.** In a run with the charts' values four reads at once were
all answered.

**Plan cache.** Caffeine LRU of the compiled plans of SQL questions over tables, keyed by the model's name as translate
gives it, the SHA-256 of the source, the stated schema and the parameter names and types (not values). The first
question that meets another model empties it; `POST /refresh` empties it on request. A question over entities, and any
source that is not SQL, is compiled on each request, and so is every question when translate names no model.
Caller-dependent validation is never cached. Query needs Translate reachable for every question, so that a question
always runs against the present model: without it, a question with a kept plan is refused `detector_unavailable` too, and
the kept plan is used again when translate is back.

**Identity.** Roles travel in `PipelineContext.auth_roles`, set by the door that verified the caller (query-mcp or the
Flight SQL edge), and go to validate unchanged. Query does not parse tokens on its gRPC port.

**Row writes.** A row-write plan is accepted only from the technical principals listed in
`QUERY_ROW_WRITES_PRINCIPALS` (by `user_id`); the empty default refuses every write (`row_writes_principal`).

**Procedure calls.** A plan that is one stored procedure call (`ProcedureCall`) is accepted as `REL_NODE`, passed on
unchanged and dispatched once; `Compile` validates it and executes nothing. Who may call it is validate's decision
([procedures](validate.md#procedures)): without a rule it is denied. The denial is gRPC `PERMISSION_DENIED` with the reason,
the same on `Run` and on `Compile`. The principals of row writes are not asked for.

A message in the answer means that nothing of the call stayed. Any other gRPC status means that the outcome is not
known, on `Run`. Query's own refusals are therefore messages, always before the dispatch:

| Code | Meaning |
|---|---|
| `procedure_plan_changed` | translate or validate gave back another plan than the call |
| `procedure_not_decided` | validate's answer does not record a grant for this call, as from a validate older than procedure calls |
| `procedure_request_invalid` | the request also has a row window, a read scope or query parameters; a call carries its own arguments |
| `identity` | no `user_id` |
| `access_denied` | the connection is reserved for a protected read |
| `unknown_world`, `world_unspecified`, `translator_unavailable`, `validator_unavailable`, `query_unavailable` | as for any request |

No worker executes procedures yet, so an allowed call ends with dispatch's `no_procedure_worker`. Query's gRPC port does not
verify who the caller is: the user and the roles are what the calling service states, as for reads and row writes.

**Receipts.** The first batch carries the plan half of the execution receipt (dispatched plan, security rules applied,
dispatch target, cache hit, compile time); the last batch carries the full receipt, the worker's statement half
included. A plan left out of the receipt has a reason in `plan_omitted_reason`: `over_cap` when it is larger than 256 KiB,
`values_in_plan` when it writes rows which stand in the plan itself: a row write, a procedure call's arguments, a store over
literal rows. A store whose rows come from a read is kept. To the answer of a row write or a procedure call `query` adds
no plan half today.

## Flight SQL edge

An Arrow Flight SQL server in the same pod (`org.tatrman.query.flight`) for JDBC, ADBC and the `tatrman://` SQLAlchemy
dialect. It is a client of the door: every statement is this service's own `Run`, over a loopback channel, as the
verified caller. Client set-up is in [connect Flight SQL clients](../../how-to/connect-flight-sql-clients.md).

- **Catalog** from metadata, cached by model version: the catalog is the connection's world; schemas `er.entity`
  (entities), `obj.query` (saved logical queries without parameters) and `db.dbo` (bound tables and views). Primary
  keys come from the model; foreign keys only from E-R relations that state join pairs.
- **Statements run eagerly**: `GetFlightInfo` and `CreatePreparedStatement` start the run and read its first batch, so
  the schema is real. A started run nobody fetches is cancelled after `QUERY_FLIGHT_PENDING_TTL_SECONDS`.
- **Results** are the worker batches re-framed. The last batch carries JSON app metadata: `correlation_id`,
  `connection_id`, `rows_total`, `top_n_applied`, `notices`. An error becomes a Flight error `"<code>: <sentence>"`,
  with `x-ttr-code` and, when it points into the statement, `x-ttr-line` and `x-ttr-column`.
- **Read-only**: no DML, no transactions, no `DoPut`, no bound parameters.
- **Identity**: a bearer verified against `QUERY_FLIGHT_AUTH_ISSUER` (RS256 over the realm's JWKS, `iss`, `exp`, and
  `aud` when set), or a user name and password the edge exchanges for one with Keycloak's direct-access grant. An
  enabled edge without an issuer does not start.
- **Single replica.** A statement's ticket lives in the pod that started it; the chart refuses `flight.enabled` with
  `replicaCount` above 1.
- `/status` has a `flight` block (running, port, bind, statements, receipts). An enabled edge that cannot listen stops
  the service from starting, and `/ready` is not ready while an enabled edge is not running.
- Telemetry: span `bi.statement` (`user_id`, `world`, `client`, `rows`, `status`); metrics
  `bi_statements_total{client,status}` and `bi_statement_seconds`.
- The JVM needs `--add-opens=java.base/java.nio=ALL-UNNAMED` for Arrow; `build.gradle.kts` sets it for run, test and
  the image.

## Receipts store

Every statement through the Flight SQL edge leaves one row in `bi_receipts` (schema `query`): correlation id, time,
user, roles, world, connection, client (`jdbc`, `adbc`, `superset`, `other`), the statement as sent, the SQL the door
ran, the row rules applied, rows, `top_n_applied`, the notices, how it ended (`ok`, `refused`, `failed`, `cancelled`,
`expired`) and the error code.

- **On and off.** No `QUERY_RECEIPTS_DB_HOST` = no receipts. A missing or empty password logs
  `Flight edge: receipts off …` at WARN and statements run without receipts. The password is read once at start-up,
  so a rotation needs a restart.
- **Writing** is best effort, after the stream, on a bounded queue: a full queue or a database outage drops receipts
  and logs it, never failing a statement. The warning for a failed write has the correlation id, the error's class and
  the SQLSTATE; the error's message and the exception are at DEBUG, where they can hold values. The service creates the
  table on first use (Flyway); its database user must own the database or schema `query`.
- **Size.** A row is typically 1-4 KB; 10 000 statements a day is roughly 10-40 MB a day.
- **Retention.** Nothing is deleted automatically. Prune by time (the `ts` index serves it), for example a nightly
  `DELETE FROM query.bi_receipts WHERE ts < now() - interval '90 days'`.
- **Reading.** `GET /receipts` on the HTTP port, below.

## Network policy

With `networkPolicy.enabled` (off by default) the chart renders a network policy for the gRPC port and the Flight SQL
port: only the pods of `networkPolicy.grpcFrom` reach the one, and only those of `networkPolicy.flightFrom` the other
(`[]` for nobody). The HTTP port is not covered: it stays open to the cluster, and of its routes `GET /receipts` asks
for its own bearer token. Each entry of a list is a whole peer selector (`podSelector`, `namespaceSelector`); a caller
in another namespace needs both in one entry. The policy takes effect where the cluster enforces network policies.

## HTTP routes

| Method | Path | Purpose |
|---|---|---|
| GET | `/health` | liveness: the process answers over HTTP. It does not ask the gRPC server or the connections behind it. A lost HTTP server ends the process with [exit code 4](../libraries.md#exit-codes) |
| GET | `/ready` | 200 when the downstream clients are wired and an enabled Flight edge is running |
| GET | `/status` | gRPC port, active runs, cache statistics, `worlds`, `require_world`, the `flight` block |
| POST | `/refresh` | empty the plan cache; answers `cleared_entries` |
| GET | `/receipts?correlation_id=…` or `?user_id=…[&since=<ISO-8601>][&limit=…]` | Flight edge receipts, newest first; a verified bearer with realm role `query-platform-admin` (401 without a valid bearer, 403 without the role); `limit` default 100, at most 1000 |

## Configuration

### Service and downstreams

| Env | Default | Meaning |
|---|---|---|
| `QUERY_SERVER_PORT` | `7305` | HTTP port |
| `QUERY_SERVER_GRPC_PORT` | `7306` | gRPC port |
| `QUERY_SERVER_GRPC_BIND_ADDRESS` | empty (all interfaces) | gRPC bind address |
| `QUERY_SERVER_GRPC_PROTECTED_INGRESS` | `false` | protected mode: needs bind `127.0.0.1`, reflection off, the Flight edge off, a loopback dispatch proxy and the HOCON `query.scoped-read` binding |
| `GRPC_REFLECTION_ENABLED` | `false` | gRPC server reflection |
| `QUERY_LARGE_REQUESTS_HEAP_PERCENT` | `75` | what the [large requests](#room-for-large-requests) under way may need together, in percent of the largest heap (1 to 100); the service does not start with another value |
| `TRANSLATE_SERVER`, `TRANSLATE_SERVER_GRPC_PORT` | `translate`, `7276` | translate |
| `TRANSLATE_DEADLINE_SECONDS` | `120` | translate deadline (room for a cold first parse) |
| `VALIDATE_SERVER`, `VALIDATE_SERVER_GRPC_PORT` | `validate`, `7286` | validate |
| `VALIDATE_DEADLINE_SECONDS` | `120` | validate deadline |
| `DISPATCH_SERVER`, `DISPATCH_SERVER_GRPC_PORT` | `dispatch`, `7291` | dispatch |
| `METADATA_GRPC_HOST`, `METADATA_GRPC_PORT` | `metadata`, `7261` | metadata (saved queries, Flight catalog) |
| `METADATA_DEADLINE_SECONDS` | `10` | metadata deadline |
| `QUERY_CACHE_MAX` | `1000` | plan cache entries |
| `QUERY_CACHE_TTL_MIN` | `60` | plan cache expiry after write, minutes |
| `QUERY_RETRY_MAX` | `3` | attempts per downstream call |
| `QUERY_RETRY_BACKOFF_MS` | `100` | initial retry backoff |
| `QUERY_USE_FIXTURE` | `false` | boot without downstream clients (tests, local smoke) |
| `QUERY_ROW_WRITES_PRINCIPALS` | empty | `user_id`s allowed to send row-write plans; empty refuses all |
| `OTEL_ENABLED_QUERY` | `false` | OpenTelemetry export |
| `QUERY_OTEL_PROTOCOL` | `grpc` | OTLP protocol |

### Worlds

| Env (Helm `query.*`) | Default | Meaning |
|---|---|---|
| `QUERY_WORLDS` (`worlds`) | empty | `world=connection_id` pairs, comma-separated: `hartland_us=pg-hartland-us,hartland_cz=pg-hartland-cz` |
| `QUERY_REQUIRE_WORLD` (`requireWorld`) | `false` | with more than one world, refuse `Run` and `RunSavedQuery` without a world |

`RunRequest.world` and `RunSavedQueryRequest.world` map through this table to `DispatchRequest.connection_id`. A world
not in the table is refused `unknown_world`, whatever the flag says. With `QUERY_REQUIRE_WORLD` on and more than one
world, an omitted world is refused `world_unspecified` before compilation, cache lookup or saved-query lookup,
regardless of roles. With the flag off, or zero or one world, an omitted world keeps dispatch's routing: exact table
match, then prefix match, then the default connection. `Compile` ignores the world. An empty table is a single-world
configuration in which any named world is unknown; a malformed table fails the start.

Configure every world the door serves: query does not discover dispatch's connections, and uses this table to count
worlds. Turn the requirement on only once every caller names a world. Do not turn it on for a door whose dispatch
routes tables outside its worlds through `world.table-connections` patterns: a named world overrides those patterns
(`connection_id_overrides_derived`) and omission is refused
([ttr-server#344](https://github.com/Collite/ttr-server/issues/344)).

A world selects the data; the caller's roles and row rules decide what of it they read. Any signed-in caller may name
any world in the table.

### Flight SQL edge

| Env (Helm `query.flight.*`) | Default | Meaning |
|---|---|---|
| `QUERY_FLIGHT_ENABLED` (`enabled`) | `false` | start the edge |
| `QUERY_FLIGHT_PORT` (`port`) | `7308` | its port; expose it with the chart's `ports.extra` and route it with a `GRPCRoute` (TLS at the gateway, h2c to the pod, a route timeout of 300 s or more for long reads). The door's own 7306 stays unrouted. |
| `QUERY_FLIGHT_BIND` (`bind`) | `127.0.0.1` (chart: `0.0.0.0`) | listen address; loopback unless a gateway fronts it |
| `QUERY_FLIGHT_LOOPBACK` | empty (`127.0.0.1:<grpc port>`) | the door the edge calls |
| `QUERY_FLIGHT_PENDING_TTL_SECONDS` | `60` | cancel a started statement nobody fetched |
| `QUERY_FLIGHT_CATALOG_TTL_SECONDS` | `30` | how long a catalog snapshot is trusted before metadata is asked again |
| `QUERY_FLIGHT_AUTH_ISSUER` (`auth.issuer`) | required when enabled | the realm's issuer URL; the JWKS and token endpoints derive from it |
| `QUERY_FLIGHT_AUTH_JWKS_URI` (`auth.jwksUri`), `QUERY_FLIGHT_KC_TOKEN_URL` (`auth.tokenUrl`) | derived | in-cluster URLs when the issuer's host is not reachable from the pod |
| `QUERY_FLIGHT_AUTH_AUDIENCE` (`auth.audience`) | empty | required `aud`; empty accepts any (logged as a warning) |
| `QUERY_FLIGHT_KC_CLIENT` (`auth.passwordClient`) | `jdbc` | Keycloak client for password login (direct-access grants on); empty = bearer tokens only |
| `QUERY_FLIGHT_KC_CLIENT_SECRET` | empty | its secret, for a confidential client |
| `QUERY_RECEIPTS_DB_HOST` (`receipts.db.host`) | empty | receipts database; empty = no receipts |
| `QUERY_RECEIPTS_DB_PORT`, `_NAME`, `_USER` | `5432`, `query`, `query` | its connection |
| `QUERY_RECEIPTS_DB_PASSWORD` (`receipts.db.passwordSecret`) | empty | its password, by Secret reference in the chart; missing = receipts off |

## Build and test

```bash
just build query
just test-kt query                         # unit tests, including the plan-cache replay specs
./gradlew :services:query:componentTest    # component tier (also in just test-component)
just lint query
```

General commands: [build and test](../../how-to/build-and-test.md). Tag lane `query/v*`
([release](../../how-to/release.md)).
