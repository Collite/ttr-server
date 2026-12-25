# APIs

Every interface the Server exposes. Which unit provides and consumes which API is also in the generated
[unit table](../catalog/units.md), read from the code.

## gRPC services

The contracts are the protos under
[`shared/proto/src/main/proto/org/tatrman/`](https://github.com/Collite/ttr-server/tree/master/shared/proto/src/main/proto/org/tatrman),
published as `org.tatrman:server-proto`. A change is additive only ([change a wire contract](../how-to/change-a-wire-contract.md)).
Reflection is off by default (`GRPC_REFLECTION_ENABLED`).

| Service | Proto | Served by | Default gRPC port |
|---|---|---|---|
| `MetadataService` | `meta/v1/meta.proto` | [metadata](units/metadata.md) | 7261 |
| `QueryService` | `query/v1/query.proto` | [query](units/query.md) | 7306 |
| `TranslateService` | `translate/v1/translate.proto` | [translate](units/translate.md) | 7276 |
| `ValidateService` | `validate/v1/validate.proto` | [validate](units/validate.md) | 7286 |
| `DispatchService` | `dispatch/v1/dispatch.proto` | [dispatch](units/dispatch.md) | 7291 |
| `WorkerService` | `worker/v1/worker.proto` | [worker-mssql](units/worker-mssql.md) (7296), [worker-postgres](units/worker-postgres.md) (7303), [worker-polars](units/worker-polars.md) (7301) | see the worker |
| `FuzzyService` | `fuzzy/v1/fuzzy.proto` | [lex-matcher](units/lex-matcher.md) | 7266 |
| `NlpService` | `nlp/v1/nlp.proto` | [nlp](units/nlp.md) | 7271 |
| `ResolverService` | `resolver/v1/resolver.proto` | [resolver](units/resolver.md) | 7276 |
| `GroundingService` | `grounding/v1/grounding.proto` | [chrono](units/chrono.md) (7220), [geo](units/geo.md) (7221), [money](units/money.md) (7222) | see the service |
| `CharonService` | `transfer/v1/transfer.proto` | [charon](units/charon.md) | 7251 |
| `MetisService` | `metis/v1/metis.proto` | no server in this repository; `charon` is a client | — |
| `LlmGatewayService` | `llm/v1/llm_gateway.proto` in `shared/proto-llm` | no server: the [LLM gateway](units/llm-gateway.md) serves HTTP only | — |

Messages shared by several services live in `common/v1`, `security/v1` and `capabilities/v1`.

To call a service by hand, see [operate the server](../how-to/operate-the-server.md#call-a-grpc-service-by-hand).

## HTTP

The Kotlin services serve health probes (`GET /health`, `GET /ready`, and on most `GET /status`) on their HTTP port;
`metadata`, `charon`, `llm-gateway` and `query-mcp` also serve Prometheus `GET /metrics`. The service-specific routes
are on each unit page:

| Unit | Default HTTP port | What the HTTP surface is for |
|---|---|---|
| [metadata](units/metadata.md#http-routes) | 7260 | model reads, vocabularies, concept candidates, `/refresh` |
| [query](units/query.md#http-routes) | 7305 | probes, `/refresh`, `/receipts` |
| [translate](units/translate.md), [validate](units/validate.md), [dispatch](units/dispatch.md) | 7275, 7285, 7290 | probes; translate `/refresh` |
| [lex-matcher](units/lex-matcher.md#http-routes) | 7265 | `/match`, `/refresh` |
| [resolver](units/resolver.md#http-routes) | 7275 | probes |
| [chrono](units/chrono.md), [geo](units/geo.md), [money](units/money.md) | 7120, 7121, 7122 | probes, `/refresh` |
| [charon](units/charon.md#http-routes) | 7250 | probes, `/refresh` |
| [automation](units/automation.md#http-routes) | 7131 | queries, requests for workflow runs (`POST /automation/requests`), reads of past runs and the descriptor under `/automation/…` |
| [llm-gateway](units/llm-gateway.md#http-routes) | 7280 | OpenAI-compatible `/v1/chat/completions`, `/v1/embeddings`, `/v1/models`; `/admin/keys` |
| [health](units/health.md#http-routes) | 7000 | the status page and health rollups |
| [identity](units/identity.md#http-routes) | 7110 | `/whois`, OPA role bundles |
| [nlp](units/nlp.md#http-routes) | 7270 | a development and health mirror of the gRPC contract |
| [morph-studio](units/morph-studio.md#http-routes) | 7290 | the morphology editor's `/v1/*` API; OpenAPI committed at `services/morph-studio/frontend/openapi.json` |

The LLM gateway's committed OpenAPI file is being regenerated from the code; until then its unit page is the
reference.

## MCP tools

The MCP doors serve the Streamable HTTP transport at `/mcp` on their port. The tool lists are also in the generated
catalog.

| Unit | Default port | Tools |
|---|---|---|
| [query-mcp](units/query-mcp.md) | 7307 | `query`, `compile` |
| [meta-mcp](units/meta-mcp.md) | 7262 | `get_entities`, `get_entity_details`, `get_model`, `get_relationships`, `get_roles_for_entity`, `get_tables`, `get_table_details`, `list_roles`, `resolve_area`, `get_sql_queries`, `get_sql_query_details`, `get_stored_procedures`, `get_stored_procedure_details`, `get_pattern_queries`, `get_pattern_query_details` |
| [resolver](units/resolver.md) | 7277 (loopback by default) | `resolve.bind:v1`, `statement.explain:v1`, `statement.lower:v1`, `statement.validate:v1`, `assertion.explain:v1`, `assertion.lower:v1`, `assertion.validate:v1`, `concept.search:v1`, `definition.render:v1` |
| [grounding-mcp](units/grounding-mcp.md) | 7153 | `scan_time` |
| [lex-matcher-mcp](units/lex-matcher-mcp.md) | 7267 | `match` |
| [nlp-mcp](units/nlp-mcp.md) | 7272 | `analyze` |

query-mcp's error codes: [query-mcp error codes](query-mcp-error-codes.md).

## Flight SQL

`query` can serve an Arrow Flight SQL edge for BI clients on port 7308, off by default and always authenticated. The
settings are on the [query](units/query.md#configuration) page; connecting a client is
[connect Flight SQL clients](../how-to/connect-flight-sql-clients.md).
