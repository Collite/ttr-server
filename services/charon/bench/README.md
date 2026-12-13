# Charon throughput benchmark

Measures the move-pipe throughput (rows/s and MB/s) of [charon](../../../docs/reference/units/charon.md).

## Move-core micro-bench

`services/charon/src/test/kotlin/org/tatrman/charon/bench/MovePipeBench.kt` is a plain `main()` that pumps 1e5- and
1e6-row Arrow reference sets through the real `ArrowPipe`, from an in-memory IPC source into a buffering target (the
same `serializeBatchesToIpcStream` the object-store target uses), and prints rows/s, MB/s and the cost of computing the
schema fingerprint. It isolates the Kotlin move core from network and I/O: the floor every legal pair is bounded by.

```bash
./gradlew :services:charon:bench
```

`bench` is a `JavaExec` task on the test runtime classpath (see `services/charon/build.gradle.kts`). It is a
measurement, not an assertion, so it is not a test and does not run in CI.

## Per-pair live numbers

Throughput for each legal `(source, target)` pair against real object-store, Redis, PostgreSQL, MSSQL and worker
endpoints needs a running estate; it is not part of this repository's tests.

## Cost-hint fields

When a deployment publishes move costs for its capability registry, these are the fields:

| Field | Meaning |
|---|---|
| `typical_latency_ms` | median wall-clock time of a representative (about 1e5-row) move on that pair |
| `is_idempotent` | `true` for evict and describe; `false` for the moves |
| `max_concurrent` | the per-pod concurrency the move pipe sustains without memory pressure |
