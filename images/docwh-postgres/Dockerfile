# SPDX-License-Identifier: Apache-2.0
#
# The CloudNativePG operand image of the document warehouse's PostgreSQL (docwh-store). One database carries all four
# planes: relational, full-text (tsvector/GIN, core), vector (pgvector) and graph (Apache AGE). The stock CNPG operand
# image ships neither pgvector nor AGE, so this image adds both on top of the CNPG PostgreSQL 18 base, which keeps the
# CNPG contract (barman-cloud, the postgres uid 26, the entrypoint). pg_trgm is core contrib and already present.
#
# Released by tag: `docwh-postgres/v<x.y.z>` → release-image.yml's dockerfile lane builds it on an amd64 runner and
# pushes ghcr.io/collite/docwh-postgres:18-<x.y.z>. Two rules the lane keeps:
#   1. the tag carries the PostgreSQL major in front — CNPG parses it to determine the major and refuses a tag
#      without one ("invalid version tag");
#   2. the image is built for the cluster's architecture (linux/amd64). A plain `docker build` on an Apple-silicon
#      Mac produces arm64 only, which an amd64 node refuses with "no match for platform".
#
# Three pins keep a rebuild's extensions the same as the deployed image's, 18-0.11.1 (the README says how to move each):
#   - the base by digest: CNPG operand tags float. `18-standard-trixie` is the PostgreSQL 18 line on Debian 13;
#   - pgvector by its exact PGDG package version: the apt package floats too;
#   - Apache AGE by its release ref.
# Move the base in step with the operator's supported operand version, and the `18-` tag prefix in release-image.yml
# with PG_MAJOR.

ARG PG_MAJOR=18
# ghcr.io/cloudnative-pg/postgresql:18-standard-trixie, the multi-arch index as of 2026-12-21
# (PostgreSQL 18.7, Debian 13).
ARG BASE_DIGEST=sha256:098d55e73d851849dc7eb0cc4d7f2c93c33c57696bcccccedbde746641e21b54
# pgvector 0.8.7, the version deployed in 18-0.11.1: the PGDG build of the same Debian revision for Debian 13,
# against PostgreSQL 18.7.
ARG PGVECTOR_VERSION=0.8.7-1.pgdg13+2
# The Apache AGE release for PostgreSQL 18. There is no 1.6.x for PG18 — the PG18 line starts at 1.7.0, and
# PG18/v1.8.0-rc0 is the "Release v1.8.0 for PG18" (2026-07-09).
ARG AGE_REF=PG18/v1.8.0-rc0

# ── Stage 1: compile Apache AGE against the matching PostgreSQL dev headers ──
FROM ghcr.io/cloudnative-pg/postgresql:${PG_MAJOR}-standard-trixie@${BASE_DIGEST} AS age-build
ARG PG_MAJOR
ARG AGE_REF
USER root
RUN apt-get update && apt-get install -y --no-install-recommends \
        build-essential git flex bison \
        postgresql-server-dev-${PG_MAJOR} \
    && rm -rf /var/lib/apt/lists/*
RUN git clone --depth 1 --branch ${AGE_REF} https://github.com/apache/age.git /tmp/age \
    && cd /tmp/age \
    && make PG_CONFIG=/usr/lib/postgresql/${PG_MAJOR}/bin/pg_config \
    && make install PG_CONFIG=/usr/lib/postgresql/${PG_MAJOR}/bin/pg_config

# ── Stage 2: the runtime image = CNPG base + pgvector (apt) + AGE (copied) ────
FROM ghcr.io/cloudnative-pg/postgresql:${PG_MAJOR}-standard-trixie@${BASE_DIGEST}
ARG PG_MAJOR
ARG PGVECTOR_VERSION
USER root
# pgvector from PGDG (the CNPG trixie base has the PGDG apt source configured). The `standard` base already ships
# pgvector (1.0.0 at BASE_DIGEST), so the pin replaces it: hence --allow-downgrades.
RUN apt-get update && apt-get install -y --no-install-recommends --allow-downgrades \
        postgresql-${PG_MAJOR}-pgvector=${PGVECTOR_VERSION} \
    && rm -rf /var/lib/apt/lists/*
# AGE artifacts (the .so + the SQL/control files) from the build stage.
COPY --from=age-build /usr/lib/postgresql/${PG_MAJOR}/lib/age.so           /usr/lib/postgresql/${PG_MAJOR}/lib/
COPY --from=age-build /usr/share/postgresql/${PG_MAJOR}/extension/age*      /usr/share/postgresql/${PG_MAJOR}/extension/
# Back to the CNPG-required non-root uid.
USER 26
