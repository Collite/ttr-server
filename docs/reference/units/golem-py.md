# golem-py

The showcase agent: a Python reference implementation of the resolution loop, written with Pydantic AI and
pydantic-graph. The deterministic [resolver](resolver.md) answers what it can; golem-py reads the gaps it left and
decides: climb the escalation ladder, ask one question, answer, or refuse with the lattice attached. It never binds
anything itself: every binding comes from the resolver's `resolve.bind:v1` or `resolve.gate:v1`
(`tests/test_single_binder_fence.py` enforces it). It sits in the
[understanding layer](../../overview/understanding.md#golem-py-the-showcase-agent).

```
start ─┬─(fresh)──> call_core ──> assess_gaps ──> {ladder_loop | ask | emit | refuse}
       └─(resume)──────────────────> assess_gaps        ^         │
                                                        └─────────┘  the loop edge
```

## Interfaces

golem-py has no HTTP or gRPC server. The image `ghcr.io/collite/golem-py` is a CLI that runs one turn and prints the
outcome. It is not part of the umbrella chart; `k8s/certification-job.yaml` is a template for running one turn as a
Kubernetes Job.

It calls the resolver over gRPC (`Resolve`, `Gate`), and, when the LLM lane is on, the query service (`query.v1 Run`),
metadata (`meta.v1`, for the model slice) and an LLM gateway over HTTP (`POST <target>/chat/completions`, one
non-streaming call at temperature 0, model class `smart`).

### CLI

```bash
uv run python src/main.py --question "Show revenue for 2025" --core localhost:7276 --json
```

| Option | Default | Meaning |
|---|---|---|
| `--question` | required | the user's question |
| `--locale` | `cs` | the question's locale |
| `--core` | `GOLEM_CORE_TARGET` | resolver `host:port` |
| `--conversation-id` | `golem-py-cli` | |
| `--profile` | `GOLEM_PROFILE` | budget profile |
| `--subject` | empty | the on-behalf-of caller; the query service applies that caller's row rules |
| `--ladder` | `GOLEM_LADDER_CONFIG`, else the shipped file | a `golem-ladder/v1` file |
| `--json` | off | print the answer's envelope (`sql`, `provenance.lane`, `llm_model`, `sql_sha256`, `row_count`, `rows`, `llm_handled`, `gaps_carried`), or the refusal or ask without its lattice |
| `--verbose` | off | |

The CLI exits 0 on a completed turn and 2 when the configuration is incomplete (it names what is missing, never the
key).

## Behaviour

- **Zero rungs by default.** The shipped `config/golem-ladder.yaml` defines the four rungs (`lookup`, `local`,
  `capable`, `emulated`) and admits none: the agent resolves deterministically, asks at most once about a blocking
  gap, and otherwise refuses honestly. Enabling a rung is a per-estate edit of the policy table.
- **Budgets.** Three budgets bound a turn: LLM invocations, ladder wall clock and clarification rounds (profile
  `CHAT_QUICK` allows 2 LLM invocations: the write and one repair).
- **The LLM lane.** On when `GOLEM_LLM_LANE_ENABLED` is true and a gateway (`GOLEM_LLM_TARGET`) and a query door
  (`GOLEM_QUERY_TARGET`) are configured. At `emit`, a question that composed and carries no blocking gap is answered by
  one LLM call that writes a `SELECT` over the model slice's `er.*` entities. The code checks it (`lane_checks.py`) and
  the query door runs it under the caller's row rules. A door rejection buys one repair; anything else refuses with
  `QUERY_NOT_WRITTEN` or `LANE_UNAVAILABLE`. The envelope records `provenance.lane = "llm"`, the model, the SQL and its
  SHA-256, and `llm_handled` beside the resolver's own `gaps_carried`. With the lane off, `emit` answers structurally.
- **Operator library.** `GOLEM_LEXICON_ARCHIVE_PATHS` names the compiled lexicon archives the operator library is read
  from. Without it, a question naming an operator (`Show …` → `op:show`) refuses `NO_CAPABLE_PLUGIN`.
- **Resume.** pydantic-graph has no persistence: resume is a `ResolutionState` snapshot plus a start step that routes
  on the pin, and the resume token stays the resolver's.

## Configuration

| Variable | Default | Meaning |
|---|---|---|
| `GOLEM_CORE_TARGET` | `localhost:7276` | resolver gRPC target |
| `GOLEM_CORE_TOKEN_MAX_AGE_S` | `3600` | |
| `GOLEM_SNAPSHOT_TTL_S`, `GOLEM_SNAPSHOT_DIR` | `3600`, empty | resume snapshots |
| `GOLEM_PROFILE` | `CHAT_QUICK` | budget profile |
| `GOLEM_LADDER_CONFIG` | the shipped file | ladder file |
| `GOLEM_LLM_LANE_ENABLED` | `true` | the lane switch |
| `GOLEM_LLM_TARGET` | empty | LLM gateway base URL, ending in `/v1` |
| `GOLEM_LLM_API_KEY` | empty | the gateway key, sent as `Authorization: Bearer`; inject it from a Secret |
| `GOLEM_LLM_MODEL_CLASS`, `GOLEM_LLM_MODEL` | `smart`, empty | the gateway tier sent as `model_tags`; a pinned model is sent instead when set |
| `GOLEM_LLM_MODEL_SLICE_ENTITIES` | `40` | the slice's cap; its entity names are the read allow-list |
| `GOLEM_QUERY_TARGET`, `GOLEM_QUERY_WORLD`, `GOLEM_QUERY_TIMEOUT_S` | empty, empty, `30` | the query door and the world lane queries run in |
| `GOLEM_META_TARGET`, `GOLEM_META_PACKAGES`, `GOLEM_META_TIMEOUT_S` | empty, empty, `10` | metadata and the packages the slice is read from |
| `GOLEM_LEXICON_ARCHIVE_PATHS` | empty | lexicon archives, `os.pathsep`-separated, estate first |

Run one turn with the image against an estate (the key comes from your environment, not the command line):

```bash
docker run --rm \
  -e GOLEM_QUERY_TARGET=query:7306 -e GOLEM_QUERY_WORLD=hartland_us \
  -e GOLEM_LLM_TARGET=http://llm-gateway:7280/v1 -e GOLEM_LLM_API_KEY \
  -e GOLEM_META_TARGET=metadata:7261 -e GOLEM_META_PACKAGES=hartland \
  -e GOLEM_LEXICON_ARCHIVE_PATHS=/lexicon/lexicon.tar.zst -v "$PWD/lexicon:/lexicon:ro" \
  ghcr.io/collite/golem-py:<version> \
  --core resolver:7276 --subject <caller> --question "Show revenue for 2025" --json
```

## Build and test

```bash
just test-py services/golem-py     # unit suite, no network
just lint-py golem-py              # ruff
cd services/golem-py && uv run mypy && uv run python scripts/gen_proto.py
```

The pydantic-ai and pydantic-graph versions are pinned exactly; `tests/test_graph_shape.py` shows when a bump changes
edge semantics. In pydantic-graph `.to(a, b)` is a fan-out, not a branch: every fork must be a `g.decision()`, and
`test_no_node_is_a_fork` asserts it. Tag lane `golem-py/v<x.y.z>` (`release-image.yml`). See
[build and test](../../how-to/build-and-test.md) and [release](../../how-to/release.md).
