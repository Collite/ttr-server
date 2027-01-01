# worker-mssql

The Microsoft SQL Server worker of the [governed query path](../../overview/query-path.md). A stateless executor: it
receives a validated plan from dispatch, asks translate to unparse it to MSSQL, runs it over JDBC on a named connection
and streams the result as Arrow IPC batches.

## Interfaces

| Interface | Port | Notes |
|---|---|---|
| HTTP | 7295 (`MSSQL_SERVER_PORT`) | probes |
| gRPC | 7296 (`MSSQL_SERVER_GRPC_PORT`) | `org.tatrman.worker.v1.WorkerService` (`Execute`, `GetCapabilities`, `GetStatus`), see [gRPC services](../apis.md#grpc-services) |

It advertises `engine_name = "mssql"`, `supports_stateful_sessions = false` and the connection ids it serves. Dispatch
registers it through `DISPATCH_WORKER_MSSQL_ENDPOINT`. It calls translate `UnparseFromRelNode` (gRPC 7276). Image
`ghcr.io/collite/worker-mssql`; Helm value key `mssql`.

The chart can close the gRPC port to all but `dispatch` with `networkPolicy.enabled` (off by default); the HTTP port
stays open. It takes effect in a cluster that enforces network policies.

**Execution.** A JDBC `ResultSet` becomes Arrow vectors and Arrow IPC batches (`ResultSetToArrow`,
`ArrowIpcSerializer`). The first batch carries the schema and its `schema_fingerprint` (SHA-256, the same algorithm on
every engine); the last batch carries the statement half of the execution receipt. A native type outside the type map
is emitted as Arrow Binary with an `unsupported_type_as_binary` warning; a cell over 8 MiB is rejected
(`blob_too_large`). `ArrowIpcFormatterContractSpec` pins that the `data-formatter` library reads exactly what this
worker emits.

When translate is not reached, or has no current model, the answer is `translator_unavailable`: nothing has been sent to the
database, and the same request may come again. So it is when translate no longer has the model that the plan was checked with
(`checked_model` in the request). More in [translate](translate.md#a-new-model).

**A failed statement in the log.** One warning names the run: the connection id, the number of parameters, the length
of the statement, the correlation id (`(empty)` when the request has none), the error's class, its SQLSTATE and SQL
Server's error number (`(none)` when the database gave none). A run that fails before there is a statement has the same
warning without the parameters and the length.

The statement, the error's message and the exception with its trace are at DEBUG. These lines can hold values: a
statement has the literals of its plan, and a database's message can quote a row. The masking of the
[call log](../libraries.md#the-call-log) does not reach them. At `LOG_LEVEL=INFO`, the default, the worker does not
write them. The caller gets the message and the receipt at every level.

## HTTP routes

| Method | Path | Purpose |
|---|---|---|
| GET | `/health` | liveness |
| GET | `/ready` | 200 when a JDBC connection is configured (or in fixture mode) |
| GET | `/status` | engine, gRPC port, supported connections, active queries, pool statistics |

## Configuration

| Env | Default | Meaning |
|---|---|---|
| `MSSQL_SERVER_PORT` | `7295` | HTTP port |
| `MSSQL_SERVER_GRPC_PORT` | `7296` | gRPC port |
| `GRPC_REFLECTION_ENABLED` | `false` | gRPC server reflection |
| `MSSQL_ENGINE_VERSION` | `MS SQL Server` | advertised engine version |
| `MSSQL_USE_FIXTURE` | `false` | skip pools and translator wiring (tests, local smoke) |
| `TRANSLATE_SERVER`, `TRANSLATE_SERVER_GRPC_PORT` | `translate`, `7276` | translate |
| `TRANSLATE_TIMEOUT_SECONDS` | `120` | unparse deadline |
| `MSSQL_DB_HOST`, `MSSQL_DB_PORT`, `MSSQL_DB_NAME`, `MSSQL_DB_USER`, `MSSQL_DB_PASSWORD` | unset | the `mssql-default` connection; inert without a host |
| `OTEL_ENABLED_MSSQL` | `false` | OpenTelemetry export |
| `OTEL_EXPORTER_OTLP_ENDPOINT` | `http://localhost:4317` | OTLP endpoint |
| `MSSQL_OTEL_PROTOCOL` | `grpc` | OTLP protocol |

**Connections.** JDBC connections are declared per `connection_id` in the HOCON `connections {}` block. The image
ships one template, `mssql-default`, filled from `MSSQL_DB_*`; its id is also dispatch's default
`WORLD_DEFAULT_CONNECTION`, so the two pair up with no further configuration. Without `MSSQL_DB_HOST` the worker boots
with no connections. Credentials come from the environment, never from a request; pools open lazily. Execution
limits (`execution {}`): batches of 10 000 rows by default and 100 000 at most, a 300 s default and 600 s maximum
timeout.

## Build and test

```bash
just build worker-mssql
just test-kt worker-mssql                          # mocked JDBC and translator
./gradlew :workers:worker-mssql:componentTest      # component tier (also in just test-component)
just lint worker-mssql
./gradlew :workers:worker-mssql:benchThroughput    # Arrow IPC serialize throughput; not in CI
```

The bench measures only the serialize step (no database). On a single host it serializes 100 000 rows by 3 columns
(2.24 MB of IPC) in about 1.2 ms at p50; read-out is not the bottleneck, the database fetch is.
General commands: [build and test](../../how-to/build-and-test.md). Tag lane `worker-mssql/v*`
([release](../../how-to/release.md)).
