# worker-polars

The Polars worker of the [governed query path](../../overview/query-path.md), in Python. It executes plans over
in-memory Polars DataFrames instead of sending SQL to a database, and it is **stateful**: a session-scoped workspace
store lets a caller build derived DataFrames step by step (`assign_to_workspace`, then later `WorkspaceRef` reads).
Dispatch's sticky routing keeps a session on one pod.

## Interfaces

| Interface | Port | Notes |
|---|---|---|
| HTTP | 7300 (`POLARS_SERVER_PORT`) | FastAPI probes |
| gRPC | 7301 (`POLARS_SERVER_GRPC_PORT`) | `org.tatrman.worker.v1.WorkerService`, see [gRPC services](../apis.md#grpc-services) |

| RPC | Type | Notes |
|---|---|---|
| `Execute` | server stream | Arrow IPC `ResultBatch` chunks |
| `GetCapabilities` | unary | `engine_name = "polars"`, `supports_stateful_sessions = true`, session caps |
| `GetStatus` | unary | `active_sessions` from the workspace store |
| `ImportDataFrame` | client stream | load Arrow data into a session workspace (charon's `Stage`) |
| `DropWorkspaceEntry` | unary | remove a workspace entry (charon's `Evict`) |

Handlers are registered with `grpc.method_handlers_generic_handler`, so only the `*_pb2.py` message modules are
generated (from `org.tatrman.worker.v1`, `plan.v1`, `validate.v1` and `common.v1`). Dispatch registers the worker
through `DISPATCH_WORKER_POLARS_ENDPOINT`. Image `ghcr.io/collite/worker-polars`; Helm value key `polars`.

The chart can close the gRPC port to all but the pods of `networkPolicy.grpcFrom` (`dispatch`) with
`networkPolicy.enabled` (off by default); the HTTP port stays open. Where `charon` uses this worker
(`CHARON_WORKER_POLARS_TARGET`), it needs an entry of its own. The policy takes effect in a cluster that enforces
network policies.

## Plan conversion

`PlanToPolars` (`converter.py`) walks a `plan.v1.PlanNode` into a `pl.LazyFrame`:

| Plan node | Polars |
|---|---|
| `workspace_ref` | the stored DataFrame for `(session_id, workspace_name)` |
| `table_scan` | refused, `unsupported_table_scan` (dispatch routes table scans to the SQL workers) |
| `project` | `lf.select(...)` with aliases |
| `filter` | `lf.filter(...)` |
| `join` | equi-join on column references (`eq` or an AND of `eq`s); cross join without a condition |
| `aggregate` | `lf.group_by(keys).agg(...)` |
| `sort` | `lf.sort` with descending and nulls-last per key |
| `limit_offset` | `lf.slice(offset, limit)` |
| `values` | a LazyFrame from the literal rows |
| `subquery` | recurse |

Expressions: literals (string, int, float, bool, datetime, null), column references, parameter references (bound from
`PipelineContext.parameters`), cast; `add`, `subtract`, `multiply`, `divide`, `modulo`, `negate`; `eq`, `ne`, `lt`,
`le`, `gt`, `ge`, `between`, `in`; `and`, `or`, `not`; `is_null`, `is_not_null`, `coalesce`; `concat`, `lower`,
`upper`, `like` (translated to a regex). Anything else is `unsupported_expression`.

Polars executes the plan itself, so its execution receipt has `statement_kind = PLAN_EXECUTED` and an empty
statement. The first batch carries the cross-engine `schema_fingerprint`; the pinned reference fixtures in
`shared/testdata/fingerprints/` keep the Kotlin and Python implementations equal (list value field `item`, map field
`entries` with `key` and `value`). Display labels are added downstream, never written into Arrow field metadata here.

## Workspaces

A workspace is a DataFrame keyed by `(session_id, workspace_name)`:

1. **Created** by an `Execute` with `assign_to_workspace = "<name>"`, or by `ImportDataFrame`.
2. **Read** by a later `Execute` in the same session whose plan has a `workspace_ref` leaf with that name.
3. **Evicted** after the idle TTL (60 min, matching dispatch's sticky-session TTL), by `DropWorkspaceEntry`, or with
   the pod. A cap breach rejects the new entry and leaves existing ones alone. There is no persistence.

The `polars_workspace_bytes` gauge on `/metrics` shows the live total; the byte caps reject a `put` before the pod
runs out of memory.

## Error codes

Errors travel in `ResultBatch.messages` with severity ERROR.

| Code | Meaning |
|---|---|
| `workspace_requires_session` | the plan has a `workspace_ref` but the request has no `session_id` |
| `workspace_not_found` | the workspace is not in this session's store |
| `workspace_cap_exceeded` | storing the result would breach a byte, entry or session cap |
| `workspace_put_failed` | storing failed for another reason |
| `unsupported_table_scan` | a table scan reached this worker |
| `unsupported_expression` | an expression operator outside the supported set |
| `unsupported_node` | a plan node the converter does not implement |
| `polars_execution_failed` | Polars raised during `collect()` |

## Local confined runner

`workers_polars.local_foreign_supervisor` is a local-only HTTP supervisor (`POST /v1/foreign-dry/evaluate`, bearer
token, Arrow stream out) that runs each request in one disposable, confined Polars container built from
`Dockerfile.local-foreign` through Podman: read-only root, no network, no ambient environment or secrets. It is
not part of the worker image, and nothing else in this repository calls it.

## HTTP routes

| Method | Path | Purpose |
|---|---|---|
| GET | `/health` | 200 while the process is up |
| GET | `/ready` | 200 once the gRPC server is bound |
| GET | `/status` | engine, capabilities, workspace statistics |
| GET | `/metrics` | Prometheus exposition |

## Configuration

HOCON in `conf/application.conf` (namespace `workers-polars`); `WORKERS_POLARS_CONFIG` selects another file.

| Env | Default | Meaning |
|---|---|---|
| `POLARS_BIND_HOST` | `0.0.0.0` | bind address of both servers (a local interface, not the service DNS name) |
| `POLARS_SERVER_GRPC_PORT` | `7301` | gRPC port |
| `POLARS_SERVER_PORT` | `7300` | HTTP port |
| `METADATA_SERVER`, `METADATA_GRPC_PORT` | `metadata`, `7261` | metadata client (configured, unused for execution) |
| `OTEL_ENABLED_POLARS` | `false` | OpenTelemetry export |
| `OTEL_EXPORTER_OTLP_ENDPOINT` | `http://localhost:4317` | OTLP endpoint |

HOCON only: `workspace` caps (`max-sessions` 1000, `max-dfs-per-session` 50, `max-bytes-per-df` 512 MiB,
`max-total-bytes` 8 GiB, `idle-ttl-seconds` 3600, `sweeper-interval-seconds` 60) and `limits`
(`max-rows-per-result` 1 000 000, `execute-timeout-seconds` 300, batches of 10 000 rows by default and 100 000 at most,
8 MiB per cell).

## Build and test

```bash
just build worker-polars
just test-py worker-polars                     # pytest (asyncio_mode = auto)
just test-py worker-polars -m component        # the testcontainers component tier
just lint-py worker-polars
cd workers/worker-polars && uv run python bench/bench_throughput.py   # read-out throughput; not in CI
```

Run it locally with `uv sync` and `uv run python -m workers_polars.main` in `workers/worker-polars`. General
commands: [build and test](../../how-to/build-and-test.md). Tag lane `worker-polars/v*`
([release](../../how-to/release.md)).
