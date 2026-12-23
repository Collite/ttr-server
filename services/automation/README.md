# automation

The automation service runs recipes through the governed query path and records
[traces and outcomes for started evaluations](../../docs/reference/units/automation.md#recipe-evaluation-tracing).
It keeps a ledger and a sealed
protocol of every run, and serves the run API under `/automation/...`.
Query and typed Perform execution attempts emit [ad hoc traces and outcome logs](../../docs/reference/units/automation.md#ad-hoc-attempt-observations).

With OpenTelemetry enabled, Automation reports the count and duration of committed terminal
recipe, query and typed perform runs.

Native recipe parts and output ports report bounded execution outcomes in logs and, when
OpenTelemetry is enabled, in `automation.island` spans.

It also holds the engine for [workflow runs](../../docs/reference/units/automation.md#workflow-runs), asked for through
`POST /automation/requests`. No workflow is served yet.

Documentation: [automation](../../docs/reference/units/automation.md) ·
[overview](../../docs/overview/automation.md) ·
[debug an automation run](../../docs/how-to/debug-an-automation-run.md)

Authorized authors can load managed Change branches for explicit debug dry runs. The preview registry defaults to
16 branches per service instance and sweeps entries idle for 24 hours, independently of served-bundle polling.
At capacity, adding a new branch returns `429 previews-full`. Refreshing an active branch remains available.
Eviction releases the in-memory registry entry. Already opened runs keep their pinned bundle and ledger history.

Automation emits an `automation.write` span and a structured outcome log for each mutating Door call.
See [write observations](../../docs/reference/units/automation.md#write-observations) for the fields and how to interpret them.
