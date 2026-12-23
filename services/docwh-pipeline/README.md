# DocWH Pipeline

Pipeline catalogues document assets, validates processing packs, dispatches work, and records completions and lineage. The operator REST and Pipeline gRPC interfaces use the isolated DocWH contracts. The service uses the Server parser, DX queue contracts, JDBC pgmq and operator authentication modules.

The hosted artifact writer emits the existing `protocol/v1.0` JSON. It preserves the processor section order, quoted 64-bit values, omitted scalar defaults and summary metadata. Worker-authored artifacts are read as stored, both while hot and after archival.

A reprocessing job promotes a document when every step of its new plan is done or skipped, apart from shadow steps (families in the role `mentor` or `auditor`). A failed shadow step leaves the plan `PLAN_PARTIAL` and is not reused by later jobs: each later job over the document runs it again.

A subject's later live round retires its earlier rounds. When a live round's subject step answers, the same family's run of every earlier live round of the subject is superseded, in the document store and here. A round that answers after a later one is retired at once, and its successors that have not started are skipped. A later round's `record-etl` step waits while an earlier round's step of the same family is still running, so the world-database rows end with the newest round's view. A promoted reprocessing job retires every earlier live round, not only the newest. `record-etl` families load nothing to retire.

`POST /v1/subjects/retire-earlier` with `{"dryRun": true|false, "subjectIds": [...]}` retires what a release from before this change left live. For each subject given, or every subject with two live rounds or more, each earlier live round's run is superseded by the newest round's run of its family. It needs `docwh-operator` and a person's bearer; the service token is refused (`auth/person-required`). A dry run lists the runs and changes nothing; a repeat finds nothing more. The answer is `{dryRun, retired: [{subjectId, family, round, runId, by}]}`.

A `compile` family runs at `unit: document`. A pack whose `compile` runs at any other unit is refused at load (`manifest/compile-unit`): a compile's pages are not tied to the run that loaded them, so each live round of a subject would leave its own pages, and nothing could retire them.

## Withdrawing a document

`POST /v1/documents/{documentId}/withdraw` with `{"reason": "…"}` withdraws every version of a registered document; `"prepareRebuild": false` (a JSON boolean; default true) opts out of preparing the subjects' rebuild. It is REST only. The caller must be a person with `docwh-operator` who sees the document's mart: the service token is refused with 403 `auth/person-required`, and a blank reason with 400.

The steps run in this order, and each one is safe to repeat:

1. While a run of the document, or a run of a subject it belongs to, is in flight, the request is refused with 409 `document/runs-in-flight`, naming the runs. That check holds the document's row lock in the pipeline database. A run start of the document, and a subject step's reading of its members, read the document's status under the same lock, so no such run starts between the check and the next step, and a subject run started after the withdrawal leaves the document out.
2. The catalogue records the withdrawal as `pending` and sets the status `withdrawn` on every version; the pipeline database then sets the same status. The withdrawal record keeps each version's status from before, as the connector had set it (`statusBefore` in the answer), and a repeated request does not change it.
3. The Store removes the document (`POST /load/withdraw`). If it fails, the answer is 502 `store/unavailable`, the withdrawal stays `pending`, and the same request completes it.
4. The withdrawal turns `done`, with the Store's counts. A request on a `done` withdrawal answers its record with `alreadyWithdrawn: true` and does not call the Store.
5. The subjects' rebuild is prepared (below). Nothing in this step undoes or fails the withdrawal.

Afterwards no run starts for the document, it is no subject's member, a reprocess and a detected pack change leave it out of their documents and their estimate (a job estimated before the withdrawal marks it `skipped`), a step or plan retry is refused with 409 `document/withdrawn`, and a registration of any version (the same bytes, a new version, or recovery of a lost plan) is refused with `asset/withdrawn`.

Withdrawn does not mean erased. The answer lists what is kept: the catalogue rows, the staged bytes and the run history (runs, steps, run artefacts and lineage, which name ids that no longer exist). It also names the subjects the document was a member of (`subjects`): what their earlier rounds built from it stays until each subject's next round, namely the subject's consolidated `Record.<entity>` annotations, written on another member's unit, and its rows in the world database. A withdrawal prepares that round as a job (below); once the job is approved, run and promoted, the subject's world-database rows are rebuilt without the document and the Record of the subject's newest live round is replaced. The Records of the subject's earlier live rounds are not visible: each was retired when a later round of the subject answered, and a promoted job retires every one of them. Rounds that an earlier release left active stay visible until `POST /v1/subjects/retire-earlier` retires them. A compiled page that other documents also feed is kept, still holding the withdrawn document's share of its text until its subject is compiled again (`/v1/reprocess`). A withdrawal cannot be undone (`reversible: false`).

### The subjects' rebuild

After the withdrawal is `done`, one reprocessing job is estimated over all the document's subjects, scoped `{"subjectIds": [...]}`, from the pack's first subject-level families (those no other subject-level family feeds); the families after them join its affected set. The job is `JOB_ESTIMATED`: it never runs until a person approves it (`POST /v1/jobs/{id}/approve`), since a job can cost money. Its id is kept on the withdrawal record, beside `withdrawnBy`. The answer's `rebuild` is one of:

- `{"jobId", "status", "subjects", "estimate": {"documents", "costEstimateUsd", "families"}}`: the job prepared. A repeat answers the same job, with its status now.
- `{"refused": "job/overlap", "openJobs": [...], "pendingSubjects": [...]}`: an open job holds one of the subjects' documents; `openJobs` names those jobs. An open job over other documents does not block.
- `{"skipped": "prepareRebuild=false", "pendingSubjects": [...]}`, or `{"skipped": "no subjects"}`.
- `{"skipped": "already withdrawn", "pendingSubjects": [...]}`: a repeat on a `done` withdrawal that prepared no job prepares none now.

Should preparing fail for any other reason, such as the pipeline database not answering, the answer is a 500 although the withdrawal is `done`; the same request then answers `alreadyWithdrawn: true` with `skipped: already withdrawn` and the subjects to rebuild.

To withdraw several documents and rebuild once, send each withdrawal with `"prepareRebuild": false` (or let a later one be refused with `job/overlap`), then one `POST /v1/reprocess` of the subjects' first family with `{"subjectIds": [...]}`, the union of their `pendingSubjects` (each call with a person's operator bearer, left out below):

```bash
curl -X POST "$PIPELINE/v1/documents/$DOC1/withdraw" -d '{"reason":"…","prepareRebuild":false}'   # pendingSubjects: [HL-1001]
curl -X POST "$PIPELINE/v1/documents/$DOC2/withdraw" -d '{"reason":"…","prepareRebuild":false}'   # pendingSubjects: [HL-1001, HL-2040]
curl -X POST "$PIPELINE/v1/reprocess" -d '{"family":"consolidate-review","scopeJson":"{\"subjectIds\":[\"HL-1001\",\"HL-2040\"]}"}'
```

A second withdrawal from a subject that an earlier withdrawal's job already covers is refused with `job/overlap`, naming that job. That job reads the subject's members when its subject step runs: if it has not run it yet, the job rebuilds the subject without both documents; if it has, reprocess the subject once the job is promoted.

Documents withdrawn before this release prepared no job: rebuild their subjects with `/v1/reprocess` the same way.

## Reprocessing jobs: cost and abort

### The estimate
A job is estimated before anybody approves it. `cost_estimate_usd` is the sum of `budget.max_cost_per_run_usd` over the affected steps, for one attempt of each. A step that the promotion runs again (`compile`, `lemmatize`, `record-etl`, and what reads them) is counted twice. The job's `detail` says the rest: the sum with every retry of the manifests used, and the families without an enforced limit, whose cost comes on top. An `embed` family is always one of those. It is a plan, not a bill: `pipeline_run_cost_usd` counts what the runs reported.

### A limit for each run of `compile`
State `budget.max_cost_per_run_usd` in the manifest. It is not part of the version hash, so stating one opens no job. The deployment needs three settings; without them a limited `compile` fails with `compile/limit-not-configured` before its first call, and the start logs a warning:

| Setting | Meaning |
|---|---|
| `DOCWH_PIPELINE_LLM_GATEWAY_PRICE_IN_PER_M`, `DOCWH_PIPELINE_LLM_GATEWAY_PRICE_OUT_PER_M` | USD per million tokens of the dearest model that `DOCWH_PIPELINE_LLM_GATEWAY_MODEL` can reach, the gateway's fallbacks included |
| `DOCWH_PIPELINE_COMPILE_MAX_OUTPUT_TOKENS` | the cap on one answer, sent as `max_tokens`. For a reasoning model it covers the reasoning too. An answer cut at it becomes a mechanical summary, and the call's status in the run's artefact is `degraded (output cap)`; leave room for the longest real one |

Set the prices and the cap first, then the limit. Before each call the worst case is added to what the run has spent: the prompt's bytes as tokens, plus the cap. If that could pass the limit, the call is not made: the step fails at once with `compile/cost-limit`, is not tried again and writes no pages.

A call that broke off, or an answer without any usage, counts its worst case against the limit, because the provider may have charged for it. The reported cost leaves it out, so `pipeline_run_cost_usd` can be too low.

The cap acts on every `compile`, also without a limit. If the model refuses `max_tokens`, the gateway answers 400 and every `compile` becomes a mechanical summary with `SUCCEEDED`. Make one real call with the cap on the real route before you set it.

What it does not cover:
- The limit holds for one run. A step tried again starts from zero.
- The count goes on over redeliveries of a run, in memory. A restart forgets it.
- The gateway repeats a failed request itself. If the provider charged for a try that timed out, the gateway does not report it.

### Aborting a job
`POST /v1/jobs/{id}/abort` sets `JOB_ABORTED` and then cancels every step of the job that no worker holds: `STEP_FAILED` with the error `job/aborted`, its message removed, its run closed. The job's `detail` says how many were cancelled and how many a worker held.

- **A held step runs to its end.** Its cost is recorded, and nothing starts after it.
- **"Read before":** a run can outlive its hold on a message. A step whose message was read before is cancelled too, and the detail counts it apart, because its run may still go on and cost.
- **What the job had promoted stays,** and the steps of those documents still run, so that they keep their pages.
- **An approval or a promotion still going on** stops at the next document.
- **A cancelled step is not retried:** 409 `job/aborted`. Reprocess again instead.
- The same abort can be sent again. It finishes one that was cut off; so does the next start.
- `pipeline_steps_total{state="failed"}` does not count the steps an abort cancels.

## Local checks

```sh
./gradlew :services:docwh-pipeline:test :services:docwh-pipeline:ktlintCheck --max-workers=1
./gradlew :services:docwh-pipeline:componentTest --max-workers=1
```

The unit and component suites use the existing worker's contract fixtures and generic pack. The component suite also needs a local Testcontainers runtime with its PostgreSQL image and uses local fake upstreams.

Profile, provider and processor compatibility checks are maintained separately from these local suites.

Applied migrations never change, comments included: a fix is a new version. The unit suite's `ReleasedMigrationsSpec` checks each one against the bytes recorded in `src/test/resources/released-migrations.sha256`.

The unsigned operator bearer mode is for isolated fixtures only. Before any use outside isolated tests, set `DOCWH_PIPELINE_AUTH_VERIFY_SIGNATURE=true` and configure the trusted issuer, JWKS and expected audience.

The realm role that sees every mart is `docwh.pipeline.auth.admin-role` (`DOCWH_PIPELINE_AUTH_ADMIN_ROLE`). Its default is `kantheon-admin`. Set it to the role your realm grants its administrators; job reads still require `docwh-operator`.
