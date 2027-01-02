# Connect Superset

Tatrman Server publishes the model through its [governed query path](../overview/query-path.md), and any SQL-speaking
BI tool can read through it. Apache Superset is the reference pairing: it reads through the query service's Flight SQL
edge with [ttr-sqlalchemy](../reference/units/ttr-sqlalchemy.md), which carries the `tatrman://` SQLAlchemy dialect and
Superset's engine spec for it. On the open server you run Superset yourself; this page shows how.

Every chart, dataset and SQL Lab statement goes through translate, validate and dispatch like any other caller's.
Validate writes the viewer's row rules into the plan, however the chart was built. Put a rule that has to hold for every
chart on the table: a rule on an entity does not cover its table. The rules hold only if the edge knows who the viewer
is, so **a Tatrman database always reads as its viewer**, with the viewer's own Keycloak token, never a shared login.
Each statement leaves a [receipt](../reference/units/query.md#receipts-store) on the server.

## Before you start

- A server whose Flight SQL edge you can reach (see [connect Flight SQL clients](connect-flight-sql-clients.md#before-you-start)).
- The Keycloak realm that edge trusts (its `QUERY_FLIGHT_AUTH_ISSUER`), reachable at the same URL from the browser
  and from Superset: Keycloak stamps a token with the URL it was asked at, and the edge refuses any other issuer.
- A confidential client in that realm for Superset, standard flow on.

## Try it locally with compose

`compose/superset/` runs Superset 6.1.0 against a server's Flight edge, with two example databases (`hartland_us`,
`hartland_cz`) and Keycloak sign-in. It is for trying the pairing out, not a production topology: one container, no
workers, no cache, metadata in a local Postgres, plain HTTP on localhost.

1. Make the edge reachable on the host at 7308: `kubectl -n <namespace> port-forward deploy/query 7308:7308`. For an
   edge behind a gateway, change the URIs in `compose/superset/bundle/databases/` to `tatrman://flight.<host>/<world>`
   (TLS on 443).
2. In the realm, give the Superset client two redirect URIs: `http://localhost:8088/oauth-authorized/keycloak`
   (signing in) and `http://localhost:8088/api/v1/database/oauth2/` (reading). A second client may do the reading
   instead (`TATRMAN_CLIENT_ID`). If the edge sets `QUERY_FLIGHT_AUTH_AUDIENCE`, the reading client's tokens must carry
   that audience (an audience mapper).
3. Fill in the environment and start the stack:

   ```bash
   cd compose/superset
   cp .env.example .env              # SUPERSET_SECRET_KEY, KEYCLOAK_ISSUER, KEYCLOAK_CLIENT_ID/SECRET
   docker compose up -d --build
   ```

4. Open `http://localhost:8088` and choose *Sign in with keycloak*.

The `init` service builds the metadata schema and Superset's roles, then imports the two example databases (one per
world, impersonation on, DML off). Users who sign in become `Gamma`; members of the group in `SUPERSET_ADMIN_GROUP`
become `Admin`, which needs a `groups` mapper on the client. `docker compose down -v` stops the stack and discards
its metadata.

**Check it worked:** open `hartland_us` in SQL Lab. Superset sends you to Keycloak once to let it read on your behalf;
then `SELECT * FROM er.entity.warehouse` returns rows, and the database lists the schemas `er.entity`, `obj.query` and
`db.dbo`.

To try an unreleased `ttr-sqlalchemy`, put its wheel into `compose/superset/wheels/`; it replaces the pinned one:

```bash
uv build --wheel ../../shared/libs/python/ttr-sqlalchemy -o wheels
docker compose build
```

Another release of the base image: `docker compose build --build-arg SUPERSET_IMAGE=ghcr.io/collite/superset:<tag>`.

## Set up your own Superset

1. Install the driver into Superset's own Python environment:

   ```bash
   pip install ttr-sqlalchemy
   ```

   The engine spec registers itself through the `superset.db_engine_specs` entry point. It is tested on Superset 6.1.0
   (SQLAlchemy 1.4.54). The official `apache/superset:6.1.0` image also needs `psycopg2-binary` (a Postgres metadata
   database) and `authlib` (Keycloak sign-in); the [image below](#the-superset-image) has all three.

2. Add a per-database OAuth2 client, `DATABASE_OAUTH2_CLIENTS["tatrman"]`, to `superset_config.py`. This is how each
   viewer's token reaches the edge:

   ```python
   DATABASE_OAUTH2_CLIENTS = {
       "tatrman": {
           "id": "superset-db",                                      # a confidential client, standard flow on
           "secret": "…",
           "issuer": "https://keycloak.example.com/realms/hartland",  # the realm the edge trusts
           # "scope": "openid",                                      # the default
           # or, for a provider that is not Keycloak: "authorization_request_uri" and "token_request_uri"
       }
   }
   ```

   The client's redirect URI is `https://<superset host>/api/v1/database/oauth2/`. If the edge sets
   `QUERY_FLIGHT_AUTH_AUDIENCE`, the client's tokens must carry that audience.

3. Let viewers sign in to Superset with the same realm (`AUTH_OAUTH`, Flask-AppBuilder's `keycloak` provider), so the
   consent is one click and the Superset user is the person reading.

4. Add one database per world, with *Advanced → Security → Impersonate logged in user* on, and DML and file uploads
   off:

   ```
   tatrman://flight.<host>/hartland_us              behind a gateway (TLS on 443)
   tatrman://localhost:7308/hartland_us?tls=false   through a port-forward
   ```

   A database without impersonation refuses to connect, and so does one with no OAuth2 client to get a token from;
   both say why. `BI_REQUIRE_IMPERSONATION = False` lifts this for a local trial with a fixed token or a user in the
   URL; it is not for a shared Superset.

5. **Check it worked:** open the database in SQL Lab as a viewer, give consent once, and run a query.

## What viewers see

- **The first read of a database asks for consent** in a Keycloak tab. Superset then keeps the token and refreshes it;
  when the Keycloak session behind it ends, or the edge stops accepting the token, the viewer signs in again.
- **Schemas:** `er.entity` (entities), `obj.query` (saved logical queries, read like views), `db.dbo` (bound tables).
  Columns are typed from the model; dates and timestamps are temporal.
- **Time grains:** day, month, quarter and year. There is no week grain: the translator cannot truncate a date to its
  week.
- **Answers the row cap cut are refused, not shown.** The door caps every answer at the viewer's ceiling
  (`VALIDATE_MAX_TOP_N`, raised per role with `VALIDATE_MAX_TOP_N_BY_ROLE`; see
  [row caps](../reference/units/validate.md#row-caps)); a chart's own row limit lowers it. A chart whose answer reaches
  the ceiling gets a warning naming the ceiling, because a chart over part of the rows would mislead. SQL Lab asks for
  one row more than its limit, so keep SQL Lab's limit below the ceiling. Superset holds a whole answer in memory, so
  the ceiling also bounds that.
- **Refusals** read as the edge's code and sentence, for example `translator_rejected: Object 'warehouse' not found
  within 'er' …`.
- **Embedded dashboards** (Superset guest tokens) cannot read a Tatrman database: a guest has no token of their own.

## The Superset image

`ghcr.io/collite/superset` is the official Apache Superset image plus what a deployment needs and the image does not
ship: `psycopg2-binary`, `authlib` and `ttr-sqlalchemy`. No configuration is baked in; a deployment mounts its own
`superset_config.py`. The compose stack above builds on it.

- **Pinned:** the base by digest (`apache/superset:6.1.0@sha256:…`), the three packages by version, and everything they
  pull in held to Superset's own pins (its `/app/requirements/base.txt`, as a constraint). The build fails if the
  engine spec does not load inside that Superset.
- **Tags:** `<Superset version>-ttr<N>`, for example `6.1.0-ttr1`. A new pin is the next `N`; a new Superset restarts at
  `-ttr1`. A pushed tag is never rebuilt.
- **amd64 only.** The base is pulled from Docker Hub directly (it is not a Docker official image, so the base-image
  mirror does not copy it); on `TOOMANYREQUESTS`, rerun the job.

To build it locally: `docker build -t superset-ttr:local images/superset`. CI builds it, without pushing, on any change
under `images/superset/`.

To release a new tag (tag-only; not part of `just publish`), from an up-to-date `master`:

1. Push the tag:

   ```bash
   git tag superset/v6.1.0-ttr1 && git push origin superset/v6.1.0-ttr1
   ```

2. `release-image.yml` builds `images/superset` and pushes `ghcr.io/collite/superset:6.1.0-ttr1`. It refuses a version
   that is not `<x.y.z>-ttr<N>`.
3. The first push of a new package creates it unlinked and private, and a cluster's pull credential gets `403` on it.
   In the package's settings on GitHub, connect it to `Collite/ttr-server` and make it public, as for the other
   images. Later tags keep these settings.
4. **Check it worked:** the package page on GitHub lists the new tag, linked to `Collite/ttr-server` and public.

See [release lanes](../reference/release-lanes.md) for the other image lanes.
