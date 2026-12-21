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

For `GET /notebooks`, Store verifies the caller's Keycloak bearer and requires a nonblank `sub`.
The list includes notebooks the caller owns or can read through a role in `realm_access.roles` or `roles`.
Store computes walk fields for the resulting notebooks. A verified caller without access receives an empty list.
Requests without a usable identity or with malformed subject or role claims receive HTTP 401.
The configured `DOCWH_STORE_SERVICE_TOKEN` can still list across marts.

User listing requires explicit nonblank values for `DOCWH_STORE_AUTH_KEYCLOAK_ISSUER` and
`DOCWH_STORE_AUTH_AUDIENCE`. Store requires the token's issuer to match and its audience claim
to include the configured audience. If either setting is missing or blank, user listing returns HTTP 401.
The configured service credential works independently of these settings.
`DOCWH_STORE_AUTH_JWKS_URI` defaults to the issuer's `/protocol/openid-connect/certs` endpoint.
Named corpus reads continue to use the mart scope established by the gateway.
Keep the service and its administration routes isolated from untrusted callers.
The local catalog entry is experimental.

## Withdraw a document

`POST /load/withdraw` with `{"documentId": "..."}` removes one registered document from the corpus. It accepts the
configured service credential only; any other bearer receives HTTP 401. The document pipeline calls it, after its
own checks, and the route is not meant for people or agents.

In one transaction it removes:
- the document's sources and units;
- their annotations, chunk vectors, notebook memberships and full-text entries;
- their nodes and edges in the live graph arm.

A page derived from this document alone is removed with its vector. A page also derived from another document stays,
with only its edges to the other document, and is listed in `pagesKept`. The answer counts what went. A second call,
or an unknown document, answers zeros.

The route does not remove the pipeline's catalogue row or the staged original bytes, and it does not change the
standby graph arm: when the live arm is the graph database, `standbyGraphStale` is `true` in the answer. A withdrawal
cannot be undone.

Applied migrations never change, comments included: a fix is a new version. The unit suite's
`ReleasedMigrationsSpec` checks each one against the bytes recorded in
`src/test/resources/released-migrations.sha256`.
