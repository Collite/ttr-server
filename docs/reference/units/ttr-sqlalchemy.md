# ttr-sqlalchemy

A Python DB-API driver and the **`tatrman://`** SQLAlchemy dialect for a Tatrman Server's Arrow Flight SQL edge
([query](query.md#flight-sql-edge)). Published to PyPI as `ttr-sqlalchemy`, imported as `ttr_sqlalchemy`. Superset,
pandas and anything else that takes a SQLAlchemy URL use it to read the model through the
[governed query path](../../overview/query-path.md), with the caller's roles and row rules applied. It speaks Flight
SQL through `pyarrow.flight`: no gRPC stubs, no native driver beyond pyarrow.

## Interfaces

- Entry points: `sqlalchemy.dialects` → `tatrman = ttr_sqlalchemy.dialect:TatrmanDialect`, and
  `superset.db_engine_specs` → `tatrman = ttr_sqlalchemy.superset:TatrmanEngineSpec`.
- Modules: `ttr_sqlalchemy.dbapi` (PEP 249 driver), `ttr_sqlalchemy.dialect`, `ttr_sqlalchemy.superset` (Superset's
  engine spec), `ttr_sqlalchemy.errors`.
- Requires Python 3.10 or later, SQLAlchemy 1.4 or 2.x, pyarrow 16 or later. Install with `pip install ttr-sqlalchemy`.

### Connection URL

```python
import sqlalchemy as sa

engine = sa.create_engine(
    "tatrman://flight.<host>/hartland_us",     # one URL = one world
    connect_args={"token": access_token},       # or user= / password=
)
```

| URL part | Meaning |
|---|---|
| host, port | the edge: `flight.<host>` (port 443, TLS) behind a gateway; `localhost:7308` with `?tls=false` through a port-forward |
| database | the world (`hartland_us`, `hartland_cz`), sent on every call; the connection reads that world only. Without one the door keeps its routing by table, unless it requires a world (`world_unspecified`). |
| user, password | optional; the edge exchanges them for a bearer at connect, and the password is not sent again |
| `?tls=` | `true` (default) or `false` |
| `?tls_skip_verify=` | `true` skips certificate verification (a test server with its own CA) |
| `?timeout=` | seconds, for every call; none by default |
| `?client=` | `superset`, `jdbc`, `adbc` or `other` (default): the client the receipts record |

`connect_args` take the same names (`token`, `user`, `password`, `tls`, `timeout`, `client`), plus `tls_root_certs`
as PEM bytes. A `token` is an access token from the realm, sent as `Authorization: Bearer`; Superset's impersonation
puts the viewer's there. Access tokens are short-lived and a pooled connection outlives them: with
`pool_pre_ping=True` a connection whose bearer is no longer accepted is replaced on checkout (with a user and password
the replacement logs in again; a fixed `token` keeps failing until you pass a fresh one). To read two worlds, make two
engines.

### Catalog

```python
inspector = sa.inspect(engine)
inspector.get_schema_names()                 # ['er.entity', 'obj.query', 'db.dbo']
inspector.get_table_names("er.entity")       # the model's entities
inspector.get_view_names("obj.query")        # saved logical queries without parameters
inspector.get_table_names("db.dbo")          # bound physical tables and views
inspector.get_columns("warehouse", schema="er.entity")
```

Columns are typed from the Arrow schema the edge publishes (`int64` → `BigInteger`, `decimal128(p, s)` →
`Numeric(p, s)`, `date32` → `Date`, `timestamp` → `DateTime`, `utf8` → `String`, `bool` → `Boolean`). Primary keys come
from the model; foreign keys only from E-R relations that state join pairs, one key per relation (named
`<table>_<columns>_fkey`). The edge is read-only: no DML, no transactions (`commit` and `rollback` are no-ops so pools
keep working).

Every identifier the dialect writes is quoted, and a dotted schema is two quoted names:
`SELECT "er"."entity"."warehouse"."city" FROM "er"."entity"."warehouse"`. Hand-written SQL may stay unquoted
(`SELECT city FROM er.entity.warehouse`) except for reserved words (`"count"`, `"value"`, `"year"`).

### Parameters

Named, `:name`, from a mapping:

```python
conn.execute(sa.text("SELECT * FROM er.entity.warehouse WHERE city = :city"), {"city": "Boston"})
```

The edge takes no bound parameters, so the driver writes each value into the statement as a literal: strings quoted
(`'O''Brien'`), `DATE '…'`, `TIMESTAMP '…'`, `TIME '…'`, `None` as `NULL`, booleans as `TRUE` and `FALSE`. A `:name`
inside a string literal, a quoted identifier or a comment is left alone. A name with no value is refused before
anything is sent (`parameter_unbound`); a value with no safe literal (bytes, a datetime with a time zone, NaN) is
refused (`parameter_type`); positional parameters are refused (`parameter_style`).

### Results

A result is read **whole** before its first row is returned: the edge holds an answer's last batch until the door's
receipt names the connection it ran on, and fails the stream with `world_mismatch` if that is another world's, so such
an answer yields no rows, only the error. The door caps every answer at the caller's ceiling
([row caps](validate.md#row-caps)); a statement without a `LIMIT` gets the ceiling. The ceiling also bounds the memory
an answer takes.

The DB-API cursor carries what the edge says about the answer (its last batch's app metadata):

```python
with engine.connect() as conn:
    result = conn.exec_driver_sql("SELECT * FROM er.entity.channel_sales LIMIT 10000")
    rows = result.fetchall()
    cursor = result.cursor
    cursor.correlation_id   # finds the statement's receipt
    cursor.connection_id    # the connection the door ran it on
    cursor.top_n_applied    # True: the cap cut the answer
    cursor.notices          # [{'code': 'top_n_applied', 'requested': 0, 'applied': 200, …}]
```

`cursor.fetch_arrow_table()` returns the answer as the Arrow table it arrived as.

### Errors

Refusals keep the edge's code and sentence: `err.code`, `err.message`, and `str(err)` = `"<code>: <sentence>"`.
Through SQLAlchemy they arrive wrapped (`sqlalchemy.exc.DBAPIError`, the driver's error as `.orig`).

| PEP 249 class | Codes |
|---|---|
| `ProgrammingError` | the statement's fault: `translator_rejected`, `parameter_unbound`, … (the default) |
| `DatabaseError` | refused on access: `access_denied`, `column_denied`, `permission_denied`, `world_mismatch` |
| `OperationalError` | no answer to give: `missing_credentials`, `invalid_token`, `password_refused`, `unknown_world`, `world_unspecified`, any `*_unavailable` |
| `InternalError` | the door's own failure: `query_failed`, `translator_failed`, … |
| `NotSupportedError` | `executemany`, a value with no literal |

### Superset engine spec

The engine spec makes a Tatrman database always read as its viewer: it needs Superset's per-database OAuth2
(`DATABASE_OAUTH2_CLIENTS["tatrman"]`) and *Impersonate logged in user*, and refuses to connect without them. Tested on
Superset 6.1.0. Set-up: [connect Superset](../../how-to/connect-superset.md).

### The DB-API without SQLAlchemy

```python
from ttr_sqlalchemy import dbapi

with dbapi.connect(host="localhost", port=7308, world="hartland_us", tls=False, user="<user>", password="…") as conn:
    cur = conn.cursor()
    cur.execute("SELECT * FROM er.entity.warehouse")
    print(cur.fetchall())
```

## Configuration

None of its own: everything is in the URL or `connect_args`. The live test suite reads `TTR_FLIGHT_URL`,
`TTR_FLIGHT_USER` and `TTR_FLIGHT_PASSWORD`.

## Build and test

```bash
just test-py ttr-sqlalchemy                      # against the recorded edge (tests/fixtures/edge.py)
just lint-py ttr-sqlalchemy
cd shared/libs/python/ttr-sqlalchemy
TTR_FLIGHT_URL=localhost:7308 TTR_FLIGHT_USER=<user> TTR_FLIGHT_PASSWORD=… uv run pytest -m live -v
# the engine spec, inside Superset 6.1.0 (its PyPI package leaves cachetools out of its dependencies)
uv run --isolated --python 3.10 --with apache-superset==6.1.0 --with cachetools pytest -q
```

The recorded edge is an in-process Flight SQL server that answers as the real one does; it decodes the driver's
commands with Apache Arrow's `FlightSql.proto` (vendored under `tests/fixtures/vendor/`), so the driver's encoding is
checked against the real schema. CI also runs the suite on Superset's floor (Python 3.10, SQLAlchemy 1.4.54, pyarrow
16) and inside Superset 6.1.0. Release: `just publish alchemy release set <x.y.z>` (short for
`just publish wheel ttr-sqlalchemy release set <x.y.z>`) pushes a `python-sqlalchemy/v<x.y.z>-RELEASE` tag and the
wheel goes to PyPI ([release](../../how-to/release.md)).
