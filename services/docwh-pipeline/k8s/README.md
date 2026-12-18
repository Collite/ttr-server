# docwh-pipeline Helm chart

docwh-pipeline manages the document processing loop. It works from a mounted domain pack, a pipeline database and a
durable catalogue database.

```yaml
module: docwh-pipeline
image: ghcr.io/collite/docwh-pipeline     # jib
ports: { http: 7280, grpc: 7281 }
needs:
  object-store-bucket: docwh-stage   # DOCWH_PIPELINE_SEAWEED_ENDPOINT + DOCWH_PIPELINE_SEAWEED_BUCKET
  identity-provider: {}              # the operator REST's bearer
  downstream: [ docwh-store ]        # DOCWH_PIPELINE_STORE_HOST:PORT (7261)
externally-exposed: {}
```

The chart is a thin consumer of the `tatrman-service` library chart. It is also an opt-in subchart of the umbrella chart
(`docwh-pipeline.enabled`, off by default); see the note on the pack below.

## Notes

- **Downstream and storage wiring** (object-store endpoint and bucket, docwh-store host and port) lives in the
  `extraEnv` defaults; setting `extraEnv` replaces the list.
- `DOCWH_PIPELINE_STORE_PORT=7261` targets docwh-store's HTTP API port.

## Values

| value | env it sets | notes |
|---|---|---|
| `pipelineDb.urlSecret` (+ `urlKey`, default `url`) | `DOCWH_PIPELINE_PIPELINE_DB_URL` | The pipeline database, from a Secret whose key holds the full JDBC URL, credentials included. Unset = a pack is served, nothing is planned. |
| `catalogDb.urlSecret` (+ `urlKey`) | `DOCWH_PIPELINE_CATALOG_DB_URL` | The durable catalogue database (migrated at boot). Unset = an in-memory catalogue (a warning). |
| `pack.image` (+ `pullPolicy`, `path` = `/pack`) | `DOCWH_PIPELINE_PACK_PATH` | An initContainer copies the image's `/pack` into an emptyDir, mounted read-only at `pack.path`. A refused pack keeps `/ready` at 503, so a bad pack image never replaces a serving pod. |

Set through `extraEnv` by the deploying context (estate-specific):

- `DOCWH_PIPELINE_STORE_SERVICE_TOKEN` — docwh-store's service token (one key shared by the store, the pipeline and the
  document worker); the bearer of every write and of the operator REST's service identity.
- `DOCWH_PIPELINE_HOSTS_{PIPELINE,DOCPROC,DOCPROC_LLM}_CODE_VERSION` — each host's deployed image tag; part of every
  version hash, so an image bump becomes a reprocessing job at boot.
- `DOCWH_PIPELINE_SUBJECTS_DEBOUNCE` (30s), `DOCWH_PIPELINE_MAX_DELIVERIES` (10),
  `DOCWH_PIPELINE_ARTEFACTS_{HOT_DAYS,COLD_BUCKET}` (14, `docwh-artefacts`), `DOCWH_PIPELINE_EMBED_DIMENSIONS` (1536).
- The operator REST's bearer: `DOCWH_PIPELINE_AUTH_VERIFY_SIGNATURE=true` and `DOCWH_PIPELINE_AUTH_KEYCLOAK_ISSUER`
  (or `_JWKS_URI`), `_AUDIENCE`.

Before a pack image change, drain the hosted families. A refused pack is visible at `/ready` (the slug and the file) and
`/status`.

**The pack inside the umbrella chart.** The pack's initContainer comes from the library chart's `initContainers` hook,
which the `charon` subchart replaces wholesale. In an umbrella render with `charon` enabled, `pack.image` therefore
renders the volume, the mount and `DOCWH_PIPELINE_PACK_PATH` without the initContainer that fills the volume. Deploy this
chart standalone when a pack is needed.

## Check

```sh
helm dependency build services/docwh-pipeline/k8s && helm lint services/docwh-pipeline/k8s
helm template check services/docwh-pipeline/k8s
```
