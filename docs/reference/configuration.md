# Configuration

Every service is configured by environment variables (through the umbrella chart, see
[operate the server](../how-to/operate-the-server.md#configure)). A Kotlin service reads them through its
`src/main/resources/application.conf` (`${?VAR}` overrides a default); a Python service through its own settings.
Each unit page lists its variables under **Configuration**.

## Variables most services share

| Variable | Default | Meaning |
|---|---|---|
| `OTEL_EXPORTER_OTLP_ENDPOINT` | unset | The OpenTelemetry collector the service exports traces to. |
| `OTEL_ENABLED_<SERVICE>` | per service | Switches a service's telemetry on or off (for example `OTEL_ENABLED_QUERY`). |
| `GRPC_REFLECTION_ENABLED` | `false` | gRPC server reflection, for `grpcurl`. Leave off where the port is reachable from outside the cluster. |
| `MCP_DNS_REBINDING_PROTECTION` | `true` | The MCP doors' DNS-rebinding protection on the Streamable HTTP transport. |

## Per unit

| Area | Units |
|---|---|
| Model | [metadata](units/metadata.md#configuration) |
| Query path | [query](units/query.md#configuration) · [translate](units/translate.md#configuration) · [validate](units/validate.md#configuration) · [dispatch](units/dispatch.md#configuration) · [charon](units/charon.md#configuration) |
| Workers | [worker-postgres](units/worker-postgres.md#configuration) · [worker-mssql](units/worker-mssql.md#configuration) · [worker-polars](units/worker-polars.md#configuration) · [worker-docproc](units/worker-docproc.md#configuration) |
| Understanding | [nlp](units/nlp.md#configuration) · [lex-matcher](units/lex-matcher.md#configuration) · [resolver](units/resolver.md#configuration) · [chrono](units/chrono.md#configuration) · [geo](units/geo.md#configuration) · [money](units/money.md#configuration) · [morph-studio](units/morph-studio.md#configuration) |
| MCP doors | [query-mcp](units/query-mcp.md#configuration) · [meta-mcp](units/meta-mcp.md#configuration) · [grounding-mcp](units/grounding-mcp.md#configuration) · [lex-matcher-mcp](units/lex-matcher-mcp.md#configuration) · [nlp-mcp](units/nlp-mcp.md#configuration) |
| Agents and automation | [golem-py](units/golem-py.md#configuration) · [automation](units/automation.md#configuration) · [llm-gateway](units/llm-gateway.md#configuration) |
| Operations | [health](units/health.md#configuration) · [identity](units/identity.md#configuration) |
| Connectors | [n8n-nodes-tatrman](units/n8n-nodes-tatrman.md#configuration) · [openmetadata](units/openmetadata.md#configuration) · [platform-question](units/platform-question.md#configuration) |
| Python libraries | [ttr-nlp](units/ttr-nlp.md#configuration) · [ttr-morph](units/ttr-morph.md#configuration) · [ttr-sqlalchemy](units/ttr-sqlalchemy.md#configuration) |

The Helm value keys that set them: the umbrella chart's
[values contract](https://github.com/Collite/ttr-server/blob/master/helm/tatrman-server/values-contract.md).
