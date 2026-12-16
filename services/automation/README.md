# automation

The automation service: it runs automation recipes through the governed query path, keeps a ledger and a sealed
protocol of every run, and serves the run API under `/automation/...`.

With OpenTelemetry enabled, Automation reports the count and duration of committed terminal
recipe, query and typed perform runs.

Documentation: [automation](../../docs/reference/units/automation.md) ·
[overview](../../docs/overview/automation.md) ·
[debug an automation run](../../docs/how-to/debug-an-automation-run.md)
