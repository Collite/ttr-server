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

The `Language` and `SqlDialect` enums come from the library's `translator.proto` (same package). Translate asks
metadata's `GetSnapshot` for the model at every call that does not name the one it holds, and calls `GetQuery` for saved-query bodies. It has
no MCP door; agents compile through [query-mcp](query-mcp.md). Image `ghcr.io/collite/translate`; Helm value key `translate`.

**Joins.** A bare `JOIN` with no `ON` that the model cannot condition, and that no table foreign key completes, is
refused with `join_unconditioned` instead of running as a Cartesian product. A comma list or a `CROSS JOIN` runs, with
a `JOIN_*` warning naming the sides.

**Questions in TransDSL and in the DataFrame DSL.** `ParseToRelNode` takes a question in TransDSL or in the DataFrame DSL
through the same steps as one in SQL: each scan in its plan names its columns, a stored query is put in, and tables in
several `core` entries are joined by the one foreign key between them, as in a comma list. Without such a key every pair
stays, with a `JOIN_*` warning. Such a question reads either tables or entities: one that is stated on tables, or without
a schema for a plan on tables, and reads an entity is refused with `schema_mixed` and the entity's name; state the schema
`er`. A question on a workspace keeps the plan that it is written as. `Translate` and `Explain` take these steps for SQL
alone. A stored query of the model that is written in one of the two languages keeps its plan as written too: write it in
SQL if other queries or entities read it. If it reads another stored query, a question on tables that reads it is refused with
`schema_mixed` and the name of that other one.

**The names in a plan.** `ParseToRelNode` writes the model's own name of a table, an entity or a stored query into the
plan, whatever letters the source has. [validate](validate.md#the-names-in-a-rule) compares its rules with that name.

**A table's schema in the SQL.** `db-schema` under `[schemas.<name>]` in `modeler.toml` binds a schema of the model to one of the
database, and a table of it is written under that one, for PostgreSQL as for SQL Server: `"Sales"."ITEM"`, `[Sales].[ITEM]`. On
PostgreSQL the name is quoted, so `db-schema` is the schema's name in the database letter by letter; another spelling is a
table that is not found. **The binding holds on every connection, in reads and in writes,** whatever `default-schema` or the search
path says: where connections of one model choose between copies of the tables, leave the schema unbound, or give each copy a model of
its own. **Without a binding** SQL Server gets the schema's name in the model, and PostgreSQL the table's name alone, which it looks up
on the connection's search path. A view of the model (`def view`) is always written so, bound or not.

### A new model

**Translate takes a new model with the next question.** The first call of a question asks metadata whether the model has changed: an
unchanged one is a small request, a new one is fetched once for all calls that wait for it, and a call works with one model from its
beginning to its end. A further call of the same question names the model of the first one, and metadata is not asked again while
translate has that model. A call that names no model asks.

- **Without metadata there is no translation.** When metadata does not answer within 5 seconds, the call is refused with the gRPC
  status `UNAVAILABLE`, and the model held so far is not used. The next call asks again. One request runs at a time, so while one
  hangs, calls are refused until it ends, after `METADATA_SNAPSHOT_DEADLINE_SECONDS` at the latest. Before the first model is loaded
  every call is refused in the same way.
- **The SQL of a question is written from the model that its plan was checked with.** `validate` names that model in its answer,
  `checked_model`, and `query`, `dispatch` and the worker hand the name on to `UnparseFromRelNode`. When translate has another model
  it asks metadata, and when the current one is not the named one either, the answer is `UNAVAILABLE`: nothing has been sent to the
  database, and the question may come again. This happens when the model changes while a question is on its way. Where no
  rule on tables is loaded the plan comes without a name, and gets the current model.
- **Run `validate` and `translate` of one release.** The name begins with the form in which it was made. When translate does not
  know the form, it takes the current model, and its log has one warning for each such form.
- **While metadata itself is updated,** the old and the new instance both answer for some seconds, and `validate` can be connected to
  the one and translate to the other. When their models differ, questions are refused with `UNAVAILABLE` until both ask the new one.
- **The statements of one write come from one model.** `UnparseFromRelNode` names its model in `model_name`. The worker sends that
  name with the other rows of the write, and metadata is asked once for all of them. When translate has another model by then, the
  answer is `UNAVAILABLE` and the write is refused before anything is sent to the database.
  **Update the workers before translate.** A worker of an earlier version does not send the name, so metadata is asked for each row:
  the statements of 9,999 rows then take 2 seconds and not 1.
- **While metadata still parses the stored queries of a new model,** translate goes on with the one it has (more below). A call is
  refused with `UNAVAILABLE` when the new model leads a table of its plan to another place, or when one of the two does not have the
  table. The call may come again. **A statement over a table that only the new model has** is answered as over any unknown table
  until then, `METADATA_UNPARSED_LIMIT_SECONDS` at the longest: the model that is held cannot read it.
- **What it costs.** Metadata is asked once for the translation of a question, which takes 0.1 to 0.2 ms, and twice where no rule on
  tables is loaded. A caller that names no model, as one of an earlier version, makes translate ask at every call, two to four times
  for a question: its translation then takes 0.1 to 0.7 ms longer, and with ten callers at once one replica translates 5 to 11 %
  fewer questions in a second. A large write takes the same time either way. This was measured on a laptop, with one processor for
  translate and without a network between the services. **With many callers, give translate another replica.** Each caller keeps its
  connection to one replica, so `query` and the workers can share the load between two of them, and one `query` alone cannot.

**The model's name.** `ParseToRelNode` and `DetectSourceSchema` name the model they answered from in `model_identity`, refusals
included. A caller can put it into the next `ParseRequest` of the same question; that call is answered from the current model when
it is another one by then, so compare the answers. It is the mark of metadata's snapshot (`fixture` for the built-in model): compare
it for equality only. It also changes when metadata restarts or finishes parsing a stored query. The mark names one metadata
process, so run one metadata pod: two pods with the same model give different marks, and query would then take each switch between
them for a change of the model.

**Stored queries of a new model.** Metadata serves a model before it has parsed the model's stored queries. Translate
waits for them: it keeps the model it has (at start, `/ready` stays 503 and every call is refused) and asks again every
`METADATA_INITIAL_RETRY_SECONDS`. A query that fails to parse does not hold the model back. After
`METADATA_UNPARSED_LIMIT_SECONDS` it takes the model as it is, logs a warning with the names of the unparsed queries,
sets `model_taken_unparsed` on `/status`, and keeps asking at the short interval; calls get the progress with it. If Metadata cannot be reached in
between, that time starts anew. A question about an entity over a stored query without a plan is refused with
`saved_query_not_parsed` and the query's name.

## HTTP routes

| Method | Path | Purpose |
|---|---|---|
| GET | `/health` | liveness |
| GET | `/ready` | 200 once the first model snapshot has loaded (or in fixture mode); 503 `OUT_OF_SERVICE` before that, while every call is refused |
| GET | `/status` | model version, gRPC port, entity, relation and saved-query counts, `model_taken_unparsed`, `unparsed_query_count`, `waiting_for_parse`, time of the last successful refresh |
| POST | `/refresh` | fetch the model now, and say how it went. No call needs it: each asks by itself. 202 with `status: waiting` while metadata is still parsing the new model's stored queries: the model served so far stays, and the new one follows by itself |

## Configuration

| Env | Default | Meaning |
|---|---|---|
| `TRANSLATE_SERVER_PORT` | `7275` | HTTP port |
| `TRANSLATE_SERVER_GRPC_PORT` | `7276` | gRPC port |
| `GRPC_REFLECTION_ENABLED` | `false` | gRPC server reflection |
| `METADATA_GRPC_HOST`, `METADATA_GRPC_PORT` | `localhost`, `7261` | metadata |
| `METADATA_POLL_INTERVAL_SECONDS` | `600` | how often the model is fetched when no call comes; a call never waits for it |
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
