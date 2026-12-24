# automation

The automation service runs automation recipes over the governed query path. It serves the run API: a caller opens a
run of a recipe's deployment, the service reads the data through `query` (the door), decides which rows go to which
route, previews the writes and, on close, applies them through the door. Every run is kept in a ledger (PostgreSQL)
with a sealed protocol. What it is and how a run flows: [automation overview](../../overview/automation.md).

## Interfaces

| | |
|---|---|
| HTTP | port `7131` (`AUTOMATION_SERVER_PORT`): the run API under `/automation/...`, probes `/health`, `/ready` |
| gRPC (consumed) | `query` (door: compile and run governed reads, row writes) and `metadata` (model status). See [gRPC services](../apis.md#grpc-services). |
| HTTP (consumed) | the IdP's JWKS and token endpoint; optionally a process engine's REST API (answer runs, approval expiry), an agent front for the `golem` lane of `POST /automation/query`, and a change-preview authority for preview branches |
| Storage | its own PostgreSQL database (schemas `automation` and, for the workflow engine, `engine`; pgmq queues); a staging store for run outputs (`local`, `redis` or `seaweed`) |
| Image | `ghcr.io/collite/automation` |
| Helm value key | `automation` (opt-in: off by default in the umbrella chart) |

The chart runs one replica with the `Recreate` strategy by default. More replicas, and `RollingUpdate`, need a staging
store they share (`staging.kind` `redis` or `seaweed`); the chart does not render otherwise. `RollingUpdate` also needs two
replicas or more: with one, an update would run two processes that each believe they are alone. So an install with one
replica is away for a short time at every update.

- **A workflow run** (`/automation/requests`) goes on in any replica.
- **A run that its caller drives** (`POST /automation/recipes/{name}/runs`) lives in the process that opened it: its pinned
  bundle, the caller's credentials, the open executor. While more than one replica serves, an open is refused with
  `501 one-replica-only` and claims nothing.
- **A decision on a waiting run** (an answer, a held commit or reject, an expired approval) and a **revert** are safe only
  under a lock inside one process, so they are refused in the same way. **A run that waits when you scale up is answered only
  after you go back to one replica**; until then it keeps waiting and nothing of it is lost.
- **Such a run does not outlive its process.** After a restart, an update or a scale-up its next call answers
  `503 run-abandoned`, and the run is marked abandoned at its deadline. A dry run has written nothing: open it again, on one
  replica. The durable records stay readable.

The service learns the count from the chart's `replicaCount` (`AUTOMATION_REPLICAS`), so a change of it replaces the pods.
`kubectl scale` and an autoscaler change the count without telling the service; do not use them. The clocks of the machines
must agree: a replica whose clock is about 20 seconds ahead can take over steps that are still running, and their writes
are then reported as not confirmed.

### Identity

Every route except `/health`, `/ready` and `/automation/health` needs a bearer that verifies: RS256 against the
realm's JWKS, the configured issuer, not expired, and the audience when `AUTOMATION_AUTH_AUDIENCE` is set (without it,
a token the realm issued to any client verifies; the service logs a warning at start). Anything else is
`401 unauthenticated`.

A deployment runs **as caller** (the door sees the caller's own token), **as author** (the deployer, mapped from the
bundle's commit author through `AUTOMATION_AUTHOR_MAP`) or **as a named identity** (`def identity` in the world,
running on its client credentials `TTR_CONN_<NAME>` = `<client id>:<client secret>`). Running as someone else needs a
`def grant`; the deployer may always run their own deployment as author. Run reads (status, protocol, batch, outputs)
are owned by the verified subject that opened the run; another subject gets `403 identity`.

## HTTP routes

Read from `services/automation/src/main/kotlin/org/tatrman/automation/api/*Routes.kt`. All paths except the probes
require the bearer. `{id}` is a run UUID.

**Probes and descriptor**

| Method | Path | Purpose |
|---|---|---|
| GET | `/health` | Liveness: `{"status":"UP"}`. |
| GET | `/ready` | `UP` when the ledger database answers, else `503 DOWN`. |
| GET | `/automation/health` | Report: `status` (`UP`, `DEGRADED` when the last bundle refresh failed, `DOWN`/503 when the ledger is unreadable), the served bundle, abandoned-run count, `refreshFailed`, `paused`. |
| GET | `/automation/` | The descriptor: served bundle, recipes, programs, deployments and what the caller may run. `?bundle=<id>` describes a loaded preview bundle. |
| GET | `/automation/recipes/{r}` | One served recipe and its verdict schema. |
| GET | `/automation/deployments/{d}` | One served deployment: run-as, registry cell, unapproved objects, coverage, staleness. |
| GET | `/automation/programs/{p}/manifest` | The program's recipe `manifest.json`, byte for byte, with an ETag. `?bundle=<id>` reads a preview bundle. |
| POST | `/automation/refresh` | Reload the served bundle from git, for every replica. `409 refresh-in-progress` while another refresh runs, or when one on another replica was quicker. `?branch=<name>` loads an authorized preview. Needs a role in `AUTOMATION_AUTH_REFRESH_ROLES`, else `403 refresh-forbidden`. An authorized new preview at capacity receives `429 previews-full`. |

**Recipe runs**

| Method | Path | Purpose |
|---|---|---|
| POST | `/automation/recipes/{r}/runs` | Open a run: `{deployment, port, asOf?, bundle?, dryRun?, idempotencyKey?, origin?, engine?, …fingerprints}`. `201` new, `200` replay of an earlier run with the same key, `202` while that run is still live (`Location`, `Retry-After: 15`). An `engine` block with `taskId` and `answeredBy` makes an answer run (see the overview). |
| POST | `/automation/runs/{id}/evaluate` | Evaluate the run: `200 {verdict, guards, mode?}`, or `202 {runId, status: "running", location}` when the sync budget expires first (`Location`, `Retry-After: 15`). Concurrent callers share one evaluation. |
| POST | `/automation/runs/{id}/parts/{name}` | Preview of a part by role: `candidates`, `decision` or a context name. |
| POST | `/automation/runs/{id}/islands/{name}` | Preview of an island by its manifest name. |
| GET | `/automation/runs/{id}/routes/{route}` | Rows of one route after evaluation: every column the compiled route selects, in its order (the key columns, the columns an action's wiring names, such as an address, and `verdict_reason`), plus `detail` refs. `offset` (≥ 0) and `limit` (1 to `displayRows`); `rowCount` and `truncated` count the whole route. After close the rows come from the run's captured route history, with the same columns; a run captured before this shape carried only the key and `verdict_reason`, and reads back that way. |
| GET | `/automation/runs/{id}/routes/{route}/details/{context}` | A route's bounded detail snapshot for one context; `?row=<n>` selects one route row's key. |
| GET | `/automation/runs/{id}/outputs/{island}.{port}` | One output port. `format=json` (default, paged), `csv` (paged, UTF-8 BOM, formula-safe) or `arrow` (the staged Arrow IPC stream, no paging). Downloads carry `X-Row-Count` and `X-Truncated`. |
| GET | `/automation/runs/{id}` | Durable status from the ledger: status, verdict, guards, pinned recipe/program/deployment, batch summary, actions, error. `Retry-After: 15` while open or running. Never starts execution. |
| GET | `/automation/runs/{id}/protocol` | The owner's protocol document (`protocol/v1`, nine sections). The default and `?render=raw` return `410 protocol-expired` once a terminal run's stored end reaches the configured age limit. `?render=pt` answers `501 protocol-renderer-unavailable` for the owner. The last `writes` entry is the run's final count: `rows`, `applied`, `failed`, `skipped`, `unknown`, `staleState`, `settled`, `reconciled`, `history` and the same per entity, plus `held` and `groups` when rows wait for a decision. `state` is `committed`, `held`, or `deadline-exceeded` for a run abandoned after it had sent rows. That last state also counts `unsent` rows, and its `unknown` history includes requests that were never answered. |
| GET | `/automation/runs/{id}/batch` | The run's ordered apply batch (`mode: "preview"` rows). `409 batch-not-ready` before evaluation completes. |
| POST | `/automation/runs/{id}/close` | Close the run. A dry run seals its preview and writes nothing; otherwise the batch is applied through the door and committed, then sealed. Retries return the same result. |
| POST | `/automation/runs/{id}/actions/{a}/perform` | Apply one action's rows ahead of close, for the keys given (all keys when none). Idempotent per key; held rows are skipped; a dry run performs nothing. |
| POST | `/automation/runs/{id}/actions/{a}/outcome` | Record per-key delivery outcomes (`key`, `status`, `at`, `detail?`) in the protocol. |
| POST | `/automation/runs/{id}/revert` | Apply the inverse of a committed batch as a new batch. Needs the world's ops role. |
| GET | `/automation/runs/{id}/digest` | The run's `notify` entries grouped by `who`, rendered as text and HTML. `?group=`, `?action=` (default `notify`), `?lang=` (default `en`). |

**Workflow runs**

| Method | Path | Purpose |
|---|---|---|
| POST | `/automation/requests` | Ask for one run of a workflow: `{workflow, key, requestId, callback?, origin?, deployment?}`. `202 {runId, status: "running"}` with a `Location`, also for a repeated request while the run is live; `200` with the result once it is sealed. |
| GET | `/automation/requests/{runId}` | The same envelope while the run is live, its result (`result/v1`) once it is sealed. |

The service serves no workflow yet, so `POST` answers `404 workflow_unknown`. See [Workflow runs](#workflow-runs).

### Recipe evaluation tracing

A worker records one outcome log when a claimed recipe evaluation returns or escapes, before it archives the
evaluation ticket. With OpenTelemetry enabled, the worker also ends one internal `automation.run` span.
POST Evaluate, lazy route and detail reads, and decision-output downloads share the same evaluation.

Both signals carry `run.phase=evaluate` and `run.outcome` (`succeeded`, `failed` or `cancelled`).
The outcome log also carries the server-issued `runId`. Both omit authored names, identities, payloads and
exception details. The executing coroutine supplies the trace parent when one is present.

Open, queue delivery, passive reads, additional waiters, replay and Close add no evaluation observation.
A lost worker's observation is never reconstructed. The evaluation outcome describes the worker body.
Terminal run metrics use the committed ledger status and can include time spent waiting for approval.

**Engine seam, queries and lists**

| Method | Path | Purpose |
|---|---|---|
| POST | `/automation/deployments/{d}/actions/{a}/perform` | Apply one typed action to one key without a recipe run (a `perform` run with its own protocol). Optional `expiry` block for a verified approval expiry from a process engine. |
| POST | `/automation/query` | Run one governed read: exactly one lane of `query` (a `def query`, by name or qname), `statement` (SQL over ER entities, `{name}` parameters) or `golem` (a question to an agent front). `200` answered or replayed, `202` while the key's run is live. |
| GET | `/automation/queries` | The served bundle's `def query` objects and their parameters. |
| GET | `/automation/runs` | The caller's runs, newest first. `status` (default `closed`; `any` for all), `kind` (`recipe`, `query`, `perform`, `answer`, `import`), `deployment`, `since` (ISO-8601), `limit` (default 100), `cursor`. |
| GET | `/automation/templates/{target}` | Engine templates for `camunda-7`, `camunda-8` or `n8n`. Not served yet: answers a `templates` error naming the reason. |
| POST | `/automation/runs/import` | Import offline (ungoverned) run evidence from a service subject allowed by `ops.importDeployments`. JSON body up to 1 MiB, at most 64 runs. |

### Ad hoc attempt observations

Each started Query or typed Perform execution emits one internal `automation.run` span and one outcome log.
A verified approval-expiry resume emits an observation on the linked hold run, even when it only seals the journal.
Requests refused before admission, active-handle responses and sealed replays produce no attempt observation.

| Field | Values |
|---|---|
| `step.kind` | `query`, `perform` |
| `step.lane` | `query`, `statement`, `golem`, `typed`, `verified_expiry` |
| `step.attempt` | `claimed`, `resumed` |
| `step.outcome` | `succeeded`, `clarify`, `refused`, `failed`, `unknown`, `cancelled` |

The outcome follows the execution result. A Golem clarification or refusal can return HTTP 200, and a typed Perform
response can be failed or unknown. A verified hold that stays pending after admission reports unknown.
Refused, failed and unknown outcomes set span status to Error with an empty description.
The `automation.write` spans of a typed Perform attempt are children of its `automation.run` span.
The log adds the server-issued `runId`. Both signals omit authored names, identities, request and response data,
exception details and inherited diagnostic context.

**Ops artefacts**

| Method | Path | Purpose |
|---|---|---|
| GET | `/automation/ops/package.ttrm` | The bundled automation ops TTR-M package; `Accept: application/x-tar+gzip` returns it as a tarball. ETag and `If-None-Match`. |
| GET | `/automation/ops/policies.conf` | The ops policies with the configured `ops.roles` substituted. |

Both need a role in `ops.roles`, or a service token whose subject is in `ops.readerSubjects`.

**Development only** (mounted when `AUTOMATION_DEV_ROUTES=true`, otherwise 404; each needs the world's ops role)

| Method | Path | Purpose |
|---|---|---|
| POST | `/automation/dev/approvals` | Record one approval of a served object's current fingerprints. |
| POST | `/automation/dev/runs/{id}/held/{group}/commit` | Commit a waiting run's held group (`{group}` is the group key's canonical JSON, URL-encoded). |
| POST | `/automation/dev/runs/{id}/held/{group}/reject` | Discard a held group. |

**Errors.** Every error is the envelope `{"error": {"code", "message", "detail?"}}`. The codes and their HTTP statuses
are the `ErrorCode` enum in
[`api/Errors.kt`](https://github.com/Collite/ttr-server/blob/master/services/automation/src/main/kotlin/org/tatrman/automation/api/Errors.kt);
common ones: `401 unauthenticated`, `403 identity`, `404 recipe` / `deployment`, `409 recipe-stale`, `409 superseded`,
`409 close-not-ready`, `409 run-closed`, `410 staging-released`, `501 preview-unsupported`, `501 one-replica-only`,
`503 run-abandoned`,
`503 paused`, `504 budget`. The codes of `/automation/requests` are `RequestErrorCode` in `api/RequestErrors.kt`, written
with underscores. A refusal with a 5xx status also leaves one WARN line,
`refused <status> <code> runId=<id or -> method=<method>`, without the message or any authored name.

## Workflow runs

A workflow is a process the service takes through its steps by itself, with the CIB seven engine as a library in the
same process. A caller asks for a run and reads one result. The caller's own `requestId` makes a repeated request
harmless:

- An id belongs to the client the token was issued to (`azp`, else `client_id`). A token that names no client is
  refused with `403 client_unknown`. Another client's run is `404 request_unknown`.
- The same id with the same content is the same run. The content is the workflow, the key and the deployment; the order
  of names and the spelling of a number (`1`, `1.0`) do not matter. A word or number that JSON does not have, such as
  `TRUE` or `01`, is `400 bad-request`. The callback and the origin are not part of it.
- The same id with another content is `409 request_id_conflict`. An id is never freed, also not by a failed run: another
  try is a new request with a new id.

`callback` is recorded and not called yet.

**A replica that stops.** From the stop signal on, every call that is not a read is answered `503 draining` with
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
| started, any other write | Nothing is sent. The effect is `done_not_confirmed` and the run goes on. |

**The deadline.** The engine fires a run's deadline on one of its step threads, and a step holds its thread for its whole
call. So `engine.deadlineThreads` threads of the service's own look for due deadlines every `engine.deadlineEveryMs` and
seal the run, also while every step thread is in a call. A deadline that cannot be kept, for example because the database is
away, is logged once and tried again after a pause that grows from `engine.deadlineEveryMs` to 30 seconds; it holds up no
other run. A call still in flight then is not cut off: its answer changes nothing any more.

A step that is entered after the run's deadline does not run. A run ends once, by its last step, a failed step or its
deadline, and the first end wins. The result says `done` or `failed`; a failed run names the `step`, the `kind` (`step` or
`deadline`) and a `message`. `effects` lists every write that may have happened: `done_confirmed`, or `done_not_confirmed`
with `why` (`restart`, `no_answer`, `target_error` or `deadline`).

The engine's tables hold the run's id, its deadline and each step's outcome (`ok` or `failed`), and no business data.
Each step in flight holds one database connection with an open transaction for as long as it runs. The engine has pools
of its own, up to `engine.threads` + `engine.deadlineThreads` + 7 connections, and turns the session limits
`idle_in_transaction_session_timeout` and `transaction_timeout` off for them. A database that refuses this stops the start
with a message. Behind a connection pooler, use one that keeps a session per client.

A connection that dies without a word, as after a network cut, ends by itself: a statement that waits longer than
`engine.longestStepSeconds` and 30 seconds fails, the renewal of locks after `engine.lockRenewSeconds`, and the database
ends a transaction of the service's own pool that is idle as long. A step's call is not affected, however long it takes.

## The served bundle

A refresh reads git in the one replica it reaches. That replica stores the files the bundle is loaded from
(`automation.bundle_files`, with their sha256) and moves a shared slot (`automation.served_bundles`). Every replica reads the
slot before it admits a request and loads a new bundle from the stored files. If a bundle does not load on a replica, it
goes on with the one it has, reports `refreshFailed` and tries again.

A start takes the bundle the slot names, and git is read only when there is none for the configured branch. **A restart does
not pick up a newer commit**; that takes a refresh or the poll. A preview has a slot of its own, and its owner can use it on
every replica.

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
| `AUTOMATION_DOOR_SIDECAR_URL` (`door.sidecarUrl`) | unset | Loaded, not used by the current code. |
| `AUTOMATION_DOOR_IRIS_URL` (`door.irisUrl`) | unset | Base URL of the agent front for the `golem` lane of `POST /automation/query`; unset disables that lane. |
| `query.defaultLimit` / `maxLimit` / `maxTableRows` | `1000` / `10000` / `500` | `POST /automation/query`: rows per answer, ceiling, and the `table` variable's row limit. |
| `AUTOMATION_PG_SCHEMAS` (`pgSchemas`) | empty | `world=schema` pairs: where refresh creates each world's model tables in the service's database. An unmapped world refuses refresh with `422 bundle-invalid`. |
| `AUTOMATION_PG_DOOR_ROLE` (`pgDoorRole`) | unset | Database role granted USAGE and DML on the created model tables; unset grants none. |
| `AUTOMATION_WORLD_ZONES` (`worldZones`) | empty | `world=Region/City` pairs: the zone an `expect` row's `due` date is computed in. Unmapped worlds use UTC; a fixed offset or unknown zone stops the start. |
| `AUTOMATION_AUTH_JWKS_URL` (`auth.jwksUrl`) | required | The realm's JWKS URL. |
| `AUTOMATION_AUTH_ISSUER` (`auth.issuer`) | required | Required `iss`. |
| `AUTOMATION_AUTH_AUDIENCE` (`auth.audience`) | unset | Required `aud` when set. |
| `AUTOMATION_AUTH_TOKEN_URL` (`auth.tokenUrl`) | the JWKS URL's sibling token endpoint | Where named identities exchange client credentials for tokens. |
| `AUTOMATION_AUTHOR_MAP` (`auth.authorMap`) | empty | `author=principal` pairs mapping a commit author (e-mail, else name) to a deployment's author principal. |
| `AUTOMATION_AUTH_REFRESH_ROLES` (`auth.refreshRoles`) | `ops` | Realm roles that may call `POST /automation/refresh`, comma-separated. |
| `TTR_CONN_<NAME>` (`connections.<NAME>`) | none | A named identity's or connector's client credentials, `<client id>:<client secret>`. Never logged. |
| `AUTOMATION_BUNDLE_GIT_URL` (`bundle.git.url`) | unset | The model repository bundles are read from. Unset serves nothing. |
| `AUTOMATION_BUNDLE_GIT_BRANCH` / `_PATH` / `_TOKEN` | `master` / empty / unset | Served branch, path inside the repository, read token. |
| `AUTOMATION_BUNDLE_POLL_SECONDS` (`bundle.git.pollSeconds`) | `0` | Refresh poll interval; `0` is off (`POST /automation/refresh` remains). |
| `AUTOMATION_BUNDLE_CHECKOUT_DIR` (`bundle.git.checkoutDir`) | `/tmp/automation-bundles` | Local checkout directory. |
| `AUTOMATION_BUNDLE_METADATA_SOURCE` (`bundle.metadataSource`) | unset | The `metadata` source that must serve this repository's model; unset accepts any. |
| `bundle.previews.allowedBranches` / `idleEvictHours` | `[]` / `24` | Preview branches that may be loaded (exact names or prefixes). The service sweeps idle entries every minute even when served-bundle polling is off. |
| `bundle.previews.max` | `16` | Positive limit on loaded preview branches, for all replicas together. Expiry frees a slot, and refreshing an active branch does not consume another slot. |
| `AUTOMATION_CHANGE_PREVIEW_AUTHORITY_URL`, `_REPOSITORY_ID`, `_CREDENTIAL`, `_AUTHORITY_CA_FILE`, `_TOKEN_URL`, `_TOKEN_CA_FILE` (`bundle.previews.authority.*`) | unset | The external service that authorizes preview branches for a verified person. All unset disables it; when set, the origin, a numeric repository id, a client credential and an HTTPS token URL are required. |
| `AUTOMATION_REPLICAS` (`replicas`) | `1` | How many processes serve this ledger together. Above 1 the service starts only with `redis` or `seaweed` as its staging store. |
| `AUTOMATION_STAGING_KIND` (`staging.kind`) | `local` | `local`, `redis` or `seaweed` (S3). |
| `AUTOMATION_STAGING_PATH` | `/tmp/automation-staging` | Local staging root. |
| `AUTOMATION_STAGING_URL` | unset | Redis `redis[s]://…` URL, or the S3 endpoint origin. |
| `AUTOMATION_STAGING_BUCKET` | unset | Dedicated unversioned bucket; required for `seaweed`. |
| `AUTOMATION_STAGING_PREFIX` / `_REGION` / `_ANONYMOUS` | `automation/staging` / `us-east-1` / `false` | Namespace in the store, S3 region, anonymous S3. S3 credentials come from the AWS default provider chain. |
| `AUTOMATION_ENGINE_URL` / `_CA` / `_CLIENT_ID` (`engine.*`) | unset / unset / `process-engine` | The process engine's REST base, its CA (PEM path) and the IdP client it is called as; `engine.timeout` `5s`. Unset disables engine checks. This is the engine outside; the next rows are the one inside the service. |
| `HOSTNAME` (`engine.replica`) | the host's name | The name that owns the locks of the workflow jobs this process runs. Unique among live processes; a process that starts under the name of a dead one takes over its jobs at once. |
| `AUTOMATION_ENGINE_THREADS` (`engine.threads`) | `10` | Workflow steps in flight at most (1 to 256). |
| `engine.deadlineThreads` / `deadlineEveryMs` | `2` / `500` | Threads beside the step threads that seal a run at its deadline (0 to 16), and how often each looks. With `0` a run whose deadline passes while every step thread is in a call is sealed late. |
| `engine.lockSeconds` / `lockRenewSeconds` / `acquireWaitMs` / `acquireMaxWaitMs` | `30` / `10` / `1000` / `5000` | How long a dead process's step stays locked, how often a live step's lock is renewed, and how often the engine looks for work. |
| `AUTOMATION_ENGINE_LONGEST_STEP_SECONDS` (`engine.longestStepSeconds`) | `120` | The longest a step's call may take. A database statement without an answer for this and 30 seconds more ends with its connection. |
| `requests.defaultDeadline` | `2m` | How long a workflow run may take when its workflow names no deadline. |
| `retention.stagingHours` / `graceHours` / `protocolDays` | `24` / `1` / `400` | Staging is released at close plus grace or at start plus staging hours. `protocolDays` sets the raw protocol GET window from a terminal run's stored end. |
| `AUTOMATION_RUNNER_WORKERS` (`runner.workers`) | `4` | Evaluation consumers (1 to 256). |
| `budgets.syncDefault` / `batchDefault` / `displayRows` / `detailLimit` | `60s` / `30m` / `200` / `200` | Default sync wait, default run budget, page size cap, detail rows per key. A program can pin its own budgets. |
| `automation.clock.skew` | `0` | Offset applied to the service clock (tests). |
| `AUTOMATION_PAUSED` (`paused`) | `false` | `true` answers new runs, queries and performs `503 paused`. |
| `AUTOMATION_DEV_ROUTES` (`devRoutes`) | `false` | Mount the `/automation/dev/...` routes. |
| `AUTOMATION_POLICIES_FRAGMENT` (`policies.fragment`) | unset | Loaded, not used by the current code. |
| `ops.roles` / `ops.readerSubjects` / `ops.importDeployments` | empty | Who may read the ops artefacts, and which service subjects may import runs for which deployments. |
| `OTEL_ENABLED_AUTOMATION` | `false` | OpenTelemetry export; `AUTOMATION_OTEL_PROTOCOL` (default `grpc`). |

The protocol GET window ends at the stored end plus `retention.protocolDays`, inclusive. Imports use the end recorded at
first successful ingest. An unfinished run or a run without a stored end remains readable to its owner. Expired GETs leave
stored evidence available to internal digest, replay, and recovery paths.

## Terminal run metrics

With OpenTelemetry enabled, each committed terminal recipe run, query or typed perform adds one to
`automation_runs_total` and one sample to the `automation_run_duration_seconds` histogram. Both use
`recipe` (validated recipe, named query or action, or the fixed `statement` and `golem` labels),
`status` (ledger `closed`, `failed` or `abandoned`) and `kind` (`run`, `query` or `perform`).
A query clarification or a typed perform with failed rows uses `closed` if that is the ledger's final status.

Duration is the difference between the stored start and end timestamps, in seconds at millisecond
precision. A held recipe ends at the last group decision, so approval wait time is included.
A backwards clock yields zero. Replays, active or waiting responses, pre-claim refusals, and
rolled-back attempts leave both instruments unchanged.

Telemetry is recorded after commit and delivery is best effort. A process crash between commit and
observation can lose a sample. The refresh and abandonment counters continue to report independently.
`automation_abandoned_total` has the label `recipe` with the same values as above.

## Native execution tracing

Each started native storage part or output port has one `automation.island` span when tracing is
enabled and one outcome log when the logger is enabled. Both carry `step.kind` (`part` or `port`),
`step.engine` (`query` or `duckdb`), and `step.outcome` (`succeeded`, `refused`, `failed` or
`cancelled`). Refused and failed spans have error status. The log also carries `runId`.
These observations exclude authored names, statement text, bindings, data, identity and exceptions.

A storage part succeeds after its journal write and combine load. A port succeeds after its staged
output is published and recorded. The coroutine that starts shared work supplies the trace parent.
That context follows the work across suspensions, and additional waiters and cached reads add no
observation. Cancelling a waiter leaves the shared execution running. Foreign recipes use their
existing execution path.

## Write observations

Each mutating Door call in Automation produces an `automation.write` span and an outcome log.
`write.kind` is `group` for a grouped apply request and `history` for a separate state-history write.
A refused route or identity within the Door counts even when the request never reaches Query.
Dry runs, replay without a write, journal-only work, and reconciliation readbacks produce no write observation.
A guarded resend creates a fresh observation. The log adds the `runId` used for the request, including the linked
hold run for an approval-expiry write. OpenTelemetry export is controlled by `OTEL_ENABLED_AUTOMATION`.

| `write.outcome` | Door result | Span status |
|---|---|---|
| `acknowledged` | The Door returned normally, including a reply with zero affected rows. Journal and seal durability are tracked separately. | Unset |
| `refused` | The Door refused the request. | Error |
| `rolled_back` | The Door reported a row failure that rolled back the group. | Error |
| `unknown` | The Door could not confirm what happened. | Error |
| `cancelled` | Cancellation propagated after entry into the Door. | Unset |
| `failed` | The Door threw another failure. | Error |

Error status descriptions are empty. These observations omit SQL, row data, caller identity, inherited diagnostic
context, and exception text and stacks.

## Build and test

```bash
just build-kt automation
just test-kt automation                      # mocked unit tier
./gradlew :services:automation:componentTest # real PostgreSQL, Redis and SeaweedFS (needs Docker)
just test-automation-debug                   # contract tests of scripts/debug-run.sh (no services)
```

General commands: [build and test](../../how-to/build-and-test.md). Images publish from tags
`automation/v<x.y.z>`: [release](../../how-to/release.md). To walk a dry run against a deployed service:
[debug an automation run](../../how-to/debug-an-automation-run.md).
