# Automation

The `automation` service is the home of **automation recipes**: a TTR model's description of "find these rows, decide what
happens to each, and write the result back". It reads and writes only through the governed query path. Every run is
recorded in a ledger and leaves a sealed protocol that says what was read, what was decided, what was proposed and what
was applied.

**What it does today.** It serves the bundle of a model repository and says what is approved, answers governed queries,
keeps past runs readable, and holds the engine for [workflow runs](#workflow-runs). Until 0.12.0 a caller took a recipe's
run through open, evaluate and close. Those calls are
[no longer served](../reference/units/automation.md#no-longer-served): the service is to take a run through its steps by
itself, as a workflow. No workflow is served yet, so today no recipe runs.

There is no scheduler inside the service. The route reference and configuration are on the
[unit page](../reference/units/automation.md).

## Where it sits

```mermaid
flowchart LR
    caller["Caller<br/>(process engine, script, client)"]
    idp["IdP (JWKS, token endpoint)"]
    git[("Model repository<br/>(bundles)")]

    subgraph au["automation"]
        api["API<br/>/automation/..."]
        runner["Queries"]
        engine["Workflow engine<br/>(library)"]
        ledger[("Ledger<br/>PostgreSQL + pgmq")]
        staging[("Staging<br/>local · Redis · S3")]
    end

    query["query (door)"]
    metadata["metadata"]

    caller -- "bearer" --> api
    api -- "verify" --> idp
    api --> runner
    runner -- "governed reads (gRPC)" --> query
    api -- "model status (gRPC)" --> metadata
    api -- "releases old outputs" --> staging
    api --> ledger
    api -- "workflow runs" --> engine
    engine --> ledger
    git -- "refresh" --> api
```

- **Bundles.** The service serves one bundle: the compiled automation objects (recipes, programs, deployments,
  grants, identities) of a model repository's branch, read from git by a refresh
  (`POST /automation/refresh` or a poll) and kept in the ledger, from which every replica and every start loads it. Preview branches can be loaded beside it to look at them.
  A bundle of a version the service does not read is passed over and named; a wrong one refuses the whole commit.
- **Deployments** bind a program (a recipe with its parameters and budgets) to a world and say who it runs as: the
  caller, the deployment's author, or a named service identity. Anything other than "as caller" needs a grant in the
  model.
- **Approvals.** A recipe's text and values carry fingerprints. The ledger records which fingerprints are approved, and the
  descriptor lists the served objects whose current ones are not.

## Past runs

The ledger keeps runs permanently and protocols for 400 days by default. The subject that opened a run reads its status,
batch and stored route rows. Its protocol is read by operators only, callers with a role in `ops.roles`. Staged outputs
are released an hour after close, or 24 hours after start.

Run statuses: `open`, `running`, `evaluated`, `waiting`, `closed`, `failed`, `abandoned`. A run that an older
version left open is marked `abandoned` after its budget plus two minutes. A run that an older version left `waiting`
for a decision on a held group becomes `failed`, and its undecided rows are recorded as rejected. A run can also miss its deadline after its rows were
written but before its close committed. When such a run is abandoned, its protocol gets a last `writes` entry with state
`deadline-exceeded` and is sealed. The entry counts the rows by outcome, so the writes stay visible. It is a snapshot at
that moment: the batch stays a preview.
Runs abandoned by an earlier version have no such entry; their rows are in the run's batch.

## Workflow runs

The service runs a **workflow** by itself: the caller asks once (`POST /automation/requests`) under an id of its own and
reads one result. An engine inside the service keeps the order of the steps and the run's deadline; the ledger's journal records each step before it runs and
decides what may be repeated after a crash. Threads of the service's own keep the deadline, so a run is sealed on time also
while every step is waiting for an answer. A write whose answer was lost is never sent twice unless the step says that a
repeat does no harm; the result then says `done_not_confirmed`. The service loads the workflows of its bundle and cannot perform their steps yet, so no run can be asked for. Rules and routes:
[unit page](../reference/units/automation.md#workflow-runs).

## Design rules

- **The door is the only data path.** The service holds no warehouse credentials; every read and write is a governed
  `query` call as the run's identity, scoped to the recipe's declared objects.
- **No process owns a run.** A workflow run is in the database, not in the process that took the request; it goes on in any
  replica.
- **Durable before visible.** Decisions, outputs and protocol entries are committed under a per-run lock before a
  response reports them; identical retries are harmless, changed ones refuse.
- **Evidence, not side effects, in previews.** The batch of a dry run proposes inserts, updates and transitions with their
  authored English "would" text; it called no connector and changed no model row.
