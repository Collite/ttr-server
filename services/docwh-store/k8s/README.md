# docwh-store Helm chart

```yaml
module: docwh-store
image: ghcr.io/collite/docwh-store     # jib
ports: { http: 7260, grpc: 7261 }   # http = probe/management port (7260); grpc = HTTP API port (7261)
needs:
  pg-database: docwh_store           # postgres storage profile; needs the vector and age extensions
  downstream: [ ]
externally-exposed: {}
```

The chart is a thin consumer of the `tatrman-service` library chart. It is also an opt-in subchart of the umbrella chart
(`docwh-store.enabled`, off by default; see its values contract).

## Notes

- **Port mapping:** the library targets probes at `ports.http` and names the container and service ports `http` and
  `grpc`. So `ports.http = 7260` is the probe/management port and `ports.grpc = 7261` is the HTTP API port (it carries
  no gRPC). The environment variables `DOCWH_STORE_PROBE_PORT` and `DOCWH_STORE_HTTP_PORT` are 7260 and 7261.
- **Database wiring** (`DOCWH_STORE_STORAGE_PROFILE=postgres`, `DOCWH_STORE_DB_URL`, `DOCWH_STORE_DB_USER`) lives in the
  `extraEnv` defaults; setting `extraEnv` replaces the list. The database password is supplied out of band, not by this
  chart.
- **Lexicon:** setting `lexicon.configMapName` mounts the compiled lexicon archive read-only at `lexicon.mountPath` and
  sets `DOCWH_STORE_CONCEPTS_ARCHIVE_PATH`, through the library chart's lexicon mount. The ConfigMap must exist in the
  release's namespace. Empty = no concept mirror.

## Check

```sh
helm dependency build services/docwh-store/k8s && helm lint services/docwh-store/k8s
helm template check services/docwh-store/k8s
```
