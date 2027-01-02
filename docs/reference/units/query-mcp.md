# query-mcp

The MCP door for agents on the [governed query path](../../overview/query-path.md). It exposes the `query` and
`compile` tools over StreamableHTTP, turns Arrow IPC results into JSON, CSV, TSV, Markdown, XLSX or Parquet, and
resolves the caller's identity into the `PipelineContext` that flows through every step. It calls [query](query.md);
it never reaches data any other way.

## Interfaces

| Interface | Port | Notes |
|---|---|---|
| HTTP | 7307 (`QUERY_MCP_SERVER_PORT`) | MCP StreamableHTTP at `/mcp`, probes, metrics |

Upstreams (gRPC, channels created at boot with 32 MiB messages, 30 s keepalive and retry on `UNAVAILABLE`):

| Upstream | Used for | Default |
|---|---|---|
| query | `Run` (streaming) and `Compile` | `query:7306` |
| translate | `ParseToRelNode`, `UnparseFromRelNode` for `compile` | `translate:7276` |
| validate | `Validate` for `compile` | `validate:7286` |
| metadata | attribute decorations (display labels, value labels); best effort | `metadata:7261` |

The tool manifests (`query.run:v1`, `query.compile:v1`, in `src/main/resources/manifests/tools/`) are registered with a
capability registry at start when `CAPABILITIES_MCP_URL` is set. Image `ghcr.io/collite/query-mcp`; Helm value key
`query-mcp`. Error and warning codes: [query-mcp error codes](../query-mcp-error-codes.md).

## Tools

### `query`

Runs a query and returns the formatted result plus a structured envelope.

| Input | Required | Meaning |
|---|---|---|
| `source` | yes | query text in the chosen language |
| `source_language` | yes | `sql`, `transdsl`, `dfdsl` or `rel_node` |
| `parameters` | no | bound parameters by name: a bare scalar (type inferred) or `{"value": …, "type": "varchar\|int\|decimal\|bool\|date\|…"}`. A bare `null` is an empty value and takes the [type of the column beside it](query.md#behaviour); give its type for a date and in `COALESCE({p}, column)` |
| `world` | no | the world to read (query's `QUERY_WORLDS`); required when the door requires one |
| `session_id` | no | sticky-routing token for stateful workers |
| `format` | no | `json` (default), `csv`, `tsv`, `markdown`, `xlsx`, `parquet`; the last two return bytes as a resource |
| `row_limit` | no | default 500; a value outside `[1, QUERY_MCP_ROW_LIMIT_MAX]` (100000 by default) is refused `row_limit_out_of_range` |
| `user_id` | no | trusted-network override; ignored when a bearer token resolves, refused when it disagrees with one |
| `hide_columns_matching` | no | regex patterns; matching columns are hidden |
| `row_numbering` | no | `none` (default) or `one_based` (prepends a `#` column) |
| `language` | no | BCP-47 language for display labels and value labels; default `cs` |
| `substitute_value_labels` | no | replace codes with their labels from the model; default true |
| `include_column_labels` | no | JSON only: add a `__columnLabels` object beside the rows; default false |
| `source_schema` | no | `er`, `db` or `obj`: the catalog identifiers resolve against; default `db` for `sql`, otherwise unset |

Output: `content[0]` is the formatted result (its media type matches `format`); `structuredContent` is the envelope.
A row-write plan sent as `rel_node` is refused `row_writes_not_at_edge`: row writes are accepted only from a service
writer through query directly. A stored procedure call is refused `procedure_not_at_edge` in the same way.

### `compile`

Compiles a query into target-dialect SQL without running it.

| Input | Required | Meaning |
|---|---|---|
| `source`, `source_language` | yes | as for `query` |
| `target_dialect` | yes | `mssql`, `postgresql` or `mysql_mariadb` |
| `parameters`, `user_id` | no | as for `query` |
| `apply_security` | no | default true; `false` needs the admin role (`permission_denied` otherwise) |
| `source_schema` | no | `er`, `db` or `obj`, passed to `ParseToRelNode`. Absent, translate detects it, which differs from `query`'s `db` default for `sql`: pass `db` to compile exactly what `query` ran. Pass `er` for a question in `transdsl` or `dfdsl` on entities: without it the question is taken as one on tables, and an entity in it is refused with `schema_mixed`. `compile` asks the rules on tables; a rule on an entity is not in its SQL. Another value is `unknown_source_schema`. |

Output: `content[0]` is the SQL (`text/plain`); `structuredContent.compiledSql` is the same string and
`structuredContent.parameterPlan` lists `{name, type, bound, label?}`; `type` is empty for a bare `null`, and
`{"value": null, "type": ""}` is taken as one.

The SQL is written from the model that the plan was checked with. When the model changes in between and translate no longer has
that one, the answer is the error `translator_unreachable`, and the call may come again.

### The envelope

```jsonc
{
  "ok": true,
  "tool": "query",
  "rowCount": 5,
  "columnCount": 4,
  "truncated": false,
  "format": "json",
  "mediaType": "application/json; charset=utf-8",
  "columns": [{ "name": "id", "type": "Int64", "nullable": true }],
  "messages": [{ "severity": "warning", "code": "partial_results_truncated", "text": "..." }],
  "pipelineWarnings": [{
    "code": "security_predicate_applied", "severity": "info",
    "text": "Filter applied for table dbo.inventory", "sourceService": "validator",
    "metadata": { "sourceStage": "security" }
  }]
}
```

`pipelineWarnings` is always present, empty when there are none, so a client needs one parser. `query` reads the first
result batch only; when it was not the last, `truncated` is true and `partial_results_truncated` is in `messages`.

## Identity

Three sources, in order: the `Authorization: Bearer <jwt>` header (`preferred_username`, else `sub`; roles from
`realm_access.roles`), the `X-User-Id` header, then the `user_id` argument. The resolved roles become
`PipelineContext.auth_roles` and reach validate unchanged. The gate fails closed:

- a bearer plus a different `user_id` is refused `identity_conflict`;
- with `QUERY_MCP_REQUIRE_IDENTITY=true`, a call with no identity is refused `missing_user_identity`; a
  service-account token with no user claim resolves to no identity, so agents must call with their user's token.

**Decode or verify.** By default the door decodes the token without verifying it and must sit behind something that
verifies. With `QUERY_MCP_VERIFY_SIGNATURE=true` and the realm's issuer it verifies every bearer (RS256 against the
realm's JWKS, keys cached by `kid` and re-fetched at most every 30 s, `iss`, `exp`, and `aud` when set). A bearer that
fails is answered 401 `invalid_token` before the MCP transport sees it. A verifying door trusts the token alone: the
`X-User-Id` header, the `user_id` argument and the `admin:` id prefix are no longer identities. Without verification a
caller with no bearer and `user_id = "admin:x"` carries the validator's admin role.

**Scoped instance.** With `QUERY_MCP_SCOPED_QUERY_WORLD` set, every call must name that world (`scoped_world_required`
otherwise) and carry a signed token whose subject matches any asserted id; the token is forwarded to a protected query
instance.

## HTTP routes

| Method | Path | Purpose |
|---|---|---|
| POST, GET, DELETE | `/mcp` | MCP StreamableHTTP; `DELETE` with the `mcp-session-id` ends a session |
| GET | `/health` | liveness |
| GET | `/ready` | 200 while the query, translate and validate channels are `READY` or `IDLE` (metadata is not required) |
| GET | `/status` | port, MCP path, transport, active requests, upstream channel states, tool names |
| GET | `/metrics` | Prometheus exposition, including the `query_mcp_open_sessions` gauge |
| GET | `/shutdown` | shutdown endpoint of the shared MCP server base |

**Sessions.** A session no request has used for `QUERY_MCP_SESSION_IDLE_TIMEOUT_SECONDS` is closed; a request in flight
is never cut, and the clock restarts when it ends. A request with a closed session's id is answered 404, and the client
starts a new session.

## Configuration

| Env | Default | Meaning |
|---|---|---|
| `QUERY_MCP_SERVER_PORT` | `7307` | HTTP port |
| `QUERY_MCP_SERVER_BIND_ADDRESS` | `0.0.0.0` | bind address (a scoped instance binds loopback behind an authenticating proxy) |
| `QUERY_MCP_SESSION_IDLE_TIMEOUT_SECONDS` | `600` | idle session expiry |
| `QUERY_SERVER`, `QUERY_SERVER_GRPC_PORT` | `query`, `7306` | query |
| `QUERY_DEADLINE_SECONDS` | `240` | deadline of a whole `Run` (room for a cold first parse) |
| `TRANSLATE_SERVER`, `TRANSLATE_SERVER_GRPC_PORT` | `translate`, `7276` | translate (30 s deadline) |
| `VALIDATE_SERVER`, `VALIDATE_SERVER_GRPC_PORT` | `validate`, `7286` | validate (30 s deadline) |
| `METADATA_SERVER`, `METADATA_SERVER_GRPC_PORT` | `metadata`, `7261` | metadata (10 s deadline) |
| `METADATA_DECORATION_CACHE_TTL_SECONDS` | `30` | cache of attribute decorations; `0` = ETag check on every call |
| `QUERY_MCP_ROW_LIMIT_MAX` | `100000` | the largest `row_limit` a caller may ask for (the default stays 500) |
| `QUERY_MCP_REQUEST_TIMEOUT_SECONDS` | `240` | request timeout |
| `QUERY_MCP_REQUIRE_IDENTITY` | `false` | refuse calls with no identity |
| `QUERY_MCP_VERIFY_SIGNATURE` | `false` | verify every bearer before trusting a claim (chart `auth.verifySignature`) |
| `QUERY_MCP_AUTH_ISSUER`, `QUERY_MCP_AUTH_JWKS_URI`, `QUERY_MCP_AUTH_AUDIENCE` | empty | the realm for verification; the JWKS URI derives from the issuer when empty |
| `QUERY_MCP_SCOPED_QUERY_WORLD` | empty | dedicated instance for one world, forwarding signed credentials to query |
| `CAPABILITIES_MCP_URL` | empty | capability registry to register with |
| `MCP_DNS_REBINDING_PROTECTION` | `true` | DNS-rebinding protection of the MCP transport |
| `OTEL_ENABLED_QUERY_MCP` | `false` | OpenTelemetry export |
| `OTEL_EXPORTER_OTLP_ENDPOINT` | `http://localhost:4317` | OTLP endpoint |

HOCON only: tool timeouts `query-mcp.tool-timeouts.query` (240000 ms, at least the query deadline) and `.compile`
(60000 ms).

## Build and test

```bash
just build query-mcp
just test-kt query-mcp       # includes RunQueryFullChainComponentSpec: run_query through an in-process query to JSON rows
just lint query-mcp
```

`./gradlew :tools:query-mcp:integrationTest` drives a running server and is not part of CI. General commands:
[build and test](../../how-to/build-and-test.md). Tag lane `query-mcp/v*` ([release](../../how-to/release.md)).
