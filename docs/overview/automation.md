# Automation

The `automation` service runs **automation recipes**: a TTR model's description of "find these rows, decide what
happens to each, and write the result back". It does the reading and writing only through the governed query path,
so a recipe sees exactly what its identity may see and writes exactly what its identity may write. Every run is
recorded in a ledger and leaves a sealed protocol that says what was read, what was decided, what was proposed and
what was applied.

There is no scheduler inside the service. A run starts when a caller opens it: a process engine's timer or task, an
n8n workflow (the [n8n nodes](../reference/units/n8n-nodes-tatrman.md)), a script, or a person through a client. The
route reference and configuration are on the [unit page](../reference/units/automation.md).

## Where it sits

```mermaid
flowchart LR
    caller["Caller<br/>(process engine, n8n, script)"]
    idp["IdP (JWKS, token endpoint)"]
    git[("Model repository<br/>(bundles)")]

    subgraph au["automation"]
        api["Run API<br/>/automation/..."]
        runner["Runner<br/>(DuckDB, Arrow)"]
        engine["Workflow engine<br/>(library)"]
        ledger[("Ledger<br/>PostgreSQL + pgmq")]
        staging[("Staging<br/>local · Redis · S3")]
    end

    query["query (door)"]
    metadata["metadata"]

    caller -- "bearer" --> api
    api -- "verify" --> idp
    api --> runner
    runner -- "governed reads, row writes (gRPC)" --> query
    api -- "model status (gRPC)" --> metadata
    runner --> staging
    api --> ledger
    api -- "workflow runs" --> engine
    engine --> ledger
    git -- "refresh" --> api
```

- **Bundles.** The service serves one bundle: the compiled automation objects (recipes, programs, deployments,
  grants, identities) of a model repository's branch, read from git by a refresh
  (`POST /automation/refresh` or a poll) and kept in the ledger, from which every replica and every start loads it. Preview branches can be loaded beside it for testing.
- **Deployments** bind a program (a recipe with its parameters and budgets) to a world and say who it runs as: the
  caller, the deployment's author, or a named service identity. Anything other than "as caller" needs a grant in the
  model.
- **Approvals.** A recipe's text and values carry fingerprints; a run of an object whose current fingerprints are not
  approved in the ledger refuses (`409 recipe-stale` and similar). A run also pins the fingerprints it opened with; if
  the served bundle has moved on by the time held rows are decided, the decision refuses `409 superseded`.

## How a run flows

```mermaid
sequenceDiagram
    participant C as Caller
    participant A as automation
    participant Q as query (door)
    participant L as Ledger

    C->>A: POST /automation/recipes/{r}/runs (deployment, port, idempotencyKey)
    A->>L: claim the run (OPEN), pin bundle, identity, budgets
    A-->>C: 201 {runId}
    C->>A: POST /automation/runs/{id}/evaluate
    A->>L: RUNNING
    A->>Q: governed reads (scoped to the recipe's declared objects)
    Q-->>A: Arrow rows
    A->>A: combine in DuckDB, decide routes, plan the writes
    A->>L: decision + preview batch (EVALUATED)
    A-->>C: 200 {verdict, guards} or 202 + Location
    C->>A: GET routes / outputs / batch / protocol
    C->>A: POST /automation/runs/{id}/close
    A->>Q: row writes (not for a dry run)
    A->>L: commit, seal the protocol (CLOSED)
    A-->>C: 200 final status
```

1. **Open.** The caller names the recipe, the deployment and the **port**: what the run is about (`{"none": true}`,
   one key, or a list of keys). The service checks identity, grants and approvals, pins everything the run needs
   (bundle, model, identity, budgets, query routes) and claims the run in the ledger. An idempotency key makes a repeated
   open return the same run: `200` for an earlier finished run, `202` while it is still live.
2. **Evaluate.** The runner reads each source through `query` as the run's identity. Before a read runs, `query`
   checks that it touches only the entities the recipe declares; a read outside them refuses. Results are staged as
   immutable Arrow blobs, combined in an embedded DuckDB, and the decision island splits the candidate keys into
   routes. Guards stop the run when the data is incomplete: a security-narrowed view, a read ceiling reached,
   duplicate keys or truncated candidates. The service then plans the writes each route's actions would make and
   stores the decision and the preview batch atomically. Evaluation waits up to the program's sync budget; past it the
   caller polls `GET /automation/runs/{id}`.
3. **Inspect.** Route rows, detail snapshots, output ports (JSON, CSV or Arrow), the ordered batch and the protocol
   are all readable by the subject that opened the run. Status, batch and protocol come from the ledger and stay
   readable after close, failure or a restart.
4. **Close.** A **dry run** seals its preview and writes nothing. Otherwise the batch is applied through the door's
   row writes as the run's identity, with compare-and-set on state transitions and recorded history, then committed
   and sealed. A close never resends a write whose outcome is unknown. Rows that need a person's approval are
   **held**: the run waits (`waiting`) until they are decided.
5. **Afterwards.** A committed batch can be reverted (`POST /automation/runs/{id}/revert`) as a new inverse batch.
   Staging is released an hour after close (or 24 hours after start); the ledger keeps runs permanently and protocols
   for 400 days by default.

Run statuses: `open`, `running`, `evaluated`, `waiting`, `closed`, `failed`, `abandoned`. Every run has a budget: if
it is exceeded the run fails `504 budget`, and a run whose process is lost is marked `abandoned` after its budget plus
two minutes, which frees its idempotency key for a bounded retry. A run can also miss its deadline after its rows were
written but before its close committed. When such a run is abandoned, its protocol gets a last `writes` entry with state
`deadline-exceeded` and is sealed. The entry counts the rows by outcome, so the writes stay visible. It is a snapshot at
that moment: the batch stays a preview and cannot be reverted, and the program's next window reads the same range again.
Runs abandoned by an earlier version have no such entry; their rows are in the run's batch.

## Workflow runs

Beside recipe runs, which a caller takes through open, evaluate and close, the service can run a **workflow** by itself:
the caller asks once (`POST /automation/requests`) under an id of its own and reads one result. An engine inside the
service keeps the order of the steps and the run's deadline; the ledger's journal records each step before it runs and
decides what may be repeated after a crash. Threads of the service's own keep the deadline, so a run is sealed on time also
while every step is waiting for an answer. A write whose answer was lost is never sent twice unless the step says that a
repeat does no harm; the result then says `done_not_confirmed`. No workflow is served yet. Rules and routes:
[unit page](../reference/units/automation.md#workflow-runs).

## Working with a process engine

The service has three seams for a process engine (and other orchestrators):

- **Perform and outcome.** `POST /automation/runs/{id}/actions/{a}/perform` applies one action's rows ahead of close;
  the engine's own task delivers notifications and reports per-key results through `…/outcome`. `GET …/digest`
  renders a run's `notify` entries for the engine's send task; the service renders, it never sends.
- **Answer runs.** When a person answers a held decision in the engine, the engine opens a run with an `engine` block
  (`instanceId`, `taskId`, `answeredBy`). The service verifies the answer against the engine's task history, commits
  the held rows of that key in the waiting run and closes, all at open. Repeating the answer replays the recorded
  decision.
- **Typed perform.** `POST /automation/deployments/{d}/actions/{a}/perform` applies one action to one key without a
  recipe run, for example an engine's timeout path. With an `expiry` block it applies a verified approval expiry.

The recommended engine loop: open with an idempotency key, evaluate, follow `Location` every 15 to 30 seconds while
the run is running, consume the verdict, and stop on a guard, identity or policy refusal. A lost response is retried
with the same key; a new key is never used to bypass a slow evaluation.

## Design rules

- **The door is the only data path.** The service holds no warehouse credentials; every read and write is a governed
  `query` call as the run's identity, scoped to the recipe's declared objects.
- **One process owns a run.** Execution contexts (pinned bundle, credentials, executor) are never reconstructed from
  today's bundle. While several replicas serve, a run that its caller drives is refused, and so is a decision on
  a waiting one; workflow runs go on in any replica.
- **Durable before visible.** Decisions, outputs and protocol entries are committed under a per-run lock before a
  response reports them; identical retries are harmless, changed ones refuse.
- **Evidence, not side effects, in previews.** A preview proposes inserts, updates and transitions with their
  authored English "would" text; it calls no connector and changes no model row.
