# DocWH Store

DocWH Store serves the warehouse's corpus, notebook, annotation, and retrieval APIs. It returns page and chunk
citations with their title, locator, source reference, and the legacy `partId` alias. Retrieval accepts graph signals
from its caller and combines them with the stored text, vector, and graph data.

## Local checks

Run the module from a Server checkout composed with `proto-docwh`, `dx-protocol`, `doc-parser`, and the JSON Schema
validator catalog entry. It uses Server's shared NLP proto and Kotlin service libraries. The test suite reuses the
worker's contract fixtures and synthetic `hartland-mini` pack. Library coverage includes bundled response parity
checks and deterministic in-process examples.

```sh
./gradlew --max-workers=1 :services:docwh-store:assemble :services:docwh-store:ktlintCheck
./gradlew --max-workers=1 :services:docwh-store:test
```

To compare the Library cases with a separate approved fixture set, add
`-Pdocwh.library.fixtures=/absolute/path/to/library-fixtures` to the test command. That directory needs
`listPages.json`, `listSources.mart.json`, and `getContext.matches.json`. The override is test-only.

The component suite needs a reviewed local PostgreSQL image containing pgvector and Apache AGE. The fixture
creates its own disposable database and non-superuser role. Pass the local image name explicitly.

```sh
./gradlew --max-workers=1 :services:docwh-store:componentTest -Pdocwh.postgres.image=local-docwh-postgres:test
```

The default storage profile is `memory`. To exercise the PostgreSQL profile locally, supply the database URL,
user, and password with the `DOCWH_STORE_DB_*` environment variables. Any configured downstream service endpoint
must point to the intended development instance.

Store expects an authenticated gateway to establish the caller's identity.
Keep the service and its administration routes isolated from untrusted callers.
The local catalog entry is experimental.

Applied migrations never change, comments included: a fix is a new version. The unit suite's
`ReleasedMigrationsSpec` checks each one against the bytes recorded in
`src/test/resources/released-migrations.sha256`.
