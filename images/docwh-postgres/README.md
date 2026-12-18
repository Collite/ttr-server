<!-- SPDX-License-Identifier: Apache-2.0 -->
# `ghcr.io/collite/docwh-postgres`

The PostgreSQL image of the document warehouse: the CloudNativePG PostgreSQL 18 operand image with pgvector 0.8.7 (from
PGDG) and Apache AGE 1.8.0 (`PG18/v1.8.0-rc0`, built from source) added, so the relational, full-text, vector and graph
planes share one database. It keeps the CNPG contract (the postgres uid 26, the entrypoint, barman-cloud), so a
CloudNativePG `Cluster` can name it in `spec.imageName`.

## Pins

A rebuild produces the same extensions as the deployed image `18-0.11.1`, because three inputs are pinned in the
`Dockerfile`:

| Pin | Value | Why |
|---|---|---|
| `BASE_DIGEST` | the `ghcr.io/cloudnative-pg/postgresql:18-standard-bookworm` index as of 2026-12-18 (PostgreSQL 18.7) | the operand tag floats |
| `PGVECTOR_VERSION` | `0.8.7-1.pgdg12+2` (pgvector 0.8.7) | the base bundles pgvector and moves it with the base; the pin replaces it |
| `AGE_REF` | `PG18/v1.8.0-rc0` (AGE 1.8.0) | a git ref, built from source |

To move one, change it in the `Dockerfile`, then check the result in a container (after `CREATE EXTENSION vector, age`):
`SELECT extname, extversion FROM pg_extension`. Read the new base digest with
`docker buildx imagetools inspect ghcr.io/cloudnative-pg/postgresql:18-standard-bookworm`, and the pgvector builds
PGDG still serves with `apt-cache madison postgresql-18-pgvector` inside the image. A pgvector version change needs
`ALTER EXTENSION vector UPDATE` on existing databases; moving to pgvector 1.0.0 is planned separately.

## Tags

A `docwh-postgres/v<x.y.z>` tag publishes `ghcr.io/collite/docwh-postgres:18-<x.y.z>` for linux/amd64 through
`.github/workflows/release-image.yml` (the dockerfile lane). The tag always starts with the PostgreSQL major, because
CloudNativePG reads the major from it and refuses a tag without one. The image has its own version line, so it is
released by tag only and is not part of an `all` dispatch. When the PostgreSQL major changes, bump `PG_MAJOR`, the
base tag and the `18-` prefix in `release-image.yml` together.

## Accepted scan findings

The release scan (`.github/workflows/scan-image.yml`) fails on CRITICAL findings unless an allow-list lists them with a
statement. Three CRITICAL findings of the Debian 12 base image are accepted in `trivyignore.yaml` in this directory
until 2027-03-31, each scoped to its one Debian package: `libsqlite3-0` (CVE-2025-7458), `libxml2` (CVE-2026-6653) and
`zlib1g` (CVE-2023-45853). Debian has no fixed package for any of them. The file is read only by the scan of this
image, together with the repository-wide `.trivyignore.yaml`, so no other image's scan is affected. The statements say
why each is accepted, and the report attached to the tag's release shows them as suppressed. After the expiry date they
fail the scan again, unless the base image has moved to a release with the fixes.

## Build it locally

```sh
docker build -t local-docwh-postgres:dev images/docwh-postgres
```

This builds for the machine's own architecture, which is what local tests need. For an amd64 cluster from an
Apple-silicon Mac, add `--platform linux/amd64` (slow under emulation: AGE compiles from source).

## Use it in the Store's database tests

The docwh-store component tests start this image with Testcontainers. Pass the image with
`-Pdocwh.postgres.image=<image>`: a released tag (`ghcr.io/collite/docwh-postgres:18-<x.y.z>`) or a local build
(`local-docwh-postgres:dev`). Without the property, the database cases are skipped; add
`-Pdocwh.store.requireImage=true` to make a missing image fail the run instead, as a CI job will want.

`just test-docwh-store-db <image>` runs exactly that strict command for a local image. CI does it too: the `docwh-store-db`
job in `.github/workflows/ci.yml` builds this directory on the runner for linux/amd64 (no push, no registry login: the base
image is public, and the layers are cached between runs), tags it `local-docwh-postgres:ci` and runs the Store's component
tests with `-Pdocwh.store.requireImage=true`, so a missing image fails the job instead of skipping the database cases. The
general `component-test` job does not set the flag; there those cases are still reported as skipped.
