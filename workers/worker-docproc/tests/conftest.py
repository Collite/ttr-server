# SPDX-License-Identifier: Apache-2.0
"""Shared fixtures: the repo paths, the cross-repo fixture directory, a pgmq Postgres."""

from __future__ import annotations

from collections.abc import Iterator
from pathlib import Path

import psycopg
import pytest

# Swap included: a container without a limit can take the memory of the whole Docker host.
MEMORY_LIMIT = {"mem_limit": "1g", "memswap_limit": "1g"}

WORKER = Path(__file__).resolve().parents[1]
REPO = WORKER.parents[1]
# The DX fixtures have one source, shared/proto/fixtures/dx: the contracts at its top, the pack, schemas and types below.
DX = REPO / "shared" / "proto" / "fixtures" / "dx"
CONTRACTS = DX
# The D-130 install this repo already vendors (sha-checked by the automation service's PgmqVendorSpec).
PGMQ_SQL = REPO / "services" / "automation" / "src" / "main" / "resources" / "db" / "migration" / "V2__pgmq_1_13_0.sql"


@pytest.fixture(scope="session")
def pg_url() -> Iterator[str]:
    from testcontainers.community.postgres import PostgresContainer

    with PostgresContainer("postgres:18-alpine", driver=None).with_kwargs(**MEMORY_LIMIT) as pg:
        url = pg.get_connection_url()
        with psycopg.connect(url, autocommit=True) as c:
            c.execute(PGMQ_SQL.read_text(encoding="utf-8"))  # no parameters → the simple protocol, many statements
        yield url


@pytest.fixture(scope="session")
def world_db() -> Iterator[str]:
    from testcontainers.community.postgres import PostgresContainer

    from tests.fakes import PACK

    with PostgresContainer("postgres:18-alpine", driver=None).with_kwargs(**MEMORY_LIMIT) as pg:
        url = pg.get_connection_url()
        with psycopg.connect(url, autocommit=True) as conn:
            conn.execute((PACK / "records/ddl/review.sql").read_text())
            # Frozen PX DDL predates the fixed engine columns in S3.3 T6.
            # An explicit test-only migration demonstrates the required deployment delta.
            conn.execute((WORKER / "tests/fixtures/sql/record_columns.sql").read_text())
        yield url
