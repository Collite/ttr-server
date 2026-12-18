# Verify the document warehouse locally

The existing `worker-docproc` fixtures supply the synthetic inputs for these local checks.

| Module | Responsibility |
| --- | --- |
| `worker-docproc` | Processes deterministic jobs from the queue. |
| `docwh-store` | Serves the corpus, annotations, pages and retrieval results. |

The DX library carries work items and completions, and the JDBC queue client carries
them between runtimes.

## Run the default checks

Use JDK 21 from the Server root. These tests use synthetic data, in-memory
services and local mock endpoints.

```sh
./gradlew --max-workers=2 \
  :shared:libs:kotlin:dx-protocol:test \
  :shared:libs:kotlin:pgmq-client:test \
  :services:docwh-store:test
```

Build the three images as tarballs without pushing them, then render the three charts:

```sh
./gradlew --max-workers=2 \
  :services:docwh-store:jibBuildTar :services:docwh-pipeline:jibBuildTar :tools:docwh-mcp:jibBuildTar
for chart in services/docwh-store services/docwh-pipeline tools/docwh-mcp; do
  helm dependency build "$chart/k8s" && helm lint "$chart/k8s" && helm template check "$chart/k8s" > /dev/null
done
```

The strict queue check needs the Python worker environment and a disposable
PostgreSQL instance.

For a local database run, use the Store README. The Store suite needs PostgreSQL
with pgvector and Apache AGE.

## Keep the test boundary intact

Store expects an authenticated gateway that verifies the caller before forwarding
identity.
