# translate

The translator of the [governed query path](../../overview/query-path.md): a gRPC service around the `ttr-translator`
Calcite engine from [ttr-core](https://github.com/Collite/ttr-core). It converts between the supported languages
(SQL, the transformation DSL, the DataFrame DSL, RelNode) and SQL dialects. Query calls it at the front of the path to
turn a source into a canonical plan against the model; the SQL workers call it at the end to unparse the validated
plan into their dialect. It reads the model from metadata.

## Interfaces

| Interface | Port | Notes |
|---|---|---|
| HTTP | 7275 (`TRANSLATE_SERVER_PORT`) | probes and refresh |
| gRPC | 7276 (`TRANSLATE_SERVER_GRPC_PORT`) | `org.tatrman.translate.v1.TranslateService`, see [gRPC services](../apis.md#grpc-services) |

`TranslateService` RPCs:

- `ParseToRelNode`: source language to a canonical RelNode in the target schema (the front of the path).
- `UnparseFromRelNode`: a validated RelNode to dialect SQL (the back of the path; the workers call it).
- `Translate`: one-shot any-to-any conversion.
- `Explain`: like `Translate`, returning the artefacts of each stage.
- `DetectSourceSchema`: infer the schema a source's identifiers resolve against.

The `Language` and `SqlDialect` enums come from the library's `translator.proto` (same package). Translate polls
metadata's `GetSnapshot` for the model and calls `GetQuery` for saved-query bodies. It has no MCP door; agents compile
through [query-mcp](query-mcp.md). Image `ghcr.io/collite/translate`; Helm value key `translate`.

**Joins.** A bare `JOIN` with no `ON` that the model cannot condition, and that no table foreign key completes, is
refused with `join_unconditioned` instead of running as a Cartesian product. A comma list or a `CROSS JOIN` runs, with
a `JOIN_*` warning naming the sides.

**The names in a plan.** `ParseToRelNode` writes the model's own name of a table, an entity or a stored query into the
plan, whatever letters the source has. [validate](validate.md#the-names-in-a-rule) compares its rules with that name.

**A table's schema in the SQL.** `db-schema` under `[schemas.<name>]` in `modeler.toml` binds a schema of the model to one of the
database, and a table of it is written under that one, for PostgreSQL as for SQL Server: `"Sales"."ITEM"`, `[Sales].[ITEM]`. On
PostgreSQL the name is quoted, so `db-schema` is the schema's name in the database letter by letter; another spelling is a
table that is not found. **The binding holds on every connection, in reads and in writes,** whatever `default-schema` or the search
path says: where connections of one model choose between copies of the tables, leave the schema unbound, or give each copy a model of
its own. **Without a binding** SQL Server gets the schema's name in the model, and PostgreSQL the table's name alone, which it looks up
on the connection's search path. A view of the model (`def view`) is always written so, bound or not.

**The model's name.** `ParseToRelNode` and `DetectSourceSchema` name the model they answered from in `model_identity`,
refusals included. It is the mark of metadata's snapshot (`fixture` for the built-in model): compare it for equality only.
It also changes when metadata restarts or finishes parsing a stored query. The mark names one metadata process, so run
one metadata pod: two pods with the same model give different marks, and query would then take each switch between them
for a change of the model.

**Stored queries of a new model.** Metadata serves a model before it has parsed the model's stored queries. Translate
waits for them: it keeps the model it has (at start, `/ready` stays 503) and asks again every
`METADATA_INITIAL_RETRY_SECONDS`. A query that fails to parse does not hold the model back. After
`METADATA_UNPARSED_LIMIT_SECONDS` it takes the model as it is, logs a warning with the names of the unparsed queries,
sets `model_taken_unparsed` on `/status`, and keeps asking at the short interval. If Metadata cannot be reached in
between, that time starts anew. A question about an entity over a stored query without a plan is refused with
`saved_query_not_parsed` and the query's name.

## HTTP routes

| Method | Path | Purpose |
|---|---|---|
| GET | `/health` | liveness |
| GET | `/ready` | 200 once the first model snapshot has loaded (or in fixture mode); 503 `OUT_OF_SERVICE` while it serves the boot fixture |
| GET | `/status` | model version, gRPC port, entity, relation and saved-query counts, `model_taken_unparsed`, `unparsed_query_count`, `waiting_for_parse`, time of the last successful refresh |
| POST | `/refresh` | re-poll metadata now, so a new model version reaches the plans translate emits. 202 with `status: waiting` while metadata is still parsing the new model's stored queries: the model served so far stays, and the new one follows by itself |

## Configuration

| Env | Default | Meaning |
|---|---|---|
| `TRANSLATE_SERVER_PORT` | `7275` | HTTP port |
| `TRANSLATE_SERVER_GRPC_PORT` | `7276` | gRPC port |
| `GRPC_REFLECTION_ENABLED` | `false` | gRPC server reflection |
| `METADATA_GRPC_HOST`, `METADATA_GRPC_PORT` | `localhost`, `7261` | metadata |
| `METADATA_POLL_INTERVAL_SECONDS` | `600` | steady-state model poll |
| `METADATA_SNAPSHOT_DEADLINE_SECONDS` | `30` | deadline of the `GetSnapshot` fetch |
| `METADATA_INITIAL_RETRY_SECONDS` | `5` | retry interval until the first model has loaded, and while a model's stored queries are unparsed |
| `METADATA_UNPARSED_LIMIT_SECONDS` | `120` | how long translate waits for the stored queries of a new model |
| `TRANSLATE_PLACED_PACKAGES` | empty | comma-separated packages whose unbound entities own the same-name table in the connection's schema |
| `TRANSLATE_PLACED_ENTITIES` | empty | the same, for single entities |
| `TRANSLATE_REFUSE_UNCONDITIONED_BARE_JOINS` | `true` | refuse an unconditioned bare `JOIN`; `false` runs it with a warning |
| `TRANSLATE_USE_FIXTURE_MODEL` | `false` | boot against the built-in fixture model when no metadata is reachable (local, tests) |
| `OTEL_ENABLED_TRANSLATE` | `false` | OpenTelemetry export (endpoint from `OTEL_EXPORTER_OTLP_ENDPOINT`) |
| `TRANSLATE_OTEL_PROTOCOL` | `grpc` | OTLP protocol |

## Build and test

```bash
just build translate
just test-kt translate                         # includes the Calcite golden round-trip suite
./gradlew :services:translate:componentTest    # component tier (also in just test-component)
just lint translate
```

General commands: [build and test](../../how-to/build-and-test.md). Tag lane `translate/v*`
([release](../../how-to/release.md)).
