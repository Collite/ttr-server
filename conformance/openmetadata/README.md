<!-- SPDX-License-Identifier: Apache-2.0 -->
# OpenMetadata conformance

A disposable, local OpenMetadata 2.0.6 catalog (Docker Compose, listening only on `127.0.0.1:18585`) that runs the
`ttr-connect-openmetadata` CLI against tables scanned by OM's real PostgreSQL connector. Its basic-auth `admin`/`admin`
login and fixture passwords are public test data: never expose it as a service.

```sh
just om-up          # health → migrate → server → bot token → scan the fixture database
just om-test        # live tests: check, sync, read-back, no-op second sync, deprecation and restore
just om-image-test  # the built connect-openmetadata:ci image against the same catalog (after om-test)
just om-down        # remove only this compose project's containers and data volumes
```

Steps and what a pass looks like:
[sync to OpenMetadata](../../docs/how-to/sync-to-openmetadata.md#try-it-on-a-local-catalog).

Lane facts:

- The fixture database (PostgreSQL 16, separate from OM's) holds three tables and a view matching the connector's
  export fixture; tests never seed OM table entities directly. The scan service is opt-in (`profiles: [scan]`) because
  its token exists only after the server boots; `just om-scan` reruns it.
- Live tests are marked `om_live` and skip unless both `OM_URL` and `OM_TOKEN` are set (`just om-test` sets them).
  `OM_PORT`/`OM_URL` select another local port, `OM_RESULTS_DIR` the evidence directory (default the ignored
  `results/`). Never point the suite at a shared catalog: it changes it.
- Pinned stack: OM server 2.0.6, SDK and ingestion-base 2.0.6, PostgreSQL, OpenSearch 3.4.0, basic auth, a one-shot
  migration, no Airflow client.
- `pull-images.sh` resolves the images from Google's cache, Docker Hub or the vendor and verifies the OM index digests
  before build and compose (CI and release use it; it needs `jq`):

    ```sh
    bash conformance/openmetadata/pull-images.sh lane /tmp/om-images.env
    set -a; source /tmp/om-images.env; set +a
    just om-up && just om-test && just om-image-test && just om-down
    ```

    `OM_SERVER_IMAGE`, `OM_INGESTION_IMAGE`, `OM_POSTGRES_IMAGE` and `OM_OPENSEARCH_IMAGE` override the images; the
    connector's Dockerfile accepts `OM_BASE_IMAGE`.

Verification records: [V-OM-1](V-OM-1.md) (OWL import acceptance; why the default CN path is the glossary) and
[V-OM-2](V-OM-2.md) (the supported search version). SDK and live facts:
[`sdk-facts.md`](../../connectors/openmetadata/docs/sdk-facts.md).
