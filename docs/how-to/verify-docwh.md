# Verify the document warehouse locally

The existing `worker-docproc` fixtures supply the synthetic inputs for these local checks.

| Module | Responsibility |
| --- | --- |
| `worker-docproc` | Processes deterministic jobs from the queue. |

The DX library carries work items and completions, and the JDBC queue client carries
them between runtimes.

## Run the default checks

Use JDK 21 from the Server root. These tests use synthetic data, in-memory
services and local mock endpoints.

```sh
./gradlew --max-workers=2 \
  :shared:libs:kotlin:dx-protocol:test \
  :shared:libs:kotlin:pgmq-client:test
```

The strict queue check needs the Python worker environment and a disposable
PostgreSQL instance.
