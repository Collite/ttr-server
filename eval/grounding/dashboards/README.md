# Grounding dashboard and alerts

Two monitoring files for the grounding services. They are not deployed from this repo; import them into the
monitoring stack that scrapes the services.

- `grounding-overview.json`: a Grafana dashboard (outcome, source and latency per service).
- `grounding-alerts.yaml`: a Prometheus rule group.

## Metrics consumed

| Metric | Type | Labels | Emitted by |
|--------|------|--------|------------|
| `chrono_ground_total`, `geo_ground_total`, `money_ground_total` | counter | `outcome`, `source` | chrono, geo, money |
| `chrono_ground_latency_ms`, `geo_ground_latency_ms`, `money_ground_latency_ms` | histogram | `outcome`, `source` | chrono, geo, money (queried as `_bucket`, `_sum`, `_count`) |
| `golem_grounding_total` | counter | `tool`, `status`, `source` | an agent that calls `grounding-mcp`; not emitted by this repo |

OpenTelemetry metric names reach Prometheus with dots as underscores and the counter's `_total` suffix kept. Some
collectors add a namespace prefix; check the names against your Prometheus.

## Rules

- `grounding:llm_fallback_share:ratio1d` (recording rule): the LLM-fallback share of `OK` groundings over one day,
  per service. It reads `grounding_ground_total`, a placeholder for a relabelled union of the three
  `*_ground_total` counters: add a `service` label with relabelling, or replace the rule with three explicit sums.
- `GroundingLlmFallbackHigh`: the share above 10% for 2 h.
- `GroundingUngroundableHigh`: more than 30% of grounding attempts `UNGROUNDABLE` over 1 h for 1 h.
