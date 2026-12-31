# dispatch

The worker dispatcher of the [governed query path](../../overview/query-path.md). It routes a validated physical plan to
a capable worker and pipes the worker's Arrow IPC batches back unchanged, adding only routing warnings on the first
batch.

- **Routing.** It walks the plan's table scans against the world configuration to derive a `connection_id`: exact
  table match, then prefix match (`world.table-connections`), then `world.default-connection`, which also serves plans
  with no scans. A caller (query, from its world table) may supply the connection instead; when it disagrees with the
  derived one the plan carries `connection_id_overrides_derived`. Caller roles never affect routing.
- **Capability match.** Among the workers that advertise the connection (and, for a plan that reads a workspace,
  `supports_stateful_sessions = true`), it picks a healthy one. Capabilities are polled from each worker's
  `GetCapabilities`.
- **Sticky sessions.** A `session_id` is pinned to one stateful worker; consistent hashing keeps the choice stable
  across dispatcher restarts. If the pinned worker is gone the call fails `session_lost`, or, with
  `DISPATCH_STICKY_ALLOW_FAILOVER=true`, moves to another worker with a `sticky_failover` warning.
- **Fail closed.** A plan across two databases (`cross_database_not_supported`) or one no worker serves
  (`no_worker_for_connection`, `no_stateful_worker_available`) ends the stream with a typed error.
- **Procedure calls.** A plan that calls a stored procedure goes to one healthy worker that reports the call's
  connection in `procedure_connections`. No session steers it, and no second worker is tried. See
  [stored procedures](#stored-procedures).

## Interfaces

| Interface | Port | Notes |
|---|---|---|
| HTTP | 7290 (`DISPATCH_SERVER_PORT`) | probes |
| gRPC | 7291 (`DISPATCH_SERVER_GRPC_PORT`) | `org.tatrman.dispatch.v1.DispatchService`, see [gRPC services](../apis.md#grpc-services) |

`DispatchService` RPCs: `Dispatch` (streams `worker.v1.ResultBatch`), `ListWorkers`, `GetStatus`. It calls each
worker's `org.tatrman.worker.v1.WorkerService`. Image `ghcr.io/collite/dispatch`; Helm value key `dispatch`.

## Stored procedures

A message in the answer says that nothing of the call stayed. These are refused with a message, before any worker takes
the call:

| Code | When |
|---|---|
| `procedure_connection_missing` | the call names no connection |
| `procedure_connection_mismatch` | it names another connection than the request; a request that names none means `world.default-connection` |
| `no_procedure_worker` | no healthy worker reports the connection for procedures |
| `procedure_shape` | the call is under another plan node |

When the worker's stream breaks, nobody knows what stayed. The call then ends with the gRPC status `UNAVAILABLE` instead
of the message `worker_stream_failed` that every other plan gets.

- **A connection is usually callable within a minute of its worker's start**, because capabilities are polled every
  `DISPATCH_CAP_REFRESH_INTERVAL` seconds. After the worker was away it can take some minutes, because the channel waits
  longer and longer between its attempts to connect. Until then the answer is `no_procedure_worker`, and nothing ran.
- **Order of a rollout:** `validate` and `query` first, then `dispatch`, and last any worker that reports procedures. The
  policy that decides who may execute a procedure is in `validate`, and `query` insists on its decision. A rollback goes
  the other way round, the worker first.
- **Direct callers pass no policy.** Whoever reaches the gRPC port can have rows written and procedures executed. Close it
  to all but `query` with `networkPolicy.enabled` in a cluster that enforces network policies.

## HTTP routes

| Method | Path | Purpose |
|---|---|---|
| GET | `/health` | liveness |
| GET | `/ready` | 200 while at least one worker is healthy (or in fixture mode); answers `healthy_workers` |
| GET | `/status` | gRPC port, default connection, known and healthy workers, active sticky sessions |

## Configuration

| Env | Default | Meaning |
|---|---|---|
| `DISPATCH_SERVER_PORT` | `7290` | HTTP port |
| `DISPATCH_SERVER_GRPC_PORT` | `7291` | gRPC port |
| `DISPATCH_SERVER_GRPC_BIND_ADDRESS` | empty (all interfaces) | gRPC bind address |
| `DISPATCH_SERVER_GRPC_PROTECTED_INGRESS` | `false` | protected mode: one loopback worker proxy and a non-default HOCON `dispatch.protected-connection-id` |
| `GRPC_REFLECTION_ENABLED` | `false` | gRPC server reflection |
| `DISPATCH_WORKER_MSSQL_ENDPOINT` | unset (chart: `mssql:7296`) | worker-mssql; unset = slot skipped |
| `DISPATCH_WORKER_POLARS_ENDPOINT` | unset (chart: `polars:7301`) | worker-polars; unset = slot skipped |
| `DISPATCH_WORKER_POSTGRES_ENDPOINT` | unset (chart: `postgres:7303`) | worker-postgres; unset = slot skipped |
| `DISPATCH_CAP_REFRESH_INTERVAL` | `60` | capability poll, seconds (a worker is degraded after 2 failed polls, unreachable after 5) |
| `DISPATCH_CAP_REFRESH_TIMEOUT` | `5` | capability poll timeout, seconds |
| `DISPATCH_STICKY_IDLE_SECONDS` | `3600` | idle expiry of a sticky session (matches the Polars workspace TTL) |
| `DISPATCH_STICKY_ALLOW_FAILOVER` | `false` | move a session whose worker is gone instead of failing `session_lost` |
| `WORLD_DEFAULT_CONNECTION` | `mssql-default` | the connection for unmatched tables and scan-less plans; set it per deployment (e.g. `pg-hartland-us`) |
| `DISPATCH_USE_FIXTURE` | `false` | skip the capability poller (tests, local smoke) |
| `OTEL_ENABLED_DISPATCH` | `false` | OpenTelemetry export |
| `DISPATCH_OTEL_PROTOCOL` | `grpc` | OTLP protocol |

Worker slots are the `dispatch.workers` list in HOCON; adding an engine is a new slot there.

**Table routing.** `world.table-connections` maps table qnames or `*`-suffixed prefixes to connection ids. It is empty
in the image, because a table name baked into a shared image would capture that name in every model. A deployment
that needs table routing supplies it through the chart's `configFragment.content`, mounted as a HOCON file (the chart
adds the include of the shipped defaults):

```yaml
configFragment:
  content: |
    world.table-connections {
      "db.dbo.inventory_*" = "pg-hartland-us"
    }
```

Explicit worlds in query override this routing; see [query worlds](query.md#worlds) before turning
`QUERY_REQUIRE_WORLD` on for a door that relies on table routing.

## Memory

With the chart's values the heap gets 33 percent of the pod's memory limit of 1 GiB, about 338 MiB, and the C library uses two arenas
(`jvm.maxRamPercentage`, `jvm.mallocArenas`). `dispatch` passes rows on and keeps none, so it needs little heap. Much of what it holds
are the buffers of messages on their way, and Java lets them grow about as large as the heap.

- **What a pod holds.** In three runs with up to eight callers at once, with reads of 33 MB and writes of 14 MB, it held up to about
  860 MiB, and up to about the same when the work was done. The request is 512 MiB, so leave room on the node.
- **When the buffers are full,** calls that are under way at that moment fail with `worker_stream_failed` or `query_failed`, and the next
  ones are answered. Four reads of 33 MB at once did not fill them, eight did:
  [the figures](query.md#large-calls-at-the-same-time).
- **`query` first, or both together.** It has to be one that has [room for large requests](query.md#room-for-large-requests), and
  that one knows the setting `QUERY_LARGE_REQUESTS_HEAP_PERCENT`. With an older `query` one of 22 reads with up to four callers
  failed, because `query` ran out of memory. With an older one keep the share of 40 percent.
- **The three values belong together.** With a memory limit of your own, set the share as well.

## Build and test

```bash
just build dispatch
just test-kt dispatch
just lint dispatch
```

General commands: [build and test](../../how-to/build-and-test.md). Tag lane `dispatch/v*`
([release](../../how-to/release.md)).
