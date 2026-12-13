# Connect JDBC, ADBC and other Flight SQL clients

The query service speaks [Arrow Flight SQL](https://arrow.apache.org/docs/format/FlightSql.html) on its Flight SQL edge
(port 7308, opt-in). Any Flight SQL client can read the model through it: the stock Arrow Flight SQL JDBC driver
(DBeaver, IntelliJ, DataGrip, any JVM tool), ADBC (`adbc_driver_flightsql` for pandas, Polars or DuckDB), and the
`tatrman://` SQLAlchemy dialect ([ttr-sqlalchemy](../reference/units/ttr-sqlalchemy.md); for Superset see
[connect Superset](connect-superset.md)). Every statement goes through the
[governed query path](../overview/query-path.md) as you: your roles and row rules apply.

## Before you start

- The edge is enabled on the server (`QUERY_FLIGHT_ENABLED=true` with an issuer; see
  [query configuration](../reference/units/query.md#flight-sql-edge)). Ask the operator for the edge address: behind a
  gateway it is TLS on port 443 (for example `flight.<host>`); without one, port-forward the pod.
- You have a user in the realm the edge trusts. Password login needs the realm's password client (default `jdbc`) to
  allow direct-access grants.
- You know the world you want to read, for example `hartland_us`. The served worlds are in `/status` of the query
  service (`worlds`).

To reach an edge without a gateway:

```bash
kubectl -n <namespace> port-forward deploy/query 7308:7308
```

## Connect with DBeaver or IntelliJ

1. Download `flight-sql-jdbc-driver-18.3.0.jar` from Maven Central (`org.apache.arrow:flight-sql-jdbc-driver`; the
   edge is tested with 18.3.0).
2. Register it as a custom driver:
   - **DBeaver:** *Database → Driver Manager → New*. Class name `org.apache.arrow.driver.jdbc.ArrowFlightJdbcDriver`,
     URL template `jdbc:arrow-flight-sql://{host}:{port}/`, default port `443`; add the jar under *Libraries*.
   - **IntelliJ or DataGrip:** *Database → + → Driver*, the same class and jar.
3. Add the JVM flag Arrow needs on JDK 17 and later, `--add-opens=java.base/java.nio=ALL-UNNAMED`: in DBeaver on its
   own line after `-vmargs` in `dbeaver.ini`; in IntelliJ in the data source's *Advanced → VM options*.
4. Create a connection with that driver: host and port of the edge, your realm user name and password in the login
   fields. Under *Driver properties* add `world` = `hartland_us`, and `useEncryption` = `false` for a port-forward.
5. Click *Test connection*.

The equivalent JDBC URLs:

```
jdbc:arrow-flight-sql://flight.<host>:443/?useEncryption=true&world=hartland_us
jdbc:arrow-flight-sql://localhost:7308/?useEncryption=false&world=hartland_us
```

A URL property the driver does not know travels as a gRPC header; that is how `world` reaches the edge.

## Connect with pandas over ADBC

1. Install the driver: `pip install adbc-driver-flightsql pyarrow pandas`.
2. Connect with a user name and password (or a bearer token) and the world as a call header:

```python
import adbc_driver_flightsql.dbapi as flightsql
from adbc_driver_flightsql import DatabaseOptions

with flightsql.connect(
    "grpc+tls://flight.<host>:443",                  # grpc://localhost:7308 for a port-forward
    db_kwargs={
        "username": "<user>",
        "password": "<password>",                    # or DatabaseOptions.AUTHORIZATION_HEADER.value: f"Bearer {token}"
        f"{DatabaseOptions.RPC_CALL_HEADER_PREFIX.value}world": "hartland_us",
    },
) as conn, conn.cursor() as cur:
    cur.execute(
        "SELECT warehouse.warehouse_name AS dc, SUM(channel_sales.ext_sales_price) AS revenue "
        "FROM er.entity.channel_sales JOIN er.entity.warehouse GROUP BY warehouse.warehouse_name"
    )
    df = cur.fetch_df()
```

Receipts record the client as `adbc`, from the driver's user agent.

## Check it worked

- The navigator shows one catalog, the world, with the schemas `er.entity`, `obj.query` and `db.dbo`.
- `SELECT * FROM er.entity.warehouse` returns rows.
- A wrong password fails the connect with `password_refused: Keycloak refused the password grant (401 invalid_grant).`;
  a world the server does not serve fails with `unknown_world: World '<x>' is not served here; the worlds are …`.

## Authentication

Every call is authenticated; there is no anonymous mode. Both ways end in the same identity, the realm's
`preferred_username` and realm roles:

- **User name and password** (`user` and `password` properties). The edge exchanges them for an access token with
  Keycloak's direct-access grant, returns the token in the handshake, and the driver sends it from then on. The edge
  keeps neither. The driver logs in once per connection and does not refresh the token: when it expires, reconnect.
- **A bearer token** (`token` property), sent as `Authorization: Bearer`. Access tokens are short-lived, so a `token=`
  URL goes stale; password login is the practical desktop path.

A token the realm did not sign, or an expired one, fails with `invalid_token: The bearer token was not accepted
(<reason>).`; no credential at all fails with `missing_credentials: …`.

## Choosing the world

A connection reads one world. Name it with either property:

| Property | How it travels | Notes |
|---|---|---|
| `world=<world>` | a gRPC header on every call | recommended |
| `catalog=<world>` | the driver's `SetSessionOptions(catalog)` at connect; the edge answers with a `ttr_world` cookie the driver returns on every call | with driver 18.3.0, closing such a connection reports `Channel shutdown invoked` ([apache/arrow-java#863](https://github.com/apache/arrow-java/issues/863)); statements are unaffected |

The world is the connection's only catalog. With no world, no catalog is listed, and the door keeps its routing by
table unless the server requires a world (`world_unspecified`). To read another world, create a second connection.

A statement may qualify a table with its own catalog (`hartland_us.er.entity.warehouse`); the qualifier is ignored.
Naming **another** catalog is refused before anything runs: `world_mismatch: the statement reads catalog
'hartland_cz', but this connection's world is 'hartland_us'.` The edge also checks the answer: if the door ran the
statement on a connection other than the world's, the read fails with `world_mismatch`.

A world selects the data; your roles and row rules decide what of it you read. Worlds grant nothing.

## Writing statements

| Flight SQL / JDBC | Tatrman |
|---|---|
| catalog | the connection's world |
| schema `er.entity` | the model's entities |
| schema `obj.query` | saved logical queries without parameters, read like views |
| schema `db.dbo` | bound physical tables and views |

- Use full names: `SELECT * FROM er.entity.warehouse`, `SELECT * FROM obj.query.revenue_per_customer`,
  `SELECT * FROM db.dbo.inventory`. Quote a reserved word (`"count"`, `"value"`, `"year"`); the edge publishes its
  keyword list as `SQL_KEYWORDS`, so clients quote for you.
- A tool that writes SQL from the catalog quotes the dotted schema as one name (`SELECT t.* FROM "er.entity".warehouse
  t`); the edge reads a quoted `"er.entity"`, `"db.dbo"` or `"obj.query"` at the head of a name as its two parts.
- The layer comes from the names: `er.entity` and `obj.query` read entities, `db.dbo` reads tables, so a name both
  layers hold is never ambiguous. A bare name is read in the layer of the statement's qualified names; in a statement
  with none, the door refuses a name both layers hold (`detection_failed`).
- Write each statement in one layer. Mixing `er.entity` and `db.dbo` is refused (`validator_mixed_layer_tree`, or
  `detection_failed`), except when every entity named is also a table: the door then reads the entities as their
  tables and adds a `schema_corrected` warning.
- Entity and table columns are typed from the model; a saved query's columns come from its first row, run as you.
- The edge is read-only: no DML, no transactions, no bound parameters (`?`), no uploads.

## Reading results

- Rows stream batch by batch. An answer with no rows still has its columns (driver 15.0.0 and later lists them twice:
  [apache/arrow#44467](https://github.com/apache/arrow/issues/44467)).
- The last batch carries JSON app metadata: `correlation_id` (quote it when asking an operator about a statement),
  `connection_id`, `rows_total`, `top_n_applied` and `notices`. The JDBC driver does not surface it; ADBC and
  `pyarrow.flight` can read it.
- **Row caps.** A statement gets up to your ceiling: the server's `VALIDATE_MAX_TOP_N`, or a higher value for a role
  the realm grants you (for example `bi-reader`, if the operator configured one in `VALIDATE_MAX_TOP_N_BY_ROLE`). Your
  own `LIMIT` lowers it. An answer the ceiling cut carries `top_n_applied: true` and a notice with `requested: 0` and
  `applied` = the ceiling: a full page with that notice means the ceiling, not the end of the data. See
  [row caps](../reference/units/validate.md#row-caps).
- **Errors** are Flight errors whose description is `"<code>: <one sentence>"`, for example
  `translator_rejected: Object 'warehouse' not found within 'er' — did you mean: warehouse, warehouse_id?`. The code is
  also in the `x-ttr-code` error metadata; a refusal that points into the statement carries `x-ttr-line` and
  `x-ttr-column` (1-based). Refusals raised while the call is authenticated (`missing_credentials`, `invalid_token`,
  `unknown_world`) carry no metadata.

Every statement leaves a receipt on the server, refused ones included. Operators look it up by `correlation_id` or
user; see [the receipts store](../reference/units/query.md#receipts-store).
