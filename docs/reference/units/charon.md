# charon

The Arrow data mover. It moves tabular data, as Arrow, between an S3-compatible object store, Redis, named database
connections and worker sessions, so that agents and services can stage data where the
[governed query path](../../overview/query-path.md) or a compute engine can read it. Every move is checked against a
fixed legality matrix, verified by schema fingerprint and bounded by per-connection allow-lists.

## Interfaces

| Interface | Port | Notes |
|---|---|---|
| HTTP | 7250 (`CHARON_HTTP_PORT`) | probes, connection reload, metrics |
| gRPC | 7251 (`CHARON_GRPC_PORT`) | `org.tatrman.transfer.v1.CharonService`, see [gRPC services](../apis.md#grpc-services) |

`CharonService` RPCs: `Materialize`, `Stage`, `Copy`, `Evict`, `Describe`. Each returns a `MoveResult` (or an evict
or describe result) with the schema fingerprint it computed. Locations (`transfer.v1.Location`):

| Kind | What it is |
|---|---|
| `seaweed` | a bucket and key in the S3 gateway, with an optional retention tag |
| `redis` | a Redis key holding Arrow IPC bytes, with a TTL |
| `worker_df` | a DataFrame in a worker session: `POLARS` (worker-polars, `worker.v1` `ImportDataFrame` / `Execute` / `DropWorkspaceEntry`) or `METIS` (a compute engine reachable over `metis.v1`) |
| `db_table` | a table on a named connection (PostgreSQL or MSSQL, over JDBC) |

**Legality** (the matrix in `core/Legality.kt`; `MovePlannerSpec` walks every cell):

- `Materialize` writes to `seaweed`, `redis` or `db_table`, never to a worker session; `db_table` to `db_table` is not
  a materialize.
- `Stage` writes only to `worker_df`.
- `Copy` is the generic verb for any pair, `db_table` to `db_table` across connections included.
- `Evict` works on every kind except `db_table` (cleaning a database is its owner's job).
- `Describe` is read-only and works on every kind.
- An illegal pair is refused with `INVALID_ARGUMENT` naming the pair. A move to a `db_table` needs a write mode.

A move into a `db_table` is one transaction, and a `MoveResult` comes only after a commit that charon has seen succeed. A
commit that the database refuses is an error, and none of the move's rows stay. What a failed write into a table tells its
caller depends first on whether the gRPC status carries a response message (trailer `charon-response-messages-bin`). Only
charon itself sends one.

| Code in the response message | gRPC status | What happened | Repeat the move? |
|---|---|---|---|
| `commit_outcome_unknown` | `UNKNOWN` | the commit was sent, and nothing proves what became of it; the rows may be stored | only after a look at the table: a repeated append can store the rows twice |
| `write_refused` | `FAILED_PRECONDITION` | the database refused to prepare the table, or refused the rows or the commit; nothing was written | safe, but it will usually be refused again; a deadlock (`40P01`) or a serialization failure (`40001`) can pass the next time |
| `endpoint_unavailable` | `UNAVAILABLE` | a database or the source could not be reached or read, or was lost before the commit was sent; nothing was written | yes |
| any other code | the code's own | charon refused the move, or ended it before the commit; nothing was written | safe, once its cause is gone |
| **no response message** | `DEADLINE_EXCEEDED`, `CANCELLED`, `UNAVAILABLE`, `UNKNOWN` or any other | the answer came from gRPC, not from charon: the caller's deadline passed, or the connection to charon broke; charon may go on and commit | as for `commit_outcome_unknown` |

After the commit is sent, charon answers `write_refused` only when PostgreSQL proves the refusal: a plain `ERROR` with an
SQLSTATE of class `0A`, `22`, `23`, `26`, `40` (without `40003`), `42`, `44` or `P0`, or the server's own warning that no
transaction is in progress (`25P01`). Those speak about the transaction's work. Every other class, such as `08`, `25`, `53`,
`57`, `58` or `XX`, can also come from a lost server or a connection pooler, so it is `commit_outcome_unknown`, as is every
failed commit on SQL Server. A foreign table is outside this proof: when a commit reaches several foreign servers and one of
them refuses, the others may keep their rows. A PostgreSQL server whose `lc_messages` is another
language translates the word `ERROR`, so there every refused commit is `commit_outcome_unknown`.

A failed write into **object storage, Redis or a worker** has the same codes with the same meaning. These targets have no
append: one move writes one named object, key or DataFrame, so **repeating the same move is safe, also after
`commit_outcome_unknown`** and after a status without a response message. It replaces the data and does not store it twice.

| Target | `write_refused` | `commit_outcome_unknown` |
|---|---|---|
| `seaweed` | the store answers the upload, or the first try of the copy to the real key, with a 4xx status (not `408` or `429`) | the copy to the real key was sent and has no such answer |
| `redis` | Redis answers the first try of the write with an error; the older value under the key stays (also when the Redis user may not run `EVAL`) | the write was sent and has no answer; the key holds either the older value or the whole new one |
| `worker_df` | the worker answers `INVALID_ARGUMENT`, `FAILED_PRECONDITION`, `NOT_FOUND`, `PERMISSION_DENIED` or `UNAUTHENTICATED` | the whole DataFrame was handed over, and the call ended in another way; a full workspace keeps its code `worker_resource_exhausted` |

The clients of the object store and of Redis repeat a write by themselves when its answer is lost. If the repeat succeeds, so
does the move. If the repeat is refused, the answer is `commit_outcome_unknown`, because the first try may be stored.

A temporary object that cannot be deleted does not fail the move: charon logs it, and the object stays under
`<key>.tmp.<uuid>`. An object and its retention tag appear in one step: a tag that the store refuses fails the move with
`write_refused`, and an older object under the key stays.

**`Describe`, `Evict` and a move of an object onto itself, in object storage.** `exists=false`, `existed=false` and
`source_not_found` mean that the store has said so. When it did not say, the answer is an error:

| Code in the response message | gRPC status | What happened |
|---|---|---|
| `store_refused` | `FAILED_PRECONDITION` | the store answered with a 4xx status other than `404`, `408` and `429`, for example `403`; it is not known whether the object exists. The same request will usually be refused again |
| `endpoint_unavailable` | `UNAVAILABLE` | the store could not be reached, failed, or was too busy; the request can be repeated |

- `Evict` asks whether the object is there before it deletes it. When either is refused or fails, the answer is an error.
  After `store_refused` the object was not deleted; after `endpoint_unavailable` it may be there or not.
- `Evict` of a prefix (a key that ends in `/`) goes on when the store refuses to delete one object, and stops when the store
  fails. Both end in an error that says how many objects were deleted. A repeat takes the rest.
- An object that is already gone is no error, so `Evict` can always be repeated.
- **A missing bucket cannot be told from a missing object:** the store gives both the same answer, and so does charon.
- Some stores, Amazon S3 among them, answer `403` for a missing object when the identity may not list the bucket. Charon then
  answers `store_refused`. Give the identity the right to list.

**The Redis user needs the right to run `EVAL`.** Charon sets a value and its schema fingerprint in one script, so that they
appear together. An ACL for its user has to allow the commands `EVAL`, `SET` and `MSET` (inside the script), `GET`, `DEL`,
`EXISTS`, `STRLEN` and `PTTL`, on the keys of the moves and on `<key>:schema-fp`. Without the right to run `EVAL` every
move into Redis answers `write_refused` and changes nothing. The default user of Redis has all of these rights.
A `CHARON_REDIS_URL` that names a database (`redis://host:6379/1`) needs `SELECT` too: without it the connection fails, and
charon connects when it starts.

A Redis in **cluster mode** refuses the script with `CROSSSLOT`, and the move answers `write_refused` and changes nothing,
unless the key has a hash tag, such as `{k}x`: only then the value and its fingerprint lie in the same slot.

**Redis 7.0 or later is needed.** The script starts with `#!lua`, which an older Redis does not know: there every move into
Redis answers `write_refused` and changes nothing. The address must be that of the primary; a read-only replica refuses the
write in the same way.

**Memory.** A write needs several times the size of its value for a moment. After it the script clears its own copy, whether
the value was stored or refused; `used_memory_vm_eval` in `INFO memory` is then far below the size of a value. The clearing
uses Lua's `collectgarbage`, which Redis 7.0, 7.2 and 7.4 allow in scripts. On a server without it the value is stored and
the move succeeds all the same, but one copy stays in the script engine: `used_memory_vm_eval` shows it. On
Redis 7.4 that copy counts against `maxmemory`, so other writes are refused earlier; on 7.0 it does not.

Measured on Redis 7.4 with an append-only file and values of 16 to 64 MiB (`charon.redis.max-value-bytes` is 64 MiB):

- **Without `maxmemory`**, writes without a pause took up to 6.0 times the value, by the memory of the container. Allow seven
  times the largest value beside what Redis holds already.
- **With `maxmemory`** (and `noeviction`), Redis checks before it runs the script. It counts the arriving value too, about
  two to two and a half times its size, so a value is refused well before the limit is full. A refused write answers
  `write_refused` and keeps the older value. One connection that writes took up to 2.1 times the value above `maxmemory`:
  give the container at least `maxmemory` plus three times the largest value. For a moment after a large write its buffer
  still counts, and Redis can refuse the writes of others. With few connections that was over within 250 ms, with 200 open
  connections it took up to two seconds.
- **More than one large value at the same time** needs more, on top of this: the largest value once more for each further
  connection that writes, also when Redis refuses the write (every charon has one connection), and once more for each value
  that is read. With `maxmemory` 256 MiB and values of 64 MiB, three writers got a container with 448 MiB killed; with 512 MiB
  three were safe and four were not.
- **`used_memory_peak` is no guide to the container's limit.** For 64 MiB values it shows 321 MiB with and without the
  clearing, because Redis reaches that point inside the script, before the clearing. The container's highest point comes
  after the script, when Redis writes the append-only file: there one copy less is held, 331 to 384 MiB instead of 385 to
  435 in four runs each. Without an append-only file the clearing does not lower the container's highest point.

When the request carries an expected schema fingerprint it is verified end to end; the fingerprint is the same
cross-engine algorithm the workers stamp on their first batch. Charon consumes `transfer-core` (shared move types,
see [libraries](../libraries.md#transfer-core)). Image `ghcr.io/collite/charon`; Helm value key `charon`.

**Size cap.** Every move is held to the smaller of two numbers: the server's cap for the target
([Configuration](#configuration)) and `max_bytes` of the request, if it is above 0. A request can lower the server's cap and
never raise it; a larger `max_bytes` is no error. A move above the cap answers `byte_cap_exceeded` (`RESOURCE_EXHAUSTED`),
stores nothing, and says when it was the server's cap. For object storage and Redis the cap holds for the finished value with
the header of each batch, before it is sent. For a table it holds for the data that charon has read. For a worker every byte
that is sent counts, the schema before each batch included.

**Memory.** All moves share the memory of the pod, in two counts: one on the Java heap, for whole values, and one outside
it, for Arrow's batches and for what the connection to Redis takes. A move whose source is a blob asks for its size first,
and waits until there is room in both before it reads anything, so it holds nothing while it waits. A blob
that is not there is answered at once, however full the memory is. A worker's frame waits
for a first 8 MiB on the heap; a larger one asks for more as it is read, and is refused if there is none.

The size of a table is not known beforehand. A table that takes up to 16 MiB outside the heap is read at once. A larger
one, unless it goes into another table, then takes room for all that its size cap allows. If others hold that room, the
move gives back its rows and its connection, waits, and **reads the table again from the start**. This happens once for a
move at most, and nothing was written before it. A table that changes between the two reads arrives as the second read saw
it, and so do the row count and the fingerprint in the answer. The connection to the database goes back to its pool after
the last row, before the value is built and sent.

Room is given first come, first served, to tables and to values alike, so a large move that waits is not overtaken by
smaller ones that would fit earlier. Outside the heap, stored values of up to about 9.7 MiB have a part of their own, an eighth of
the whole: there they wait for each other and never for a large move. Small tables ask for no room at all. On the heap
values of up to 1 MiB pass, and a larger one waits behind those that came first. `max_bytes` in the request lowers the
size cap, and with it the room a large table takes: two with a low one can be read at the same time.

The wait for memory ends after `charon.move.wait-ms`, or earlier at the caller's deadline; until then the
caller sees only a call that takes longer. A move that starts again has this time once more. **Large moves queue when
several come at once**: each takes longer than if some of them were refused, and more of them work. A caller's deadline
has to allow for both waits, and for the move itself. The waits are 60 seconds by default, and with Redis up to 5 more for a
write and up to 15 for a read; a move from Redis to Redis can have both. Then, and when memory runs out all the same, the
move answers `memory_exhausted` (`RESOURCE_EXHAUSTED`): nothing was written, and the text says whether
the same move can work later or is too large for this charon. A move into a table keeps its memory while it waits for a
connection, for up to 30 seconds.

**How many large moves at once are too many.** At the default limits large moves pass practically one at a time. If more
of them come at once than can pass within `charon.move.wait-ms`, or if the machine is slow, some find no room in time. Such
a move answers `memory_exhausted` after its wait, and nothing was written. The caller sends it again, better with fewer
large moves at once, or the operator raises `charon.move.wait-ms`; the callers' deadlines then have to allow for the longer
wait. Small moves pass meanwhile.

One batch of a table takes at most 16 MiB outside the heap, however many columns the table has, unless a single row is
wider. From PostgreSQL charon fetches at most 64 MiB of rows at once; rows that are wider than that together are refused
with `memory_exhausted`, and trying again does not help. `maxResultBuffer` in the connection's `jdbc_url` sets another
limit.

**Steady load.** Measured on the default limits, with seven or eight large moves at once for several minutes. The figures
are the most the container took, before the image had the second of the two variables below and with it. They are from the
time before large moves waited for each other:

| Load | Machine | Without | With |
|---|---|---|---|
| between object storage and Redis | amd64 | 833 MiB | 669 MiB |
| reads of large tables beside them | amd64 | 1,024 MiB | 747 MiB |
| reads of large tables beside them | arm64 | 1,003 MiB | 739 and 733 MiB |

With reads of large tables the container came within 21 MiB of its limit of 1 GiB on arm64 without the variable, and
reached it on amd64, though it was not killed. For amd64 one run of each kind is shown. Three more with tables are left
out, because object storage was killed on the way and the load fell. **The figures are no upper bound:** single runs under
other conditions went higher with the variable too, to 788 MiB on amd64 and to 998 on amd64 under emulation.

Since large moves wait for each other, the container took at most 715 MiB in three runs of ten minutes on arm64, with reads
of large tables beside other large moves, and every move worked. That is no upper bound either.

Two more runs of ten minutes, on a native amd64 machine that was busy with other work at the same time:

| Load | Most the container took | Moves that worked |
|---|---|---|
| the same as on arm64: six large moves and two small ones at once | 705 MiB | all; a large one took 20 seconds in the median, 32 at the longest |
| beside them a table of 120 MiB, a table of rows of 1,000 bytes, and writes into a table | 740 MiB | all small ones, and 127 of 178 large ones; the other 51 answered `memory_exhausted` after a wait of about 30 seconds |

In the second run nine large moves were too many for that machine: a large move that worked took about 30 seconds. The
written table had exactly the rows of its source. The second load was not measured on a machine without other work.

**The variable changes the memory, not what is refused.** Under such a load a move can still answer `memory_exhausted`
and work when it is tried again.

The image sets two variables for the C library. Without them it keeps memory outside the Java heap that moves have given
back, and steady large moves can get the container killed. `MALLOC_ARENA_MAX=2` limits the pools it keeps.
`MALLOC_MMAP_THRESHOLD_=131072` lets every block from 128 KiB on go back to the system when it is freed; the underscore at
the end belongs to the name. Do not override them.

While the connection to Redis is down, a move that needs it waits for it up to the client's time limit of one minute,
and then fails as after any command without an answer. When Redis keeps the connection and says nothing, a move fails at
the same limit, and charon lets its value go. If Redis has not even taken the whole command by then, charon closes the
connection, for nothing can pass on it, and the client makes a new one. All moves share this connection. When it closes,
the client sends what is still waited for again on the new one: a read gets its own value, and a write stores the same
value once more. If the answer to a write does not come after that either, or the repeat is refused, the move answers
`commit_outcome_unknown`. When memory runs out before the whole command is written, nothing was sent, and the answer is
`memory_exhausted`. A large move that waits for a silent Redis keeps its share of the memory until its time limit, so
meanwhile other large moves can be refused with `memory_exhausted`; small ones pass. After that limit Redis is asked first:
until it answers again, moves that need it get `endpoint_unavailable` within about a second and hold no memory.
When an answer of Redis cannot be read to its end, for example because memory ran out in the middle of it, charon closes the connection
and the client makes a new one: only the command whose answer it was fails.

**Batches of a table.** `chunk_rows` below 1000 is raised to 1000, and a log line names both numbers. It is the most rows
that a batch may have: one of wide rows ends earlier, at 16 MiB, and the first one has 1,000 rows at most. It changes how
the rows are packed, never the rows.

### Decimals of a table

A decimal column keeps its declared digits: `numeric(24,4)` in PostgreSQL is 24 digits with 4 decimals in Arrow and in the
new table. SQL Server always says the digits. In PostgreSQL three kinds of columns do not say digits that Arrow can have:

- `numeric` without digits, and most columns that a view computes, such as `SUM(amount)` or `amount * 1.21`
- more than 38 digits with decimals, such as `numeric(60,45)`
- a scale outside the precision, such as `numeric(3,5)` or `numeric(5,-2)`

**Charon looks at the amounts of such a column before it moves the table,** and `Describe` does the same. Both read the whole
table or view once for it, so they take longer there. The look and the read see one state of the table.

| The amounts | Type in Arrow and in a new table |
|---|---|
| `numeric` without digits, all whole | 38 digits, no decimals |
| `numeric` without digits, one has decimals | 38 digits, 18 decimals; fewer when an amount has more than 20 digits before the point |
| the two other kinds | as many of the declared digits and decimals as Arrow has room for |

- **When an amount has more decimals than that, it is rounded.** The `MoveResult` then has the warning `numeric_scale_rounded`, with
  the column and the number of decimals that were kept. An average or a quotient often has 20.
- **When an amount has more than 38 digits before the point, the move ends** with `decimal_too_large` (`FAILED_PRECONDITION`), which
  names the column. Nothing is written.
- **The type follows the amounts,** so it can change from one day to the next, and the fingerprint with it. An `APPEND` takes a
  decimal into every column that keeps its decimals, and is refused where it would round. So let the first copy have the decimals, or
  create the table yourself with the digits that you want. In a view, a cast such as `SUM(amount)::numeric(38,4)` sets them.

**Which columns are concerned** in a PostgreSQL database; materialized views are not in this list:

```sql
SELECT table_schema, table_name, column_name
FROM information_schema.columns
WHERE data_type = 'numeric'
  AND (numeric_precision IS NULL
       OR (numeric_precision > 38 AND numeric_scale > 0)
       OR numeric_scale NOT BETWEEN 0 AND numeric_precision)
  AND table_schema NOT IN ('pg_catalog', 'information_schema');
```

Versions up to 0.12.0 rounded the amounts of the first kind to whole numbers, without a word. A copy that they made has `NUMERIC(38,0)` there.

### Connections

**Named connections.** Database connections are declared in a YAML file (`CHARON_CONNECTIONS_PATH`, default
`/etc/charon/connections.yaml`), never in a request:

```yaml
connections:
  - id: analytics-staging
    kind: postgres            # or mssql
    jdbc_url: ${ANALYTICS_PG_URL}
    username: ${ANALYTICS_PG_USER}
    password: ${ANALYTICS_PG_PASSWORD}
    allow:
      read: true
      write: true
      schemas: ["staging"]
    pool: { max: 4 }
```

`${ENV}` tokens are substituted from the container environment. Each operation is checked against the connection's
`allow` block; a forbidden read, write or schema is refused. Connections are validated lazily: a broken one degrades
that connection, never the pod. `POST /refresh` re-reads the file and swaps the set atomically. The chart mounts the
file from the ConfigMap named in `connections.configMapName` (empty by default, so a default install boots with object
store and Redis only) and reads credentials from the optional Secret `charon-db-credentials`.

**Secret store.** By default credentials come from the environment. A deployment can mount a secret-store adapter jar
into `CHARON_PLUGIN_DIR` (chart `pluginDir.image`); charon loads it in an isolated class loader as a
`ConnectionSecretResolver`. With `CHARON_REQUIRE_SECRET_RESOLVER=true` the pod refuses to start when no resolver
registers.

## HTTP routes

| Method | Path | Purpose |
|---|---|---|
| GET | `/health` | liveness; 503 when moves that have ended still hold so much memory that a value of `charon.redis.max-value-bytes` no longer fits, which only a restart heals. Moves that are running never count |
| GET | `/ready` | 503 in that same state, else 200 (a broken connection does not make the pod unready); lists the registered connection ids |
| GET | `/status` | service name, endpoint kinds and registered connection ids |
| POST | `/refresh` | reload the connections file; `no-op` when there is none |
| GET | `/metrics` | Prometheus scrape; `charon_move_memory_reserved_bytes` (heap), `_held_bytes` (outside the heap) and `_lost_bytes` show the memory of moves |

## Configuration

| Env | Default | Meaning |
|---|---|---|
| `CHARON_HTTP_PORT` | `7250` | HTTP port |
| `CHARON_GRPC_PORT` | `7251` | gRPC port |
| `CHARON_S3_ENDPOINT` | `http://data-seaweedfs:8333` | S3 gateway |
| `CHARON_S3_REGION` | `us-east-1` | S3 region |
| `CHARON_S3_ACCESS_KEY`, `CHARON_S3_SECRET_KEY` | empty | S3 credentials; set both or neither, one alone stops the start. Neither: requests go unsigned, for a store that asks for no key |
| `CHARON_S3_SDK_CREDENTIALS` | `false` | `true`: the AWS SDK looks for the credentials itself (`AWS_ACCESS_KEY_ID` and `AWS_SECRET_ACCESS_KEY`, a profile file, the instance's role); only with both keys empty. `false`: those are not used, and a warning at the start says so when the two variables are there |
| `CHARON_REDIS_URL` | `redis://data-redis:6379` | Redis |
| `CHARON_CONNECTIONS_PATH` | `/etc/charon/connections.yaml` | the named-connection file |
| `CHARON_PLUGIN_DIR` | empty | directory of a mounted secret-store adapter |
| `CHARON_REQUIRE_SECRET_RESOLVER` | `false` | fail at boot without a secret resolver |
| `CHARON_WORKER_POLARS_TARGET` | unset | `host:port` of worker-polars; unset = `POLARS` sessions unavailable |
| `CHARON_WORKER_METIS_TARGET` | unset | `host:port` of a `metis.v1` engine; unset = `METIS` sessions unavailable |
| `OTEL_ENABLED_CHARON` | `false` | OpenTelemetry export |
| `OTEL_EXPORTER_OTLP_ENDPOINT` | `http://localhost:4317` | OTLP endpoint |

HOCON only: `charon.move.max-bytes-default` (128 MiB, the size cap of a move into every target but Redis),
`charon.redis.max-value-bytes` (64 MiB, the size cap of a move into Redis), `charon.redis.default-ttl-s` (86400),
`charon.move.min-chunk-rows` (1000), `charon.move.wait-ms` (30000) and
`charon.grpc.max-inbound-message-size-bytes` (32 MiB). `charon.move.chunk-rows` (65536) and
`charon.move.deadline-default-ms` (120000) stand in the file too, but charon does not read them yet.

## Build and test

```bash
just build charon
just test-kt charon
just lint charon
./gradlew :services:charon:bench    # move-core throughput micro-bench; not a test, not in CI
```

The bench is described in
[`services/charon/bench/README.md`](https://github.com/Collite/ttr-server/blob/master/services/charon/bench/README.md).
General commands: [build and test](../../how-to/build-and-test.md). Tag lane `charon/v*`
([release](../../how-to/release.md)).
