# identity

The user and role directory, and an OPA bundle server. It serves user records with their roles per source (Keycloak,
an ERP, Entra ID), synced from those sources into its own PostgreSQL, and OPA policy bundles that carry the role
hierarchy. It is a role-enrichment source, never an identity authority: callers identify users from their bearer
tokens, and `validate` asks `identity` only to expand an ERP role hierarchy the token does not carry (when its role
source is `whois`). See [architecture](../../overview/architecture.md).

## Interfaces

| | |
|---|---|
| HTTP | port `7110` (`WHOIS_SERVER_PORT`); no gRPC, no MCP |
| Consumed | in `db` mode: its own PostgreSQL, the Keycloak admin API, an ERP database (JDBC) |
| Image | `ghcr.io/collite/identity` |
| Helm value key | `whois` |

The user record shape is `UserRecord` from the `whois-common` library: `internalId`, `email`, `firstName`,
`lastName` and `identities`, a map from source (`KEYCLOAK`, `ERP`, `ENTRAID`) to `{userId, userName, active,
userRoles}`.

## HTTP routes

Read from `infra/identity/src/main/kotlin/org/tatrman/identity/routes/WhoisRoutes.kt`. All `GET`, no authentication.

| Path | Purpose |
|---|---|
| `/whois` | Look up users; answers a JSON array of `UserRecord` (empty when none). One form, the first present in this order: `?internal_id=<n>`, `?user_id=<id>&user_id_type=<keycloak\|erp\|entraid>`, `?email=<address>`, or `?id=<id>` (a user id in any source). No parameter, or an unknown `user_id_type`, is `400`. |
| `/bundle/{type}/roles.tar.gz` | An OPA bundle (`application/gzip`) for `{type}` = `keycloak`, `erp` or `entraid` (case-insensitive; else `400`): `.manifest` (roots `erpsql/authz`, `role_hierarchy`, `table_permissions`), `data.json` (every `.json` file under the policy directory deep-merged, plus `role_hierarchy` from the repository) and every `.rego` file under the policy directory. ETag from the policy files' timestamps; `If-None-Match` answers `304`. |
| `/health` | Liveness: `{"status":"ok"}`. |
| `/ready` | `{"status":"ready","users":"<count>"}`. |

## Repository modes

- **`json`** (default): users are read once at start from the file at `WHOIS_JSON_FILE_PATH`, or, when that is unset
  or missing, from the `whois.json` bundled in the image. No database, no sync. The bundled file holds five fictional
  sample users on an `.example` domain, each with a Keycloak, ERP and Entra ID identity; it serves local runs and tests.
- **`db`**: users live in PostgreSQL (`who-is-database`, Flyway migrations at start). Each enabled source syncs on its
  own interval (`interval-seconds` > 0; the first sync runs at start). Keycloak and the ERP have sync clients; the
  Entra ID sync settings are read but no client is registered, so that source is skipped.

### The ERP user source

An ERP's user schema is its own, so the image ships no ERP SQL. The ERP sync (`WHOIS_ERP_SYNC_ENABLED`, `db` mode)
runs four queries from `erp-database.queries`, each returning the columns named here:

| Key (env var) | Columns |
|---|---|
| `users` (`ERP_USERS_QUERY`) | `user_id`, `username`, `fullname` (`"First Last"`), `email`: the users to sync, active ones only |
| `roles` (`ERP_ROLES_QUERY`) | `id`, `code`, `description` |
| `user-roles` (`ERP_USER_ROLES_QUERY`) | `user_id`, `role_id` |
| `role-hierarchy` (`ERP_ROLE_HIERARCHY_QUERY`) | `parent_role`, `child_role` (a role that is its own parent is a root) |

While any of the four is unset the ERP source is skipped: a WARN at start names the missing keys and no ERP connection
is opened. Users are matched across sources by e-mail; a user with a blank e-mail becomes
`<username>@<ERP_FALLBACK_EMAIL_DOMAIN>`, or is skipped (counted in a WARN) when no domain is set.

## Configuration

[`application.conf`](https://github.com/Collite/ttr-server/blob/master/infra/identity/src/main/resources/application.conf):

| Env var | Default | Meaning |
|---|---|---|
| `WHOIS_SERVER_PORT` | `7110` | HTTP port. |
| `WHOIS_REPOSITORY_TYPE` | `json` | `json` or `db`. |
| `WHOIS_JSON_FILE_PATH` | empty | `json` mode: users file; empty uses the bundled `whois.json`. |
| `WHOIS_OPA_FILE_PATH` | `/mnt/opa` | Directory of `.json` data and `.rego` policies for the bundle. |
| `WHOIS_CACHE_TTL_SECONDS` | `300` | Declared; not read by the current code. |
| `WHOIS_DB_TYPE` / `_HOST` / `_PORT` / `_NAME` / `_USER` / `_PASSWORD` | `POSTGRES` / `localhost` / `7432` / `whois` / `whois` / empty | `db` mode database. |
| `WHOIS_KEYCLOAK_SYNC_ENABLED` | `false` | Sync from Keycloak. |
| `WHOIS_KEYCLOAK_SYNC_USERS` / `_ROLES` / `_ROLE_HIERARCHY` / `_USER_ROLE_MAPPINGS` | `true` / `false` / `false` / `false` | What the Keycloak sync copies. |
| `WHOIS_KEYCLOAK_SYNC_INTERVAL` | `0` | Seconds between Keycloak syncs; `0` runs none. |
| `WHOIS_ERP_SYNC_ENABLED` | `false` | Sync from the ERP. |
| `WHOIS_ERP_SYNC_USERS` / `_ROLES` / `_ROLE_HIERARCHY` / `_USER_ROLE_MAPPINGS` | `true` each | What the ERP sync copies. |
| `WHOIS_ERP_SYNC_INTERVAL` | `0` | Seconds between ERP syncs; `0` runs none. |
| `WHOIS_ENTRAID_SYNC_*` | `false` / `true` / `0` | Entra ID sync settings (no client yet, see above). |
| `ERP_DB_TYPE` / `_HOST` / `_PORT` / `_NAME` / `_USER` / `_PASSWORD` | `MSSQL` / `localhost` / `1433` / `ERP` / `sa` / empty | The ERP database. |
| `ERP_USERS_QUERY`, `ERP_ROLES_QUERY`, `ERP_USER_ROLES_QUERY`, `ERP_ROLE_HIERARCHY_QUERY` | empty | The ERP source's SQL (above). |
| `ERP_FALLBACK_EMAIL_DOMAIN` | empty | Domain for ERP users with a blank e-mail. |
| `KEYCLOAK_SERVER` / `KEYCLOAK_SERVER_PORT` / `KEYCLOAK_PROTOCOL` | `localhost` / `8443` / `https` | Keycloak for the sync. |
| `KEYCLOAK_REALM` | `tatrman` | The realm the sync reads (the umbrella chart's dev IdP realm). |
| `KEYCLOAK_WHOIS_CLIENT_ID` / `KEYCLOAK_WHOIS_CLIENT_SECRET` | `whois` / empty | The sync's client credentials. |
| `KEYCLOAK_BUFFER_SECONDS` / `KEYCLOAK_EXPIRES_IN` | `30` / `300` | Token refresh margin and assumed lifetime. |
| `OTEL_ENABLED_WHOIS` | `false` | OpenTelemetry export; `OTEL_EXPORTER_OTLP_ENDPOINT` (default `http://localhost:4317`), `WHOIS_OTEL_PROTOCOL` (default `grpc`). |

The chart's `repositoryType` value sets `WHOIS_REPOSITORY_TYPE`; database, Keycloak and ERP settings go in `extraEnv`.

## Build and test

```bash
just build-kt identity
just test-kt identity
```

General commands: [build and test](../../how-to/build-and-test.md). Images publish from tags `identity/v<x.y.z>`:
[release](../../how-to/release.md).
