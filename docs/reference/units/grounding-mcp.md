# grounding-mcp

The MCP door of the three grounding services: [chrono](chrono.md) (time), [geo](geo.md) (places) and
[money](money.md) (amounts). Thin wrappers with no grounding logic: each tool's arguments are the camelCase mirror of
the service's proto request, and its `structuredContent` the camelCase mirror of the response
(`org.tatrman.grounding.v1`, through protobuf `JsonFormat`). It sits in the
[understanding layer](../../overview/understanding.md#grounding).

## Interfaces

| Interface | Port | What |
|---|---|---|
| MCP (streamable HTTP) | 7153, path `/mcp` | the four tools below ([MCP tools](../apis.md#mcp-tools)) |

| Tool | Capability id | Service RPC | Arguments | Result |
|---|---|---|---|---|
| `ground_time` | `grounding.time:v1` | chrono `Ground` (kind `DATE_TIME`) | `spanText`, `questionText`, `package`, `context` (`referenceDatetime` required), `clarificationAnswerId` | `GroundResponse`: `status`, `result` (interval, recipe, `sqlPreview`), `options`, `messages` |
| `ground_geo` | `grounding.geo:v1` | geo `Ground` (kind `LOCATION`) | as `ground_time`; no reference date needed | `GroundResponse` |
| `ground_money` | `grounding.money:v1` | money `Ground` (kind `MONEY`) | as `ground_time`; no reference date needed | `GroundResponse` |
| `scan_time` | `grounding.time.scan:v1` | chrono `Scan` | `text` (quoted literals blanked, length kept), `package`, `context` (`referenceDatetime` required, `locale`, `priorQuestions`) | `{spans: [{start, end, text, kind, confidence, trigger}], messages}`; every field printed, so a span at offset 0 has `start: 0` and none is `spans: []` |

`scan_time` finds the time phrases of a question; ground each span with `ground_time`. It stays listed whatever chrono
runs, but calls `Scan` only while chrono's `GetStatus` declares `capabilities["scan"] = "true"` (re-read every
`GROUNDING_STATUS_TTL_SECONDS`). Otherwise, or while `GetStatus` fails, it answers a tool error with
`errorCode: "not_available"` and does not call `Scan`. The chrono in this repo does not declare the capability.

`isError` is set for a bad argument (`INVALID_ARGUMENT`), a failed call to the service (`TRANSPORT_ERROR`), a chrono
without Scan (`not_available`), or any ERROR message from the service; warnings (including `text_too_long` after 128
tokens) are preserved. `AWAITING_CLARIFICATION`, `UNGROUNDABLE` and a scan that finds nothing are ordinary results.
Each tool is wrapped in `safeMcpTool`, so a timeout is a well-formed error result.

With `CAPABILITIES_MCP_URL` set, the manifests in `src/main/resources/manifests/tools` register the capability ids
with a capabilities registry. Image `ghcr.io/collite/grounding-mcp`, umbrella chart key `grounding-mcp`.

## Configuration

| Variable | Default | Meaning |
|---|---|---|
| `MCP_GROUNDING_SERVER_PORT` | `7153` | MCP port |
| `CHRONO_HOST` (or `CHRONO_SERVER`), `CHRONO_GRPC_PORT` (or `CHRONO_SERVER_GRPC_PORT`) | `chrono`, `7220` | chrono gRPC target |
| `GEO_HOST` (or `GEO_SERVER`), `GEO_GRPC_PORT` (or `GEO_SERVER_GRPC_PORT`) | `geo`, `7221` | geo gRPC target |
| `MONEY_HOST` (or `MONEY_SERVER`), `MONEY_GRPC_PORT` (or `MONEY_SERVER_GRPC_PORT`) | `money`, `7222` | money gRPC target |
| `GROUNDING_GRPC_DEADLINE_SECONDS` | `20` | per call |
| `GROUNDING_STATUS_TTL_SECONDS` | `60` | how long chrono's `GetStatus` answer is kept |
| `CAPABILITIES_MCP_URL` | empty | capabilities registry to register the manifests with |
| `SECURITY_ENABLED`, `API_KEYS`, `SECURITY_SERVICE_NAME` | `false`, none, `grounding-mcp` | API-key check on the door |
| `OTEL_ENABLED_GROUNDING_MCP`, `GROUNDING_MCP_OTEL_PROTOCOL` | `false`, none | tracing |

## Build and test

```bash
just build-kt grounding-mcp
just test-kt grounding-mcp     # mocked services; ToolsTest replays a recorded ScanResponse
```

Tag lane `grounding-mcp/v<x.y.z>` (`release-image.yml`). See [build and test](../../how-to/build-and-test.md) and
[release](../../how-to/release.md).
