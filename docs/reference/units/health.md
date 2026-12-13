# health

The health aggregator: it checks a roster of targets (HTTP, TCP or Prometheus `up`), reads each target's reported
content (the model commit it serves, what it loaded and when), and serves the roll-up plus a minimal status page. It is
the operator's read-only front door; it exposes no mutating route. It is stateless: no database, no gRPC, no MCP. See
[architecture](../../overview/architecture.md) for where it sits.

## Interfaces

| | |
|---|---|
| HTTP | port `7000` (`HEALTH_CHECK_SERVICE_PORT`) |
| HTTP (consumed) | each roster target; Prometheus for `prometheus` checks; `metadata` `GET /status` for the model fingerprint; optionally the Kubernetes API for `k8s:` content URLs |
| Image | `ghcr.io/collite/health` |
| Helm value key | `health` |

## HTTP routes

Read from `infra/health/src/main/kotlin/org/tatrman/health/api/HealthRoutes.kt` and `StatusRoutes.kt`. All `GET`,
no authentication.

| Path | Purpose |
|---|---|
| `/` | Minimal HTML status page: Server version, model fingerprint, per-target health. |
| `/status` | The same as JSON: `{serverVersion, modelFingerprint, summary, services[]}`. |
| `/health/all` | Roll-up over every target: `200` when healthy, else `503`. `?threshold=<percent>` (default 100) is the share of healthy targets that counts as healthy. |
| `/health/all/detailed` | The roll-up with each target's `content` and a `content` summary saying whether every service that reports a model commit reports the same one. What a landing page polls. |
| `/status/all` | The content alone, for every target with a `status` block. |
| `/health/{technology}` | One target's check (`healthy` 200 / `unhealthy` 503); an unknown name is `404` with the list of supported ones. |
| `/health/{technology}/detailed` | The same check, bypassing the per-target cache. |
| `/healthz` | The aggregator's own liveness, answered immediately. The pod probe target; never use `/health/all` as a probe. |

- **Server version** is the single release version of the Server, built into the image.
- **Model fingerprint** is `metadata`'s `model_version` from its `/status`. If `metadata` is unreachable the page shows
  `unavailable`; it never fails because a target is down.
- **Caching.** `/health/all` and `/health/all/detailed` share one fan-out over every target for 15 seconds. One
  target's own check is cached for `HEALTH_CACHE_TTL_SECONDS`. Each target's content read is kept 30 seconds (5 seconds
  after a failure, and only that target is asked again); a failed read is that row's `error`, never a failed answer.

Each Server service also serves its own `GET /health`, `GET /ready` and usually `GET /status`.

## Roster

The roster is the list of targets, `health-check-service.technologies.<name>` in HOCON. Each target is one of:

| `type` | Check | Keys |
|---|---|---|
| `native` | HTTP GET `<url><healthEndpoint>`, healthy on 2xx | `url`, `healthEndpoint` (default `/health`), `timeout` (ms, default 5000), optional `strictHttps.caFile` |
| `tcp` | TCP connect to `<host>:<port>` (name lookup included in the timeout) | `host`, `port`, `timeout` |
| `prometheus` | PromQL `up{job="<job>"}` equals 1 | `job` (default the target name), optional `prometheusUrl`, `timeout` |

The image carries a bundled roster in its `application.conf`. **A deployment supplies its own** as a
`health-check-service.roster` block through the chart's config fragment; the roster's `technologies` **replace** the
bundled ones (a merge would keep every target the estate does not run, as a red tile). The chart mounts the fragment,
points the JVM at it and restarts the pod when it changes:

```yaml
health:
  configFragment:
    content: |
      health-check-service.roster {
        technologies {
          metadata  { type = native, url = "http://metadata.ttr-server:7260",  healthEndpoint = "/ready" }
          query     { type = native, url = "http://query.ttr-server:7305",     healthEndpoint = "/ready" }
          warehouse { type = tcp,    host = "postgres.data", port = 5432 }
        }
      }
```

A `roster` without a `technologies` block stops the service at start. Any other key in the roster (for example
`prometheus`) overrides the bundled value.

**Strict HTTPS.** `strictHttps.caFile` on a `native` target makes its client trust only that PEM CA certificate,
verify the hostname, refuse redirects and require HTTP 200 with the exact body `OK`. An invalid setting, CA file or URL
stops the service at start.

### Content

A target may carry a `status` block: where the service reports its content and how to read it. Paths are dotted JSON
paths into the body.

```hocon
translate {
  type = native
  url = "http://translate.ttr-server:7275"
  healthEndpoint = "/ready"
  status {
    url = "http://translate.ttr-server:7275/status"
    at = "last_successful_refresh_timestamp"
    commit = "model_version"
    commitPattern = "\\|([0-9a-f]{7,40}):"    # the commit inside `stock-v1|<sha>:<hash>`
    ok = "model_version"
    failValues = ["boot-fixture-v0"]
    failNote = "boot fixture served: no model snapshot loaded yet"
    summary = [ { k = entities, path = "er_entity_count", kind = count } ]
  }
}
```

| Key | Meaning |
|---|---|
| `url` | The status endpoint. A `k8s:/apis/…` URL is read from the Kubernetes API as the pod's service account. |
| `adapter` | `generic-json` (default), `metadata`, `nlp`, `prometheus-targets`, `k8s-externalsecrets`, `k8s-certificates`: code for what a path cannot say. A named adapter still applies the block's `summary`, `note` and `ok`. |
| `at`, `commit`, `commitPattern` | Path of the load time; path of the model commit, and a regex with one group to take the commit out of a longer string. |
| `ok`, `okValues`, `failValues`, `failNote` | Path whose value says the content is fine; accepted and rejected values; a fixed sentence shown when it is not. |
| `summary` | Figures `{k, path, kind}`, `kind` one of `count`, `time`, `date`, `commit`, `list`, `text`. |
| `note`, `children`, `headers`, `timeout` | Path of a sentence to show; path of an object of booleans (one sub-row each); extra request headers; timeout (ms, default 10000). |
| `probes` | Sub-rows the aggregator checks itself: `{name, url}` with `http://…` (2xx) or `tcp://host:port`. |

A service configured to name a commit that names none (a boot fixture, no model loaded) is not ok and is listed as
`missing` in the summary. The summary's `lastRefresh` is the newest load among the services that name a commit. Only
what a service exposes is shown; nothing is estimated.

The `k8s-externalsecrets` and `k8s-certificates` adapters need the chart's `serviceAccount.name` (the account the pod
runs as) and `rbac.enabled` (read access to the status of ExternalSecrets and Certificates, nothing else).

## Configuration

[`application.conf`](https://github.com/Collite/ttr-server/blob/master/infra/health/src/main/resources/application.conf):

| Env var | Default | Meaning |
|---|---|---|
| `HEALTH_CHECK_SERVICE_PORT` | `7000` | HTTP port. |
| `METADATA_STATUS_URL` | `http://metadata:7260/status` | Where the status page reads the model fingerprint. |
| `HEALTH_PROMETHEUS_URL` | `http://mon-prometheus-server.monitoring` | Prometheus for `prometheus` checks. |
| `HEALTH_PROMETHEUS_TIMEOUT` | `5000` | Prometheus query timeout (ms). |
| `HEALTH_CACHE_TTL_SECONDS` | `30` | How long one target's own check (`/health/{technology}`) is cached. |
| `OTEL_ENABLED_HEALTH` | `false` | OpenTelemetry export. |
| `OTEL_EXPORTER_OTLP_ENDPOINT` | `http://localhost:4317` | OTLP endpoint; `HEALTH_CHECK_SERVICE_OTEL_PROTOCOL` (default `grpc`). |

The roster is configuration, not env vars: see [Roster](#roster).

## Build and test

```bash
just build-kt health
just test-kt health      # unit tests, incl. reading the fixtures in src/test/resources/status through the bundled config
```

General commands: [build and test](../../how-to/build-and-test.md). Images publish from tags `health/v<x.y.z>`:
[release](../../how-to/release.md).
