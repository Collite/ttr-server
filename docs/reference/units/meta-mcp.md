# meta-mcp

The MCP door to the model. It exposes [metadata](metadata.md)'s read and area-resolution calls as MCP tools over
StreamableHTTP, so an agent can discover entities, tables, relations, saved queries and roles before it asks
[query-mcp](query-mcp.md) for data. It reads the model only; it never reaches data. See the
[governed query path](../../overview/query-path.md).

## Interfaces

| Interface | Port | Notes |
|---|---|---|
| HTTP | 7262 (`META_MCP_SERVER_PORT`) | MCP StreamableHTTP at `/mcp`, probes |

Tools (listed under [MCP tools](../apis.md#mcp-tools)):

| Tool | Returns |
|---|---|
| `get_entities`, `get_entity_details` | the model's entities; one entity with its fields and relationships |
| `get_relationships` | the relationships between entities |
| `get_tables`, `get_table_details` | the bound tables; one table with columns, types and keys |
| `get_model` | the model bundle (entities, relations, tables, views, pattern and named queries, roles, drill maps, package versions) for one or more packages in one call |
| `resolve_area` | the packages, description and tags of a subject area (`found = false` when unknown) |
| `get_sql_queries`, `get_sql_query_details` | predefined SQL queries; one with its template and parameters |
| `get_pattern_queries`, `get_pattern_query_details` | pattern query templates; one with its template and parameters |
| `get_stored_procedures`, `get_stored_procedure_details` | stored procedures; one with its parameters |
| `list_roles` | the conceptual roles (`cnc.role.*`) with labels and descriptions |
| `get_roles_for_entity` | the conceptual roles attached to an entity (local name or full qname) |

It calls `org.tatrman.meta.v1.MetadataService` (gRPC 7261); the two must use the same generation of the proto. At
start it registers its tool capabilities (manifests in `src/main/resources/manifests/tools/`) with a capability
registry when `CAPABILITIES_MCP_URL` is set, and logs a warning otherwise. Image `ghcr.io/collite/meta-mcp`; Helm value
key `meta-mcp`.

## HTTP routes

| Method | Path | Purpose |
|---|---|---|
| POST, GET, DELETE | `/mcp` | MCP StreamableHTTP transport |
| GET | `/health` | liveness |
| GET | `/ready` | readiness |
| GET | `/shutdown` | shutdown hook of the shared MCP server base |

## Configuration

| Env | Default | Meaning |
|---|---|---|
| `META_MCP_SERVER_PORT` | `7262` | HTTP port |
| `METADATA_PROTOCOL` | `grpc` | backend protocol |
| `METADATA_GRPC_HOST` | `metadata` | metadata host |
| `METADATA_GRPC_PORT` | `7261` | metadata gRPC port |
| `CAPABILITIES_MCP_URL` | empty | capability registry to register with; empty = no registration |
| `MCP_DNS_REBINDING_PROTECTION` | `true` | DNS-rebinding protection of the MCP transport |
| `OTEL_ENABLED_META_MCP` | `false` | OpenTelemetry export |
| `OTEL_EXPORTER_OTLP_ENDPOINT` | `http://localhost:4317` | OTLP endpoint |

## Build and test

```bash
just build meta-mcp
just test-kt meta-mcp
just lint meta-mcp
```

General commands: [build and test](../../how-to/build-and-test.md). Tag lane `meta-mcp/v*`
([release](../../how-to/release.md)).
