# nlp-mcp

The MCP door of the [nlp](nlp.md) service: one tool, `analyze`, that runs the NLP analysis on a text. A thin wrapper
over nlp's gRPC `Analyze`. It sits in the [understanding layer](../../overview/understanding.md#nlp).

## Interfaces

| Interface | Port | What |
|---|---|---|
| MCP (streamable HTTP) | 7272, path `/mcp` | the `analyze` tool ([MCP tools](../apis.md#mcp-tools)) |

| Tool | Capability id | Arguments | Result |
|---|---|---|---|
| `analyze` | `nlp.analyze:v1` | `text` and `ops` (required; `TOKENIZE`, `SENTENCE_SPLIT`, `LEMMATIZE`, `POS_TAG`, `DEP_PARSE`, `NER`, `DETECT_LANGUAGE`), `language` (empty detects it), `mode` (`NORMAL` or `COMPARE`), `engineHints` (engine per operation) | the analysis: tokens, sentences, entities, engines used |

With `CAPABILITIES_MCP_URL` set, it registers the tool manifest (`src/main/resources/manifests/tools/analyze.yaml`)
with a capabilities registry. Image `ghcr.io/collite/nlp-mcp`, umbrella chart key `nlp-mcp`.

## Configuration

| Variable | Default | Meaning |
|---|---|---|
| `MCP_NLP_SERVER_PORT` | `7272` | MCP port |
| `NLP_GRPC_HOST` | `localhost` | nlp host |
| `NLP_GRPC_PORT` | `7271` | nlp gRPC port |
| `NLP_GRPC_TIMEOUT` | `30000` | call timeout in milliseconds |
| `CAPABILITIES_MCP_URL` | empty | capabilities registry to register the manifest with |
| `NLP_MCP_OTEL_PROTOCOL` | none | OTLP protocol for tracing |

## Build and test

```bash
just build-kt nlp-mcp
just test-kt nlp-mcp
```

Tag lane `nlp-mcp/v<x.y.z>` (`release-image.yml`). See [build and test](../../how-to/build-and-test.md) and
[release](../../how-to/release.md).
