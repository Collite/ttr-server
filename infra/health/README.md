# health

The health aggregator: it checks a roster of targets (HTTP, TCP, Prometheus), reads what each reports about its
loaded model, and serves the roll-up and a minimal status page on HTTP port 7000. A deployment supplies its own roster
through the chart's config fragment.

Documentation: [health](../../docs/reference/units/health.md)
