# pgmq-client

A plain JDBC client for pgmq queues. Consumers supply their JDBC driver and add
`PgmqMigrations.LOCATION` to their Flyway locations. The vendored pgmq 1.13.0 SQL
body retains its upstream digest. `LICENSE-pgmq` carries the PostgreSQL License
and Tembo copyright notice and ships in the JAR as `META-INF/LICENSE-pgmq`.

Applied migrations never change, comments included: a fix is a new version. The
unit suite's `ReleasedMigrationsSpec` checks the migration against the bytes
recorded in `src/test/resources/released-migrations.sha256`.

Run the vendor and queue-name checks with
`./gradlew :shared:libs:kotlin:pgmq-client:test :shared:libs:kotlin:pgmq-client:ktlintCheck`.

The component tests start disposable PostgreSQL 16 containers. The Kotlin/Python
round trip uses this checkout's `workers/worker-docproc` and its existing
`uv.lock`. Run with Python 3.13 or later, `uv`, and Docker:

```sh
./gradlew :shared:libs:kotlin:pgmq-client:componentTest -Pdx.requirePeer=true
```

Without the peer or `uv` (on PATH, or named by `UV`), the two cross-language cases are
reported as skipped. The strict flag (or `DX_REQUIRE_PEER=true`, which CI sets) makes a
missing peer or a missing `uv` fail the test instead. For an offline run, use locally cached container images and Python
dependencies and set `UV_OFFLINE=1`.
