# automation

The automation service serves the automation objects of a model repository, runs governed reads for callers and keeps a
ledger and a sealed protocol of every run. Its API is under `/automation/...`.

It also holds the engine for [workflow runs](../../docs/reference/units/automation.md#workflow-runs), asked for through
`POST /automation/requests`. Workflows are loaded from the served bundle; their steps cannot be performed yet, so no run can
be asked for.

Since 0.12.0 a caller no longer opens, evaluates or closes a recipe run: see
[what is no longer served](../../docs/reference/units/automation.md#no-longer-served). Past runs stay readable.

Query attempts emit [ad hoc traces and outcome logs](../../docs/reference/units/automation.md#ad-hoc-attempt-observations).
With OpenTelemetry enabled, the service also reports the count and duration of
[ended runs](../../docs/reference/units/automation.md#terminal-run-metrics).

Documentation: [automation](../../docs/reference/units/automation.md) ·
[overview](../../docs/overview/automation.md)

Authorized authors can load managed Change branches to look at. The preview registry defaults to 16 branches for all
replicas together and sweeps entries idle for 24 hours, independently of served-bundle polling. At capacity, adding a new
branch returns `429 previews-full`. Refreshing an active branch remains available.
