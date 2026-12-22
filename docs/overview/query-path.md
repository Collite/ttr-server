# The governed query path

The governed query path turns a query against the model into typed rows. An agent, an MCP client or a BI tool states
what it wants in model terms. Every step after that is deterministic: the query is translated to a physical plan, the
caller's row rules are written into that plan, the plan is routed to an engine, and the rows come back with a receipt
of what ran. No LLM sits on this path. The units and how they fit the rest of the server are on the
[architecture](architecture.md) page.

```mermaid
flowchart LR
    agent["Agent or MCP client"]
    bi["BI tool (JDBC, ADBC, Superset)"]

    subgraph doors["Doors"]
        qmcp["query-mcp"]
        mmcp["meta-mcp"]
        flight["Flight SQL edge (in query)"]
    end

    query["query"]
    translate["translate"]
    validate["validate"]
    dispatch["dispatch"]
    workers["worker-postgres · worker-mssql · worker-polars"]
    metadata[("metadata")]
    engines[("databases")]
    charon["charon"]
    stores[("object store · Redis · databases · worker sessions")]

    agent --> qmcp --> query
    agent --> mmcp --> metadata
    bi --> flight --> query
    query --> translate --> validate --> dispatch --> workers --> engines
    translate -. model .-> metadata
    validate -. model version .-> metadata
    query -. saved queries, catalog .-> metadata
    workers -. unparse to SQL .-> translate
    charon --> stores
```

## The steps

1. **metadata** holds the model. It loads a TTR model from one or more git repositories (or a mounted directory or an
   HTTP tar tree), checks it strictly and serves it over gRPC and HTTP. Every other step reads the model from here:
   entities, relations, physical bindings, saved queries, roles. A refused model change never replaces the model
   being served.
2. **query** is the door. It takes a query in any supported language (SQL, the transformation DSL, the DataFrame DSL
   or a RelNode), runs it through the steps below and streams Arrow result batches back. It keeps the compiled
   plans of questions over tables by model, source text and parameter names and types, so a repeated one is not
   compiled again. All translation steps of a question use one model. `Compile` runs
   only the front of the path and returns the validated plan without executing it.
3. **translate** turns the source into a canonical relational plan against the model (`ParseToRelNode`), mapping
   entities to the tables they are bound to. It refuses a join it cannot condition rather than running a Cartesian
   product. Workers call it again at the end to turn the validated plan into the SQL dialect of their engine
   (`UnparseFromRelNode`).
4. **validate** is the one mandatory checkpoint between what the caller asked for and what runs. It writes the
   caller's row-level security into the plan: each matching table scan is wrapped in a filter, a denied column
   rejects the plan and a masked column is rewritten. It applies the row cap as a limit. Roles come from the caller's
   verified token, passed along by the door; validate never takes a role from the request body. The only bypass of
   security needs a configured admin role.
5. **dispatch** routes the validated plan. It derives a connection from the tables the plan reads (or takes the
   connection of the world the caller named), picks a healthy worker that serves that connection, pins stateful
   sessions to one worker, and pipes the worker's batches back unchanged. A plan that spans two databases, or that no
   worker can serve, is refused with a typed error instead of hanging.
6. **The workers** run the plan. `worker-postgres` and `worker-mssql` unparse it to their dialect and run it over
   JDBC through named connections whose credentials never travel in a request; `worker-postgres` can also bind a
   tenant for the database's own row-level security.
   `worker-polars` executes plans over in-memory DataFrames and keeps a per-session workspace, so a caller can build
   a result step by step. Every worker streams Arrow IPC batches and stamps the first one with a schema fingerprint
   that is the same across engines.

## Worlds

A deployment can serve several **worlds**: the same model over different data, such as `hartland_us` and
`hartland_cz`. The door maps each world to the connection it runs on. A caller that names a world reads that
connection; a caller that names none keeps dispatch's routing by table, unless the deployment requires a world. A world
selects data and grants nothing: the same roles and row rules apply in each.

## Identity

The door establishes who is asking. `query-mcp` reads the caller's bearer token (and can verify it against the realm's
keys); the Flight SQL edge always verifies it, or exchanges a user name and password for one. The user and the realm
roles travel in the pipeline context to every step. An agent calls with its user's token, never with a service
identity of its own, so the row rules that apply are the user's.

## Receipts and provenance

Every answer says what ran. The first and last result batches carry an **execution receipt**: the plan dispatch
received, the security rules validate applied, the worker and connection chosen, the statement the engine ran (or that
Polars executed the plan itself), the row count, timings and whether the plan came from the cache. Parameter values
are masked by default. Receipts are best effort: a failure to build one never fails a run. A capped answer says so with
a `top_n_applied` notice on its last batch.

Statements through the Flight SQL edge also leave a stored receipt, one row per statement, that an operator can look up
by correlation id or user.

## The doors

- **query-mcp** is the MCP door for agents: the `query` and `compile` tools, with results formatted as JSON, CSV, TSV,
  Markdown, XLSX or Parquet.
- **meta-mcp** is the MCP door to the model: entities, tables, relations, saved and pattern queries, roles and areas.
- **The Flight SQL edge** inside `query` serves BI tools over Arrow Flight SQL: JDBC, ADBC and the `tatrman://`
  SQLAlchemy dialect that Superset uses. It is a client of the door, not a second path: each statement is the door's
  own `Run`, as the verified caller.

All three reach data only through the path above.

## Moving data: charon

`charon` moves Arrow data between places the path cannot write to by itself: an S3-compatible object store, Redis,
named database connections and worker sessions (a Polars workspace, or a compute engine reachable over `metis.v1`).
It checks each move against a fixed matrix of legal source and target pairs, verifies the data by its schema
fingerprint and keeps every database connection behind read, write and schema allow-lists.

## Where the details are

| Unit | Page |
|---|---|
| metadata | [metadata](../reference/units/metadata.md) |
| query (and the Flight SQL edge) | [query](../reference/units/query.md) |
| translate | [translate](../reference/units/translate.md) |
| validate | [validate](../reference/units/validate.md) |
| dispatch | [dispatch](../reference/units/dispatch.md) |
| workers | [worker-postgres](../reference/units/worker-postgres.md), [worker-mssql](../reference/units/worker-mssql.md), [worker-polars](../reference/units/worker-polars.md) |
| charon | [charon](../reference/units/charon.md) |
| MCP doors | [query-mcp](../reference/units/query-mcp.md), [meta-mcp](../reference/units/meta-mcp.md) |
| BI clients | [connect Flight SQL clients](../how-to/connect-flight-sql-clients.md), [connect Superset](../how-to/connect-superset.md), [ttr-sqlalchemy](../reference/units/ttr-sqlalchemy.md) |

The gRPC contracts are listed under [gRPC services](../reference/apis.md#grpc-services).
