# Operate the server

The open Server is operated through configuration and a CLI, not through an admin application: there is no privileged
web console to secure and no operator write path to your data. This page lists the day-to-day tasks and where each
setting lives.

## Configure

Every setting is an environment variable, set through the umbrella chart (`<key>.extraEnv`, or a documented value key
of the [values contract](https://github.com/Collite/ttr-server/blob/master/helm/tatrman-server/values-contract.md)) and
kept under version control. Nothing is set through a running UI. Each service reads its peers from its
`application.conf` with environment overrides (for example `METADATA_GRPC_HOST`). The variables of every unit:
[configuration](../reference/configuration.md).

## Check health and status

The `health` service (port 7000) is the operator's front door. All its routes are read-only.

1. Open `GET /` for the human status page: the Server version, the model fingerprint (the model version `metadata`
   serves) and the health of every service.
2. Poll `GET /health/all` (`200` healthy, `503` otherwise) or `GET /health/all/detailed` (with what each service
   loaded and whether the model-serving services agree on one model commit).
3. Use `GET /healthz` as the pod's own liveness probe, not `/health/all`.

Each service also serves its own probes (`GET /health`, `GET /ready`, and on most `GET /status`). The routes, the roster of targets and
the settings: [health](../reference/units/health.md).

## Refresh the model

`metadata` re-reads its model source on a schedule (`METADATA_REFRESH_INTERVAL_SECONDS`, default 300 s) and skips the
reload when the source commit is unchanged. To reload now, call the refresh routes from inside the cluster, in this
order, so the recompiled plans carry the new model version:

```bash
curl -fsS -X POST http://metadata:7260/refresh    # reload the model sources now
curl -fsS -X POST http://translate:7275/refresh   # re-read the model from metadata
curl -fsS -X POST http://query:7305/refresh       # drop every cached compiled plan
```

`metadata` parses the new model's stored queries after it has loaded the model. If `translate` answers 202 with
`status: waiting`, it takes the new model by itself as soon as they are parsed: wait until `waiting_for_parse` on its
`GET /status` is `false`, then refresh `query`. An older `translate` has no such field and takes the model unparsed.
There, compare `saved_query_count` on its `GET /status` with the count from before, and post `/refresh` again until it
is back; a lower count means that entities over stored queries are refused until the next poll.

The refresh routes are unauthenticated; keep the HTTP ports inside the cluster.

`chrono`, `geo`, `money`, `lex-matcher` and `charon` have their own `/refresh`. `POST /admin/reload-stop-words` on
`metadata` needs the `X-Admin-Token` header. These verbs are meant for the platform's own reconciliation inside the
cluster and are not exposed as an operator surface.

## Choose worlds, row caps and the Flight SQL edge

- Which data a request runs on (`QUERY_WORLDS`, `QUERY_REQUIRE_WORLD`) and the Flight SQL edge for BI clients:
  [query](../reference/units/query.md#configuration).
- How many rows an answer may have (`VALIDATE_DEFAULT_TOP_N`, `VALIDATE_MAX_TOP_N`, `VALIDATE_MAX_TOP_N_BY_ROLE`):
  [validate](../reference/units/validate.md#configuration).
- Connect a BI tool: [Flight SQL clients](connect-flight-sql-clients.md), [Superset](connect-superset.md).

## Call a gRPC service by hand

gRPC reflection is off by default on every service. To let `grpcurl` list and call services without the `.proto`
files, set `GRPC_REFLECTION_ENABLED=true` in the service's `extraEnv`; leave it off where the port is reachable from
outside the cluster. Without reflection, pass the protos:

```bash
grpcurl -plaintext -import-path shared/proto/src/main/proto \
  -proto org/tatrman/query/v1/query.proto query:7306 list
```

The services and their ports: [APIs](../reference/apis.md#grpc-services).
