# worker-postgres

The PostgreSQL worker of the [governed query path](../../overview/query-path.md). A stateless executor: it receives a
validated plan from dispatch, asks translate to unparse it to PostgreSQL, runs it over JDBC on a named connection and
streams the result as Arrow IPC batches. A connection can carry a tenant binding, so the database's own row-level
security scopes every row.

## Interfaces

| Interface | Port | Notes |
|---|---|---|
| HTTP | 7302 (`POSTGRES_SERVER_PORT`) | probes |
| gRPC | 7303 (`POSTGRES_SERVER_GRPC_PORT`) | `org.tatrman.worker.v1.WorkerService` (`Execute`, `GetCapabilities`, `GetStatus`), see [gRPC services](../apis.md#grpc-services) |

It advertises `engine_name = "postgres"`, `supported_dialects = ["POSTGRESQL"]`, `supports_stateful_sessions = false`
and the connection ids it serves. Dispatch registers it through `DISPATCH_WORKER_POSTGRES_ENDPOINT`. It calls translate
`UnparseFromRelNode` (gRPC 7276) with target dialect `POSTGRESQL`. Image `ghcr.io/collite/worker-postgres`; Helm value
key `postgres`.

**Execution.** A JDBC `ResultSet` becomes Arrow vectors and Arrow IPC batches; the first batch carries the schema and
its `schema_fingerprint` (SHA-256, the same algorithm on every engine), and the last batch carries the statement half
of the execution receipt (dialect, statement, masked parameters, connection, rows, duration, RLS outcome).
`PostgresArrowTypeMapper` maps native types: `NUMERIC(p,s)` to `Decimal128(p,s)`, `timestamptz` to UTC, `uuid` and
`json`/`jsonb` to VARCHAR with metadata, ranges and arrays to opaque VARBINARY with an `unsupported_type_as_binary`
warning. A cell over 8 MiB is rejected (`blob_too_large`).

**One statement, read-only.** A question is one statement in a read-only transaction, on every connection, also on one
that may write. Only row writes and stored procedures write.

- A text with more statements is answered with `more_than_one_statement`, and none of them runs. A semicolon in a literal,
  in a name or in a comment is no further statement, nor is one at the end with nothing behind it. A comment behind it counts.
- PostgreSQL refuses a write to its tables, also in a function that a question calls, itself or through a view, and it refuses
  `nextval`. The answer is `worker_execution_failed` with the database's message.
- What a statement sets for its session does not stay: the transaction ends with a rollback.
- A connection's own `jdbc-url` must not set `readOnlyMode=ignore` or `preferQueryMode=simple`. With one of them the
  connection answers every question with `connection_not_for_questions`, and the message names the setting. Its row writes
  go on.

**Empty parameters.** An empty value goes out with the type that its parameter declares, and PostgreSQL decides by it
whether it can compare the value with a column. The names are `text`, `string`, `varchar`, `char`, `int`, `integer`,
`bigint`, `long`, `float`, `double`, `real`, `decimal`, `numeric`, `bool`, `boolean`, `date`, `timestamp` and `datetime`, in
small letters or in capitals. Any other name is taken for text. An empty number that is not whole goes as a `numeric`,
whichever name it has: an empty `float8` would cut the digits of a `numeric` column beside it.

- A number or a `boolean` beside a column of texts ends with `worker_execution_failed` ("operator does not exist"),
  whether it is empty or not. Declare the parameter `text`.
- A date or a time goes with a column of texts too. The two are then compared as text, and a value is sent with its time of
  day, so a day such as `2026-09-18` is not found there. Declare the parameter `text` here as well.

**Tenant binding.** On a connection with `requires-tenant-id = true`, the transaction of each `Execute` first issues
`SET LOCAL app.tenant_id = '<uuid>'`, the tenant parsed from `PipelineContext.tenant_id` to a canonical UUID. A missing or
invalid tenant fails closed (`tenant_id_required`, nothing runs); a failed `SET LOCAL` rolls back (`rls_set_failed`).
`SET LOCAL` is transaction-scoped, so no tenant leaks across pooled connections. Use a role that does not own the tables,
so the database enforces its policies.

**Row writes.** One request is one transaction, on a connection that is not `read-only`. It answers one batch with one row
per write: `seq`, `rows_affected` and `prior`. Every row is translated by a call of its own, which carries only the
parameters that the row names, so the cost of a request grows with its rows and not with their square. Measured on the
worker, called directly on a developer's machine with the real translate service and PostgreSQL 16, seven parameters
per row, one run each: 3,000 new rows took 4 s and 10,000 took 8 s.

The answer's batch comes only after a commit that the worker has seen succeed. A write that fails is the message
`worker_execution_failed` or the translator's own code, and its text says where:

- `row_writes seq N: …`: the write at position N failed and the whole request was rolled back.
- `row_writes commit: …`: the commit failed. Nothing may be stored, but a session lost at the commit can have written
  everything. Read the rows back before you send them again.

When translate is not reached, or has no current model, a read and a write are answered with `translator_unavailable`: nothing has
been sent to the database, and the same request may come again. So it is when translate no longer has the model that the plan was
checked with (`checked_model` in the request). All statements of one write come from one model
([translate](translate.md#a-new-model)); if the model changes while they are made, or translate is updated from a version that does
not name its model, the write is refused in the same way.

**Large calls at the same time.** With the charts' values four reads of 33 MB at once were answered, and of eight at once most failed.
**More than four can also reach the memory limit of the pod and end it,** and every call that is under way there fails with it. So keep to
four; a later release changes the memory shares. Large writes reach
the worker only as far as `query` has [room for them](query.md#room-for-large-requests), and each replica of `query` has a room of its
own. The figures are on the page of [query](query.md#large-calls-at-the-same-time).

**Stored procedures.** A plan that is a `ProcedureCall` is executed as one prepared `CALL "schema"."name"("p" => ?, …)`:
names quoted, parameters by name, every value bound. It needs PostgreSQL 14 or later. The answer is one batch with one
row: the column `code` (int32), read from the output parameter that `code_out` names, then one column per declared
output.

| Declared type | Read from | Arrow type |
|---|---|---|
| `int` | integers; a `numeric` without a fraction | Int64 |
| `float` | any number | Float64 |
| `bool` | `boolean` | Bool |
| `datetime` | `timestamptz`; `timestamp`, taken as UTC | Timestamp, nanoseconds, UTC |
| `text` | anything; use it for an exact decimal or a `date` | Utf8 |

- **Where.** On connections that are not `read-only`, have no `requires-tenant-id` and whose JDBC URL sets `autosave` to
  nothing but `never`. `GetCapabilities` lists them in `procedure_connections`. The procedure runs with the
  connection's database login, and row rules do not reach what it reads or changes.
- **Once, in a transaction of its own,** committed after the row is read. The transaction also keeps the driver from
  running a statement again by itself, which it does outside a transaction after SQLSTATE `26000`. So a procedure that
  commits or rolls back inside is not supported: the database answers `2D000` and nothing stays.
- **A message says that nothing of the call stayed.** `procedure_failed` is the database's own error, with the SQLSTATE in
  the message's `target_code`; the worker's statement timeout arrives as `57014`. `procedure_shape`: the call cannot be
  bound, or its row cannot be read as declared. `procedure_not_started`: the call could not begin.
- **A gRPC status says nothing about what stayed.** The worker gives one (`UNAVAILABLE`) when the session was lost or the
  fate of the commit is unknown. A caller must not take it for "not executed". A commit that the database refuses with
  `26000` ends so too: the driver sends that commit again, and the second one hides the refusal.
- **A caller that has gone,** or whose deadline has passed, has its statement cancelled and rolled back. A worker that is
  killed cancels nothing: the statement runs to its end in the database and is then undone, unless its commit was
  already sent.
- **Rollout.** `validate` and `query` before any worker that reports procedures, see
  [dispatch](dispatch.md#stored-procedures). Whoever reaches the gRPC port directly passes no policy: close it to all but
  `dispatch` with `networkPolicy.enabled` in a cluster that enforces network policies.

**A failed statement in the log.** One warning names the run: the connection id, the number of parameters, the length
of the statement, the correlation id (`(empty)` when the request has none), the error's class and its SQLSTATE
(`(none)` when the database gave none). A failed row write has the same warning. A run that fails before there is a
statement, and a failed tenant binding, have it without the parameters and the length.

The statement, the error's message and the exception with its trace are at DEBUG. These lines can hold values: a
statement has the literals of its plan, and a database's message can quote a row. The masking of the
[call log](../libraries.md#the-call-log) does not reach them. At `LOG_LEVEL=INFO`, the default, the worker does not
write them. The caller gets the message and the receipt at every level.

## HTTP routes

| Method | Path | Purpose |
|---|---|---|
| GET | `/health` | liveness: the process answers over HTTP. It does not ask the gRPC server or the connections behind it. A lost HTTP server ends the process with [exit code 4](../libraries.md#exit-codes) |
| GET | `/ready` | 200 when at least one connection is configured (or in fixture mode) |
| GET | `/status` | engine, gRPC port, supported connections, active queries, pool statistics |

## Configuration

| Env | Default | Meaning |
|---|---|---|
| `POSTGRES_SERVER_PORT` | `7302` | HTTP port |
| `POSTGRES_SERVER_GRPC_PORT` | `7303` | gRPC port |
| `POSTGRES_SERVER_GRPC_BIND_ADDRESS` | empty (all interfaces) | gRPC bind address |
| `POSTGRES_SERVER_GRPC_PROTECTED_INGRESS` | `false` | protected mode: exactly one read-only pool behind a local authenticated proxy |
| `GRPC_REFLECTION_ENABLED` | `false` | gRPC server reflection |
| `POSTGRES_ENGINE_VERSION` | `PostgreSQL` | advertised engine version |
| `POSTGRES_USE_FIXTURE` | `false` | skip pools and translator wiring (tests, local smoke) |
| `TRANSLATE_SERVER`, `TRANSLATE_SERVER_GRPC_PORT` | `translate`, `7276` | translate |
| `TRANSLATE_TIMEOUT_SECONDS` | `120` | unparse deadline |
| `OTEL_ENABLED_POSTGRES` | `false` | OpenTelemetry export |
| `OTEL_EXPORTER_OTLP_ENDPOINT` | `http://localhost:4317` | OTLP endpoint |
| `POSTGRES_OTEL_PROTOCOL` | `grpc` | OTLP protocol |

**Connections.** JDBC connections are declared per `connection_id` in the HOCON `connections {}` block; the id is
what arrives in `ExecuteRequest.connection_id`. Fields: `host`, `port`, `database`, `default-schema`, `username`,
`password`, `max-pool-size`, `read-only`, `requires-tenant-id`. Pools open lazily on first use. A block whose `host`
is empty is skipped, so a declared connection stays inert until its environment is set; but only declared blocks are
read, so a new connection needs a block in the config, not just environment variables. Credentials come from the
environment, never from a request. Execution limits (`execution {}`): batches of 10 000 rows by default and 100 000
at most, a 300 s default and 600 s maximum timeout.

The image declares these connections, each activated by its `_HOST` variable:

| Connection id | Environment prefix | Database | Notes |
|---|---|---|---|
| `pg-hartland-us`, `pg-hartland-cz` | `POSTGRES_PG_HARTLAND_US_*`, `POSTGRES_PG_HARTLAND_CZ_*` | `hartland_us`, `hartland_cz` | the Hartland demo worlds, read-only |
| `pg-hartland-us-writer`, `pg-hartland-cz-writer` | `POSTGRES_PG_HARTLAND_US_WRITER_*`, `POSTGRES_PG_HARTLAND_CZ_WRITER_*` | `hartland_us`, `hartland_cz` | write-capable, for row writes |
| `pg-hartland-automation-us`, `pg-hartland-automation-cz` | `POSTGRES_PG_HARTLAND_AUTOMATION_US_*`, `POSTGRES_PG_HARTLAND_AUTOMATION_CZ_*` | `automation` (schemas `us`, `cz`) | write-capable, for automation |
| `pg-entry` | `POSTGRES_PG_ENTRY_*` | `entry` | read-only |
| `pg-tpcds` | `POSTGRES_PG_TPCDS_*` | `tpc-ds-1g` | read-only; has a default host |

Each prefix takes `_HOST`, `_USER` and `_PASSWORD`. Other connections are added with a HOCON block in a mounted config.

## Build and test

```bash
just build worker-postgres
just test-kt worker-postgres                          # includes RlsEnvelopeSpec (SET LOCAL order, fail-closed, rollback)
./gradlew :workers:worker-postgres:componentTest      # real Postgres via Testcontainers: round trip, tenant leakage, procedures
just lint worker-postgres
```

General commands: [build and test](../../how-to/build-and-test.md). Tag lane `worker-postgres/v*`
([release](../../how-to/release.md)).
