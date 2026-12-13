# lex-matcher-mcp

The MCP door of [lex-matcher](lex-matcher.md): one tool, `match`, that finds vocabulary matches for a name and an
optional category. A thin wrapper with no matching logic of its own. It sits in the
[understanding layer](../../overview/understanding.md#lex-matcher).

## Interfaces

| Interface | Port | What |
|---|---|---|
| MCP (streamable HTTP) | 7267, path `/mcp` | the `match` tool ([MCP tools](../apis.md#mcp-tools)) |

| Tool | Capability id | Arguments | Result |
|---|---|---|---|
| `match` | `fuzzy.match:v1` | `name` (required), `category` (omit to search every category), `algorithm` (default `tatrman`), `limit` (default 10) | `matches`: candidates with id, category, text and score |

It calls lex-matcher over gRPC `Match` (default) or REST `POST /match`, chosen by `MCP_FUZZY_CLIENT_PROTOCOL`. With
`CAPABILITIES_MCP_URL` set, it registers the tool manifest (`src/main/resources/manifests/tools/match.yaml`) with a
capabilities registry. Image `ghcr.io/collite/lex-matcher-mcp`, umbrella chart key `fuzzy-mcp`.

## Configuration

| Variable | Default | Meaning |
|---|---|---|
| `MCP_FUZZY_SERVER_PORT` | `7267` | MCP port |
| `MCP_FUZZY_CLIENT_PROTOCOL` | `gRPC` | `gRPC` or `REST` |
| `FUZZY_GRPC_HOST` | `localhost` | lex-matcher host |
| `FUZZY_GRPC_PORT` | `7266` | lex-matcher gRPC port |
| `FUZZY_REST_PORT` | `7265` | lex-matcher HTTP port (REST mode) |
| `CAPABILITIES_MCP_URL` | empty | capabilities registry to register the manifest with |
| `SECURITY_ENABLED`, `API_KEYS` | `false`, none | bearer or API-key check on the door |
| `KEYCLOAK_URL`, `KEYCLOAK_REALM`, `FUZZY_MCP_KEYCLOAK_CLIENT_ID`, `FUZZY_MCP_KEYCLOAK_CLIENT_SECRET`, `SECURITY_SERVICE_NAME` | none, `fuzzy-mcp` | identity-provider settings |
| `FUZZY_MCP_OTEL_PROTOCOL` | none | OTLP protocol for tracing |

## Build and test

```bash
just build-kt lex-matcher-mcp
just test-kt lex-matcher-mcp
```

Tag lane `lex-matcher-mcp/v<x.y.z>` (`release-image.yml`). See [build and test](../../how-to/build-and-test.md) and
[release](../../how-to/release.md).
