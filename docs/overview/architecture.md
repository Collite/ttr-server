# Architecture

Tatrman Server is a set of small services, each with one job, that together answer an entity-level question with typed
rows and provenance. Most services are Kotlin (Ktor, gRPC); the language-heavy ones are Python. Every service ships as
an image `ghcr.io/collite/<name>` and installs through one umbrella Helm chart, `helm/tatrman-server`.

## The units and how they fit

```mermaid
flowchart LR
    agent["Agent or MCP client"]
    bi["BI tool (Flight SQL)"]

    subgraph doors["MCP doors"]
        qmcp["query-mcp"]
        mmcp["meta-mcp"]
        gmcp["grounding-mcp"]
        fmcp["lex-matcher-mcp"]
        nmcp["nlp-mcp"]
    end

    subgraph understanding["Understanding"]
        resolver["resolver"]
        nlp["nlp"]
        lex["lex-matcher"]
        ground["chrono · geo · money"]
    end

    subgraph path["Governed query path"]
        query["query"]
        translate["translate"]
        validate["validate"]
        dispatch["dispatch"]
        workers["worker-postgres · worker-mssql · worker-polars"]
    end

    metadata[("metadata")]
    db[("warehouse")]

    agent --> doors
    bi --> query
    qmcp --> query
    mmcp --> metadata
    gmcp --> ground
    fmcp --> lex
    nmcp --> nlp
    resolver --> nlp
    resolver --> lex
    resolver --> ground
    query --> translate --> validate --> dispatch --> workers --> db
    translate --> metadata
    validate --> metadata
    lex --> metadata
    ground --> metadata
```

| Area | Units | What it does |
|---|---|---|
| Model | `metadata` | Loads the TTR model and serves it: entities, relations, physical bindings, vocabularies, saved queries, row rules. Every other service reads the model from here. |
| Governed query path | `query`, `translate`, `validate`, `dispatch`, the workers, `charon` | `query` is the door. It chains `translate` (entity-level query to a physical plan), `validate` (row-level security and row caps written into the plan), `dispatch` (route the plan to a worker) and a worker (run it on an engine), and streams Arrow results back. `charon` moves data between engines. See [the query path](query-path.md). |
| Understanding | `nlp`, `lex-matcher`, `resolver`, `chrono`, `geo`, `money`, `morph-studio` | Turn a user's words into model terms: NLP analysis, vocabulary matching, deterministic resolution and grounding of time, places and money. See [understanding](understanding.md). |
| MCP doors | `query-mcp`, `meta-mcp`, `grounding-mcp`, `lex-matcher-mcp`, `nlp-mcp`; the resolver also serves MCP tools | The tool contract an MCP agent calls, with per-user identity passed through. See [MCP tools](../reference/apis.md#mcp-tools). |
| Agents and automation | `golem-py`, `automation`, `llm-gateway` | `golem-py` is the showcase agent; `automation` serves a model's automation recipes, answers governed queries and keeps the ledger of past runs; it runs no recipe yet ([automation](automation.md)); `llm-gateway` is the one door to LLM providers ([LLM gateway](llm-gateway.md)). |
| Operations | `health`, `identity` | `health` is the read-only status page and health rollup; `identity` is an optional user and role directory and OPA bundle server that `validate` can ask to expand a caller's roles. |
| Connectors | `n8n-nodes-tatrman`, `openmetadata`, `platform-question` | Integrations with n8n, OpenMetadata and process engines. |
| Libraries | `shared/libs/kotlin/*`, `shared/libs/python/*`, `shared/proto`, `shared/proto-llm` | Shared bootstrap, clients, the wire contracts and the Python NLP, morphology and SQLAlchemy packages. See [libraries](../reference/libraries.md). |

The generated [unit table](../catalog/units.md) lists every unit with the APIs it provides and consumes and its
dependencies, read from the code.

## Design rules

- **Deterministic from intent to data.** No LLM sits on the query path. The resolver uses none either; a miss is
  reported to the caller, whose agent may ask its LLM.
- **Security is in the plan.** `validate` rewrites the physical plan: row rules become filters, column rules deny or
  mask, the row cap becomes a limit. There is no flag that skips it; the one bypass needs a configured admin role.
- **Contracts first.** Services talk gRPC over the `*.v1` protos in `shared/proto`. A wire change is additive only and
  guarded by a baseline ([change a wire contract](../how-to/change-a-wire-contract.md)).
- **Read-only operations.** Operators configure through Helm values and environment variables; the open tier has no
  admin application ([operate the server](../how-to/operate-the-server.md)).

## Place in the Tatrman ecosystem

- [ttr-core](https://github.com/Collite/ttr-core) (open) holds the TTR language family, the translator and the editor
  tooling. This repository consumes its published `org.tatrman:ttr-*` libraries (parser, metadata, translator,
  snapshot, lexicon, plan proto) from GitHub Packages; it does not need a checkout of it.
- [ttr-demo](https://github.com/Collite/ttr-demo) (open) holds the Hartland demo world: the model and data the
  examples in these docs use.
- Kantheon (the personas), the Tatrman Studio and the commercial Server modules are closed source. They consume this
  repository's images, libraries and protos; nothing here depends on them.
- Deployment of a concrete estate lives outside this repository; here is the chart and its
  [values contract](https://github.com/Collite/ttr-server/blob/master/helm/tatrman-server/values-contract.md).
