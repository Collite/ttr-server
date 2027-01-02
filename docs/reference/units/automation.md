# automation

The automation service serves a model repository's automation objects (recipes, programs, deployments) and their
approvals, runs governed reads for callers, and holds the engine for [workflow runs](#workflow-runs). Every run is kept in
a ledger (PostgreSQL) with a sealed protocol, and past runs stay readable. What it is:
[automation overview](../../overview/automation.md).

**Since 0.12.0 a caller no longer drives a run.** The calls that opened, evaluated, inspected and closed a recipe run are
[no longer served](#no-longer-served).

## Interfaces

| | |
|---|---|
| HTTP | port `7131` (`AUTOMATION_SERVER_PORT`): the API under `/automation/...`, probes `/health`, `/ready` |
| gRPC (consumed) | `query` (door: compile and run governed reads, row writes) and `metadata` (model status). See [gRPC services](../apis.md#grpc-services). |
| HTTP (consumed) | the IdP's JWKS and token endpoint; optionally a process engine's REST API (which process definitions are deployed), an agent front for the `golem` lane of `POST /automation/query`, and a change-preview authority for preview branches |
| Storage | its own PostgreSQL database (schemas `automation` and, for the workflow engine, `engine`; pgmq queues); a staging store for the outputs of runs (`local`, `redis` or `seaweed`) |
| Image | `ghcr.io/collite/automation` |
| Helm value key | `automation` (opt-in: off by default in the umbrella chart) |

The chart runs one replica with the `Recreate` strategy by default. More replicas need a staging store they share
(`staging.kind` `redis` or `seaweed`); the chart does not render otherwise. With `Recreate` the service is away for a short time
at every update. A workflow run goes on in any replica.

**Stay on `Recreate`, with several replicas too.** The chart accepts `RollingUpdate` with a shared staging store, but this version does
not support it: the old and the new version then run side by side. A migration can wait behind a workflow step that is in flight
on the old one, and a write that was done can read `done_not_confirmed`. The changelog will say when a rolling update is supported.

The service learns the count from the chart's `replicaCount` (`AUTOMATION_REPLICAS`), so a change of it replaces the pods.
`kubectl scale` and an autoscaler change the count without telling the service; do not use them. The clocks of the machines
must agree: a replica whose clock is about 20 seconds ahead can take over steps that are still running, and their writes
are then reported as not confirmed.

### Identity

Every route except `/health`, `/ready` and `/automation/health` needs a bearer that verifies: RS256 against the
realm's JWKS, the configured issuer, not expired, and the audience when `AUTOMATION_AUTH_AUDIENCE` is set (without it,
a token the realm issued to any client verifies; the service logs a warning at start). Anything else is
`401 unauthenticated`.

**Whose token it is.** A token is a client's own when it carries the client's id (`client_id`, also written `clientId`) and the user
name of that client's service account: exactly `service-account-<client id>`, with A to Z in lower case, as Keycloak writes it. Every
other token is a person's, by the whole user name. Refused with `401 unauthenticated` and the `detail.reason` `unclear_holder` are
a user name of the service account's form without the matching client id, a token without a user name, and one with two client ids
that differ. So the token of each client must carry its `client_id` and its user name, that of a named identity too.

**Whose role is asked.** A route that is not for everybody asks one role: those of `ops.roles`, `ops.pauseRoles`, `ops.checkRoles`,
`ops.reviewRoles`, `ops.approveRoles`, `auth.refreshRoles` or `previews.refreshRoles`. When a client asks for a person, with that person's own token in
`X-Ttr-On-Behalf-Of`, **the person's roles count and the client's own do not**; what they do has the person's name. Without the header the roles are those of the
token that the call came with, a client's or a person's. The header is refused as it is for a request, before any role is looked at:
`403 impersonation_not_allowed` when the client's `may_impersonate` is not `true`, `403 client_unknown` when no world declares the
client, `403 user_not_allowed` when the token is a service's, `401 unauthenticated` when it does not verify, and
`503 bundle_not_loaded` while nothing is served. The client's `user_roles` are not asked here. A service that
`ops.readerSubjects` names reads the ops artefacts as itself, with the header too. An approval that a client seeds on a development
service (`POST /automation/dev/approvals`) for a person is the person's, and needs the role of that person.

A deployment runs **as caller** (the door sees the caller's own token), **as author** (the deployer, mapped from the
bundle's commit author through `AUTOMATION_AUTHOR_MAP`) or **as a named identity** (`def identity` in the world,
running on its client credentials `TTR_CONN_<NAME>` = `<client id>:<client secret>`). Running as someone else needs a
`def grant`; the deployer may always run their own deployment as author. An author whose name a `def identity` has as its principal is
that service, every other a person, and the caller must be the same of the two. Run reads (status, batch, route rows)
are owned by the verified subject that opened the run; another subject gets `403 identity`. A run's protocol is for operators
only: whoever opened the run does not read it either.

## HTTP routes

Read from `services/automation/src/main/kotlin/org/tatrman/automation/api/*Routes.kt`. All paths except the probes
require the bearer. `{id}` is a run UUID.

**Probes and descriptor**

| Method | Path | Purpose |
|---|---|---|
| GET | `/health` | Liveness: `{"status":"UP"}`. `503 DOWN` when the workflow engine can take up no job any more, which only a restart of the service repairs ([when memory runs out](#when-memory-runs-out)); not while the service starts or stops. |
| GET | `/ready` | `UP` when the ledger database answers, else `503 DOWN`; `503 DOWN` too from the moment at which [the replica stops](#a-replica-that-stops). |
| GET | `/automation/health` | Report: `status` (`UP`, `DEGRADED` when the last bundle refresh failed, `DOWN`/503 when the ledger is unreadable), the served bundle, abandoned-run count, `refreshFailed`, `paused` (by either switch; without the ledger, by the installation's own). |
| GET | `/automation/` | The descriptor: served bundle, recipes, programs, deployments and what the caller may run; `workflows` has what must be approved for [each deployment of a workflow](#what-must-be-approved), and `pieces` whether each piece [is approved](#an-approval). `previews` has the caller's own [previews](#a-trial-on-a-preview), and `"previewsIncomplete": true` stands beside it only when the preview authority gave no answer about one of them in time: ask again. `?bundle=<id>` describes a loaded preview bundle. |
| GET | `/automation/deployments/{d}` | One served deployment: run-as, registry cell, unapproved objects, coverage, staleness. |
| POST | `/automation/refresh` | Reload the served bundle from git, for every replica: `{bundle, commit, changed, warnings}`. A commit with a bundle that is wrong is `422 bundle-invalid`, and `diagnostics` names every finding ([what is loaded](#what-is-loaded)). `409 refresh-in-progress` while another refresh runs, or when one on another replica was quicker. `?branch=<name>` loads an authorized preview. The served bundle needs a role in `AUTOMATION_AUTH_REFRESH_ROLES`, a preview one in `AUTOMATION_PREVIEWS_REFRESH_ROLES`, else `403 refresh-forbidden` ([who refreshes what](#who-refreshes-what)). An authorized new preview at capacity receives `429 previews-full`. |

**Past runs** (reads only; nothing here starts or changes a run)

| Method | Path | Purpose |
|---|---|---|
| GET | `/automation/runs/{id}/routes/{route}` | Rows of one route of a closed run, from its stored history: the key columns, the columns an action's wiring names, and `verdict_reason`; `detail` is empty. `offset` (≥ 0) and `limit` (1 to `displayRows`); `rowCount` and `truncated` count the whole route. A run captured before this shape reads back with only the key and `verdict_reason`. `409 run-closed` when the run keeps no rows of the route. |
| GET | `/automation/runs/{id}` | Durable status from the ledger: status, verdict, guards, pinned recipe/program/deployment, batch summary, actions, error. `Retry-After: 15` while open or running. |
| GET | `/automation/runs/{id}/protocol` | The protocol document (`protocol/v1`, nine sections) of a past run, whoever opened it, or of a query or an import, for a caller with a role in `ops.roles`. A workflow run, and the run of a [direct call](#a-direct-call), is answered with [`protocol/v2`](#the-protocol-of-a-workflow-run) and its seven sections. Everybody else gets one `403 identity`, whether they opened the run, another subject did or it does not exist, and also with a subject in `ops.readerSubjects`. The default and `?render=raw` return `410 protocol-expired` once a terminal run's stored end reaches the configured age limit. `?render=pt` answers `501 protocol-renderer-unavailable`. The last `writes` entry is the run's final count: `rows`, `applied`, `failed`, `skipped`, `unknown`, `staleState`, `settled`, `reconciled`, `history` and the same per entity, plus `held` and `groups` when rows wait for a decision. `state` is `committed`, `held`, or `deadline-exceeded` for a run abandoned after it had sent rows. That last state also counts `unsent` rows, and its `unknown` history includes requests that were never answered. |
| GET | `/automation/runs/{id}/batch` | The run's ordered apply batch (`mode: "preview"` rows). `409 batch-not-ready` before evaluation completes. |

**Workflow runs**

| Method | Path | Purpose |
|---|---|---|
| POST | `/automation/requests` | Ask for one run of a workflow, or of [a single recipe](#a-single-recipe): `{workflow, key, requestId, callback?, origin?, deployment?, dryRun?, slot?, bundleId?}`, with `recipe` in place of `workflow` for a recipe. With the `slot` of a preview it is [a trial](#a-trial-on-a-preview). `202 {runId, status: "running"}` with a `Location`, also for a repeated request while the run is live; `200` with the result once it is sealed. A run that ends at once is answered `202` too: the next read has its result. |
| GET | `/automation/requests/{runId}` | The same envelope while the run is live, its result (`result/v1`) once it is sealed. |
| GET | `/automation/requests?requestId=<id>` | The same, for this client's run with that id, when you may read it. It starts nothing. `400` when the query does not name exactly one id. |
| GET | `/automation/requests/{runId}/case` | A dry run as a golden case: what was asked, what every read answered, and what came of it. See [A run as a golden case](#a-run-as-a-golden-case). |
| POST | `/automation/requests/{runId}/cancel` | Ask for the run's end: `{runId, status: "running", cancelled: true}`, or the result when the run has ended. See [The cancel](#the-cancel). |
| POST | `/automation/requests/cancel?requestId=<id>` | The same, for this client's run with that id, when you may cancel it. |
| GET | `/automation/runs/{runId}/steps/{path}/why?key=<the candidate's key as JSON>` | Why a `decide` gave a candidate the route it has, and no other: see [Why not](#why-not). For a caller with a role in `ops.roles`, and for the person of [a trial](#a-trial-on-a-preview) with their token in `X-Ttr-On-Behalf-Of`; everybody else gets the protocol's `403 identity`, also for a run that does not exist. |

**What the Studio draws** (read only)

| Method | Path | Purpose |
|---|---|---|
| GET | `/automation/workflows/{name}/graph?slot=<slot>` | The steps of a workflow and what leads from one to another. `runId=<id>` in the place of `slot` takes the bundle of that run. See [A workflow's graph](#a-workflows-graph). |
| GET | `/automation/rule-sets/{name}/table?slot=<slot>` | What a rule set decides by: its inputs, columns, rows and routes. `runId=<id>` in the place of `slot` takes the bundle of that run. See [The table of a rule set](#the-table-of-a-rule-set). |
| GET | `/automation/instances` | The runs, the newest first, each with the step it is in. See [The instances](#the-instances). |
| GET | `/automation/instances/{runId}` | One of them with all its steps. |

**Direct calls**

| Method | Path | Purpose |
|---|---|---|
| POST | `/automation/operations/{operation}/call` | Perform one operation of the model that writes, outside any workflow: `{args, requestId}`. See [A direct call](#a-direct-call). |
| POST | `/automation/raw/procedure` | Call a procedure that no model names: `{world, connection, procedure, args, outs?, code?, returns?, onError?, idempotency?, requestId}`. Not there with `raw.enabled = false`. |

A run is its client's: to any other client it is `404 request_unknown`, like an id that nobody has used. The run of a direct call is
[its caller's alone](#a-direct-call), and [a trial](#a-trial-on-a-preview) is its person's alone.

A run starts when every step of its workflow is of a kind this version carries out: `let`, `if` and `switch`, a `call` whose operation is of the kind `query` or `llm` or a `procedure` that writes, a `decide` with a rule set, and the ends `return` and `fail`. Any other workflow is answered `501 workflow_not_supported`. See [Who may ask for a run](#who-may-ask-for-a-run), [Values between steps](#values-between-steps), [Calls](#calls) and [Decisions](#decisions).

**Queries and lists**

| Method | Path | Purpose |
|---|---|---|
| POST | `/automation/query` | Run one governed read: exactly one lane of `query` (a `def query`, by name or qname), `statement` (SQL over ER entities, `{name}` parameters) or `golem` (a question to an agent front). `200` answered or replayed, `202` while the key's run is live. A failure of the read is told by its [code and sentence](#what-a-failed-query-says). |
| GET | `/automation/queries` | The served bundle's `def query` objects and their parameters. |
| GET | `/automation/runs` | The caller's runs, newest first. `status` (default `closed`; `any` for all), `kind` (`recipe`, `query`, `perform`, `answer`, `import`), `deployment`, `since` (ISO-8601), `limit` (default 100), `cursor`. |
| GET | `/automation/templates/{target}` | Engine templates for `camunda-7`, `camunda-8` or `n8n`. Not served yet: answers a `templates` error naming the reason. |
| POST | `/automation/runs/import` | Import offline (ungoverned) run evidence from a service subject allowed by `ops.importDeployments`. JSON body up to 1 MiB, at most 64 runs. Since 0.12.0 it refuses every run: an import names a program, and a model can no longer declare one. |

### What a failed query says

When the read of a `query` or a `statement` fails, the `message` of the error is the code and the service's own sentence for it,
from the same [table](#workflow-runs) as for a run: `parse_failed: the statement could not be read as SQL`.
`detail.code` has the code alone, or `step-broken` when what came is no plain word. The text that came with it can name a host or a
schema, so it is only in the service's log, on a line with the run's id. What the service itself says of the request, of a
parameter or of a variable, is answered whole.

When a `statement` is refused (`400 statement`) and the refusal says where, `detail.line` is the line of the mistake, counted from 1.
It is left out where the line could be a wrong one, because the statement is rewritten before it is read: when `TOP` and its number
stand on two lines, when it has a `TOP` and a second `TOP`, a `LIMIT` or a `FETCH`, when it has a table hint (`WITH (...)`), and when
the name in a `{name}` holds a line end. For a named `query` there is no line, since its text is the model's.

A request that has to name a `storage` and does not is told so, but not which storages there are. A storage that is not set up is
answered with `storage-unmapped`.

**A `TOP` can be lost.** When the text of a `statement` or of a named `query` ends with a `--` comment, the `TOP` of its outermost
query has no effect: the answer has rows up to the request's `limit`, and no message says so
([ttr-core#490](https://github.com/Collite/ttr-core/issues/490)). Leave the comment out, or write it as `/* … */`.

### Ad hoc attempt observations

Each started Query execution emits one internal `automation.run` span and one outcome log.
Requests refused before admission, active-handle responses and sealed replays produce no attempt observation.

| Field | Values |
|---|---|
| `step.kind` | `query` |
| `step.lane` | `query`, `statement`, `golem` |
| `step.attempt` | `claimed` |
| `step.outcome` | `succeeded`, `clarify`, `refused`, `failed`, `unknown`, `cancelled` |

The outcome follows the execution result. A Golem clarification or refusal can return HTTP 200.
Refused, failed and unknown outcomes set span status to Error with an empty description.
The log adds the server-issued `runId`. Both signals omit authored names, identities, request and response data,
exception details and inherited diagnostic context.

**Ops artefacts**

| Method | Path | Purpose |
|---|---|---|
| GET | `/automation/ops/package.ttrm` | The TTR-M package `automation.ops`. With `Accept: application/x-tar+gzip` its three files as a tarball: the entities, the service's views with [the operator's lists](#the-operators-lists), and the bindings. Otherwise the entities alone. ETag and `If-None-Match`. |
| GET | `/automation/ops/policies.conf` | The ops policies with the configured `ops.roles` and `ops.onlyByName` substituted: for each of the eight entities of the package, and for every table in the schemas `automation`, `engine` and `pgmq`. A rule on an entity does not cover its table. A caller without a role in `ops.roles` is refused with `access_denied`. |

Both need [a role](#identity) in `ops.roles`, or a service token whose subject is in `ops.readerSubjects`.

The rules go by these names in the model, whatever the connection. A model that names the service's schemas otherwise, or
has a view over their tables, needs a rule of its own. A schema of the estate's own that is called `engine` is covered too.

**What a later version adds to the package,** an entity or a stored query, is refused to every caller outside the ops roles, also as
long as you have not loaded the new policies: it reads views of the schema `automation`, and the rule on that schema closes them.
The policies of 0.13.0 and earlier have no such rule.

**The entities without a binding** (`obligation`, `state_history`, `approvals`, the verdicts) have no schema in the model. Under
a rule on a schema `validate` therefore refuses them, with `relation_undecided`, to every caller outside the ops roles, a
workflow's own identity included, and so it does with a table that has the name of one of the service's own. An estate opens them
in one of two ways: it binds the entities in its model, or it sets `ops.onlyByName = true`, which puts the word
[`only-by-name`](validate.md#a-schema-in-which-no-connection-opens) into the rules on the three schemas.

- **What must be true before you set it:** no connection of the estate opens in `automation`, `engine` or `pgmq`, by its
  `default-schema` or by the `search_path` of its login, and no other schema of the model is bound to one of them.
- **[The operator's lists](#the-operators-lists) beside this word:** an estate can have both where its own model has the package's
  files and binds their schema ([`db-schema`](translate.md)); then no connection has to open in it.
- **It works on the route alone.** An estate that writes its rules itself, in `policies.fragment` of the chart or in `validate`'s
  own values, writes the word itself.
- **Either way opens the view `approvals` too,** to every caller without a rule against it.

In the schema that `AUTOMATION_PG_SCHEMAS` names for a world, the service makes a view `approvals` onto its own table. It
shows who approved what, and their notes. Several rows of one object can be `approved` at once, each for its own fingerprint; one
that was taken back is `withdrawn`, and `superseded` stands only in rows of earlier versions. The view is read-only in the database, whichever user reads it. The ops
policies do not cover the view, because the workflows read it under their own identity. An estate that wants it closed to
others names it in a rule of its own, with that identity and the ops roles exempt: `exact` with `db..approvals`, for the
model gives it no schema.

<a id="the-operators-lists"></a>
**The operator's lists.** The package has the entities `run`, `step`, `effect` (a write), `decision`, `review_item`, `callback`,
`admission_refusal` and `deployment`. Each is bound to a read-only view of the ledger, but `deployment` is not: the service has no
table of the deployments. And it has twelve stored queries, `db.automation.<name>`:

| Query | What it lists |
|---|---|
| `writes_not_confirmed` | the writes that may or may not have happened, with the reason |
| `runs_failed`, `runs_partial` | the runs that failed, and those that ended with a part of their work undone; with the step and the kind of the failure |
| `approvals_needed` | the writes that wait for a person's approval, with the operation and the run's key. The values are in the run's protocol, until [it is deleted](#when-a-protocol-is-deleted) |
| `callbacks_undelivered` | the results that their client did not take, the newest 1,000 |
| `runs_unsealed_old` | the runs past their deadline without an end, at most 1,000: there should be none |
| `runs_by_origin` | the runs of one `origin` |
| `runs_by_key` | the runs of one workflow that have a value in one field of their key |
| `counts_by_route_and_effect` | how many decisions by route, refused candidates by reason, writes by effect, runs by end and failures by kind; `counted` says which |
| `admission_refused` | the requests that were refused before there was a run |
| `review_open`, `review_done` | the decisions that [wait for a person](#the-review-of-decisions), and those that have their verdict |

- **The period.** They take `since` and `until`, which is not included. The two lists of writes go by the time at which the write began,
  `admission_refused` by that of the refusal, `review_open` by the draw, `review_done` by the verdict, and the others by the start of the
  run, all counts too. `callbacks_undelivered` takes
  nothing, `runs_unsealed_old` the time to compare with, as `now`.
- **The run of a trial on a preview is in none of them, nor is that of a [golden case](#a-check-of-golden-cases).** A dry run is in the lists,
  where `dry_run` says so, and not in the counts. A query of your own finds the trials by `slot`; no view has the run of a golden case.
- **Not offered:** a step's output and the text of its error, a run's result, the values of a decision, and what follows a `?` in an
  address. **The key of a run, of a refusal and of a decision is,** and it can be a person's or an order's. So is
  `because`, a sentence of the rule set that can have values in it. Load the policies with the package.
- **`review_item` has no item whose time is over,** and not the note of a verdict; the item's name for who gave it is there, as `reviewer`.
- **The names of the eight entities are taken.** The policies close an entity of the estate's own too that has one of them, such as
  `decision` or `step`. And of two entities with one name `metadata` reports an error when their sources have the same `priority`,
  and else serves the one of the higher without a word. Give yours another name first.
- **Decisions from before this version** are in no list where `verdicts.sink` was `door`: the ledger had no row for them.
- **The update builds four indexes** on the ledger's tables of runs and effects, and no run is written meanwhile. On a laptop, for
  500,000 runs and 2 million effects, the migration took 0.6 seconds.
- **How an estate gets them.** `metadata` loads the package from its address, as [a source of the type `http`](metadata.md#declared-sources),
  and `query` has a connection to the service's database, named in [`QUERY_WORLDS`](query.md). For its login `USAGE` on the schema
  `automation` and `SELECT` on the views `ops_*` are enough. A source of this type binds no schema, so on PostgreSQL the views are written
  by their names alone, and the connection has to open in `automation` (`default-schema`). An estate with `ops.onlyByName = true` may
  not have such a connection: it puts the three files into its own model, binds the schema there with `db-schema = "automation"`, and
  takes the files again with each update of the service.
- **When the package is loaded already, from an earlier version, update in this order.** `metadata` loads it again by itself, every 300
  seconds unless you change it, and the policies of the earlier version do not name the new entities.
  1. Take the package's source out of `metadata`.
  2. Remove a binding of your own for `run`, and rename an entity of your own that has one of the eight names.
  3. Update `automation`.
  4. Load the offered policies.
  5. Give the connection's login `SELECT` on the views `ops_*`.
  6. Put the source in again.

  An estate that has the three files in its own model does 2 to 5 and then takes the new files.

**The pause**

| Method | Path | Purpose |
|---|---|---|
| GET | `/automation/pause` | Whether the service is paused: `{"paused", "reason", "by", "since", "static"}`. |
| PUT | `/automation/pause` | `{"paused": true, "reason": "…"}` pauses every replica, `{"paused": false}` ends it. The same answer. `reason` may be missing and has at most 500 characters. |

Both need [a role](#identity) in `ops.pauseRoles`, else `403 identity`; it is empty by default, and then nobody may. See [The pause](#the-pause).

**Checks of golden cases**

| Method | Path | Purpose |
|---|---|---|
| POST | `/automation/checks` | `{"slot": "main", "pieces": ["recipe:still_blocked"]}` starts [a check](#a-check-of-golden-cases): `202 {"checkId"}`. `pieces` can be left out, and then `measure` can name LLM calls to be measured beside what has changed. For a caller with a role in `ops.checkRoles`, else `403 identity`; it is empty by default, and then nobody may. |
| GET | `/automation/checks/{checkId}` | What the check has come to. For a role in `ops.checkRoles` or `ops.approveRoles`, and for the person of a preview the checks of that preview; for everybody else `404 check_unknown`. |

See [A check of golden cases](#a-check-of-golden-cases).

**Approvals**

| Method | Path | Purpose |
|---|---|---|
| POST | `/automation/approvals` | Approve one piece as a slot serves it: `{slot, objectKind, object, kind, fingerprint, note?}`. `201` with the record, `200` with the same record when this fingerprint is approved already. |
| POST | `/automation/approvals/{id}/withdraw` | Take an approval back: `{"note": "…"}`, which says why. Answers the record, also when it was withdrawn before. |
| GET | `/automation/approvals` | The approvals, the newest first, the withdrawn ones too: `{"approvals": […], "next"}`. `slot`, `object`, `kind`, `fingerprint`, `limit`, `cursor`. |
| GET | `/automation/approvals/needed?slot=<slot>` | What the slot serves without an approval, what the last check says of it, and whether an approval of it was withdrawn. Without `slot` it is `main`. |

The two writes need [a role](#identity) in `ops.approveRoles`, else `403 identity`; it is empty by default, and then nobody may. See
[An approval](#an-approval).

**The review of decisions**

| Method | Path | Purpose |
|---|---|---|
| GET | `/automation/reviews` | The decisions that were drawn for a person: `{"items": […], "next"}`. `state` is `open`, also without it, or `done`; `workflow`, `route`, `limit`, `cursor`. |
| POST | `/automation/reviews/{itemId}` | The person's verdict: `{"verdict": "confirmed" \| "wrong", "note": "…"}`. `note` may be missing and has at most 500 characters. Answers the item. |

Both need [a role](#identity) in `ops.reviewRoles`, else `403 identity`; it is empty by default, and then nobody may. See
[The review of decisions](#the-review-of-decisions).

**Development only** (mounted when `AUTOMATION_DEV_ROUTES=true`, otherwise 404; each needs the world's ops role)

| Method | Path | Purpose |
|---|---|---|
| POST | `/automation/dev/approvals` | Record one approval of a served object's current fingerprints. `objectKind`: `recipe` and `workflow` (each with the kinds of its own name and `values`), `rule_set`, `context`, `llm_call`, `deployment`. `program` is refused with `400`. It asks for no check, only that a recipe has a golden case; leave it off where [approvals](#an-approval) count. `scripts/approve-all.sh` sends one for everything the descriptor names. |

### No longer served

Since 0.12.0 these calls answer `404`. Before you install that version, switch every caller of them.

| Call | What it did |
|---|---|
| `POST /automation/recipes/{r}/runs` | open a run; also an answer run |
| `POST /automation/runs/{id}/evaluate` | evaluate it |
| `POST /automation/runs/{id}/parts/{name}`, `POST …/islands/{name}` | preview a part or an island |
| `GET /automation/runs/{id}/routes/{route}/details/{context}` | a route's detail rows |
| `GET /automation/runs/{id}/outputs/{island}.{port}` | an output port |
| `POST /automation/runs/{id}/close` | close it and apply its writes |
| `POST /automation/runs/{id}/actions/{a}/perform`, `POST …/outcome` | apply an action ahead of close, report a delivery |
| `POST /automation/runs/{id}/revert` | revert a committed batch |
| `GET /automation/runs/{id}/digest` | the rendered notifications of a run |
| `POST /automation/deployments/{d}/actions/{a}/perform` | apply one action to one key |
| `POST /automation/dev/runs/{id}/held/{group}/commit`, `POST …/reject` | decide a held group (development only) |

**Runs that an older version left.** The service ends them by itself. Their records stay readable.

| The run | What happens | Its rows |
|---|---|---|
| is open, also one that wrote the hold of an expired approval | `abandoned` at its deadline | A row that was sent without an answer stays unknown; it never counts as applied. |
| is `waiting` for a decision on a held group | `failed` within a minute of the start, error code `held-undecided` | The undecided rows are recorded as rejected, decided by `automation`. Nothing is sent. |

Decide the held groups before you install this version: afterwards no call can decide them.

**Errors.** Every error is the envelope `{"error": {"code", "message", "detail?"}}`. The codes and their HTTP statuses
are the `ErrorCode` enum in
[`api/Errors.kt`](https://github.com/Collite/ttr-server/blob/master/services/automation/src/main/kotlin/org/tatrman/automation/api/Errors.kt);
common ones: `401 unauthenticated`, `403 identity`, `404 recipe` / `deployment`, `409 batch-not-ready`, `409 run-closed`,
`410 protocol-expired`, `503 paused`, `504 budget`. The codes of `/automation/requests` are `RequestErrorCode` in `api/RequestErrors.kt`, written
with underscores. A refusal with a 5xx status also leaves one WARN line,
`refused <status> <code> runId=<id or -> method=<method>`, without the message or any authored name.

<a id="the-size-of-a-request"></a>
**The size of a request.** The body of a request has at most `maxRequestBytes`, 1 MiB unless you change it. A larger one is
`413 request_too_large`, on every route under `/automation`; `detail.maxRequestBytes` has the limit. Whether the replica stops
or the service is paused is looked at first, then the token, then the size. A request that names its length is refused before
its body is read; of any other, no more than one byte over the limit is kept in memory. The import of offline runs has its own
limit, 1 MiB, and answers `400 bad-request`.

## Workflow runs

A workflow is a process the service takes through its steps by itself, with the CIB seven engine as a library in the
same process. A caller asks for a run and reads one result. The caller's own `requestId` makes a repeated request
harmless:

- An id belongs to the client the token was issued to (`azp`, else `client_id`). Another client's run is `404 request_unknown`.
- The same id with the same content is the same run. The content is the workflow or the recipe, the key, the deployment, the user,
  `dryRun: true` and what belongs to [a trial](#a-trial-on-a-preview); the order of names and the spelling of a number (`1`, `1.0`) do not matter. A word or number that JSON does not have, such as
  `TRUE` or `01`, is `400 bad-request`. The callback and the origin are not part of it.
- The same id with another content is `409 request_id_conflict`. An id is never freed, also not by a failed run: another
  try is a new request with a new id.

With a `callback` the client is [sent the result](#the-callback) when the run has ended.

### Who may ask for a run

A request is checked in this order, and the first refusal is the answer. A refusal makes no run.

| Status, code | When |
|---|---|
| `401 unauthenticated` | the caller's token does not verify, or does not say clearly [whose it is](#identity) |
| `413 request_too_large` | the body is larger than [the limit](#the-size-of-a-request) |
| `403 client_unknown` | no `def client` of the served world has the token's client as its `keycloak_client` |
| `400 bad-request` | the body is no request; `detail.problem` says why. So is `bundleId` without the `slot` of a preview |
| `403 impersonation_not_allowed` | there is a user, and the client has no `may_impersonate: true` |
| `401 unauthenticated` | the user's token does not verify, or does not say clearly [whose it is](#identity) |
| `403 user_not_allowed` | the user's token is a service's, the client's own included, not a person's: `detail.reason` is `not_a_person`. Or the user has none of the client's `user_roles`; a client without `user_roles` admits no user |
| `422 trial_invalid` | the `slot` is a preview's, and there is no `dryRun: true`, or there is a `callback`; `detail.field` says which |
| `422 user_required` | the `slot` is a preview's, and there is no user |
| | *A request id the client has used is answered here, from the run it made; nothing below is asked again.* |
| `404 slot_unknown` | the `slot` names no preview of this user: there is none, or it is somebody else's, and the answer does not say which |
| `409 change-head-changed`, `503 change-authority-unavailable` | the preview is this user's, and the preview authority names another state of the change than the one that was loaded (refresh the preview), or gives no answer (send the request again) |
| `409 preview_moved` | the preview serves another bundle than the request's `bundleId`; `detail.bundleId` names the one it serves |
| `404 workflow_unknown` | the workflow or the recipe is not served, or the client's world has no enabled deployment of it, or several and the request names none. Also when `recipe` has a workflow's name, or `workflow` a recipe's |
| `501 workflow_not_supported` | this version cannot perform a step of it, or of a workflow it runs; `detail` has the `step` and what it `lacks`. Or it cannot read how one of them declares a value (*What is loaded* below); `detail` has the `workflow` and the `field`. So is a recipe asked for by a key when the type of one of its key columns is not known here; `workflow` is then the recipe |
| `422 user_required` | the deployment runs `on_behalf_of`, and there is no user |
| `422 user_not_accepted` | there is a user, the run is not dry, and the deployment runs as a named identity without `user: gates_writes`. In a dry run the user is passed over |
| `403 no_grant` | no `def grant` on the workflow, or on the recipe (or `*` of the same), matches the caller with the deployment's `run_as` as its `as` |
| `409 not_approved` | a piece the run needs is not approved as it is served; `detail` has its `kind`, `name` and `fingerprint`. In a trial it is not asked of what the preview changed, except of an LLM call that [asks another model](#a-trial-on-a-preview). When another fingerprint of the piece is approved, `approvedWith` and `compiledWith` name the compiler of that approval and the one of the piece now: after an update of the compiler a piece that nobody changed can have another fingerprint. When an approval of this very fingerprint was [withdrawn](#an-approval), `withdrawn` says it with `at`, and there is no word of the compiler |
| `422 key_invalid` | the key does not fit the workflow's declared request, or has only some of a recipe's key columns, or another name; `detail.problems` lists why. A decimal with more digits than its declaration allows does not fit (*Decimals* below) |
| `422 callback_address_not_allowed` | the address is not one of the client's `callback_addresses` or under one (same scheme, host and port); or it has a query, and `detail.reason` is `query`; or the client's `delivery` is `poll`, which `detail.delivery` says |
| `400 bad-request` | the callback of a client with `callback_format: camunda7_message` has no `correlation`; without it the message would reach any process that waits for one of its name |
| `503 bundle_not_loaded` | the replica serves no bundle (answered before the client is looked up), or the files of the one it serves are gone; with `Retry-After` |
| `422 bundle-invalid` | a trial, and the engine refuses a workflow file of the preview; `detail.diagnostics` names it, as the answer of a refresh does |

**Decimals.** A declared decimal can have a `precision` and a `scale` in the manifest. A value with more digits after the point
than `scale`, or more before it than `precision` less `scale`, is refused and never rounded. The value counts, not how it is
written: `12.500` and `1.25e1` fit a scale of 2. A decimal without the two takes any number.

**The user.** A client that may impersonate sends the user's own token in `X-Ttr-On-Behalf-Of`. It is verified as the
caller's is, and it must be a person's: the token of a service account is refused. The run keeps the user's name and
roles, never a token. A deployment that runs as its `caller` or as its `author` has no part for a user, nor has a dry run
under a named identity without `user: gates_writes`: the token is still checked and the user still belongs to the request's content, but the run does not use the user and keeps nothing of them.

**The grant.** A client is granted through a role of its service account. The `as` of a grant is `identity.<name>`, `author`,
`caller` or `on_behalf_of`, and it opens the deployments whose `run_as` is the same, for an identity the same name, and no
others. No deployment runs without a grant, one as its caller included.

**The approvals.** Asked of are the workflow, the deployment, and everything the workflow uses, at any depth: a workflow and
a recipe on their text and on their values, a rule set, a shared context and an LLM call on their fingerprint. Every LLM call that a
recipe makes needs its approval, as the recipe's own list of calls has it (for a trial see [there](#a-trial-on-a-preview)). The fingerprint
of an LLM call covers its prompt, its model, its form and the lists it answers from. Any change of a deployment's property needs
a new approval, and so does its move to another world. [What must be approved](#what-must-be-approved) can be read beforehand.

**What is kept.** Each refusal of a caller whose token verified leaves a row in `automation.admission_refusals`: the time, the
client, the caller, the code, and the request id, the name asked for and the key as far as they could be read. It is deleted after
`retention.protocolDays`. A `401`, `503 draining` and `503 paused` leave none.

<a id="a-replica-that-stops"></a>
**A replica that stops.** From the stop signal on, `/ready` answers `503`, and every call that is not a read is answered `503 draining` with
`Retry-After`, before its token is looked at; send it again and another replica takes it. The steps in flight end, for up to
`engine.longestStepSeconds`. The replica begins no other: the jobs it holds are free for the other replicas at once, and
they go on with its runs. A replica that is killed instead leaves its steps locked for `engine.lockSeconds`.

The run's row and the engine's instance are written in one transaction, so a run that was acknowledged will be worked on,
also after a restart. What a step did is kept in the ledger's journal (`automation.effects`), and the journal decides
whether a step may run when the engine enters it, for the first time or again:

| The step's row | What happens |
|---|---|
| none | The row is written as started, then the step runs. |
| finished | The step keeps its answer and does not run. |
| started, and a repeat does no harm (every read; a write that says so of itself) | The step runs again. |
| started, but the write was never sent, or none of its sends left | The step runs again. Its earlier sends count for `retry`; when none is left, it fails with the code of the last one and there is no effect. |
| started, any other write | Nothing is sent. The effect is `done_not_confirmed` and the run goes on. |

**The deadline.** The engine fires a run's deadline on one of its step threads, and a step holds its thread for its whole
call. So `engine.deadlineThreads` threads of the service's own look for due deadlines every `engine.deadlineEveryMs` and
seal the run, also while every step thread is in a call. A deadline that cannot be kept, for example because the database is
away, is logged once and tried again after a pause that grows from `engine.deadlineEveryMs` to 30 seconds; it holds up no
other run. A call still in flight then is not cut off: its answer changes nothing any more. That of a write is
kept in the run's protocol, section `addendum`, as a `late_answer`. The effect in the result stays as it was sealed, also when
the late answer says that the write was done.

<a id="when-memory-runs-out"></a>
**When memory runs out in a step.** The step fails at once and is not entered again, now or after a restart: the next entry would need
as much. The message is `the service ran out of memory while it performed the step`, and the run ends by that step. The same holds for a
`return`. A write that was
sent and not answered is `done_not_confirmed`; one that never left has no entry in `effects`. A step that already had its end, and a run
that was cancelled or sealed in the meantime, keep it. When there is not even the memory to write this down, the step is entered again
when its lock has run out. In rare cases the database's own driver ends the process instead; the runs go on after its restart.

The service's own periodic work goes on after any error: the renewal of locks, the look for due deadlines, the upkeep, the poll of
the repository and the eviction of previews report a failed pass, and the next one comes. The engine's one thread that takes up jobs
cannot be started again in the same process. When an error has ended it, the log has one line at `ERROR`, and `/health` answers `503` until the
service is restarted; Kubernetes does that after three failed probes, which the chart asks every 15 seconds by default. The runs
go on where they were.

**After its memory has run out the process ends itself.** The same error can have ended a thread of a library, such as the connection
to `query` or the client for the LLM gateway, and later calls would hang. So once the service has met an
`OutOfMemoryError`, in a step, a request or its own periodic work, and written down what became of it, or a thread has ended by one,
the replica [stops](#a-replica-that-stops) as after a stop signal: the steps in flight end, among them every write that was sent, and
then the process exits. Kubernetes starts it again, and the runs go on.

- **What an operator sees:** one line at `ERROR`, `automation: the memory of this process ran out; …`, and a restart of the container
  with the **exit code 3**. A container that Kubernetes ended for its memory limit has `OOMKilled` and 137 instead.
- **When it comes again and again,** look for the line next to it: `run …: the memory ran out in the step …` names the run and the step.
  Such a step is not tried again once its failure is written down, so one large step ends one replica once, as a rule. A request
  that needs too much is answered `500` and ends a replica as such a step does. What the answer of a query may hold is bounded by
  `query.maxLimit` and by [the size of a message](#the-size-of-a-message). When only a thread of a library met the error, standard
  error has `Exception in thread "…" java.lang.OutOfMemoryError`, or the virtual machine's own line about it.
  Many restarts mean many such runs or requests: make what they read smaller, lower
  [`decide.maxHeldShare`](#configuration), which refuses a decision before the memory ends, or give the service
  [more memory](#the-size-of-a-message).
- **It takes** `engine.longestStepSeconds` and 30 seconds at the most. After that the process is ended even if something still hangs. While it
  stops, `/health` stays `UP`, and until Kubernetes has seen `/ready` it still sends requests here; what is no read is answered `503 draining`.
- **What does not end it:** the memory that DuckDB takes outside the heap for a decision, and what `query` or another service says of its own
  memory. Those fail the step only.
- **When it is the HTTP server that is lost,** for this or another reason, the replica stops in the same way and exits with the
  [exit code 4](../libraries.md#exit-codes). When both happen, the code is that of the end that began first.
- **What it does not notice:** a connection that hangs after an error of another kind. Then only the steps that use it fail, by their `timeout`.

**Two replicas in one step.** The lock of a step can lapse while its replica lives, after a long pause or a cut to the database;
another replica then enters the step too. A send that was refused, failed or never left says nothing of the other replica's send:
the replica that sent last ends the step, and the protocol has what the other one met, as `other_entry`. The first end stands.

A step that is entered after the run's deadline does not run. A run ends once, by its last step, a failed step or its
deadline, and the first end wins. The result says `done`, `partial` or `failed`. `partial` is a run that came to
its end and has [candidates without a route](#decisions) or [rounds of a loop that failed](#a-loop-over-a-set). A failed run names the `step`, the `kind` (`step`, `fail`, `deadline`,
`cancelled`, `paused`, `refused_candidate` or `no_candidate`) and a `message`. `effects` lists every write that may have happened, `done_confirmed` or `done_not_confirmed`
with `why` (`no_answer`: the answer was lost; `restart`: the process that sent it ended; `target_error`; `undeclared_code`; `deadline`: it was
in flight when the deadline sealed the run, and no send before it had lost its answer, by a restart or otherwise; when several sends
were lost, it is the first one's), and those that were `refused`, that wait for [a person's approval](#a-write-that-a-person-has-to-approve)
(`needs_approval`) or, in a dry run, were `skipped`.

**What the message says.** A failure that came from outside the service, from the query service, a database, the identity provider
or the staging store, is told by its code and the service's own sentence for it, as
`UNAVAILABLE: the query service could not be reached`. The text that came with it can name a host or a schema, so it is only in the
run's protocol and in the ledger (`automation.effects.error`, its code in `failure_code`, which is `(own text)` for a text of the service itself). The same holds for the `reason` of a write that
the policy refused, or whose database error the operation reads as a refusal, in `effects` and where the workflow reads it. A
message about a deadline names the step that kept failing and its code. An HTTP status of the identity provider is in the protocol only. Whole are the message of a `fail`, the reason an operation
declares for a refusal, and what the service itself says of the request's values and of the workflow. A code that is not in this
table is shown with a general sentence. A run that ended before this version keeps its message; an error that a run has when the
service is updated to it is told as `step-broken`.

<!-- failure codes -->
| Code | What the caller reads |
|---|---|
| `ABORTED` | the call was broken off |
| `CANCELLED` | the call was broken off |
| `DEADLINE_EXCEEDED` | no answer came in time |
| `INTERNAL` | the query service failed |
| `PERMISSION_DENIED` | the policy does not allow it |
| `RESOURCE_EXHAUSTED` | the query service has no capacity left, or the answer is too large |
| `UNAUTHENTICATED` | the call was not accepted without a valid identity |
| `UNAVAILABLE` | the query service could not be reached |
| `UNKNOWN` | the query service failed |
| `access_denied` | the policy does not allow it |
| `column_denied` | the policy does not allow a column of it |
| `connection-unmapped` | it is not set up which database this call goes to |
| `connection_not_supported` | the worker does not serve this connection |
| `connection_read_only` | the connection of this storage takes no rows |
| `deadline-exceeded` | no answer came in time |
| `identity` | the call named no identity |
| `identity-mismatch` | the identity provider answered with another identity |
| `identity-refused` | the identity provider gave no token |
| `identity-unavailable` | the identity provider could not be reached |
| `identity-unmapped` | the token of the run's identity names nobody |
| `invalid-result` | the answer could not be read |
| `join_unconditioned` | a join in the statement has no condition, and the model gives none |
| `llm-answer-unfit` | the answer of the LLM does not have the form that the call asks for |
| `llm-busy` | the LLM gateway has no capacity left |
| `llm-refused` | the LLM gateway refused the call |
| `llm-unavailable` | the LLM gateway gave no answer |
| `message-too-large` | the request or its answer is larger than the services take in one message |
| `metadata_unavailable` | the model could not be read |
| `no_procedure_worker` | no worker that can do this is ready |
| `no_stateful_worker_available` | no worker that can do this is ready |
| `no_worker_for_connection` | no worker that can do this is ready |
| `out-of-memory` | this service had no memory left for the answer |
| `parameter_in_string_literal` | a parameter stands inside a quoted text of the statement |
| `parameter_unbound` | a parameter of the statement has no value |
| `parameter_unknown` | the statement has a parameter that was not given |
| `parse_failed` | the statement could not be read as SQL |
| `parse_pipeline_failed` | the statement could not be translated |
| `plan_part_unknown` | the policy service does not know a part of the statement's plan, and a policy applies |
| `procedure_connection_mismatch` | the call names another connection than its world has |
| `procedure_connection_missing` | the call names no connection |
| `procedure_failed` | the database raised an error, and nothing of the call stayed |
| `procedure_not_decided` | the policy gave no decision on the call |
| `procedure_not_started` | the worker could not begin the call |
| `procedure_plan_changed` | the call was changed on its way, and was not made |
| `procedure_request_invalid` | the call carried what a procedure call cannot have |
| `procedure_shape` | the call or its answer does not fit the procedure |
| `query_failed` | the query service failed and gave no reason |
| `query_unavailable` | the query service had no memory left for it |
| `rel_conversion_failed` | the statement fits the model, but an expression or a value in it could not be converted |
| `relation_undecided` | a policy names a schema, and this relation's schema is decided later |
| `role_source_unavailable` | the roles of the identity could not be read |
| `row_writes_principal` | the run's identity may not write rows |
| `schema_ambiguous` | the statement does not fit the model or the database |
| `schema_mixed` | the statement does not fit the model or the database |
| `staging-failed` | the answer could not be kept in the staging store |
| `step-broken` | an unexpected error ended the step |
| `storage-unmapped` | it is not set up which storage this call goes to |
| `translator_failed` | the statement could not be translated |
| `translator_rejected` | the statement could not be translated |
| `translator_unavailable` | the question could not be translated just now; it can be asked again |
| `unknown_table` | the statement does not fit the model or the database |
| `unknown_world` | the query service does not serve the world this call goes to |
| `validation_failed` | the statement does not fit the model: a name in it is unknown there, or a type does not fit |
| `validator_unavailable` | the policy could not be asked |
| `worker_execution_failed` | the database raised an error |
| `worker_stream_failed` | the connection to the worker was lost |
| `write_under_row_policy` | rows cannot be written where a row policy holds |
<!-- end of failure codes -->

**Before a write leaves.** The service asks the ledger before a write starts and again before each of its sends: has the run
passed its deadline, was it cancelled, and is the service paused? If so, nothing leaves, the step fails and the run ends `failed` with that
`kind`. What the result says of the write:

| The write | Its row | In `effects` |
|---|---|---|
| was not started, or none of its sends left | `held`, with `held_by` | nothing: there is nothing to look into |
| was sent, and its answer was lost | `not_confirmed` | `done_not_confirmed` with the `why` of the lost answer |

The step's record in the protocol has `heldBy` and what its last send met. A dry run's write is asked for in the same way, so a
dry run is held where its real run would be.

**A dry run.** With `dryRun: true` in the request, or `dry_run` at the deployment, reads are made and no write is sent: its
effect is `skipped` and the run goes on. Only a write that [a person has to approve](#a-write-that-a-person-has-to-approve) ends the
run, or its round of a loop, in a dry one as in any other. A request can make a run dry, never the other way. What the write would have
answered is null, so a `return` that requires it fails the run. In the protocol the steps after a skipped write have
`afterSkippedWrite`.

The engine's tables hold the run's id, its deadline, each step's outcome (`ok` or `failed`) and the name of the branch an `if` or
a `switch` took, and no business data.
Each step in flight holds one database connection with an open transaction for as long as it runs. The engine has pools
of its own, up to `engine.threads` + `engine.deadlineThreads` + 7 connections, and turns the session limits
`idle_in_transaction_session_timeout` and `transaction_timeout` off for them. A database that refuses this stops the start
with a message. Behind a connection pooler, use one that keeps a session per client.

A connection that dies without a word, as after a network cut, ends by itself: a statement that waits longer than
`engine.longestStepSeconds` and 30 seconds fails, the renewal of locks after `engine.lockRenewSeconds`, and the database
ends a transaction of the service's own pool that is idle as long. A step's call is not affected, however long it takes.

### What must be approved

`workflows` of `GET /automation/` has one entry per deployment of a workflow or of a single recipe, in every world of the
bundle and disabled ones too, and in `asks` everything a request for it is checked for:

```json
{
  "deployment": "release_blocked_order",
  "workflow": "release_blocked_order",
  "runAs": "identity.automation_decider",
  "user": "gates_writes",
  "deadline": "PT10M",
  "enabled": true,
  "dryRun": false,
  "review": {"release": "released_sample"},
  "asks": [
    {"objectKind": "workflow", "object": "release_blocked_order", "kind": "workflow", "fingerprint": "sha256:5c1e…"},
    {"objectKind": "workflow", "object": "release_blocked_order", "kind": "values", "fingerprint": "sha256:90ab…"},
    {"objectKind": "recipe", "object": "release_stock_block", "kind": "recipe", "fingerprint": "sha256:77d2…", "served": false},
    {"objectKind": "deployment", "object": "release_blocked_order", "kind": "deployment", "fingerprint": "sha256:e40f…"}
  ]
}
```

A deployment of a single recipe has `recipe` in place of `workflow`. The fields before `asks` are the deployment's own
properties: `user` is `gates_writes` or null, `deadline` is the service's default where the deployment names none, and
`review` has by route the name of the parameter that says [how many are reviewed](#the-review-of-decisions); its value is in the
fingerprint of the deployment, so a changed value asks for a new approval. `"served": false` says that
the bundle does not serve this piece as its user names it. If the workflow or the recipe of the deployment is not there at
all, its entry has no `fingerprint`. What is approved already stands in `pieces` of the same answer.

Every caller reads the whole array, also for deployments it has no grant for. It shows which deployment uses which piece. A
fingerprint shows no value, but it confirms a guess of one.

For development, `scripts/approve-all.sh` approves what the descriptor names, each approval once. A piece that is not
served as its user names it is listed and not sent, and the script ends with 1; `--dry-run` does the same without sending
anything. A recipe without a golden case is sent, refused (`409 golden-required`) and listed, and the script ends with 1.

### An approval

A change is approved on its preview, before it is merged. An approval is of a fingerprint, so after the merge `main` serves what is
approved already, and no request is refused in between. That holds when the change contained the newest `main` when it was checked:

1. Refresh the preview and start [a check](#a-check-of-golden-cases) of its slot.
2. Read `GET /automation/approvals/needed?slot=<branch>`:

   ```json
   {
     "slot": "model/pricing/12", "bundleId": "…",
     "needed": [
       {"objectKind": "recipe", "object": "still_blocked", "kind": "recipe", "fingerprint": "sha256:…", "check": "passed",
        "checks": [{"id": "…", "slot": "model/pricing/12"}]},
       {"objectKind": "deployment", "object": "try_block", "kind": "deployment", "fingerprint": "sha256:…", "check": null,
        "checks": [], "rates": {"active": 0.05}}
     ]
   }
   ```

   `check` is `passed`, `failed`, `missing`, or null where nothing is asked of a check, and `checks` names those that say so:
   [read them](#a-check-of-golden-cases). `rates` has the share of each route that is [drawn for a review](#the-review-of-decisions).
   - **Of an LLM call look at `scores`.** `passed` says only that it was measured, however it did.
   - **With `withdrawn`** somebody has taken an approval of this very fingerprint back: `by`, `at` and `note` say who and why. It can
     be one of another slot. Whoever approves it again lets it run wherever it is served, on `main` too.
3. Send each piece with its fingerprint to `POST /automation/approvals`, with the slot and a note if you like. `kind` is the word of
   `objectKind`, or `values` for the values of a recipe or a workflow.
4. Merge.

**What is asked of a check** depends on the kind:

| To approve | there must be |
|---|---|
| the text of a recipe or a workflow | a golden case of its own, and a passed check |
| its `values` | a passed check of the recipe or the workflow. When that has no case, one of each workflow that uses it and has a case; when none has, nothing |
| a rule set, a shared context | a passed check of every recipe and workflow of the slot that uses it and has a case; when none has, nothing, for a recipe's own text needs a case |
| an LLM call | a finished measurement of [each of its golden sets](#the-golden-set-of-an-llm-call). No score is too low: `needed` and the record have it in `scores`, and the approver decides |
| a deployment | nothing |

The last check of the slot itself counts, and one of another slot only when this slot has none. So a preview that failed does not hold up `main`.

- **Who approves** is a person with a role in `ops.approveRoles`, by their own token or through a client that may ask for them. Never
  give such a role to a client that asks for runs, nor to an identity that a deployment runs as.
- **An approval stays with its fingerprint.** A new one takes nothing away from the earlier ones. So a text that was approved and is put
  back by a revert runs at once. A text whose approval was `superseded` by an earlier version of the service is approved anew when it is put back.
- **Withdraw** what must never run again. From then on a request that needs it is `409 not_approved`, on every replica; a run that is
  under way goes on. It can be approved again, and that is a new record.
- **The record** has `id`, `objectKind`, `object`, `kind`, `fingerprint`, `status` (`approved`, `withdrawn` or, from earlier versions,
  `superseded`), `approver`, `at`, `note`, `slot`, `checks` with the `id` and the `slot` of each check it rests on, `scores` of an LLM
  call, `toolchain` with the compiler of the piece, which need not be that of the check, and `withdrawn` with `by`, `at` and `note`. `slot`
  is null and `checks` is empty in one of an earlier version or of the development route.
- **Who reads.** The list and `needed` are for a role in `ops.approveRoles` or `ops.roles`, and for the person of a preview those of
  that preview, but not of one that somebody else had at a branch of the same name. So that person also sees who withdrew an approval on
  `main` and with which note, when their preview has the same text: a note is written for them too. The approvers read every check too,
  and start none.
  The descriptor says to everyone who reads it whether a piece is approved, in `pieces`, and not by whom or when.

| Status, code | When |
|---|---|
| `403 identity` | the caller has no role in `ops.approveRoles`, or for a read none that may see this |
| `400 bad-request` | the body has another field, lacks one or has a `kind` that does not go with its `objectKind`; a withdrawal has no `note` |
| `404 slot_unknown`, `404 piece_unknown` | there is no such preview, or the slot does not have this piece |
| `409 recipe-stale`, `409 deployment-stale` | the slot has the piece with another fingerprint, which `detail.current` names: look at it again |
| `409 golden_required` | the recipe or the workflow has no golden case of its own; `detail` has its `kind` and `name` |
| `409 check_missing` | no check has decided it. Send `detail.pieces` as the `pieces` of one check: a verdict comes from a check that had them all. `notChecked` names those that the last one did not have as they are now. `reason` is there when an LLM call has no golden set, and when a recipe without a case of its own is decided by those that use it |
| `409 check_failed` | the last check failed: `detail` has its `checkId`, its `slot`, and in `failed` the pieces whose cases did |
| `404 approval_unknown` | the withdrawal names an approval that is not there |
| `503 bundle_not_loaded` | the replica serves no `main`; with `Retry-After` |

### The cancel

The client that asked for a run can cancel it, by its run id or by its own request id; the run of a direct call only
[the caller that made it](#a-direct-call). **Once the cancel is answered, no write of
that run starts**, on any replica. The answer comes at once and the run ends a little later:

- A write that was already sent is not recalled. Its step runs to its end, and `effects` says what became of the write.
- The verdicts of a `decide` that is under way when the cancel comes can still be written to
  [the verdict table](#the-verdict-table), once: they belong to that step and not to a write of the workflow. They are not sent again.
- No later step is entered. The run ends `failed` with the kind `cancelled`, also when no step was left to run: a cancelled run
  never ends `done`. So a failed run can have a write that is `done_confirmed`.
- Until then both reads answer as the cancel did, with `"cancelled": true`.

The same cancel again answers the same and changes nothing. A run that has ended answers with its result, which stays as it is; the
protocol notes each such call in the section `addendum`. For an id this client has not used nothing is recorded, and a request
sent later with that id runs.

**A `404` by request id, of the cancel or of the read, says that no run with that id that you may read was stored at that
moment.** A request that is still being admitted is not stored yet, and its run starts afterwards. If the answer to a request was lost, send the request again,
which starts nothing twice, and then read or cancel.

The cancel is answered under the pause. A replica that is stopping refuses it with `503 draining`:
send it again.

**In the protocol.** The section `cancel` has when the cancel came and the principal that asked. The section `admission` of every run
says who was let in: the principals and roles of the caller and of the user who takes part, the mode, the first
grant in the model's order that matched (`"workflow": "*"` for a grant on every workflow), the deployment as the model declares it,
and the run's deadline and whether it is dry. Neither has a token. [Who reads them](#the-protocol-of-a-workflow-run).

### The callback

A client whose `delivery` is `callback` can name an address in its request: `"callback": {"address": "…", "correlation": "…"}`. When the
run has ended, however it ended, its result is sent there. A cancelled, a failed and a dry run are sent too; a client reads `status` and
`dryRun`, and `effects` as well: a run that is `done` can have ended at a write that waits for approval (`needs_approval`). A trial and
a direct call take no callback.

**The result comes at least once.** It is stored for sending in the transaction that ends the run, so neither a stop nor a crash of a
replica loses it. After a crash it can come twice, **with the same `X-Ttr-Delivery`: drop what you have had already.** The result stays
readable at `/automation/requests/{runId}` in any case.

| `callback_format` | What is sent |
|---|---|
| `webhook` | `POST <address>` with the whole result as JSON, and `correlation` in it when the request had one. The headers `X-Ttr-Run-Id` and `X-Ttr-Delivery` name the run and the delivery. Any `2xx` is taken for delivered |
| `camunda7_message` | `POST <address>/message`, the message `callback_message` of the REST API of Camunda 7: the `address` is that API's root, as `https://…/engine-rest`. `correlation` is the `processInstanceId`, or the `businessKey` with `correlate_by: business_key`. It sets the process variables `ttr_run_id`, `ttr_status` and `ttr_result`, the whole result as type `Json`, for which the receiving engine needs its Spin plugin |

- **When it is tried again.** After every other answer, a `400` too, because a process may not have reached its waiting step yet; after a
  redirect, which is never followed; and when no answer has begun within 10 s. The first pause is 5 s, and each further one twice as long,
  up to 15 minutes. `callbacks.windowHours` after the run's end it is given up, but not before it was tried once, however long no replica
  ran; an attempt during which the replica itself ended does not count for that, one that sent nothing for want of its credential does. A
  replica makes at most four calls at once, and two to one client.
- **When it is given up at once.** The client is read from the served bundle at each attempt, and a replica on which the one that is served
  now does not load sends nothing. An attempt that has just begun may still go by the bundle before. A result is not sent any more when the
  model no longer has the client, no longer gives it callbacks or no longer allows the address, and when the client's credential may not be
  sent.
- **When its replica does not survive it.** A replica whose memory runs out while it sends a result ends itself and is started again. The
  result is tried again after the usual pause, and from then on alone: while it is out its replica sends nothing else. So is every result
  that was out when a replica ended. After the fifth time in a row that its replica ended while it was sent alone it is given up, also
  before the window is over. The client still finds it at `/automation/requests/{runId}`.
- **The credential.** `callback_credential` names a `TTR_CONN_<NAME>` of the service: `<user>:<password>` is sent as basic, a value that
  begins with `Bearer ` as it stands, any other without a colon as a bearer token. **Only a credential that is named in
  `callbacks.credentials` is ever sent**, because the model names both the address and the credential; one that is named there may go to
  every address the model allows. A client with another one is not called back, not without the credential either, and the warnings of the
  refresh name it. A client without a `callback_credential` is sent its results without an `Authorization`. While an allowed one is not set,
  the result waits and is tried again. The value is in no log and in no protocol.
- **The address** has no query, for it is stored and shown to operators. The certificate of an `https` address is always checked: one of
  a private authority must be in the trust store of the service's Java. **To an `http` address, which the model may allow, the result and the
  credential travel readable:** use one only inside a network you trust. Where a network policy limits what leaves the pod, let these
  addresses through.
- **What an operator sees.** Each attempt is an entry `callback` in the section `addendum` of the run's protocol, with the status or
  the reason, never with the receiver's own words. The table `automation.outbox` has one row for each such run with its `state`
  (`pending`, `delivered`, `undelivered`), its `attempts` and its `last_error`. The gauges `automation_callbacks_pending` and
  `automation_callbacks_undelivered` count the rows of the whole ledger, and every replica reports the same numbers.
- **[The pause](#the-pause) does not hold a callback.** A replica that is stopping takes no new one and lets its calls end.
- **Runs of an older version** are not sent: neither those that ended before the update nor one that an old replica ends during it. Fetch
  their results. One that began before it and ends after it is sent, but not to an address with a query, nor to a Camunda 7 process
  without a `correlation`: it is `undelivered` at once.

### The pause

An operator pauses the service with `PUT /automation/pause`. The switch is a row of the ledger (`automation.switches`) and is read
each time, never kept in memory: once the `PUT` is answered it holds in every replica, without a restart. A write that was
let go just before still leaves.

While the service is paused:

- **`POST /automation/requests`, `POST /automation/query` and the two [direct calls](#a-direct-call) are answered `503 paused`** with `Retry-After: 30`, before the token is
  read, also for a request id that is known. No refusal is recorded.
- **A running workflow goes on until it reaches a write.** Reads, `let`, `if`, `switch` and `return` are carried out. A write is
  held, and the run ends `failed` with the kind `paused`. **It is not taken up again when the pause ends**: ask for it anew, with a new
  `requestId`. The message of the result does not have the operator's reason.
- A write that would not be sent again anyway (all its sends are used up, or it has no key and was sent before a restart) ends as
  `done_not_confirmed` as without a pause, and its run goes on.
- Everything else is answered: the reads of runs, results and protocols, the health report, the descriptor and the pause itself.

**There are two switches, and either one pauses.** `AUTOMATION_PAUSED` is the installation's own; it needs a restart, and the route cannot
end it. `paused` in the answer is what holds and `static` says that the installation's switch is on, so after a `PUT` with
`false` the answer can still say `"paused": true`. `reason`, `by` and `since` are the operator's, and null while the operator's
switch is off. A `PUT` with `true` on a pause that is on replaces `reason` and `by`; `since` stays. Each change leaves one log line.

When the ledger cannot be read, no write leaves and a request fails as at any failure of the ledger.

### Values between steps

A step reads single values: fields of the request, and what earlier steps gave, from the journal. A field that the request
does not have and a value of a step that did not run are null.

- **One value of a set.** A step may read one column of a set of rows as a single value, `block.block_type` for one. No row gives
  null, and one row gives its value. **More than one row fails the step that reads it**: the message names the value, the step that
  answered the set and the number of rows. The rows are read from the staging store at that moment. When they are no longer kept
  (`retention.stagingHours`), or what is stored is broken, the step fails at once. When the store does not answer, the step is tried again until the run's deadline.
- **A whole set.** A `let`, an `if` and a `switch` may read a set as a table, for one `count(*) FROM lines`. The table has the columns and
  types that the operation declares, also when the set has no row. The rows are read from the staging store like one value. All the sets
  of one expression may hold in memory what [one decision](#large-decisions) may, and a larger one fails the step; a large one waits for the
  place of a large decision. The protocol has the set's reference and its number of rows, and none of the rows. A
  [`decide` whose recipe is given a set](#a-decision-over-a-set) reads one too. To hand a set on as a whole to a `do` or a `call` is not
  possible yet, and a workflow that does so is not admitted.
- **`let`, `if`, `switch`.** The expression is the SQL the compiler wrote, evaluated in a DuckDB database of its own, in memory,
  that reaches no file. An `if` without a true answer takes its `else`. A `switch` takes the first case with the same value, else its
  `else`; null is equal to no case.
- **Blanks at the end of a text do not count.** A `let`, an `if` and a `switch` read every text without them, from a `call`, from the
  request or from an earlier step. A column of a fixed width, such as `char(10)`, fills its texts up with blanks, and `status = 'open'`
  would be false. The case of a `switch` may be written with them. A constant that an expression compares may not: the step fails and
  says so. The journal and the protocol have the text as it was given, and so has a `call`, and a `return` that takes it straight. A text
  that a `let` only passes on has none. One that it computes may, such as a piece from `substring`.
- **Numbers are exact, and the text's type rounds them.** A `let` has the type its text gives it, `DECIMAL(19,2)` when it gives a
  decimal none, so `1.005` in a request is `1.01` in such a `let`. A number too large for the type fails the step, and so does one
  with more than 38 digits. What a `return` takes straight from the request is passed on as it came, also
  with more digits than the declared result has.
- **Floats.** A value of the type `float` is computed with as a 64-bit float and written as a number, so `1 / 3` is
  `0.3333333333333333`. A later step reads the same float, however many digits it has or however small it is. A number in the
  request beyond the largest float fails the step that reads it. A result that is infinite or no number (`NaN`) fails its step,
  since JSON cannot write it. **A bundle built by compiler 0.23.0 does not say which number is a float:** there the limit
  of 38 digits holds for a float too, and one that a step computed can change in its last digit when a later step reads it.
  Build the model anew with a later compiler to be rid of both.
- **Times.** A `date-time` is computed with in UTC, and what a step makes of it is written with `Z`.
- **`return`.** `returned` in the result has the fields the text maps, null where there is no value. A field that the declared result
  requires and that has no value fails the run: `failure` names the `return`, the kind `step` and the field.
- **`fail`.** The run ends `failed` with the kind `fail` and the message of the text.

The branch a step took is kept with its answer, so a step that is entered again takes the same one. The run's protocol has the
`inputs` and the `value` of each step.

### A workflow that runs another

A `do` runs another workflow of the same bundle as a part of the run, and that one may run others in turn.

- **The path.** A step of the called workflow stands under the step that runs it: `answer/message` is the step `message` of the
  workflow that the step `answer` runs. Results, failures, the protocol, `why` and `automation.effects` all name it so. In the address of
  `why` the `/` is written `%2F`. A workflow that runs twice in one run has each step twice, with rows, sets and keys of its own.
- **The request.** Inside, `request` has what the `do` gives in `in`, and nothing else of the run's own request. A field
  the `do` does not give is null, also where the called workflow requires it. A value is read when a step inside reads it, so a
  value that cannot be read fails that step, not the `do`.
- **What it gives.** The fields of the called workflow's `return` are the outputs of the `do`. When the called workflow ends without a
  `return`, the outputs are null.
- **When it fails, the run ends there,** as at any failed step. `failure` in the result names the step inside, with its own kind and message:
  `answer/ttr_fail_1` with the kind `fail`, or `answer/ttr_return_1` when a required field of the called `return` has no value.
- **The deadline, the cancel and the pause** are the run's, and hold inside as they do outside.
- **In the protocol** the `do` has an entry when it ends, with the `inputs` it gave. `unread` has the ones that could not be read, each
  with the reason, and `failedAt` the path of what failed inside.

### A loop over a set

A `for each` carries out its steps once for each row of a set, one round after the other, in the order of the rows.

- **The path.** `per_block[2]/release` is the step `release` in the third round of the loop `per_block`: rounds are counted from 0. A loop
  without a name has the one the compiler gives it, `for_each_1`. In the address of `why`, `[` and `]` are written `%5B` and `%5D`. A write
  has a key of its own in each round. A round that is entered again, after a restart for one, does not send again what was answered.
- **The item** is the round's row. A step names a column of it, `block.block_id`, also in a loop inside the loop. It is read from the staging
  store when the step reads it, so an item that cannot be read fails that step.
- **What a round came to.** A step that fails, a `fail` and a failed `do` end their round, and the next one begins. In `rounds` of the
  result each has its loop as `step`, its number as `round`, its `item` and its `outcome`: `done`, `failed`, or `partial` when a candidate in it was
  refused or a round of a loop inside it failed. A failed one also has `failedAt`, the path of what failed; it is absent when the
  deadline met the round while a step of it waited for an answer. `effects`, `decisions` and `refused` have the entries of all
  rounds.
- **What the loop came to.** When some rounds failed, the run goes on and ends `partial`. **When every round failed, the loop fails, and the
  run ends there:** `failure` names the loop, how many rounds it had, and what failed in the first one. A set without rows gives no
  round, and the loop succeeds.
- **What the caller sees of an item.** Only the columns that the steps of the loop name; `{}` when they name none, or when the item could not be
  read. The whole row is in the protocol, in the entry that the round gets at its end. The round that
  was under way when the run ended has none.
- **How many rounds.** Before its first round a loop adds its rows to the rounds that the run has begun until then, in all its loops and in
  the workflows it calls. When that is more than `engine.maxRounds`, the loop fails, and the message has the numbers. **With a loop inside a
  loop a run can have more rounds than the setting,** for those that the outer one has still ahead are not counted. With a setting of 6, an
  outer loop of 5 rows may begin, and in its first round one of 4 rows: together 9 rounds.
- **The deadline, the cancel and the pause** end the run also from within a round. In its result the round that was under way is `failed`.

### Calls

A `call` performs an operation of the model. This version makes the calls of operations of the kind `query`, and of the kind
`procedure` when they write. Any other kind, a procedure that writes nothing, and a call that needs an approval, is not admitted.

Of a query:

- **What it reads, and as whom.** The query runs through `query` with the step's values bound as parameters, never written into its
  text. It runs as the identity the run was admitted with, or as the run's caller or user where the deployment says so, by the
  roles they had when the run was asked for, and with the row security of whom it runs as. The world must route exactly
  one storage beside the service's own. A query that is not in SQL cannot be called. Nor can an operation whose name two
  packages have: the workflow is not admitted, and the warnings of the load name both.
- **The answer is a set.** It is staged as one file, and the journal keeps its reference and its number of rows. A later step
  can read [one value of it](#values-between-steps). An answer with more than `query.maxLimit` rows, or larger than `staging.maxOutputBytes`, fails the
  step, which names itself and the limit; a set is never cut. So does an answer without a declared column.
- **Numbers.** `query` takes a number as a 64-bit float. A decimal that this would change fails the step.

Of every call:

- **How often it is sent.** `retry` counts the sends of the step, `calls.defaultRetry` where nothing says it, and `none` is one
  send. A read that got no answer is sent again: `query`, a service behind it or the identity provider was not reached (HTTP 429,
  every 5xx and a redirect too, which is never followed; its other errors are final), a worker was lost or none is there, `query` had no memory left for it (`query_unavailable`), or it gives no reason (`query_failed`). After a restart a read is sent once more, whatever the count.
- **How long it takes.** The step's time-out covers all sends of one entry into it, and a send gets no more than what is left of
  the run's time. Between two sends it waits 200 ms, then twice as long each time, and each wait is up to half as long again, by chance:
  so steps that were refused together do not come back together. A second send helps after a quick loss, such as a dead worker; a
  target that is silent for the whole time-out gets one send.

#### A write

A `procedure` that writes is called through `query`, where the policy decides on the connection and the procedure before the
database is reached.

- **Where it goes.** `door.procedureRoutes` maps the model's world and connection to a world of `query` and to the id that the
  database has there. Without an entry the step fails with `connection-unmapped`; no other route is taken.
- **Its arguments** are bound by their names. A parameter that the operation declares and the step does not give is sent as NULL,
  so a default of the procedure does not apply. A decimal is sent and read exactly, and a time in UTC.
- **The key.** The parameter that `idempotency` names gets `<run id>/<step path>`, the same at every send. A write that got no answer
  is sent again only with a key and within `retry`. Without a key (`idempotency: none`) it is sent once, also when that send
  never left.
- **What it came to.** The code the procedure returns is read by the operation's `returns`: done, or refused with the declared reason;
  a code that is not in it is `done_not_confirmed`. An error of the database is `done_not_confirmed` too, or a refusal where the
  operation says `on_error: refused`. A call that surely did not run (no worker is there, the policy could not be asked, the call does
  not fit the procedure) has no effect, and the step fails.
- **The outputs** are read into the types the operation declares. One that does not fit is null and the protocol says why, as `unread`;
  the code alone decides the effect.
- **A database's own code** stands in the effect when it has one to ten letters and digits. Any other is in the protocol only.
- **As whom.** The identity the run was admitted with. A refusal of the policy fails the step, and `whose` in the effect says
  whose rule it was: `identity`, or `user` for a run on behalf of a user.
- **`user: gates_writes`.** Before each send the policy is asked whether the user of the run may make this call too, by the realm roles
  the user had when the run was asked for; the groups are kept with the run and not sent. That check executes nothing. The user's no is a
  refusal with `whose: user`, and the identity does not write. If the check cannot be made, the write is not sent; with a key it is tried
  again within `retry`. **When the process ends during the check of a write that has no send left, which is every write without a key,
  the effect is `done_not_confirmed`**, although this send never left. **A run without a user is not gated**: it writes by the rule of its identity alone.
- **Time.** The database is told to give up one second before the time of the send is over, so that its own answer still arrives.
- **In the protocol** the step has its `inputs`, the `route` its call went to and, when the procedure answered, `returned`: every output it gave,
  whatever the code.

#### A write that a person has to approve

The compiler marks a write with `approval: required` when what it writes follows from an answer that an LLM has filled in, in a
workflow that says `llm: closed_list_with_params`. Such a write is never sent by the run.

- **The run ends there**, as `done`, or as `partial` when a decision before had refused a candidate. A workflow that another one runs
  ends that one too. Its entry in `effects` has the effect `needs_approval`, the `operation` and `values`: every parameter by its name as it would have
  been sent, null where the step gives none. The key that the service would have made is not among them. There is no `returned`.
- **In a loop only its round ends there.** That round is `done`, or `partial` as above, and the next one begins. So a run can have several
  writes that wait, each in `effects` with the path of its round, `per_block[2]/release`. The run goes on after the loop, and when it
  reaches its `return` it has its `returned`.
- **Nothing waits.** The service keeps no proposal and resumes no run. Whoever asked shows the values to a person, and after their yes
  sends a new request, to a workflow that takes the values as its input and makes the write.
- **A value that does not fit** its parameter, by type, digits, length or because it is missing, fails the step: nobody could approve it.
- **In a dry run and in a trial it is the same**, and not `skipped`: the result shows what a person would be given. What a write that was
  skipped before it would have answered is null there too, and when this one requires that value, the dry run fails.
- **A pause does not hold it**, for nothing leaves. A cancel and the deadline do. When one of them comes right after it, the run is `failed`
  and still has the effect, so ask a person only about a run that is `done` or `partial`.

#### A direct call

A write can be made without a workflow, by an operation of the model or by a procedure that no model names. Each is a run of one step
`call`, and everything of [A write](#a-write) holds for it: the policy, the key, what is sent again, the pause and what
is kept.

**Who may.** The caller's token must have a role of the service's own client in the realm, the one that `auth.audience` names
(Keycloak: `resource_access.<client>.roles`):

| Route | Client role |
|---|---|
| `POST /automation/operations/{operation}/call` | `guarded-write` |
| `POST /automation/raw/procedure` | `raw-write` |

A realm role of the same name, a grant and the other route's role open nothing: `403 identity`, and no run is made. Without
`auth.audience` nobody holds either role, and the service says so at its start. The call of an operation also needs a client that a world of
the model declares, or it is `403 client_unknown`; that world is where the call goes. A raw call names its world.

**As whom.** As the caller, by the realm roles of the token. A user's token in `X-Ttr-On-Behalf-Of` is ignored, and nothing of it is kept.

**The call of an operation** takes the `args` that the operation's request declares:

```json
{"args": {"block_id": 7}, "requestId": "7f3a"}
```

Only an operation of the kind `procedure` that writes can be called so. Any other is `501 workflow_not_supported`, one that is not served
`404 operation_unknown`, and `args` that do not fit `422 args_invalid`.

**A raw call** says in its body what an operation says in the model:

```json
{"world": "hero", "connection": "hartland_erp", "procedure": "erp.release_order_block",
 "args": {"block_id": 7, "action_id": null}, "code": "result_code",
 "returns": {"0": "done", "1": {"refused": "the block is already released"}},
 "idempotency": "action_id", "requestId": "7f3b"}
```

- **`args`**: a text, a whole number, a number with a fraction (a decimal, exact), a boolean or null. Every other type is written with its
  name: `{"type": "date", "value": "2026-12-24"}`. The types are `int`, `decimal`, `float`, `bool`, `text`, `date` and `timestamp`.
  A `timestamp` needs its offset, as `2026-12-24T10:00:00Z` or `…+01:00`; without one it is `422`. Two arguments whose names differ only in
  upper and lower case are `422`: a database could take them for one.
- **`outs`**: the output parameters to read, each with one of these types.
- **`code`**: the output parameter with the code; without it, the procedure's return value. PostgreSQL has none, so there it is needed.
- **`returns`**: what each code means. A code is written as the plain number, `"0"` and not `"00"`, which is `422`. A code that is not there, or a body without `returns`, ends as `done_not_confirmed` with `undeclared_code`.
- **`onError`**: `not_confirmed` (as without it) or `refused`, for an error that the database raises.
- **`idempotency`**: the argument that takes the key, `<run id>/call`. It must stand among `args` too, as null, or the answer is `422`. **Without it the call is sent once**, and a lost answer is not
  asked for again.

On both routes the service gives the key itself: a value for that argument is `422 args_invalid`. So is a field that is not known here,
and `dryRun` or `callback` with any value: there is no trial of a direct call.

**The answer** is `200 {"runId", "status", "effect"}` when the run ends within 30 seconds. When it takes longer, it is
`202 {"runId"}` with a `Location`; so it is at once with `Prefer: respond-async`, also for a repeated request whose run has ended. The run
is read and cancelled at `/automation/requests/{runId}`, and its result has `call` or `raw` in place of `workflow` and no `returned`.

- **The outputs.** What the procedure put out stands in the effect as `outputs`, by name, when the effect is `done_confirmed` and there are any:
  the operation's declared response, or the `outs` of a raw call. After any other effect they are in the protocol only.
- **Without an effect.** `effect` is not there when nothing could be sent. The `200` does not say why: the reason is in `failure` of the
  result at `/automation/requests/{runId}`.

**Whose run it is.** The caller's that made it: the same client and the same principal, a person or the client itself. Only that caller
reads and cancels it, by the run id or by the request id. To everybody else, also to another person of the same client, it is
`404 request_unknown`, like an id that nobody has used. An operator reads its [protocol](#the-protocol-of-a-workflow-run), as of every run.

The principal is a name: a person's user name in the realm, or the client id of a client's own token. So the realm must not give
a person the id of a client as their user name, and must not let people choose their own user names. And a person who is renamed in the
realm no longer finds the runs of the former name; whoever has that name next does. A grant goes by the name too.

**The request id** is one per client over these routes and `/automation/requests`. The same id with the same content is the same run, and
nothing is sent again. Another content, another route or another person is `409 request_id_conflict`. The content of a raw call is
its body as it was sent, with its numbers compared by value: `1` and `1.0` are the same content, though one is sent as an `int` and
the other as a `decimal`.

**The times** are the service's own, also where the operation names others: `engine.longestStepSeconds` for the step, `calls.defaultRetry`
sends for a call with a key, and `requests.defaultDeadline` for the run. An operation with `retry: none` is sent once.

**What is recorded.** Every refusal of a caller whose token verified, also the `403` for a missing role, is a row of the ledger's
`automation.admission_refusals`: when, the client, the principal and the code. For a missing role its `workflow` is the path that was called,
else the operation or the procedure. While the service is paused nothing is recorded.

A call that is let in leaves its run, as every other, and a [protocol](#the-protocol-of-a-workflow-run) with the sections
`request`, `admission`, `step` and `result`. `request` has the arguments as they were sent.

### Decisions

A `decide` performs a recipe of the commit: for one candidate, named by its key, or for every candidate the recipe finds. This
version performs recipes that decide by a rule set, also over texts that [an LLM has read](#what-an-llm-is-asked). A recipe with a
`switch` of its own is not admitted. Where its verdicts are kept is said by `verdicts.sink`: see [The verdict table](#the-verdict-table).

- **What it reads, and as whom.** Each part of the decision is read once, through `query`, as the identity the run was admitted
  with, at most four at a time. With a key, a part is read for that candidate only where that cannot change the answer: not when a context
  combines it with others. A part that is read whole must stay below `query.maxLimit` rows. The compiler's statement then decides
  over the rows, in a DuckDB database of its own, in memory, which reads no file and no network. With a key, only the verdict of
  that candidate counts.
- **Blanks at the end of a text do not count,** in any column that was read: not in a key, not where the rows of two databases meet, and
  not where a rule compares a text with its own or with a parameter. So `A1` in one table and `A1` in a `char(10)` of another are one key,
  as they are for the databases they come from. The key in a verdict has none, nor has a value that was read. One that a rule
  computes may, such as a piece from `substring`. The rows in the protocol are as they were read, and a parameter goes to a source as it was
  given. Blanks in front, other blank characters and capital letters count. **Write a constant of a rule without blanks at its end:**
  `status = 'open  '` would be true of no text that was read, so the step of a recipe with such a comparison fails and says so. That
  holds for a computed text too.
- **A row that nobody can place stops the decision or is counted.** This is about the reads that have every column of the recipe's key. A
  database that is asked for the rows of one candidate may take two keys for one, such as `A1` and `a1`; the decision does not. When it gives
  such a row for a candidate that is there, the step fails, with the number of the rows and without their keys. In a decision about all
  candidates such a row may rightly belong to nobody: there the read in the protocol counts them, as `withoutCandidate`, and as
  `withoutKey` those that have no key. What there is none of is not written. Nothing is counted of a part that is read whole for one
  candidate, for it has the rows of all the others.
- **The whole picture or none.** The step fails when row security narrowed a read, when a read came to `query.maxLimit` rows, or
  when a read was refused. It is not sent again; only a read that had no token yet, because the identity provider was not
  reached, is tried again while the step has time, with [the waits of the verdicts](#the-verdict-table). A refused read is told by [its code](#workflow-runs), as any text from outside. It fails too when two candidates have one key (`duplicate-key`), or one has none (`null-key`); nothing is
  decided for the others then. With a key, only the key that was asked for is looked at: another candidate's does not fail the step.
- **An answer that fits its candidates.** The step fails when the decision's own statement answers a row without a key, a row about no
  candidate, more than one row for a candidate, or none for one. In a table with `mode: all` a candidate may have several rows. That
  holds for the whole answer, also when one key was asked for; two other candidates with one key then have a row each. Keys that are times
  are compared to the microsecond. The message has the four numbers and no key, and so has the protocol, as `misfits`. It is not tried again: it is a fault of the compiled statement.
- **When.** Every evaluation is as of the start of the run. It may take `engine.longestStepSeconds` in all, the reads and the decision, and no more than what
  is left of the run's time. A step that is entered again before it ended decides anew, and its verdicts replace the earlier ones.
- **A candidate without a route.** `refused` in the result names it with the `reason`, `no_row`, `two_rows` or `missing_input`, and
  the table, input or binding it is about. When some are refused, the step succeeds and the run is `partial`. When all are, the
  step fails with the kind `refused_candidate`. A key that names no candidate fails it with `no_candidate`. In a table with
  `mode: all` a candidate that no row matches has no verdict, and is not refused.
- **What comes of it.** With a key the steps after it read `route`, `because` and the values. Without one the verdicts are a set, and
  a later step can read [one value of it](#values-between-steps). `decisions` in the result names each verdict; for more than 500 candidates it has
  numbers per route, and `refused` numbers per reason.
- **What is kept.** A row per verdict in `automation.verdict_rows`: the candidate, the route, the `because` and why it was refused. With
  `verdicts.sink: door`, the default, the whole verdict is in the model's verdict table too, and the ledger's row has no values. The
  service never removes the rows of a run; [who has to](#where-a-candidates-key-is-kept) does it in the database. The protocol has the reads, each
  with its statement's file and checksum and what it was given, the parameters, and why each row of the table fired. For a key it has also why the others did not, and the rows that
  were read. Without a key those rows are one object in the staging store, `inputsRef` in the protocol: they are there
  [as long as the run's staging](#how-long-staged-rows-are-kept). Rows larger than `staging.maxOutputBytes` are not kept, nor are those of a
  decision by a key with more than 500,000 values; the protocol then has their size. Nor are those of a decision without a key that the store did not take. The decision and its step stand either way.
- **Numbers.** A number with more than 38 digits, in a parameter or in a row, fails the step, which names it.

#### A decision over a set

A recipe can say that a workflow gives it a set, beside what it reads by itself: a `call` reads the missing lines of an order, and the
`decide` after it decides over them. The recipe names the set and its columns; the workflow says which step's answer it is. A commit in
which the set lacks one of these columns, or has it in a type that does not fit, is not loaded; the message names both.

- **What the decision gets.** Every row of the set, also for one candidate; the rule set takes the candidate's own rows by the key. A set
  may have several rows for one candidate, or none. A set without a row is an empty one. A step that did not run has answered none, and the
  `decide` fails. The candidates are never the rows of a given set: the recipe finds them itself.
- **It is read where it is staged.** The query of the first step is not sent again, also when the `decide` is entered again on another
  replica. When the rows are no longer kept, or what is stored is broken, the `decide` fails before it reads anything. When the store does
  not answer, the step is tried again until the run's deadline.
- **How much.** At most `query.maxLimit` rows; for more the step fails, and says how many there are and which step answered them. What
  the rows hold counts as the recipe's own reads do: see [Large decisions](#large-decisions).
- **What the protocol has.** `given` names for each set the recipe's name for it (`part`), the `step` that answered it and the number of
  `rows`, and `withoutCandidate` and `withoutKey` as for a read. The rows are kept with those that the recipe read itself. So [why
  not](#why-not) does not ask for the staged set again.
- **Only in a workflow.** Asked for by itself, such a recipe is refused with `501 workflow_not_supported`, for nobody gives it the set. So is
  a recipe that asks an LLM about the rows of a given set.

#### What an LLM is asked

A recipe can have an LLM say what a text means, such as what a customer's remark asks for. The model's answer is one of the items
that the `def llm_call` lists; the rule set decides over the items, not the LLM. A workflow can ask [by a step of its own](#a-step-that-asks-an-llm)
as well. It needs a gateway: without `llm.gatewayUrl` a
workflow or a recipe that asks an LLM is refused when it is asked for.

- **What is asked.** One question for each row of a candidate, with the row's values in the prompt. The same prompt is sent once and
  its answer counts for every row that has it. A row whose texts are all blank is not sent. It gives one record: each item
  is `unknown`, and a free text field is the text as it was read. A step with more rows to ask about than `llm.maxCallsPerStep` fails before its first call.
- **A text that nobody can place.** The database that is asked for the texts of one candidate may take two keys for one, such as `A1` and
  `a1`; the decision does not. When it gives such a row for a candidate that is there, the step fails before its first call. In a
  decision about all candidates, and where the texts come from several databases, such a row may rightly belong to nobody: there the
  protocol counts it.
- **A candidate without any row of a text** has no remark, and a rule of the form "every remark is …" holds for it. Let the rule set
  say what follows when there is none.
- **A dry run and a trial ask as well.** The calls are real, and are paid for. In a [trial](#a-trial-on-a-preview) a prompt that the
  preview changed gets the texts of real customers before anybody has approved it, but only at a model that an approved call of the
  served bundle asks already.
- **A text can try to steer its own type**, for it stands in the prompt. The answer stays within the list, but the item can be the one
  that the text asks for. What may follow from an item is for the rule set to say.
- **What is sent.** `POST` to the gateway's chat completions with the call's `model`, the prompt as one message and the
  form of the answer as a strict `json_schema`. No other parameter is sent, so the provider's defaults hold. The headers are the key,
  `X-Cost-Center`, `X-Turn-Ref` with the run's id and `X-Call-Purpose: automation`. No person is named. The texts are sent as they were read, with whatever a customer wrote in them.
  **The model has to be one whose provider the gateway passes the form on to**; otherwise nothing holds the answer to it.
- **What fits.** An item that is not in its list, or a `null` for it, is `unknown`. Everything else has to have the form: no field
  less or more, none twice, no text around it, not cut off, and not longer than 2 MiB. Where one text can have several records there is
  at least one.
- **A template with its parameters.** A field of a `def template_list` is asked for as one of the templates, each with its parameters. What is
  sent has two things more, whether the manifest has them or not: the template `unknown`, for a text that asks for none of them, and null
  for a parameter that the text does not give. **The prompt has to say both, and how a date is written** (`2026-12-30`), for the form that is
  sent has no `format`. A template that is not in the list is `unknown`; one with other parameters than its own, or with a value of
  another type, does not fit. In a recipe the rules read the name of the template, or `unknown`, and the parameters are in the protocol alone.
- **When it is asked again.** After an answer that does not fit, past the gateway's cache; after `429`, not before the time that the
  gateway names; and after `5xx` or no answer. `retry` of the call counts every send, or `calls.defaultRetry` where it says nothing, and its
  `timeout` covers them all, without the wait until one of the `llm.callsAtOnce` places is free.
- **All or none.** When one question ends without an answer that fits, the step fails with its [code](#workflow-runs) and nothing is
  decided. The questions that are still under way are given up.
- **What the result has.** Each entry of `decisions` has `remarks`, a list of `{text, type}` in the order of the rows: the text, or the part of
  it that the LLM named, and the item or the template. What a call does not have is left out. The client reads the texts too.
- **What is kept.** The protocol's `llmCalls` has every prompt, the answer, the model that was asked for and the one that answered, and how
  often it was sent, up to `staging.maxOutputBytes`; above it the record has the size, and of each call all but its questions and answers.
  A question without an answer has the code in `failed`, or `given-up` when another one had failed. For each call `rows` counts the texts of the candidates, `withoutText` the blank ones among them, `withoutCandidate` the
  rows whose key is not that of a candidate of this decision, and `withoutKey` those that have none; the last two are left out when there
  are none. No text is in the service's log.
  The rows that were asked about stand among the rows that the decision was made from too, for [the golden case](#a-run-as-a-golden-case)
  needs them. So a customer's words stay as long as [the rows that were read](#decisions) do: for a key in the run's protocol, and
  for a decision about all candidates as long as the run's staging. Texts that a context combines from two databases are read whole,
  also for one key, so those of the other candidates stay there too. They are in a [golden case](#a-run-as-a-golden-case) that is made of
  such a run as well, and a case that is committed stays: look at it before you commit it.
  **The gateway can keep the prompts and answers as well**, by settings of its own. [Why not](#why-not) reads the answers from the protocol and asks nobody.
- **In which form it was asked.** `form` of a call in `llmCalls` is the SHA-256 of the JSON schema of the answer, byte for byte as it was
  sent. The prompt and the model are not in it; they stand beside it. **The approval of a call does not cover this form:** a new version of
  the service, or a model compiled with another one of the compiler, can ask in another form, and the approval stays. So compare `form`
  before and after such an update, and where it differs, look at the answers again. A call that asked nobody has no `form`, and neither has
  one in a protocol that was written before this version.
- **Entered again.** A step that is entered again before it ended asks again, and may get other answers. What is decided is what
  its last entry read.

### Large decisions

A decision holds all its rows in memory, so each replica makes one large decision at a time.

- **What is large.** A `decide` whose parts hold more than `decide.smallBytes` together in the heap. The size is known only after the reads,
  so the service goes by what it has seen: the same recipe, unchanged and in an unchanged model, with a key or without one, and with the
  rows of the same principal in the same world, and with the sets of the same steps when it is [given some](#a-decision-over-a-set). One that this process has not made yet counts as large, and one that was large once stays
  so until the process ends. A small one is made beside any other. The key is not part of the mark: a recipe that reads few rows with one
  key and many with another is small until it was large once. What an LLM answers does not count here, unless the decision fails because
  it holds too much.
- **What it remembers.** 10,000 such cases in each process; the one that was not used for the longest goes first. One that is forgotten
  counts as not made yet, so its next decision may have to wait. With more people and recipes than that, small decisions wait more often.
- **How long it has the place.** From before its first read until its verdicts are written and the step has its end. One that turns out
  small gives the place back after its reads. A large one that [asks an LLM](#what-an-llm-is-asked) keeps it while it waits for the answers,
  up to the step's own time of 120 seconds by default, and the other large ones wait as long.
- **How it reads.** One that has the place reads its parts one after the other, so that at most one message lies beside the rows. One known
  as small reads up to four at once.
- **What a waiting run looks like.** It is `running`, and neither its `effects` nor its protocol has the step yet. The log says once for
  each: `the decision of the recipe … in the run … waits for the large one of the recipe … in the run …; … wait(s)`. A run without this
  line, whose `decide` has not ended, does not wait for the place. A waiting step takes no thread, and its own time has not begun; the run's
  time goes on. The waiting ones get the place in the order in which they first asked. A cancel ends such a run at its next offer, about
  seven seconds later. With several replicas, a free one takes a decision that a busy one gave back only after 5 to 20 seconds, because
  the busy one often takes it again first and gives it back once more.
- **What else takes the place.** A step whose expression reads [a whole set](#values-between-steps), by the same rule as a decision. A question "[why not](#why-not)" and a [golden case](#a-run-as-a-golden-case), when they load more than 1 MiB of
  kept rows. They get it only when it is free and nobody waits for it; otherwise they are answered `503 why_busy`.
- **What one may hold.** At most `decide.maxHeldShare` percent of the largest heap, counted by the values and the texts while the rows come.
  A number or a date counts 29 bytes, a time about 80 to 100, a decimal 109, a text one or two bytes for each character and about 45 more.
  What an LLM was asked and has answered counts as well. A decision over that fails and is not tried again, and the message names the
  recipe, what it held and the most: read fewer columns or rows, or give the service more memory.
- **One under that bound can still run out of its time.** In our runs, with a heap of 595 MiB, a decision that held 334 MB took 35 to 45
  seconds alone. Beside nine small ones without a pause it was not made in 100 seconds. The step then fails with its own words, and the
  small ones are made.
- **What is not bounded:** the `call`s of queries. Each may hold an answer up to the [message limit](#the-size-of-a-message), and several of
  them at once can fill the memory. Their reads and those of a `decide` have a connection to `query` of their own, so that they do not break
  a procedure call or a write of verdicts that is under way.

#### A step that asks an LLM

A `call` of an operation of the kind `llm` puts one question, with the arguments of the step as the parameters of the prompt. What is sent,
what fits, when it is asked again and what is kept are as [for a recipe](#what-an-llm-is-asked), and the call needs the same approval.

- **What it answers.** One row with the columns of the operation's `response`, each the text of the field of that name. A call that `returns: rows`
  answers a [set](#values-between-steps), which is staged. The load does not compare the two; a workflow whose `response` has a column that is no field of the
  call, or one that is not a text, is refused when it is asked for.
- **A template** is one text with its parameters in the order of the model, a missing one as null:
  `{"template":"change_quantity","params":{"quantity":5}}`, or the plain word `unknown`. So a person who has to approve a write reads what it was
  filled with. An `if` that compares this text with the name of a template is never true: a rule set can tell the templates apart, in a recipe.
- **A text that is missing or blank** is not sent: a field of a closed list or of a template list is `unknown`, a free text is the text as it was read.
- **How often and how long.** The operation or the step may say `retry` and `timeout`, and so may the `def llm_call`. The smaller holds.
- **In the protocol** the step has its `inputs` and `llmCalls`, both whole: `staging.maxOutputBytes` bounds a decision's record, not this
  one. `form` is there as [for a recipe](#what-an-llm-is-asked). The result has nothing of the question. Of the answer it has what the
  workflow returns, and the values of a [write that a person has to approve](#a-write-that-a-person-has-to-approve).

### The verdict table

With `verdicts.sink: door` the verdicts of a recipe go to the table of its entity `<recipe>_verdict`, which the compiler generates. The
rows are sent to the storage of the run's world whose `writable` names the entity. **The table is created in the service's own database**,
in the schema that `AUTOMATION_PG_SCHEMAS` names for the world, when the service first serves the recipe. So the routes of that storage
must lead to this database and this schema. For a storage that is routed to another database the service makes no table: whoever runs that
database creates it there, in the shape of the entity.

**The table has the recipe's name, and not its package.** Therefore:

- **A recipe's name is one in an estate, whatever its package.** A commit in which the entity is defined twice is refused with
  `422 bundle-invalid`, and the finding names both packages and both files. Every model file under `model/` and `automation/` counts, also
  one in a deeper folder, where no bundle is looked for. Only the files of a bundle of [another version](#what-is-loaded) do not. Give one
  of the two recipes another name, or take its files out of the commit. The entity has to be in the recipe's own bundle: where it is not,
  compile the recipe again. A bundle that is already stored is not judged again.
- **One database is for one service,** with any number of replicas. Two services on one database would share the ledger, the engine and the
  bundle that is served.
- **One schema that a storage leads to is for one service.** Two services whose storages lead to the same schema fill one table when each has a
  recipe of the same name. No row is lost, because the run is a part of its key. But a report over the table mixes the two recipes, and
  no column tells them apart. No service can see this.
- **When a recipe's entity had another package in the bundle that is served,** the answer to the refresh warns, for a
  preview as well. For the served bundle the warning is also in the log of the replica that loaded it. If it is another recipe, give it
  another name, best while it is still a preview. If the recipe has moved, name the new package in `TRANSLATE_PLACED_PACKAGES`, as below.
  Its table and the rows stay.

The service adds missing columns, makes a column of whole numbers wider, and removes nothing. It refuses a commit, under either sink, when
a table of that name has another key, when it has a column that the entity no longer has, and when a column has another type: so also when
a rule set loses a named value or changes its type. Drop or rename the table then.

**A column of whole numbers becomes wider** when the entity has it so: `smallint` becomes `integer` or `bigint`, and `integer` becomes
`bigint`. All rows stay, and the log has a line for each such column. A column that is wider than the entity says is left as it is, so a
bundle of an older compiler loads too.

- **The whole table is written anew, in one transaction, and until it ends that table is locked:** for every reader and writer, also
  outside this service. A `decide` of its recipe waits, within its own time, and so does a view or a report over the table. All tables that
  one refresh makes wider are locked together, and so are a table that only gets a new column in it and the view `approvals`. Everything
  else goes on while the worker has a connection free: each read that waits holds one, and it has 10 for a connection id by default. The
  new copy needs its space on the disk beside the old one.
- **How long it takes:** on a laptop with PostgreSQL 18, a table of 1 million rows (0.4 GB with its index) took 3 seconds for one column and
  7 for the columns of its key; one of 10 million rows (3.7 GB) took 2 minutes 20 seconds and 2 minutes 50. A larger table takes more than
  its share: try it on a copy first.
- **Before the first table is written, the refresh looks at all of them and takes every lock.** So a refusal comes before the
  work, and it names all that is in the way.
- **The request for the refresh is answered when all of it is done**, and an hour is the most for one table. A client or a gateway with a
  shorter time-out gets no answer, and the refresh goes on. The service answers its probes all the while and serves the bundle of before.
  Another refresh is `409 refresh-in-progress` meanwhile. On another replica it waits, for `engine.longestStepSeconds` and 30 seconds
  (150 seconds by default), and then fails with a `500`; send it again when the first one is done.
- **Do not restart the service meanwhile.** A replica that starts waits for the change before it serves a bundle, and so does every request
  to it, although `/ready` says that it is ready. The database does not notice at once that a replica is gone, and goes on with its change.
- **When a table is in use** for more than five seconds, the refresh is `409 refresh-in-progress` and names the table. The bundle that was
  served stays served. Send the refresh again. During these seconds whoever asks for the table after the refresh waits too.
- **A view over the column refuses the refresh** with `422 bundle-invalid`, which names the column and the view: drop the view, refresh, and
  create it again. A trigger, a policy, a function or a publication that uses the column does the same.
- **A connection of the worker that has read the column often** can get one error for its next read of it (`cached plan must not change
  result type`), and then reads on. When the key's column became wider, that read can be the one of a `decide`, which then fails: once for
  each such connection at the most. To avoid it, start the worker again after the change.
- **After the change** the service has the database count the statistics of these tables anew (`ANALYZE`). When that fails, the refresh is
  done all the same, and the log has a line at `WARN`: run it by hand.

The table is one of the places [where a candidate's key is kept](#where-a-candidates-key-is-kept).

| Column | |
|---|---|
| `run`, `step` | the run's id and the step's path |
| the recipe's key columns, `ordinal` | the candidate, and 0, 1, … among its rows; with `run` and `step` they are the key |
| `route` | empty for a refused candidate |
| `refused` | why it was refused, as `{"reason": …, "names": […]}` |
| `verdict_reason` | the `because` |
| the recipe's named values | |
| `as_of`, `written_at` | the run's start, and when the row was sent, the same for all rows of one request. **Both are in UTC**, in a column without a time zone |
| `parameters_fp`, `run_as` | the fingerprint of the recipe's parameters, and as whom it decided |

- **What it needs.** Without any one of these a `decide` fails:
  - a route for the storage in both `AUTOMATION_DOOR_ROUTES` and `AUTOMATION_DOOR_WRITE_ROUTES`, to the same database and not to a copy
    that lags behind it. Without a write route, or when no storage of the world may be written to for the entity, the step fails with
    `not-writable` and nothing is sent;
  - a read route whose connection finds the table by its name alone, because the read names no schema.
    [`worker-postgres`](worker-postgres.md) sets a connection's `default-schema` only when `read-only` is `false`, and it is `true`
    when it is not said. On a read-only connection the table is found only through the `search_path` of its database role: set it
    there, or lead the read route to the connection that writes;
  - the run's identity in `QUERY_ROW_WRITES_PRINCIPALS` of [`query`](query.md), which is asked as that identity, and a policy that lets it
    read and write the table;
  - the entity's package in `TRANSLATE_PLACED_PACKAGES` of [`translate`](translate.md): the recipe's own package with `.generated` behind
    it, and `automation.generated` for a recipe that declares none;
  - the rights of the database user behind the routes: when it is another one than the service's own, name it in `AUTOMATION_PG_DOOR_ROLE`,
    and the service grants it the use of the tables it creates.
- **A recipe of an older compiler** has a table without the columns `step` and `ordinal`. A workflow with it is
  `501 workflow_not_supported` until it is built again; with `verdicts.sink: direct` it is performed.
- **How a step's rows are replaced.** The service reads the rows that the step has, and one request deletes them and inserts the
  new ones, in one transaction. So a step that is entered again leaves exactly the rows of its last evaluation. A row is deleted only
  as it was read, by its key and its `written_at`.
- **How many rows.** The write of a step is one message, and so is the answer to it. A message between the services has at most
  `grpc.max-message-size-bytes`, 32 MiB unless you change it: see [The size of a message](#the-size-of-a-message).
  - **A `decide` may fill half of it.** Before its first send the service measures the request that would replace the rows of the
    step, which deletes and inserts each of them. When it is over half of the limit, the step fails before anything is sent, and the
    message names both sizes. So no verdicts are stored that a later entry of the step could not replace for their size.
  - **That is 16 MiB, or about 1,670 bytes a candidate at 9,999 candidates.** With the 13 columns of the sample recipe
    `release_stock_block` and short reasons a candidate takes about 870 bytes, 580 for the new row and 290 for the deleted one, so
    all 9,999 go in 8.5 MiB. Longer reasons and more columns take more. A letter outside ASCII, as `ž`, takes four bytes.
  - The rows that an earlier entry left can be more than this one gives. The real request is measured too, before each send, against
    the whole limit: over it nothing is sent, and the step fails with the size named.
  - The answer is about 45 % of the request for a recipe like the sample, and about 99 % for one with 200 integer columns. With more
    columns than that it can be the larger one, by an eighth at most, so a `decide` under the half still has room.
  - A `decide` that gives `query.maxLimit` rows (10,000) or more fails before anything is sent. In a table with `mode: all` one
    candidate can have several rows.
- **How long it takes.** With `query`, `dispatch` and `worker-postgres` on one machine, a request with 1,000 new rows took 2.2 s, and one
  that replaced 1,000 rows 1.8 s; with 3,000 rows it was 3.6 s and 4.7 s, with 9,999 rows 9.5 s and 13.4 s. That is one run of each. The
  services logged at INFO with a heap of 256 MiB each, `translate` ran inside the test's process, `validate` only gave back what it got,
  and the machine's load was between 6 and 10. A deployment takes longer. The step's time has to hold it, beside the evaluation.
- **When an answer is refused for its size**, on any of the ways between `automation`, `query`, `dispatch` and the worker, the step
  fails at once, with the size in its message, and the protocol has `no_answer` under `verdictTable`: the rows may be there.
- **When the answer is lost** it reads and sends again within the step's time, after 200 ms and then twice as long each time, up to 5 s.
  Each wait is up to half as long again, by chance, so steps that were refused together do not come back together. A database that is
  away is asked every 5 to 7.5 s by each step that waits. When the time is over, the step fails, and the protocol has `no_answer` under
  `verdictTable`: the rows may be there. A row that the database refuses undoes the whole request; it is sent once more. A refusal of the
  policy fails the step at once.
- **When `query` has no room for it** ([`query_unavailable`](query.md#room-for-large-requests)), nothing of it has run, and it is sent again
  with the same waits. When the step's time is over, the step fails.
- **When memory runs out while the rows are being written**, [the step fails](#when-memory-runs-out) and the protocol says nothing of
  the table: the rows may be there, as a copy of a decision that the journal does not have.
- **The table is a copy of the journal.** The run's result and `automation.ops` say whether a decision of a run stands. The rows are
  written before the step ends, so a run that was sealed in between, or whose step failed after it, can have rows of a decision that its
  result does not have. Nothing takes them back; when the step is entered again, its new rows replace them.
- **When two processes perform one step**, the later one ends it, and the request of the earlier one fails as soon as one of its
  keys is in the table. Only when none is can it still be written: then the table has, beside all the rows of the later one, rows for
  candidates that the later one did not decide. Two values of `written_at` for one `run` and `step` show it. When the later one has no
  verdict at all, only the rows of the earlier one are there, and only the run's result shows that they do not count.
- **Where the values travel.** The values of a verdict travel inside the plan of the row write, not as parameters beside it.
- **A dry run writes no rows.** Its decisions are in its result and its protocol.
- **Numbers.** A decimal with more than 15 significant digits fails the step: the table could not be given it exactly.

### Where a candidate's key is kept

Whoever has to delete what is known of a person or an order looks for its key in all of these places. The service deletes only
what the table says.

| Place | What can have the key |
|---|---|
| `automation.runs` | `key`, `result`, and `raw_call` of a [raw call](#a-direct-call). `port` and `business_key` of a run that is not a workflow's: what it was opened with. What the client chose itself: `request_id`, `origin`, `callback_address`, `callback_correlation` |
| `automation.effects` | `effect_detail`, and `verdicts`, which names up to 500 candidates. `output`, `error` and `sends`: what a step gave back, and what a target said, in its own words; a database names the key of a row that it refused. These three are emptied [with the run's protocol](#when-a-protocol-is-deleted) |
| `automation.verdict_rows` | a row for each verdict, with its candidate |
| `automation.review_items` | `candidate` of each decision that was [drawn for a person](#the-review-of-decisions), and `note`, a person's own text. An item whose time is over is not shown, and is still there |
| `automation.run_protocol` | what each step was given and what it read, the texts that an LLM was asked about among it, and the `note` of a review. [Deleted](#when-a-protocol-is-deleted) `retention.protocolDays` after the run's end. The table refuses any other deletion, unless the transaction says `SET LOCAL automation.retention = 'on'` |
| `automation.outbox` | `address` and `correlation`, as the client gave them |
| `automation.check_items` | `detail`: how a result differs from its [golden case](#a-check-of-golden-cases), with the values, and which records of a [golden set](#the-golden-set-of-an-llm-call) did not come or were too many, without their free texts. Emptied `retention.protocolDays` after the check's end; the runs of its cases go whole then |
| `automation.admission_refusals` | `key` and `request_id`. Deleted after `retention.protocolDays` |
| `automation.batch_rows` | only from an older version: the rows that a recipe's run wrote or would have written |
| `automation.run_route_rows` | only from an older version: the rows of each route of a recipe's run. Deleted with the run's protocol |
| the staging store | rows that were read, [for a time](#how-long-staged-rows-are-kept) |
| the model's verdict table | [every verdict](#the-verdict-table), and in the same database what the operations wrote |
| the LLM gateway | the prompt and the answer, in its prompt log when it has a database. A prompt has the values of the row it asks about |
| the client | the result that it fetched or was sent |
| the model repository | [a run that was taken as a golden case](#a-run-as-a-golden-case) |

A backup of any of them has it too, also of what the service has deleted since.

### The size of a message

`automation`, `query`, `dispatch`, `translate`, `validate` and the workers send each other messages of at most
`grpc.max-message-size-bytes`, 32 MiB (33,554,432 bytes) by default. A server refuses a larger request, and a client a larger answer.
What one message has to hold:

- **What a read answers.** A read under `query.maxLimit` rows comes from `worker-postgres` as one message. At 10,000 rows that is about
  3,300 bytes a row. One cell may have up to 8 MiB, the worker's own limit. It is not cut into smaller messages: the worker settles
  how many digits a number has by the first of them.
- **What a write of verdicts sends and is answered**: see [The verdict table](#the-verdict-table).

A read of a `decide`, a `call` of a query and a write of verdicts whose answer is too large end their step at once, and the message
names the size, as `a message of 40000123 bytes is over the limit of 33554432 bytes (grpc.max-message-size-bytes)`. In
`POST /automation/query` it is the code `message-too-large`. For a `call` the limit of the staging store, `staging.maxOutputBytes` with
16 MiB, comes first.

- **Raise it in all of these services or in none.** The smallest of them holds. In `automation` it is
  `AUTOMATION_GRPC_MAX_MESSAGE_SIZE_BYTES`. The other services have no environment variable for it: there it is set in the
  configuration file, or for a JVM service as a system property (`-Dgrpc.max-message-size-bytes=…` in `JAVA_TOOL_OPTIONS`). In
  `worker-polars` the key is `grpc.max-message-bytes`.
- **A lower limit in `translate` or `validate` is told in the same way.** `query` answers `detector_unavailable`,
  `translator_unavailable` or `validator_unavailable` with the size in the message, and the step ends at once. Only the call of a
  procedure is sent again, as often as its `retry` says. Nothing of a write has run then. A `query` from before this version gives no size, and the step is sent again until its time is over.
- **It costs memory.** Each of the services holds a whole message, often more than once, for each answer that is under way.
  - **`automation`'s chart sets the heap's share.** The memory limit is 1.5 GiB, and the heap gets 40 percent of it, about 595 MiB
    (`jvm.maxRamPercentage`). The share follows the limit: another limit gives another heap, and a pod without a limit takes its share
    of the whole node. The rest is for what lies outside the heap: the database that a decision is made in, and the buffers of
    messages on their way. A message is in the heap too while it becomes rows.
  - **It also sets the arenas of the C library to two** (`jvm.mallocArenas`, `MALLOC_ARENA_MAX`), which holds what is outside the heap. With
    30 percent for the heap and the library's own default a pod of 1.5 GiB came to its limit over twenty large decisions in a row. With two
    arenas and the same heap it stayed below 1.25 GiB, and with the chart's 40 percent below 1.35 GiB.
  - **The three values were measured together,** in the service's image with one CPU and a stand-in for `query`, most cases in one run. If
    you set a memory limit of your own, set the heap's share with it.
  - **What the pod holds.** About 412 MiB after its start, which is where the chart's request of 448 MiB comes from. In our runs it
    came to about 1.45 GiB under the largest decisions, file cache included, so an alert on its memory has to reckon with that.
  - **The charts of the services behind `query` set a share too.** `query` and `worker-postgres` give the heap 50 percent of their memory
    limit of 1 GiB, `translate`, `validate` and `dispatch` 40 percent, and all five use two arenas. Here too the values were measured
    together: with a memory limit of your own, set the share as well.
  - **What these five held with it.** Writing and replacing the verdicts of 9,999 candidates with up to 40 integer columns more than the
    sample recipe has, 51 columns together; four reads of 9,999 rows and about 33 MB each at the same time; and those four reads beside the
    widest write. It was measured in the services' images on arm64, with one CPU for each, a PostgreSQL database beside them and one
    caller, which sent what `automation` sends; `automation` itself was not part of it. With more callers at the same time most of eight
    such reads failed. Of large writes `query` takes as many as it has [room for](query.md#room-for-large-requests), and a step sends a
    refused one again. With the longer waits that `automation` had before, four of 14 MB at once were all written, within 64 seconds, and
    of eight five within the 120 seconds of a step: [the figures](query.md#large-calls-at-the-same-time).
  - **What sends large calls at the same time.** One replica sends the large writes of its decisions one after the other, for it makes
    [one large decision at a time](#large-decisions). Several replicas do not wait for each other, and the `call`s of queries are not held
    apart in one replica either. So with several replicas, or with workflows that read much by a `call`, start the large ones at
    different times.
  - **More than four large reads at once can end a pod of `query`, `dispatch` or `worker-postgres`,** and with it every call that is under
    way there. So keep to [four at once](query.md#large-calls-at-the-same-time). By default Java lets the buffers outside the heap grow as
    large as the heap. With a share of 40 or 50 percent the two together, and what Java holds beside them, can reach the memory limit. With
    the smaller heap before, single calls failed instead.
  - **What their pods hold.** Up to about 180 MiB after the start. With one caller up to about 900 MiB under the widest steps, and up to
    about 680 MiB still when the work is done; after the work of eight callers up to about 890 MiB. The charts' request is 512 MiB, so
    leave room on the node, or raise the request.
  - **Charts without a share** leave the heap at a quarter of the memory limit, 256 MiB of 1 GiB. `worker-mssql` is one of them, and it was
    not measured.
  - **A wide `decide` needs more than its message, also when it is under half of the limit.** Many small columns take many times their
    message in memory, in `automation` and in `query` alike. With a heap of 256 MiB a `decide` of 9,999 candidates ran out of memory in
    `query` with 20 more integer columns, and in `automation` with 40 more, a message of 16 MB.
  - **The rest of the process needs room beside the heap.** With one answer of 32 MiB on its way `automation` used about 430 MiB
    outside its heap, and more with each further answer at the same time. When the heap's share is too large, the kernel ends the pod,
    and with it every step that is under way.
  - **What `automation` did in a pod of 1 GiB**, the limit of its chart before, with that `decide` of 16 MB, a decision under evaluation and
    answers of 32 MiB at the same time, `query` a stand-in, one to three runs of each: with a quarter for the heap the writes failed for
    lack of memory; with 40 % all was done, with one such answer and with three; with half of it all was done with one or two answers, and
    with three the pod was ended in one of three runs. The runs with 40 % were two, one of each kind.
    In later runs, one of each share, four such answers came at once: the kernel ended the pod at 40, 35 and 33 %, and at 30 % the heap was
    too small for the write. So at 1 GiB none of these shares held every case. None was run there with two arenas.
  - **To set a share of your own**, set `jvm.maxRamPercentage` in the values of any of these services' charts. Or put
    `JDK_JAVA_OPTIONS` with `-XX:MaxRAMPercentage=…` in the chart's `extraEnv`: it replaces the chart's own whole. Not
    `JAVA_TOOL_OPTIONS`: the chart's config fragment sets that one when it is on. `query`'s chart fills `extraEnv` itself, and a
    values file replaces the list whole: copy its entries.
  - **Large reads add up in the heap as well.** With 256 MiB in every service, four answers of 27 MB at the same time went well and six did
    not, and of four answers of 33 MB two failed in `worker-postgres`.
- **Two clients keep the library's 4 MiB:** the workers' for `translate`, which carries one statement or one row at a time, and
  `automation`'s for `metadata`, which asks for the model's version. Neither carries a set of rows.

### A single recipe

A recipe can be asked for by itself, when it has a deployment of its own (`recipe:` in place of `workflow:`) and a `def grant` on
`recipe:` lets the caller in:

```json
{"recipe": "still_blocked", "requestId": "7f3a", "key": {"block_id": 1}}
```

It runs as a workflow of one `decide`, whose step has the path `decide`, and everything of [Decisions](#decisions) holds for it. A grant on a workflow
does not open a recipe, nor the other way.

- **The key** has all of the recipe's key columns, and the recipe decides for that candidate. With `{}` it decides for every
  candidate it finds. A part of the key is `422 key_invalid`. A decimal in it has at most 10 digits after the point and 28 before it.
- **The result** has `recipe` in place of `workflow`, and no `returned`: what the recipe decided is in `decisions` and `refused`. Its
  verdicts are not staged, so `staging.maxOutputBytes` is no limit for them.

### A trial on a preview

A person can try a workflow or a recipe of [their own preview](#who-refreshes-what) on live data before anybody approves it:

```json
{"recipe": "still_blocked", "requestId": "8c01", "key": {"block_id": 1}, "slot": "model/pricing/12", "dryRun": true}
```

`slot` is the branch of the preview; `main`, or no `slot`, is what is served. The client sends the person's own token in
`X-Ttr-On-Behalf-Of`.

- **It is a dry run without a callback.** Reads are made and decisions are taken; no write is sent, and its effect is `skipped`.
- **What is decided is the preview's; who may ask, and as whom the run reads, is the served bundle's.** The client, the grant, the
  deployment with its `run_as` and its deadline, and the identity all come from there, whatever the preview says of them. A
  workflow or a recipe without an enabled deployment in the served bundle cannot be tried: `404 workflow_unknown`.
- **No approval is asked of a piece the preview changed or added.** A piece that a workflow or a recipe of the served bundle uses
  too, as it is there, needs its approval as in every run, and so does the deployment. A rule set or a context that is served, but
  that nothing served uses, is asked for none when the preview begins to use it.
- **An LLM call may only go to a model that is asked already,** for a trial does send live texts. A call that the preview changed or added,
  or that nothing served uses, needs no approval when a served and approved call asks the same model; the prompt may be another. Otherwise
  the call needs its own approval, and without it the answer is `409 not_approved`, before anything is read or sent. So does a call whose
  model cannot be told. The names of the models are compared as the model repository writes them.
  **A first call to a new model** can be [approved](#an-approval) on the preview, when it has a golden set and a check that names the call, in `pieces` or in `measure`, has
  measured it. After that the model can be tried.
- **The run stays with the bundle the preview had.** A later refresh of the preview does not change it. A caller that wants to try
  exactly what it looked at sends that bundle's id as `bundleId`, and gets `409 preview_moved` when the preview has another one.
- **The result** has two more fields, `slot` and `bundleId`.
- **Only that person reads it.** The result, by run id or by request id, the cancel and [why not](#why-not) are answered to the client that
  asked, with the person's own token in `X-Ttr-On-Behalf-Of` again. Without it, or with somebody else's, the answer is the `404` of
  a request nobody made; with a token that no longer verifies it is `401`, for a run that is not there too. For a run that is no
  trial the header does not matter. An operator reads the protocol and `why` as of every run.
- **The request id** also belongs to the person: the same id from somebody else of the client is `409 request_id_conflict`.
  `slot` and `bundleId` are part of its content too.

#### Going back to a version without trials

Withdraw the stored trials first. Such a version does not know them, and would show each
one to every caller of its client. Version 0.12.0 performs no workflow, no
[recipe by itself](#a-single-recipe) and no [direct call](#a-direct-call): it can neither start one nor go on with one that is
under way.

1. Let nobody start a run, and let those under way end, trials included; one that takes long ends at its deadline, or when it is
   [cancelled](#the-cancel):
   `SELECT count(*) FROM automation.runs WHERE kind IN ('workflow', 'call', 'raw') AND sealed_at IS NULL` gives 0.
2. Stop all replicas, and ask for the count again. If it is not 0, start them again and go back to 1.
3. In the service's own database run
   `UPDATE automation.runs SET client = 'withdrawn ' || id || ' ' || client WHERE slot IS NOT NULL`.
4. Start the older version.

The runs and their protocols stay, but no client finds them again, also after a later update. The statement can be run again after
the next one. If step 3 was forgotten, it can be run while the older version is up; until then the trials are visible to every
caller of their client.

### A workflow's graph

`GET /automation/workflows/{name}/graph` answers what a drawing needs, from the compiled workflow alone. Cut short:

```json
{
  "bundleId": "…", "workflow": "release_order", "fingerprint": "sha256:…",
  "steps": [{"path": "blocks", "kind": "call", "name": "blocks", "operation": "read_blocks", "write": false},
            {"path": "per_block", "kind": "for_each", "name": "per_block", "item": "block"},
            {"path": "per_block/verdict", "kind": "decide", "name": "verdict", "loop": "per_block", "recipe": "still_blocked"},
            {"path": "ttr_return_1", "kind": "return"}],
  "edges": [{"from": "blocks", "to": "per_block", "kind": "next"},
            {"from": "per_block", "to": "per_block/verdict", "kind": "round"},
            {"from": "per_block", "to": "ttr_return_1", "kind": "next"},
            {"from": "blocks", "to": "per_block/verdict", "kind": "uses", "ref": "block.block_id"}]
}
```

- **A step** has its `path`, `kind` and `name`, and what it has of these: the `operation` and `write` of a call, `approval` when a
  person has to approve it, the `recipe` of a decision, the `workflow` of a `do`, the `item` of a loop, and the `loop` it stands in. A
  `do` names its workflow and has none of that one's steps: ask for the graph of that workflow.
- **An edge** is of one of four kinds. `next` leads to the step that follows. `branch` leads from an `if` or a `switch` into a branch, or
  past one that is empty, with its name in `branch` and in `value` the value that takes it. `round` leads from a loop into the first step of
  its round. `uses` leads from the step that answered a value to the one that reads it, with the reference in `ref`; what is read of the
  request has no edge. A `return` and a `fail` lead nowhere.
- **A path is the journal's**, but for the number of a round: `per_block/verdict` here is `per_block[2]/verdict` in a run. So the
  steps of a run can be laid over the drawing.
- No statement, no prompt and no expression is in it.

**Which bundle.** Without a query, or with `slot=main`, it is what is served; with the branch of a preview that preview; with `runId`
the bundle the run was pinned to, also when another one is served by now. A `slot` and a `runId` together are `400 bad-request`,
and so is any other name in the query.

| Who | sees |
|---|---|
| a role in `ops.roles` | every slot, and the bundle of every run |
| a role in `ops.approveRoles` | every slot, and no run's bundle |
| the person a preview is of, by their own token or through a client that may ask for them | that preview. Any other slot is `404 slot_unknown` for them, whether there is one or not |
| the person of [a trial](#a-trial-on-a-preview), through the client that asked for it | the bundle of that run. Any other run is `404 request_unknown` for them |
| everybody else | nothing: `403 identity` for what is served |

`404 workflow_unknown`: the bundle has no workflow of this name. `404 bundle_unknown`: the run's bundle is no longer kept; its files go some
time after nothing has used them. `422 bundle-invalid`: its files are there, and this version of the service does not take them; `diagnostics`
says why. An operator who looks at a preview does not keep it longer.

### The table of a rule set

`GET /automation/rule-sets/{name}/table` answers what a rule set decides by, so that whoever approves a decision or asks about one can
read it:

```json
{
  "bundleId": "…", "ruleSet": "line_band", "fingerprint": "sha256:…",
  "table": {
    "inputs": [{"name": "quantity", "type": "int", "set": false}, {"name": "low", "type": "int", "set": false},
               {"name": "high", "type": "int", "set": false}],
    "columns": ["quantity"],
    "mode": "exclusive",
    "rows": [{"row": 1, "cells": ["< low"], "route": "short", "because": "{quantity} is under {low}"},
             {"row": 2, "cells": ["> high"], "route": "over", "because": "{quantity} is over {high}",
              "values": [{"name": "too_many", "value": "quantity - high"}]}]
  }
}
```

- **`table`** is what the compiler wrote into the recipes that use the rule set, handed on as it is; the schema of the manifest
  (`ruleTable`) describes each field. `row` is the number that a verdict and its explanation have; a verdict by `otherwise` has the one
  after the last row. Beside what is above it can have `bindings`, `otherwise`, and `"form": "if"` for the branches of an `if`: then a row
  has its condition as the one cell, and `columns` is empty.
- **It has the rules, and no value of a deployment:** a parameter stands there by its name. It says nothing of a file or a line.
- A recipe that decides by a `switch` of its own uses no rule set, and that table is not here.

Which bundle it is, and who may see it, is as for [a workflow's graph](#a-workflows-graph). Whoever may not see the bundle is told
that, and not whether the rule set is in it.

| Status, code | When |
|---|---|
| `404 rule_set_unknown` | no recipe of the bundle uses a rule set of this name. So it is too for one that stands in the repository and that no recipe uses |
| `409 table_not_available` | the recipes that use it were compiled by a compiler before 0.23.4, which wrote no table: `detail.recipes` names them. **Compile one of them again.** Writing the table moves no fingerprint of a recipe, so it asks for no new approval by itself |
| `409 table_not_available`, with `detail.fingerprints` | the recipes were compiled with different texts of the rule set, one before a change of it and one after: `detail.fingerprints` has the recipes of each text. **Compile all of `detail.recipes` again** |

The bundle of a run is kept as it was. So a `409` for a `runId` stays, whatever is compiled later.

### The instances

For a role in `ops.roles`; everybody else gets `403 identity`. Both routes read the ledger and the journal, so every replica answers
the same. `GET /automation/instances` answers `{"instances": […], "next": "…"}`, the runs of workflows, of single recipes and of
direct calls:

```json
{"runId": "…", "workflow": "release_all", "state": "running", "client": "chat", "requestId": "…", "key": {"order": 3},
 "origin": "…", "dryRun": false, "startedAt": "…", "deadline": "…",
 "step": {"path": "per_block[2]/lines/seen", "kind": "call", "since": "…", "replica": "automation-0"}}
```

- **`step`** is where a running run is, and since when. In a loop or a `do` several steps are begun, one in the other; this is the innermost.
  A run between two steps has none. `replica` began that step.
- **`state`** is `running`, or the end: `done`, `partial` or `failed`. A run that has ended has `sealedAt`, and one that failed the
  `failure` of its result. `cancelled` is there when somebody asked for its end.
- **Filters:** `state`, `workflow` (also the name of a recipe or of a direct call's operation), `origin`, `dryRun`, and `from` and `to` for the
  start, each a time with its offset; `to` itself is not in it. [Trials](#a-trial-on-a-preview) are listed only with their `slot`.
  A name that is none of these is `400 bad-request`, for otherwise a slip would list everything.
- **Pages:** `limit` runs, 50 without it and at most 200. `next` is there when there may be more: give it as `cursor` with the same filters.
  One page looks at 5 000 runs, those of its time and for `state=running` only the running ones, and asks the other filters of these. So with
  a filter that few runs meet **a page can be short or empty and still have a `next`**: go on until there is none, or name the time with `from`.
  A run that begins meanwhile is newer than the page and moves nothing; ask without a cursor to see it.

`GET /automation/instances/{runId}` answers the same for one run, with `steps` in the order they began: `path`, `kind`, `operation`,
`write`, `state`, `effect`, `heldBy`, `attempt`, `startedAt`, `finishedAt`, `replica`, and of one that failed the `failure`, with the
service's own sentence. Of a run with more than 5 000 steps the first 5 000 are there, and `"more": true`. **No row, no output and nothing of the request but its key is in it**; those are in
[the protocol](#the-protocol-of-a-workflow-run). `404 request_unknown`: there is no such run.

The migration that comes with this builds two indexes on the ledger's table of runs. Nothing can write to it
meanwhile, so a service with very many runs is updated when little is asked of it.

### The review of decisions

The `review` of a deployment says for which routes a person looks at a share of the decisions: `review: { release: released_sample }`
names, for the route `release`, the parameter that holds the share. When a run has ended, the service draws from its decisions, and a
person with a role in `ops.reviewRoles` says of each drawn one whether it was right. **A verdict is a record. Nothing that the run did
changes by it.**

```json
{"itemId": "…", "runId": "…", "workflow": "release_all", "step": "per_block[2]/verdict", "candidate": {"block_id": 7},
 "route": "release", "because": "every line is in stock", "decisions": [{"route": "release", "because": "every line is in stock"}],
 "rate": 0.05, "drawnAt": "…", "keptUntil": "…"}
```

- **The share** is a decimal from 0 to 1 with four digits at most. A commit with another value, or without the parameter, is refused with
  `422 bundle-invalid`, and so is one where two packages define a parameter of that name, also with the same value. The value is in the
  fingerprint of the deployment: whoever approves the deployment approves the share. A run is drawn from by the share of its admission,
  whatever is served when it ends.
- **The route** is one that the deployed recipe decides, or one of the recipes that the workflow asks, also in a branch, in a loop and in the
  workflows that it runs. A commit with any other is refused with `422 bundle-invalid`, and the message lists the routes there are. Nothing is
  said while one of these pieces is not loaded. A commit that an earlier version took in stays, and of such a route nothing is drawn.
- **From which runs.** All that have ended, also failed, partial and cancelled ones, and those of a single recipe. The decisions in a
  round and in a workflow that the run calls belong to it, and go by the `review` of the run's own deployment. Nothing is drawn from a dry
  run, a trial, or a run that an older version admitted.
- **One item for a candidate of a step.** When the candidate got several routes, the one with the highest share counts, the first of equal
  ones; `decisions` has them all. The filter `route` goes by the item's own `route`. A refused candidate has no route and is not drawn.
- **The draw is no chance; everybody can compute it.** Take the text `<run id>`, a line feed, `<step>`, a line feed, `<candidate hash>`,
  without one at its end; the hash is `candidate_hash` of the entity `decision`. The first 8 bytes of its SHA-256 are a number without a
  sign, the highest byte first. The decision is drawn when that number modulo 10 000 is less than the share times 10 000.
  The draw makes the end of a run a little longer: with 100,000 decisions by 0.6 seconds, and by 1.6 seconds when every one is drawn.
- **The list** has the newest first, `limit` items, 50 without it and at most 200. `workflow` is also the name of a recipe. A name that is
  none of the five is `400 bad-request`. Go on with `next` as `cursor` and the same filters. One page looks at 5 000 items and asks `workflow`
  and `route` of these, so **a page can be short or empty and still have a `next`**.
- **The verdict is given once.** The same verdict by the same person again is `200` with what is stored, the first `note` too. Any other is
  `409 review_done`, and `detail` has the `verdict`, the `reviewer` and `at`. The person is who the realm says, not the user name.
- **A person gives it,** with their own token or through a client that may ask for them. A client that asks for nobody reads the list, and
  its verdict is `403 identity`.
- **How long.** Until `keptUntil`, which is the end of the run and `retention.protocolDays` as they were then. After it the item is in no
  list and its verdict is `404 request_unknown`, as for an id that nobody has. The service does not delete it, nor its `note`; the
  `note` in the run's protocol goes [with the protocol](#when-a-protocol-is-deleted).
- **Who reads what.** An item shows the candidate's key and `because`. The values behind a decision are in the protocol and in
  [why not](#why-not), which need a role in `ops.roles`: give the reviewers that role too when they are to look there. The other way
  round, whoever has `ops.roles` reads the verdicts with their notes in the protocol.
- **While the service is paused** a verdict is taken: it writes nothing outside the ledger.

### Why not

`GET /automation/runs/{runId}/steps/{path}/why?key={"block_id":1}` (the key percent-encoded, as are a `/`, a `[` and a `]` in the path) answers for a candidate that a `decide` decided about,
in a workflow or by itself. With a key that is the one candidate it was asked for; without one it is any that it found:

```json
{
  "run": "…", "step": "decide", "key": {"block_id": 1},
  "decisions": [{"recipe": "still_blocked", "candidate": {"block_id": 1}, "route": "blocked", "because": "…", "values": {}}],
  "refused": [],
  "explain": {"bindings": [], "tables": [{"table": "block_state", "mode": "exclusive", "rows": [{"row": 1, "fired": true}]}]}
}
```

`decisions` and `refused` are as in the result, but without the `remarks` of [what an LLM was asked](#what-an-llm-is-asked): in a table with `mode: all` there is one verdict for each row that matched. `explain` has every row of
the table; for one that did not fire, the first cell that failed and the value it met. The decision is made again by the statement of the bundle the run
is pinned to, over the rows that [were kept](#decisions): with a key in the protocol, without one in the staging store. Nothing is read from a database of the data, so the answer explains the
decision that was made, and not one on the data of today.

| Status, code | When |
|---|---|
| `403 identity` | the caller has no role in `ops.roles` and sends no token of a person, whatever the run. With such a token [the person's role](#identity) is the one that counts |
| `404 request_unknown` | a person's token was sent, and the run is no [trial](#a-trial-on-a-preview) of theirs by this client, or there is none |
| `400 bad-request` | `key` is missing or is no JSON object |
| `404 step_unknown` | the run has no decision at this path |
| `404 candidate_unknown` | the step decided for another key, or found no candidate with this one. A key is compared by value: a time is the same with another offset, and a text with the blanks of a fixed width |
| `410 protocol-expired` | the run ended `retention.protocolDays` ago or longer, or [its protocol is deleted](#when-a-protocol-is-deleted). The role is asked first; a run that has not ended does not expire |
| `503 why_busy` | the replica answers another such question at this moment, or [a golden case](#a-run-as-a-golden-case); or the rows are more than 1 MiB as they are stored, and the [place of a large decision](#large-decisions) is taken. `Retry-After` says when to ask again; a large decision can take minutes |
| `409 inputs_not_kept` | the rows were not kept: they were larger than `staging.maxOutputBytes`, or by a key more than 500,000 values; the staging store did not take them, or the service had no memory left to write them; or the decision had no key and was made by a version that did not keep them. So it is too for a decision that read nothing: its key had no value, or the step was held, by the deadline, a cancel or the pause, before it began |
| `410 staging-released` | the decision had no key, and its rows [are no longer there](#how-long-staged-rows-are-kept) |
| `503 connector-unavailable` | the decision had no key, and the staging store cannot be reached. The rows may still be there: ask again, after `Retry-After` |

### A run as a golden case

`GET /automation/requests/{runId}/case` answers a dry run of a workflow or of a single recipe with everything that it takes to
check the same piece again without a database:

```json
{
  "piece": {"kind": "workflow", "name": "try_block", "fingerprint": "sha256:…"},
  "request": {"requestId": "7f3a", "workflow": "try_block", "key": {"block": 7}, "dryRun": true},
  "asOf": "2026-03-02T09:15:00.123456Z",
  "responses": {
    "blocks": {"rows": [{"block_id": 7, "block_type": "payment"}]},
    "verdict": {"reads": {"p_4f798033": [{"block_id": 7, "order_number": 10, "state": "active"}]}},
    "release": {"outcome": null},
    "lines": {"reads": {"p_5b1c2f0a": [{"line_id": 1, "quantity": 5}]}, "afterSkippedWrite": true}
  },
  "result": {
    "status": "done", "returned": {"route": "active", "because": "the block is active"},
    "decisions": [{"step": "verdict", "recipe": "still_blocked", "candidate": {"block_id": 7}, "route": "active", "because": "the block is active", "values": {}}],
    "refused": [], "effects": [{"step": "release", "operation": "release_order_block", "effect": "skipped"}], "failure": null
  }
}
```

- **`request`** is what was sent, without who sent it and without its `callback`, whose address can hold a secret.
- **`responses`** has an entry for each step that asked somebody: a `call` that read has its `rows`; a `decide` has the rows of each part it
  `reads`, and not those of [a set it is given](#a-decision-over-a-set), which stand under the step that answered them; a write has `"outcome": null`, because a dry run does not send it: whoever keeps the case writes the outcome to check it with.
  A step that only computes has none, nor has a write that [a person has to approve](#a-write-that-a-person-has-to-approve): the result has its values.
  What an LLM answered is there without the prompt: of a `call` as its `rows`, and of a `decide` beside `reads`, as
  `"answers": {"<relation>": {"rows": […]}}`, the rows as the rule set read them; the rows that it was asked about stand in `reads`.
  So a check of the case asks no LLM. **A run of 0.14.0 or 0.15.0 did not keep the rows that only an LLM was asked
  about. A case of it lacks them, also when a later version makes the case, and its check fails with "it has no read": make a new run
  and take its case.** A row has its values by the names of the columns, each written as in the protocol.
  Rows that were read after a write was skipped have `"afterSkippedWrite": true` beside them: with the write done they might have been others.
- **`asOf`** is when the run started. Its decisions took this as the time, and a check of the case has to do so too.
- **`result`** is the run's: the end, what was returned, the decisions, the refusals and the effects, and the `rounds` when it had some.
- **A case holds what the piece decides.** So a run that failed has one only when the piece itself said so: by a `fail` of its text, because
  its candidates were refused, or because there was none. Every other failed run has none: one that was cancelled, ran out of its time or
  was ended by the pause, and one in which a step failed, be it by a database, the staging store, a lack of memory or an expression that
  has no value. So it is too for a run that came to its end and had a round that failed in such a way.
  A decision whose key has no value reads nothing, so a run that ended there has none either.
- **Who reads it.** Who may ask [why not](#why-not): a caller with a role in `ops.roles`, and of [a trial](#a-trial-on-a-preview) also its person, with
  their token. The client that made the request reads the result and not the case, which has rows as the deployment's identity read
  them. **It holds live data**: where it is kept, and who reads it there, is up to whoever keeps it.
- **One at a time.** A replica makes one case or answers one "why not" at a time, and needs the place of a large decision too when the
  rows of the run are together more than 1 MiB as they are stored.

| Status, code | When |
|---|---|
| `403 identity`, `404 request_unknown` | as for [why not](#why-not) |
| `503 why_busy` | another case is made or another question answered at this moment, or the place of a large decision is taken; with `Retry-After` |
| `409 case_not_available` | the run has not ended, was not a dry one, is a [direct call](#a-direct-call), or failed by something else than what the piece decides: a cancel, the end of its time, the pause or a step that failed, also in a round of a loop; a step of it has no answer; or the case is larger than `staging.maxOutputBytes`. The message says which, with the step or the size |
| `409 inputs_not_kept` | the rows of a decision were not kept, for the reasons under [Why not](#why-not), or what an LLM was asked for it was too large to be kept |
| `410 staging-released` | what a step read [is no longer there](#how-long-staged-rows-are-kept) |
| `410 protocol-expired` | the run ended `retention.protocolDays` ago or longer, or [its protocol is deleted](#when-a-protocol-is-deleted) |
| `503 connector-unavailable` | the staging store cannot be reached; with `Retry-After` |

### A check of golden cases

A golden case is [what a dry run was answered](#a-run-as-a-golden-case), with the outcomes of its writes and the result that is
expected. It travels with the piece, in the `tests/` of its bundle. A check runs the cases again and says which of them still come out:

```json
{"slot": "model/pricing/12", "pieces": ["recipe:still_blocked", "workflow:try_block"]}
```

- **`slot`** is `main` or the branch of a preview. The check is of the bundle that the slot has at this moment; a refresh changes nothing for it.
- **`pieces`** names recipes, workflows and LLM calls with their kind. Without it the service takes every piece that `main` does not
  have so: with another text, other values or another sentence behind `because:`, new, or using such a piece, to any depth. It also takes each piece whose own cases or
  golden set `main` does not have so, also when they are gone, and each recipe and workflow that another version of the compiler has
  built: the SQL of its rules can be another then, though no text has moved and no approval is asked. For that alone no golden set is measured.
  So after an update of the compiler `withoutCases` names every recipe and workflow that has no case, and `ttrp checks` does not end with 0
  until each has one. When nothing differs, the check is `done` with empty lists.
- **`measure`** names LLM calls whose [golden sets](#the-golden-set-of-an-llm-call) are to be measured beside the pieces that the service
  finds, changed or not: `{"slot": "model/pricing/12", "measure": [{"llmCall": "order_remark_type", "model": "small-7"}]}`. It goes only
  without `pieces`. An entry lets the texts go to its model, and what is measured already is not sent again, so a
  pipeline can send the same entries each time. While a change of the model is on its way, name the call twice, once with each. An entry for
  a call that the slot does not have is `404 piece_unknown`: take it out with the change that removes the call.
- **While no `main` is served,** no preview is checked: `503 bundle_not_loaded`.
- **One check at a time for a slot.** The same question while it runs answers the id of the running one. With other pieces or other entries of `measure`, or after
  the slot got another bundle, it is `409 check_running` with that id in `detail.checkId`.

The answer has `state`, `running` or `done`, and `bundleId`. When it is done:

```json
{
  "state": "done", "bundleId": "…",
  "cases": [
    {"piece": "recipe:still_blocked", "fingerprint": "sha256:…", "case": "an active block", "passed": true, "diff": {}},
    {"piece": "recipe:still_blocked", "fingerprint": "sha256:…", "case": "a removed block", "passed": false,
     "diff": {"decisions": [{"step": "decide", "key": {"block_id": 8}, "field": "route", "expected": "removed", "came": "active"}]}}
  ],
  "withoutCases": ["workflow:try_block"],
  "notRead": [],
  "scores": []
}
```

- **Nothing leaves the service** for a case. It is carried out by the same engine and the same steps as any run, but every read, every
  write and every question to an LLM is answered from the case. Only the texts of a golden set go to the LLM gateway, see below. No client is told, and no route shows the run, not to an operator either.
- **`passed`** is `true` when the result is the expected one, and `false` when it differs or the case has no answer for a step that the
  run came to; then `reason` says which. It is `null`, with a `reason`, when something else than the piece ended the run: its deadline, the
  pause, a lack of memory, or the staging store. Such a case has not passed.
- **`diff`** has the differences by the parts of the result. Of a text it says only that it differs, for a text can be a row's. The
  order of decisions, refusals, effects and rounds does not count, and one more than expected is a difference. A sentence that is
  the service's own is not compared.
- **`withoutCases`** names the pieces that the check was to look at and that have no case. They are not passed.
- **`notRead`** names those of them that lack no case: this version cannot read their bundle, which has another version or is of a kind
  that is not known here, and the check has not looked into it. Update the service, or compile the piece again. Only a check without
  `pieces` finds them. One that `main` has with the same manifest has not changed and is not named, so an old bundle that nobody
  touches does not stand in every check. The `warnings` of the refresh name each of them and say why.
- **`readsByColumns`** is there when a changed statement gave a read another name. The case's read with exactly the same
  columns was taken then, `{"step", "read", "from"}`: such a case says what the rules do with those rows, and nothing about the changed statement.
- **What a write gave back** has the types that the operation declares: a day is `2026-01-31`, and a decimal has no more digits than its
  column. A case that has an output wrong, or one that the operation does not have, fails, and `reason` names it. When the code
  means done, the case says every output, with `null` for one that had no value. The code itself stands at `code`.
- **A case runs the piece that the top of its file names.** One whose request names another piece fails, and so does a file that this version cannot read.
- **`scores`** has how an LLM call did on [its golden set](#the-golden-set-of-an-llm-call). A call without one stands under `withoutCases`.
- **How long it takes.** `checks.parallel` cases run at once, in all replicas together, beside the live runs. When a replica ends, the others go on.
  One thing holds all checks up: a machine that vanishes without closing its connections, in the few milliseconds in which it starts a
  case. PostgreSQL notices the dead connection by its `tcp_keepalives_idle`, with the defaults of Linux after about two hours. A lower
  `tcp_keepalives_idle` shortens that. Meanwhile each start of a case fails after 150 seconds with a warning in the log, and after three of
  them the case ends without a verdict. Live runs go on.
- **How long it is kept.** The runs and the `diff` go `retention.protocolDays` after the check's end, by the same number as
  [a protocol](#when-a-protocol-is-deleted): a new one deletes nothing for seven days. What passed stays,
  and a case that did not says that its differences were deleted.

| Status, code | When |
|---|---|
| `403 identity` | the caller has no role in `ops.checkRoles` |
| `400 bad-request` | the body has another field, no `slot`, an empty `pieces` or `measure` or both of them, a name without its kind, or an entry of `measure` without its call or its model |
| `404 slot_unknown`, `404 piece_unknown` | there is no such preview, or the slot does not have this piece or this LLM call |
| `503 bundle_not_loaded` | the replica serves no `main`; with `Retry-After` |
| `409 check_running` | another check of the slot runs |
| `404 check_unknown` | there is no such check, or it is not for this caller |

#### The golden set of an LLM call

A golden set is a list of texts, each with the records that the call should answer. It travels in the `tests/` of a recipe or a workflow
that asks the call. A check asks an LLM about every text of it, with the prompt, the model and the schema that a run has and as many
sends as the call declares, and counts the texts that were answered as expected:

```json
{"llmCall": "order_remark_type", "fingerprint": "sha256:…", "goldenSet": "sha256:…", "form": "sha256:…",
 "cases": 10, "right": 8, "score": 0.8, "models": ["small-7"],
 "wrong": [
   {"case": "asks to wait", "missing": [{"remark_type": "hold"}], "surplus": [{"remark_type": "no_request"}]},
   {"case": "two wishes at once", "missing": [{"remark_type": "change_order"}], "unfit": true}
 ]}
```

- **When a text is right.** The records are the expected ones, in any order and each as often. Numbers count by their value, so `5.00` is
  `5`, and in a free text one blank is as good as several. An answer that does not fit the schema is wrong (`unfit`), and so is a text
  that the gateway or a provider refuses with `400` (`refused`): a run would fail at both. A blank text is not sent, as in a run, and its
  answer is `unknown`.
- **What it says of a wrong one.** `missing` has the records that were expected and did not come, `surplus` those that came instead. A free text is
  a part of the set's own text, so it is left out, and `textsDiffer` says that it was another one.
- **Without a score** `score` is `null`, and `reason` says why: the gateway did not answer or its budget is used up, every text was
  refused, the set was not finished in `checks.scoreTimeout`, or a case can never be right. Such a case is found before anything is sent.
- **Which model the texts go to.** Without being asked the service sends them only to a model that an approved LLM call of the served
  bundle asks. For any other the entry has a `reason`, and nothing is sent. Whoever names the call in `pieces` lets its texts go to that
  model, approved or not. An entry of `measure` does so for the model that it names: when the call asks another one, nothing is sent and
  `reason` has both. It takes nothing away: a model that an approved call asks is asked as without the entry.
- **What is measured already.** For a call of `measure` the last score that a finished check of any slot has measured itself is taken over, for
  each set by itself, when the text of the call, the set and the `form` are the same. The last is that of the check that began last, and
  a score that was taken over is never the source of another. Then nothing is sent, whatever model the entry names, and the score has
  `checkId`, the check that measured it. Which texts were `wrong` is in that check's answer, for whoever may read that check. A score that
  is taken over counts for `passed` and for an approval like any other. A call in `pieces`, and a changed one that no entry names, is measured each time; so name
  it in `pieces` when you want a new number, for instance after the provider has changed the model behind its name.
- **`passed` for an LLM call** is a finished measurement of each of its sets, whatever the number is. Whether it is enough says the person
  who [approves](#an-approval) the call.
- **One entry for each set and each `form`.** The form is the checksum of the schema that is sent. A recipe's is as old as its bundle and
  a workflow's as old as the service, so one call can have two.
- **A second measurement can give another number,** for the service sets no temperature. What the gateway keeps is passed by
  (`X-Gateway-Cache: bypass`); a gateway that does not know this header can answer from it.
- **How fast it goes.** Every replica measures one set at a time and sends at most `checks.scorePerMinute` texts in a minute, for the
  gateway's limit is the team's and the live runs have it too. Two replicas together send twice as many. After a `429` it waits as long as the gateway says.
- **When a replica ends** another one measures the set again from its beginning, three times at most. A replica that is stopped in the
  ordinary way gives its set back, and that does not count.
- **At the gateway** the calls have `X-Call-Purpose: automation-check` and the check's id in `X-Turn-Ref`. If the gateway keeps a log of prompts, the texts of the set are in it.
- **How long it is kept.** `wrong` goes with the `diff` of the cases, `retention.protocolDays` after the check's end. The score stays.

#### Going back to a version without checks

An older version does not know the runs of a check, and goes on with one that is under way as with any other dry run. It writes nothing, but
it can send the case's text to the LLM gateway, and the newer version then judges the case by that answer, so a right piece can be called wrong.

1. Stop all replicas.
2. Wait for `checks.caseTimeout`, two minutes unless you have changed it. No case may take longer, and once its time is over no version
   performs a step of it.
3. Start the older version.

After the next update a case that was under way has no verdict, and those that had not started are run then.

### How long staged rows are kept

The rows that a `call` read, and those that a decision without a key was made from, are in the staging store. They are released:

| Run | When |
|---|---|
| a dry run, a trial and the case of a check included | `retention.stagingHours` after its start, however it ended, and not before `retention.graceHours` after its end |
| any other that ended well | `retention.graceHours` after its end, or `retention.stagingHours` after its start if that is earlier |
| any other that failed | `retention.stagingHours` after its start |
| one that has not ended | `retention.stagingHours` after its deadline |

With `redis` each object also goes by itself `staging.expiryHours` after it was written, whatever the run does.

### What a run was performed from

The section `pins` of a workflow run's protocol has the bundle, the release of the service, and every piece the run uses with its
fingerprint, who approved it and when. An operation or a list is not approved by itself and is named without an approval.

### The protocol of a workflow run

`GET /automation/runs/{id}/protocol` answers `{run, sections, schema}` with the schema `protocol/v2`. `sections` always has
these seven, in this order. Each is a list of `{seq, at, payload}` by `seq`, and an empty list when there is nothing in it.

| Section | What it has |
|---|---|
| `request` | what was asked: the client, the request id, the workflow and the key (of a direct call `call` with its `args`, or `raw` with the body, in their place); the deployment, the origin and the callback where the request has them; the user who takes part in the run; of a trial the `slot`, the `bundleId` if it was sent, and the user whose trial it is. `dryRun` is in `admission` |
| `admission` | who was let in, by which grant, and to which settings |
| `cancel` | who asked for the cancel of the running run, and when |
| `pins` | what the run is performed from |
| `step` | each step's end, and that of each round of a loop with its item; for a `let`, an `if`, a `switch`, a `do`, a loop, a call or a decision also what it read and what came of it. An `other_entry` is what another entry into the same step met, in another replica or in the same one |
| `result` | the result, as the client reads it |
| `addendum` | what came after the end: a `late_answer`, a cancel, each attempt of a [`callback`](#the-callback), and each verdict of a [`review`](#the-review-of-decisions) with its item, the person and their note |

- **Who reads it.** A caller with a role in `ops.roles`, whoever started the run. Everybody else gets the same `403 identity` as for
  a run that does not exist, also the client that asked for the run. **The entries are answered as they are stored: texts of
  databases and services can name a host or a schema.** The address of a callback is kept and shown whole in `request`; one
  that an older version took can have a query.
- **The link in the result.** `protocol` in every result is the path of this document. It is for an operator: a client without
  the role that follows it gets the `403`.
- **The times.** `at` is when the entry was written, with the run locked, so the times tell what came first across the sections, and
  nothing in `addendum` is earlier than the run's end. In entries written before this version `at` is when their transaction began.
- **How long.** Until `retention.protocolDays` after the run's end, then `410 protocol-expired`, and the service
  [deletes it](#when-a-protocol-is-deleted). What is noted after the end does not prolong it. A run that has not ended is answered with
  what is there so far.

### When a protocol is deleted

When `retention.protocolDays` are over since a run's end, the service deletes the run's protocol. Each replica looks every
15 seconds and deletes in small portions, the runs that ended first in front.

| Goes | Stays |
|---|---|
| the protocol, `automation.run_protocol` | the run, `automation.runs`, with its key and its `result` |
| what each step gave back, and what a target said: `output`, `error` and `sends` of `automation.effects` | every step with its effect, its times and the kind and code of a failure |
| the rows of the routes of an older version, `automation.run_route_rows` | the verdicts, the reviews with their notes, the callbacks |

- **What still answers.** A request that is repeated gets its run and its result as before, [the operator's lists](#the-operators-lists)
  are the same, and so is the view of one run, but for the sentence of a step that failed: `failure` has its `kind` only, and a step
  that failed under a version before 0.13.0 has no `failure` any more. The status of a run of an older version no longer says how many
  rows each route had.
- **What is `410 protocol-expired`:** the protocol, [the golden case](#a-run-as-a-golden-case) and [why not](#why-not), and a
  `POST /automation/query` that is repeated with its `idempotencyKey`: take a new one. Once the protocol is deleted the message has the
  day, and a larger number does not bring it back.
- **What is not deleted yet.** A run that has not ended, however old it is, and one whose [callback](#the-callback) is still to be sent, for
  each attempt is noted there. A run of an older version of which no end is stored keeps its protocol too.
- **Of a [check](#a-check-of-golden-cases) the runs go whole,** when the time is over since the check's end. The check and its verdicts stay.
- **A new number stands for seven days before it deletes anything,** a refused request and the runs of a check too, so that a wrong
  one can be put right. The first start with a version that deletes counts as a new number. The days are those on which a replica with that number ran: when none
  did for longer than about a day, the seven days are longer by that time. **Where a law or a contract says after how many days a
  protocol has to be gone, set the number at least seven days lower.** The way to the protocol closes at once by the new number.
- **All replicas have to have one number.** The one that was started last with a number of its own puts it into the ledger. A replica with
  another number deletes nothing and says so in its log each day, with both numbers. If its own is the right one, start it again.
- **What the log says.** Each start says how many days hold, how many protocols are due, and before which time none goes; in the
  seven days one line each day says it too. The gauge `automation_protocols_due` is the number of protocols that are over their time and
  still there. In the seven days it can be more than 0, and after them it should come back to 0.
- **There is no way back but a backup,** and a backup has what was deleted for as long as it is kept itself. The database's files
  do not get smaller: PostgreSQL uses the space again for new rows.

## The served bundle

A refresh reads git in the one replica it reaches. That replica stores the files the bundle is loaded from
(`automation.bundle_files`, with their sha256) and moves a shared slot (`automation.served_bundles`). Every replica reads the
slot before it admits a request and loads a new bundle from the stored files. If a bundle does not load on a replica, it
goes on with the one it has, reports `refreshFailed` and tries again.

A start takes the bundle the slot names, and git is read only when there is none for the configured branch, or it does not load.
**A restart does not pick up a newer commit**; that takes a refresh or the poll. There is one exception: a new version of the service can
refuse a model that an older one took. When the bundle in the slot does not load for that reason, the start reads the branch's latest
commit from git. When that is refused too, the replica serves nothing, and every request is `503 bundle_not_loaded` until a refresh or the
poll loads a repaired commit. So **repair the model before the update, while the older version still runs.**

A preview has a slot of its own, and its owner can use it on every replica.

The stored files of a bundle go a day after it was last served or used, unless an unfinished run was started with it. A run
keeps the bundle it was started with until it ends, also after a refresh.

A bad commit takes no replica out: `/ready` stays `UP`, `/automation/health` shows `refreshFailed`, and
`automation_refresh_total` counts by `outcome`: `loaded`, `unchanged`, the error code of a refresh that failed, or
`not-followed` each time a replica could not load what the others serve.

### What is loaded

A commit has one bundle per named piece, `automation/<name>/<name>.bundle/`. The service reads **version 5** of its
`manifest.json`: of every kind the common fields, and every file against its `sha256`; of `kind: workflow` also the steps, and of `kind: recipe` the
parts and the decision.

A bundle of **another version is passed over**, and the rest of the commit loads. The warnings of the refresh's answer, the
descriptor and the log name the bundle and its version. Nothing of it is served. A bundle of a `kind` the service does not
know is named and passed over too.

A key in a workflow's declared request or result that the service does not know is passed over, and the workflow loads. The
warnings name the workflow, the field and the key.

A value that the manifest declares in a way the service cannot read does not stop the load either, but **its workflow cannot be
asked for**, nor one that runs it: `501 workflow_not_supported`. That is an unknown `type` or `format`, one of `precision` and
`scale` without the other, a `precision` that is not 1 to 38, or a `scale` that is not 0 to the `precision`. It holds for the
request, the result and what each step answers, whether a step reads the value or not. The warnings name the workflow and
the field.

A deployment may be of a recipe (`recipe:` in place of `workflow:`): see [A single recipe](#a-single-recipe).

A bundle of version 5 that is wrong **refuses the whole commit**, and the served one stays:

| Finding | |
|---|---|
| a file is missing, or does not match its `sha256` | also when its path leaves the bundle or goes through a link, and also a statement of a recipe |
| the decision of a recipe's rule set is not one statement, or reads a part that is not there | |
| the folder of a bundle, or one above it in `automation/`, is a link | the other replicas load stored files, which do not follow it |
| `manifest.json` is missing or cannot be read, or its `name` is not the folder's | |
| a `call` does not say `write`, or names no `operation` | a write taken for a read could be sent twice |
| `binding` is not 1 | the agreement between the process file and this service |
| the processes of the file are not those the manifest names | the process of the workflow, and one per loop |
| the steps and the file do not agree | a step without a name, twice or of an unknown kind; a step without its activity or with one of another kind, a loop without its closing task, a `return` or `fail` without its end event; an activity that is no step, a waiting task that belongs to no asynchronous call, any other kind of task |
| a piece that the manifest names does not stand in its `uses`, or stands there with several fingerprints | see [the pieces a manifest uses](#the-pieces-a-manifest-uses) |
| a used piece, a parameter, or what an operation is asked with or answers is not the one the piece was compiled with, or is not in the model | the same |
| the entity of a recipe's verdicts is defined twice in the commit, or not in the recipe's own bundle | the finding names both packages and both files; see [The verdict table](#the-verdict-table) |
| two clients with one `keycloak_client`, or two deployments of one name | also in two worlds |
| a deployment's `deadline` is not above zero | or in a unit the service does not know |
| a `do` names a workflow that the commit does not have in that version | also inside a branch or a loop |
| a `call` is answered later (`mode: async`) | this version makes no such call |
| a step's `retry` is neither `none` nor a number above zero | |
| a step's time-out is above `engine.longestStepSeconds` | or in a unit the service does not know |
| a text of the model uses what the grammar has cut | since 0.12.0 also `def program`, `program:` of a grant or a deployment, and `def approval program`; the finding names what replaces it |
| the process file has something in it that the compiler does not write for these steps | see [the forms of a process file](#the-forms-of-a-process-file); the finding names the line |
| the key of a process does not belong to its file | also when the file has the key with zeros for its digits |
| the key of a process is not one of the workflow | it is `wf_<workflow>_<12 digits>`; a key with `_<12 digits>__` in it is reserved |
| the key of a process is held with other content | a key stands for one file; the finding names the workflow and the key |
| the name of a step or a branch is not one of the language | letters that an id in XML can hold, digits and `_`, no digit first, no `__` in it, at most 64 characters; it is not `request` and does not begin with `ttr` |
| a workflow's process has the key `ttr_recipe` or `ttr_direct` | they are the service's own, for a recipe asked for by itself and for a direct call |
| the engine refuses the process file | |

#### The pieces a manifest uses

`uses` in a manifest names the pieces that a workflow or a recipe needs, each with its fingerprint. When a commit is loaded for
the first time, as the served one or as a preview, the service compares:

- **The list is complete.** The operations, recipes and workflows of the steps, a recipe's rule sets, shared contexts and LLM
  calls, and the lists an LLM call answers from stand in `uses`, each with one fingerprint.
- **What the model defines** has the fingerprint that the service computes from the model of the same commit: an operation, an LLM
  call, a closed list, a template list. So has `fingerprints.values`: for a workflow its operations and the columns they are asked
  with and answer, for a recipe the type and the value of its parameters.
  The fingerprint of an operation covers what it names: the columns of its schemas, the text of its query, and what the entities
  of that query are bound to. An operation that names something which the commit does not have, or has twice, refuses the commit.
- **A used recipe or workflow** that is in the commit has the text fingerprint of its own manifest.

The compiler makes the text fingerprints of a workflow, a recipe, a rule set and a shared context. Let the checks of the model's
repository build the bundles again and compare them with the committed ones.

A finding names the bundle and what differs, and ends with what to do:

```
bundle release_blocked_order: its operation release_order_block is not the one it was compiled with; compile the workflow again (compiled by org.tatrman:ttrp:0.23.2, read here with 0.23.3) and approve it again
```

When a used recipe or workflow is not the one that the piece was compiled with, the finding names both, each with its compiler: the
older of the two is the one to compile first.

Compile the named pieces again, commit them with the model, and refresh. The first version is the compiler's, from the manifest;
the second is that of the library in the service. When the model has not changed, compile with the service's version: two
versions may write a fingerprint differently, as 0.23.2 and 0.23.3 do for an operation that names a schema or a query.

The service reads the model from `model/` and `automation/` of the commit, and the compiler every root that the project names. Keep
what an operation names, and what its query reads, in these two folders: with a part of it elsewhere the two never agree. An operation
whose query reads the verdicts of a recipe is compiled once that recipe's bundle is in its place, for the bundle has the entity.

A bundle that is stored is not compared again, neither at a restart nor for the runs that began with it. Where its model has two LLM
calls of one name, the recipe's own must be among them, by its fingerprint; without it the bundle does not load.

#### The forms of a process file

The loader checks a workflow's file against the forms the compiler writes, and its key against its content. A file that was
written or changed by hand is refused. A later compiler that writes another form needs a version of the service that has it.

The key is `wf_<workflow>_<12 digits>`: the first 12 hexadecimal digits of the SHA-256 of the file, taken with zeros in their
place wherever the key stands. The process of a loop has the workflow's key, `__` and the loop's name.

The file is UTF-8, begins with `<?xml version="1.0" encoding="UTF-8"?>` and has no comment, no processing instruction, no
CDATA and no document type. Its namespaces are those of BPMN 2.0 (without a prefix), `xsi` and `camunda`. It has these elements,
each with these attributes and no other; `<step>` is a name of the manifest:

| Element | In | Attributes and text |
|---|---|---|
| `definitions` | | `targetNamespace="http://tatrman.org/ttr-w"` |
| `process` | `definitions` | `id`: the key; `isExecutable="true"`, `camunda:historyTimeToLive="P30D"` |
| `subProcess` | the workflow's process | `id="ttr_steps"` |
| `startEvent` | a process, `ttr_steps` | `id`: `ttr_begin`, `ttr_start`, `<loop>__start` |
| `endEvent` | a process, `ttr_steps` | `id`: `ttr_finish`, `ttr_too_late`, `ttr_end`, `ttr_return_<n>`, `ttr_fail_<n>`, `<step>__failed`, `<loop>__done` |
| `boundaryEvent` | the workflow's process | `id="ttr_expired"`, `attachedToRef="ttr_steps"`, `cancelActivity="true"` |
| `timerEventDefinition` | `boundaryEvent` | `id="ttr_timer"`, `camunda:exclusive="false"` |
| `timeDuration` | `timerEventDefinition` | `xsi:type="tFormalExpression"`; `${ttr_deadline}` |
| `serviceTask` | `ttr_steps`, a loop's process | `id`: `<step>`, `<loop>__close`; `camunda:asyncBefore="true"`, `camunda:delegateExpression="${ttrStep}"` |
| `callActivity` | `ttr_steps`, a loop's process | `id`: `<step>`; `calledElement`: `${ttrRuns.called(execution)}` of a `do`, the key of its process of a loop; `camunda:variableMappingDelegateExpression="${ttrRound}"` |
| `multiInstanceLoopCharacteristics` | the `callActivity` of a loop | `isSequential="true"`, `camunda:collection="${ttrSets.of(execution)}"`, `camunda:elementVariable="ttr_item"` |
| `exclusiveGateway` | `ttr_steps`, a loop's process | `id`: `<step>__gate`; `default`: `<step>__gate_ok` |
| `sequenceFlow` | a process, `ttr_steps` | `sourceRef`, `targetRef`; `id`: `ttr_f_begin`, `ttr_f_start`, `ttr_f_finish`, `ttr_f_too_late`, `<loop>__f_start`, `<loop>__f_close`, `<step>__gate_in`, `_ok`, `_failed`, `_end`, `_branch_<branch>` |
| `conditionExpression` | the `sequenceFlow` of `_failed`, `_end` and `_branch_<branch>` | `xsi:type="tFormalExpression"`; `${ttr_<step>_outcome == 'failed'}`, `${ttr_<step>_outcome == 'end'}`, `${ttr_<step>_branch == '<branch>'}` |
| `extensionElements` | `endEvent`, `callActivity` | |
| `camunda:executionListener` | every `endEvent` but `ttr_finish` | `event="start"`; `expression`: `${ttrRuns.done(execution)}`, or `${ttrRuns.end(execution, '<why>', '<where>')}` with `'deadline', ''`, `'step', '<step>'` or `'fail', 'ttr_fail_<n>'` |
| `camunda:in` | `callActivity` | `businessKey="${execution.processBusinessKey}"` |

**A key stands for one file.** The loader takes one file per process key and refuses a second file under a key it already holds, in the
stored bundles and previews or in the engine; the bundle or the preview is then not served. The same file again is taken. The
first file under a key is the one that is held. A process file is held whatever its name is. The engine asks the same of every
definition of a workflow.

Every replica gives the engine the process files of a bundle before it serves the bundle; the same file is deployed once.

A bundle that is already stored is checked too, whenever it is loaded. If it is refused, the service starts and does not serve it. A
run that was started with it tries its step until its deadline and ends as failed, unless the engine refuses the definition of the
run too.

The engine asks the same two checks of every definition it reads, also of one that is stored in its tables. If it refuses the
definition of a run, that run goes no further, and its deadline does not end it. The service cannot end it either; an operator does,
with the tools of the engine's vendor.

**A lower `engine.longestStepSeconds`** judges the commits that are loaded for the first time from then on. A bundle that is
stored is served as before, and the runs started with it go on. On a stop, a step of it that takes longer than the new value
is left to the other replicas, and a write among them ends as `done_not_confirmed` unless it may be repeated. A statement of
the database is cut off by the new value too.

### Who refreshes what

| Refresh | Role | Whose it is |
|---|---|---|
| the served bundle: no `?branch=`, or the served branch by its name | `auth.refreshRoles` | everybody's |
| a preview, with a person's token, or through a client that asks for a person | `previews.refreshRoles` | that person's; only a change of their own is authorized |
| a preview, with a service's token | `previews.refreshRoles` | the person's who made the change, as if they had refreshed it. The service that asked cannot read it |

For a service's token the preview authority is asked without a `person`, and its answer names the person as
`creator: {issuer, subject}`; an answer without one is `403 refresh-forbidden`. Everything after that is asked for the
creator, as for a refresh of their own. A field of the authority's answer that the service does not know is passed over.

**Without `previews.refreshRoles` the roles of `auth.refreshRoles` refresh both.** The roles say who refreshes. Seeing and using
a preview asks none: the person whose preview it is lists and reads it with their own token, as long as the preview authority
confirms them, which is asked at every use. For anybody else, and for every service, the list is empty and the bundle is `404`.

In a configuration file the key is `automation.previews.refreshRoles`, one text with commas. The other settings of previews are
under `bundle.previews`; written there, this one is passed over without a word and the roles of `auth.refreshRoles` stay in force.

## Configuration

`automation.*` in
[`application.conf`](https://github.com/Collite/ttr-server/blob/master/services/automation/src/main/resources/application.conf).
Five keys have no default and the service stops at start naming every missing one: `db.host`, `door.queryUrl`,
`door.metadataUrl`, `auth.jwksUrl`, `auth.issuer`. Keys without an env var are set through a config overlay.

| Env var (key) | Default | Meaning |
|---|---|---|
| `AUTOMATION_SERVER_PORT` | `7131` | HTTP port. |
| `AUTOMATION_DB_HOST` (`db.host`) | required | Ledger PostgreSQL host. |
| `AUTOMATION_DB_PORT` / `_NAME` / `_USER` / `_PASSWORD` | `5432` / `automation` / `automation` / empty | Ledger database. The user must own the database; Flyway migrates schemas `automation` and `engine` at start, before the HTTP port opens. |
| `AUTOMATION_DOOR_QUERY_URL` (`door.queryUrl`) | required | `query` gRPC address. |
| `AUTOMATION_DOOR_METADATA_URL` (`door.metadataUrl`) | required | `metadata` gRPC address. |
| `AUTOMATION_DOOR_ROUTES` (`door.routes`) | empty | `world/storage=alias` pairs, comma-separated: the `query` world each logical storage reads through (each alias must exist in query's `QUERY_WORLDS`). An unmapped storage refuses before any read. |
| `AUTOMATION_DOOR_WRITE_ROUTES` (`door.writeRoutes`) | empty | The same shape for row writes; never falls back to `door.routes`. Each alias needs a writable world in `query`. |
| `AUTOMATION_DOOR_PROCEDURE_ROUTES` (`door.procedureRoutes`) | empty | `world/connection=query-world/connection-id` entries, comma-separated: where the procedure calls of workflows and the direct calls go. The left side is the model's, the right side is `query`'s world and the id of its database there. Never falls back to the other routes: a call without an entry is not made. |
| `AUTOMATION_GRPC_MAX_MESSAGE_SIZE_BYTES` (`grpc.max-message-size-bytes`, not under `automation.`) | `33554432` | The largest message, in bytes, that the service takes from `query` and sends to it: see [The size of a message](#the-size-of-a-message). 0 or less stops the start. |
| `AUTOMATION_DOOR_SIDECAR_URL` (`door.sidecarUrl`) | unset | Loaded, not used by the current code. |
| `AUTOMATION_DOOR_IRIS_URL` (`door.irisUrl`) | unset | Base URL of the agent front for the `golem` lane of `POST /automation/query`; unset disables that lane. |
| `query.defaultLimit` / `maxLimit` / `maxTableRows` | `1000` / `10000` / `500` | `POST /automation/query`: rows per answer, ceiling, and the `table` variable's row limit. `maxLimit` is also the most rows a workflow's call may read; a read of a `decide` must stay under it. |
| `AUTOMATION_PG_SCHEMAS` (`pgSchemas`) | empty | `world=schema` pairs: where refresh creates each world's model tables in the service's database. An unmapped world refuses refresh with `422 bundle-invalid`. |
| `AUTOMATION_PG_DOOR_ROLE` (`pgDoorRole`) | unset | Database role granted USAGE and DML on the created model tables; unset grants none. An estate in which anything is `writable` gives the door a database user of its own and names it here. |
| `AUTOMATION_AUTH_JWKS_URL` (`auth.jwksUrl`) | required | The realm's JWKS URL. |
| `AUTOMATION_AUTH_ISSUER` (`auth.issuer`) | required | Required `iss`. |
| `AUTOMATION_AUTH_AUDIENCE` (`auth.audience`) | unset | Required `aud` when set. |
| `AUTOMATION_AUTH_TOKEN_URL` (`auth.tokenUrl`) | the JWKS URL's sibling token endpoint | Where named identities exchange client credentials for tokens. |
| `AUTOMATION_AUTHOR_MAP` (`auth.authorMap`) | empty | `author=principal` pairs mapping a commit author (e-mail, else name) to a deployment's author principal. |
| `AUTOMATION_AUTH_REFRESH_ROLES` (`auth.refreshRoles`) | `ops` | Realm roles that may refresh the served bundle with `POST /automation/refresh`, comma-separated. |
| `AUTOMATION_PREVIEWS_REFRESH_ROLES` (`previews.refreshRoles`) | the value of `auth.refreshRoles` | Realm roles that may refresh a preview, comma-separated. See [who refreshes what](#who-refreshes-what). |
| `TTR_CONN_<NAME>` (`connections.<NAME>`) | none | A named identity's or connector's client credentials, `<client id>:<client secret>`. Never logged. |
| `AUTOMATION_BUNDLE_GIT_URL` (`bundle.git.url`) | unset | The model repository bundles are read from. Unset serves nothing. |
| `AUTOMATION_BUNDLE_GIT_BRANCH` / `_PATH` / `_TOKEN` | `master` / empty / unset | Served branch, path inside the repository, read token. |
| `AUTOMATION_BUNDLE_POLL_SECONDS` (`bundle.git.pollSeconds`) | `0` | Refresh poll interval; `0` is off (`POST /automation/refresh` remains). |
| `AUTOMATION_BUNDLE_CHECKOUT_DIR` (`bundle.git.checkoutDir`) | `/tmp/automation-bundles` | Local checkout directory. |
| `AUTOMATION_BUNDLE_METADATA_SOURCE` (`bundle.metadataSource`) | unset | The `metadata` source that must serve this repository's model; unset accepts any. |
| `bundle.previews.allowedBranches` / `idleEvictHours` | `[]` / `24` | Preview branches that may be loaded (exact names or prefixes). The service sweeps idle entries every minute even when served-bundle polling is off. |
| `bundle.previews.max` | `16` | Positive limit on loaded preview branches, for all replicas together. Expiry frees a slot, and refreshing an active branch does not consume another slot. |
| `AUTOMATION_CHANGE_PREVIEW_AUTHORITY_URL`, `_REPOSITORY_ID`, `_CREDENTIAL`, `_AUTHORITY_CA_FILE`, `_TOKEN_URL`, `_TOKEN_CA_FILE` (`bundle.previews.authority.*`) | unset | The external service that authorizes preview branches for a verified person, and says whose a branch is when a service refreshes it. All unset disables it; when set, the origin, a numeric repository id, a client credential and an HTTPS token URL are required. |
| `AUTOMATION_REPLICAS` (`replicas`) | `1` | How many processes serve this ledger together. Above 1 the service starts only with `redis` or `seaweed` as its staging store. |
| `AUTOMATION_STAGING_KIND` (`staging.kind`) | `local` | `local`, `redis` or `seaweed` (S3). |
| `AUTOMATION_STAGING_PATH` | `/tmp/automation-staging` | Local staging root. |
| `AUTOMATION_STAGING_URL` | unset | Redis `redis[s]://…` URL, or the S3 endpoint origin. |
| `AUTOMATION_STAGING_BUCKET` | unset | Dedicated unversioned bucket; required for `seaweed`. |
| `AUTOMATION_STAGING_PREFIX` / `_REGION` / `_ANONYMOUS` | `automation/staging` / `us-east-1` / `false` | Namespace in the store, S3 region, anonymous S3. S3 credentials come from the AWS default provider chain. |
| `AUTOMATION_STAGING_EXPIRY_HOURS` (`staging.expiryHours`) | `72` | With `redis`, every output goes by itself this long after it was written, a net under the service's own clean-up. It must be longer than `retention.stagingHours`, or the service does not start. With `seaweed` set a lifecycle rule on the bucket; `local` has no expiry. |
| `AUTOMATION_STAGING_MAX_OUTPUT_BYTES` (`staging.maxOutputBytes`) | `16777216` | The largest output a step may stage, in every kind of store. A larger one fails its step, naming the step and the size, and nothing is written; so does a write the store refuses, as when it is full. The rows that a decision was made from are only not kept then, and the step goes on. It is also the size of the largest [golden case](#a-run-as-a-golden-case). |
| `AUTOMATION_ENGINE_URL` / `_CA` (`engine.*`) | unset / unset | The process engine's REST base and its CA (PEM path); `engine.timeout` `5s`. Unset leaves out the check of the deployed definitions. This is the engine outside; the next rows are the one inside the service. |
| `HOSTNAME` (`engine.replica`) | the host's name | The name that owns the locks of the workflow jobs this process runs. Unique among live processes; a process that starts under the name of a dead one takes over its jobs at once. |
| `AUTOMATION_ENGINE_THREADS` (`engine.threads`) | `10` | Workflow steps in flight at most (1 to 256). |
| `engine.deadlineThreads` / `deadlineEveryMs` | `2` / `500` | Threads beside the step threads that seal a run at its deadline (0 to 16), and how often each looks. With `0` a run whose deadline passes while every step thread is in a call is sealed late. |
| `engine.lockSeconds` / `lockRenewSeconds` / `acquireWaitMs` / `acquireMaxWaitMs` | `30` / `10` / `1000` / `5000` | How long a dead process's step stays locked, how often a live step's lock is renewed, and how often the engine looks for work. |
| `AUTOMATION_ENGINE_LONGEST_STEP_SECONDS` (`engine.longestStepSeconds`) | `120` | The longest a step's call may take. A database statement without an answer for this and 30 seconds more ends with its connection. |
| `AUTOMATION_ENGINE_MAX_ROUNDS` (`engine.maxRounds`) | `1000` | The most rounds that a [loop](#a-loop-over-a-set) may bring its run to when it begins (1 to 10,000). One that would bring it to more fails before its first round. With a loop inside a loop a run can have more. |
| `AUTOMATION_MAX_REQUEST_BYTES` (`maxRequestBytes`) | `1048576` | The largest [body of a request](#the-size-of-a-request), in bytes. From 65,536 up to `grpc.max-message-size-bytes`, or the service does not start. |
| `calls.defaultRetry` | `3` | How often the call of a workflow's step may be sent when neither the step nor its operation says it. |
| `AUTOMATION_CALLBACKS_WINDOW_HOURS` (`callbacks.windowHours`) | `24` | How long after a run's end [its result is still tried](#the-callback), from 1 to 720 hours. |
| `AUTOMATION_CALLBACKS_CREDENTIALS` (`callbacks.credentials`) | empty | The names `TTR_CONN_<NAME>`, comma-separated and with or without the prefix, that may be sent with [a callback](#the-callback). A client that names another is not called back. |
| `AUTOMATION_DECIDE_SMALL_BYTES` (`decide.smallBytes`) | `2097152` | A `decide` whose parts hold at most so many bytes together in the heap is made beside any other; of the larger ones one at a time. See [Large decisions](#large-decisions). |
| `AUTOMATION_DECIDE_MAX_HELD_SHARE` (`decide.maxHeldShare`) | `55` | What the rows of one `decide`, or the sets that one expression reads, may hold in memory, in percent of the largest heap (1 to 100). More fails the step. |
| `AUTOMATION_LLM_GATEWAY_URL` (`llm.gatewayUrl`) | unset | The LLM gateway that [recipes ask](#what-an-llm-is-asked). Unset: a workflow or a recipe that asks an LLM is refused. With it the next two are required, or the service does not start. |
| `AUTOMATION_LLM_GATEWAY_KEY` / `_COST_CENTER` (`llm.gatewayKey` / `costCenter`) | unset | The gateway's key, never logged, and the cost centre the calls are booked on. It begins with the prefix of the key's team. |
| `AUTOMATION_LLM_COMPLETIONS_PATH` (`llm.completionsPath`) | `/v1/chat/completions` | The path of the gateway's chat completions. |
| `AUTOMATION_LLM_CALLS_AT_ONCE` / `_MAX_CALLS_PER_STEP` (`llm.callsAtOnce` / `maxCallsPerStep`) | `4` / `500` | The questions under way together for one step, and the most rows one step may ask about. |
| `AUTOMATION_VERDICTS_SINK` (`verdicts.sink`) | `door` | Where the verdicts of a `decide` are written whole: `direct`, the ledger, or `door`, [the model's verdict tables](#the-verdict-table). The ledger has a row for each under both. Any other value stops the start. |
| `AUTOMATION_VERSION` (`version`) | `dev` | The release that a run keeps in its protocol. The image sets it to its own tag. |
| `requests.defaultDeadline` | `2m` | How long a workflow run may take when its workflow names no deadline. |
| `retention.stagingHours` / `graceHours` / `protocolDays` | `24` / `1` / `400` | Staging is released at close plus grace or at start plus staging hours; for a workflow's run [see there](#how-long-staged-rows-are-kept). After `protocolDays` from a run's end [its protocol is deleted](#when-a-protocol-is-deleted), and so is a refused request that long after it came. 1 to 36500; a new number deletes nothing for seven days. It has no environment variable: an installation sets it in the chart's `configFragment.content`, as `automation.retention.protocolDays = 90`. |
| `budgets.syncDefault` / `batchDefault` / `displayRows` | `60s` / `30m` / `200` | Default sync wait, default run budget, page size cap. A program can pin its own budgets. |
| `automation.clock.skew` | `0` | Offset applied to the service clock (tests). |
| `AUTOMATION_PAUSED` (`paused`) | `false` | The installation's own switch of [the pause](#the-pause). |
| `AUTOMATION_RAW_ENABLED` (`raw.enabled`) | `true` | `false` takes `POST /automation/raw/procedure` away: `404`. |
| `AUTOMATION_OPS_PAUSE_ROLES` (`ops.pauseRoles`) | empty | Realm roles that may read and set the pause, comma-separated; empty: nobody. As every key under `ops` it needs `AUTOMATION_AUTH_AUDIENCE`; without one the service does not start. |
| `AUTOMATION_OPS_CHECK_ROLES` (`ops.checkRoles`) | empty | Realm roles that may start [a check of golden cases](#a-check-of-golden-cases) and read every one, comma-separated; empty: nobody. It needs `AUTOMATION_AUTH_AUDIENCE` too. |
| `AUTOMATION_OPS_APPROVE_ROLES` (`ops.approveRoles`) | empty | Realm roles that may [approve and withdraw](#an-approval), and see every check and the graph of every slot, comma-separated; empty: nobody. For people alone. It needs `AUTOMATION_AUTH_AUDIENCE` too. |
| `AUTOMATION_CHECKS_PARALLEL` / `_CASE_TIMEOUT` (`checks.parallel` / `caseTimeout`) | `2` / `2 minutes` | How many cases run at once, in all replicas together, and the longest that one may take. A shorter deadline of the piece's deployment holds. |
| `AUTOMATION_CHECKS_MAX_CASE_BYTES` / `_MAX_FILE_BYTES` (`checks.maxCaseBytes` / `maxFileBytes`) | `1048576` / `8388608` | The largest case and the largest file of cases. A larger one is not run and has not passed. |
| `AUTOMATION_CHECKS_MAX_SCORE_CASES` / `_SCORE_TIMEOUT` (`checks.maxScoreCases` / `scoreTimeout`) | `500` / `25 minutes` | The largest [golden set](#the-golden-set-of-an-llm-call) that is measured, and the longest that this may take. |
| `AUTOMATION_CHECKS_SCORE_PER_MINUTE` (`checks.scorePerMinute`) | `120` | How many texts of golden sets a replica sends to the LLM gateway in a minute, a repeated one again. |
| `AUTOMATION_DEV_ROUTES` (`devRoutes`) | `false` | Mount `POST /automation/dev/approvals`. |
| `AUTOMATION_POLICIES_FRAGMENT` (`policies.fragment`) | unset | Loaded, not used by the current code. |
| `AUTOMATION_OPS_REVIEW_ROLES` (`ops.reviewRoles`) | empty | Realm roles that may read [the decisions drawn for a review](#the-review-of-decisions) and judge them, comma-separated; empty: nobody, and they are drawn all the same. It needs `AUTOMATION_AUTH_AUDIENCE`. |
| `ops.roles` | empty | Realm roles whose callers read the protocols of runs, also of runs that others opened, and the ops artefacts. Empty: nobody reads a protocol by the route. Names are compared exactly, upper and lower case too: a misspelt one opens nothing, and nothing says so. It has no environment variable: an installation sets it in the chart's `configFragment.content`, as `automation.ops.roles = ["<operator role>"]`, with the name its own realm gives that role. It needs `AUTOMATION_AUTH_AUDIENCE`, or the service does not start. |
| `ops.onlyByName` | `false` | `true` is the estate's word that none of its connections opens in the schemas `automation`, `engine` and `pgmq`; it goes into the offered [ops policies](#http-routes) and changes nothing else. It has no environment variable, and it needs `AUTOMATION_AUTH_AUDIENCE`, as `ops.roles`. |
| `ops.readerSubjects` / `ops.importDeployments` | empty | Which service subjects read the ops artefacts too, and which may import runs for which deployments. |
| `OTEL_ENABLED_AUTOMATION` | `false` | OpenTelemetry export; `AUTOMATION_OTEL_PROTOCOL` (default `grpc`). |

The protocol GET window ends at the stored end plus `retention.protocolDays`, inclusive. Imports use the end recorded at
first successful ingest. An unfinished run or a run without a stored end remains readable. After it
[the protocol is deleted](#when-a-protocol-is-deleted).

## Terminal run metrics

With OpenTelemetry enabled, each committed terminal query, and each recipe run or typed perform of an older version
that ends as abandoned, adds one to
`automation_runs_total` and one sample to the `automation_run_duration_seconds` histogram. Both use
`recipe` (validated recipe, named query or action, or the fixed `statement` and `golem` labels),
`status` (ledger `closed`, `failed` or `abandoned`) and `kind` (`run`, `query` or `perform`).
A query clarification uses `closed` if that is the ledger's final status.

Duration is the difference between the stored start and end timestamps, in seconds at millisecond
precision. A backwards clock yields zero. Replays, active or waiting responses, pre-claim refusals, and
rolled-back attempts leave both instruments unchanged.

Telemetry is recorded after commit and delivery is best effort. A process crash between commit and
observation can lose a sample. The refresh and abandonment counters continue to report independently.
`automation_abandoned_total` has the label `recipe` with the same values as above.

## Build and test

```bash
just build-kt automation
just test-kt automation                      # mocked unit tier
./gradlew :services:automation:componentTest # real PostgreSQL, Redis and SeaweedFS (needs Docker)
```

General commands: [build and test](../../how-to/build-and-test.md). Images publish from tags
`automation/v<x.y.z>`: [release](../../how-to/release.md).
