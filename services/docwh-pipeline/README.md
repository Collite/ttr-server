# DocWH Pipeline

Pipeline catalogues document assets, validates processing packs, dispatches work, and records completions and lineage. The operator REST and Pipeline gRPC interfaces use the isolated DocWH contracts. The service uses the Server parser, DX queue contracts, JDBC pgmq and operator authentication modules.

The hosted artifact writer emits the existing `protocol/v1.0` JSON. It preserves the processor section order, quoted 64-bit values, omitted scalar defaults and summary metadata. Worker-authored artifacts are read as stored, both while hot and after archival.

A reprocessing job promotes a document when every step of its new plan is done or skipped, apart from shadow steps (families in the role `mentor` or `auditor`). A failed shadow step leaves the plan `PLAN_PARTIAL` and is not reused by later jobs: each later job over the document runs it again.

## Local checks

```sh
./gradlew :services:docwh-pipeline:test :services:docwh-pipeline:ktlintCheck --max-workers=1
./gradlew :services:docwh-pipeline:componentTest --max-workers=1
```

The unit and component suites use the existing worker's contract fixtures and generic pack. The component suite also needs a local Testcontainers runtime with its PostgreSQL image and uses local fake upstreams.

Profile, provider and processor compatibility checks are maintained separately from these local suites.

Applied migrations never change, comments included: a fix is a new version. The unit suite's `ReleasedMigrationsSpec` checks each one against the bytes recorded in `src/test/resources/released-migrations.sha256`.

The unsigned operator bearer mode is for isolated fixtures only. Before any use outside isolated tests, set `DOCWH_PIPELINE_AUTH_VERIFY_SIGNATURE=true` and configure the trusted issuer, JWKS and expected audience.

The realm role that sees every mart is `docwh.pipeline.auth.admin-role` (`DOCWH_PIPELINE_AUTH_ADMIN_ROLE`). Its default is `kantheon-admin`. Set it to the role your realm grants its administrators; job reads still require `docwh-operator`.
