# metadata

The model service. It loads a TTR model from one or more sources (git repositories by default), checks it strictly,
and serves it from an in-memory snapshot over gRPC (`MetadataService`) and HTTP. Every other step of the
[governed query path](../../overview/query-path.md) reads the model from here. The model logic (parsing, typed model,
reconciliation, graph, search, export) lives in the `org.tatrman:ttr-metadata` libraries of
[ttr-core](https://github.com/Collite/ttr-core); this service adds source loading and publication policy, the gRPC and
HTTP surfaces, and the optional concept-candidate store.

## Interfaces

| Interface | Port | Notes |
|---|---|---|
| HTTP | 7260 (`METADATA_HTTP_PORT`) | probes, refresh, the JSON read API, export, the candidate store |
| gRPC | 7261 (`METADATA_GRPC_PORT`) | `org.tatrman.meta.v1.MetadataService`, see [gRPC services](../apis.md#grpc-services) |

`MetadataService` RPCs: `GetModel`, `ResolveArea`, `ResolveTags`, `ListObjects`, `GetObject`, `ListQueries`,
`GetQuery`, `TraverseEdges`, `Search`, `GetSnapshot`, `GetStatus`, `Refresh`, `ValidateModel`, `ListRoles`,
`GetRolesForEntity`, `ListMemberVocabularies`. Clients and server must use the same generation of the proto.

- Image `ghcr.io/collite/metadata`; Helm value key `metadata`.
- The MCP door over this service is [meta-mcp](meta-mcp.md).
- Consumers: translate, validate, query (saved queries and the Flight SQL catalog), lex-matcher, the grounding
  services, automation and the MCP doors.

## Model loading

**Sources.** By default one git source, `github-model`, is cloned at boot and re-fetched every
`METADATA_REFRESH_INTERVAL_SECONDS` (300). The default is the public Hartland demo model (`Collite/ttr-demo`, branch
`master`, sub-path `model`), so a fresh install has a model without a token. To serve your own model set the URI, the
branch and the sub-path together. A second git source, `second-model`, is added when `METADATA_GIT2_REMOTE_URI` is
set; the reconciler merges the two by package. An explicit source list (git, filesystem or HTTP tar tree) replaces
both, see [Declared sources](#declared-sources).

**Strict publication.** With `METADATA_STRICT_SWAP=true` (the default) a load is refused when the library's strict
report has an error, drops a file, a source throws, or a configured source has no model content. A refused candidate
never replaces what is served: the previous accepted contribution of that source stays, and independent clean sources
can still advance. Startup, the scheduler, `POST /refresh`, gRPC `Refresh` and candidate-store refreshes share one
serialized path. `METADATA_STRICT_SWAP=false` restores partial publication for demos.

**What the report only warns of** stops nothing: the model is served. Its warnings are in the log as `model-load warning`, once for each
model that is published, and in `issues[]` of `/status` and the answer of `ValidateModel` for as long as that model is served. **Look at
them after each update:** some say that they will be an error in a later version, and that version will refuse such a model. With
`METADATA_STRICT_SWAP=false` no report is made, and its warnings are not there.

**No bundled model.** With no content source configured, startup exits non-zero with `no_model_source_configured`.
With a source that cannot load, the service starts unready: `/ready` answers 503 until every configured source has
loaded once, and a never-loaded source is retried every 5 s, backing off to 60 s. It also stays unready until the stored
queries of the model that it would then serve first are parsed, for at most 120 s; ready after the limit, `/status` says why in `ready_note`.
Once a source has loaded, a later failure keeps the last good model and readiness stays up. A later model does not take
the service out of readiness while its queries are parsed; `queries_unparsed` on `/status` counts them. An offline fallback is opt-in:
`METADATA_GIT_FALLBACK=local-model` with `METADATA_TTR_ROOT=<dir>` serves that directory while the repository is
unavailable (never merged with it), and `/status` reports `serving_fallback: true`.

**Branch refresh.** `POST /refresh?branch=<ref>` (or `RefreshRequest.branch`) switches the tracked ref. The configured
default branch is always accepted; any other branch or full commit SHA needs
`METADATA_ALLOW_NON_DEFAULT_BRANCH=true`, otherwise 409 `branch_not_allowed`. A malformed ref is 400
`invalid_git_ref`. With several git sources, name one with `source_id`. A refused attempt restores the previous
checkout and keeps serving the accepted model. An explicit switch stays tracked until another switch or a restart.

**Status.** `GET /status` and gRPC `GetStatus` report `serving` (source, branch, commit, `model_version`, `loaded_at`,
fallback), `last_attempt`, `last_success`, `kept_previous`, a per-source board (`sources[]`: `loaded`, `version`,
`last_attempt_at`, `last_success_at`, `last_error`, `consecutive_failures`, `failures_total`, `kind`, `profile`),
`issues[]` with file and location, `strict_swap`, `allow_non_default_branch`, `objects_by_kind` and `tags`. Never-loaded
sources are DOWN, last-good sources with an error are DEGRADED. Credentials in source URIs are redacted. `/metrics`
has `metadata_model_source_load_failures_total{source}` and `metadata_model_source_loaded{source}`.

**Tag closure.** `ResolveTags(tags, strict)` and `GET /model/vocabulary?tags=` select objects with any of the tags,
then add entity attributes, table and view columns, and both ends of tagged relations and foreign keys. Untagged edges
are never followed. Missing dependencies are reported as `meta/scope-violation` warnings and do not enlarge the
selection; `strict=true` returns nothing while a warning remains. Tag selection is not an authorization boundary.

**Filtered bindings.** An `er2db_entity` with `whereFilter: {sql: <c>}` over a table or view is served as a db query
`<entity>__filter` (`SELECT * FROM <table> WHERE <c>`) in the entity's package, and the entity maps to it.

**Names in a binding.** A binding may write the package of what it names, and the kind of its target:
`shop.er.entity.sale`, `shop.db.dbo.table.t_sale`. A target with a package is the table of that package and of no other.
**What a binding leaves open is a `meta/binding-ambiguous` warning of the load,** and the model is served:

- An entity or an attribute with two bindings that lead to different things is bound to neither. A query of the entity is
  refused with `entity_unmapped`, and the attribute is an unknown column; the entity's other attributes go on. Two
  bindings that lead to the same table or column are one.
- Where two packages declare a table of one name, the model keeps one of them. The binding that names its package gets
  that one or none; a binding without a package gets the one that is kept.

## HTTP routes

Read routes return 503 `{"error":"model not loaded"}` before the first model is published.

| Method | Path | Purpose |
|---|---|---|
| GET | `/health` | liveness |
| GET | `/ready` | 200 once every configured source has loaded, the first model's stored queries are parsed, and the [candidate store](#candidate-store), if on, has answered once; 503 with the reason otherwise |
| GET | `/status` | serving model, last attempt and success, source board, issues, `queries_unparsed`, `ready_note` (see above), `candidate_store` (see [Candidate store](#candidate-store)) |
| GET | `/metrics` | Prometheus scrape |
| POST | `/refresh` | reload now; optional `branch` and `source_id`. Answers `status` (`ok`, `partial`, `failed`, `rejected`), `model_version`, `swapped`, per-source results |
| POST | `/admin/reload-stop-words` | reload the search stop-word lists; needs header `X-Admin-Token` equal to `metadata.admin.token` (unset refuses every call) |
| GET | `/model/index` | counts of objects, schemas and areas, and the model version |
| GET | `/model/graph?schema=&package=` | nodes and edges (`DEFINES`, `REFERENCES`, `MAPS_TO`, …) of the model, md included |
| GET | `/model/object?qname=` | one object, its source location and outgoing references |
| GET | `/model/search?query=&limit=` | keyword search over the model |
| GET | `/model/vocabulary?tags=` | entities and attributes with aliases and search flags, by tag closure |
| GET | `/model/layouts` | the diagram layouts committed beside the model |
| GET | `/model/layout?name=` or `?tags=&schema=er\|db` | one layout, or a layout projected from a tag closure |
| GET | `/model/reports` | report templates (`reports/<id>/report.yaml` with `template.xlsx`) |
| GET | `/model/report?id=` | one report: YAML text, workbook as base64, its SHA-256 |
| GET | `/model/forms` | form documents (`forms/<name>.form.json` or `.yaml`), verbatim |
| GET | `/model/lexicon.tar.zst?source=` | the compiled lexicon archive from the served commit; ETag and `If-None-Match` |
| GET | `/model/export` | the model as TTR tar.gz, or a projection (parameters below) |
| GET | `/model/export/dot` | the model graph as Graphviz DOT |
| POST, GET | `/v1/cn/candidates` | submit a concept candidate; list candidates |
| GET | `/v1/cn/candidates/{id}` | one candidate with its history |
| POST | `/v1/cn/candidates/{id}/reject` | reject (steward role); optional `note` |
| POST | `/v1/cn/candidates/{id}/promote` | promote (steward role): a gated patch of the model text, as a pull request or inbox file |
| GET | `/v1/vocabularies`, `/v1/vocabularies/{id}/version` | registered vocabulary versions |
| POST | `/v1/vocabularies/{id}/version` | register a vocabulary version (importer role) |

The `/v1/cn/*` and `/v1/vocabularies` routes need a bearer token and answer 503 `CN_STORE_OFF` while the store is off. The caller is a
client by its id when the token carries it (`client_id`, also written `clientId`) and the user name of that client's service account:
exactly `service-account-<client id>`, with A to Z in lower case. Every other token is a person's, by the user name. Refused with 401 are a
user name of the service account's form without the matching client id, a token without a user name, and one with two client ids
that differ. So the token of each client that submits must carry its `client_id` and its user name.

**Templates and lexicon.** Reports, forms and the lexicon archive are read from git blobs at the commit the served
model came from, and are published with the model. A template that fails to read keeps the source's last good
catalog and adds an issue on `/status`; it never blocks a model load. The lexicon path is repository-relative
(`generated/lexicon.tar.zst` by default, independent of the sub-path); a blank path disables it. With several git
sources `?source=<id>` is required (400 without it); an unknown source is 404, a missing archive 404, a read failure
503. Archives are capped at 50 MiB.

**Export parameters** (`/model/export`):

| Parameter | Default | Values |
|---|---|---|
| `model` | `world` | `cn`, `md`, `er`, `db`, `lexicon`, `bindings`, binding families; comma-separated |
| `format` | `ttr` | `graph.json`, `defs.json`, `ttl`, `xmi`, `dot`, `ttr` |
| `profile` | format default | Turtle `skos`, `owl`, `both`; XMI `ttr-mdg/1`; TTR `canonical` |
| `package`, `area` | all | comma-separated names |
| `since` | none | a version among the snapshot's latest eight; `graph.json` adds a `delta` |
| `validate` | `true` | `false` skips self-validation of the plain TTR export |

Responses carry the snapshot `ETag` and honour `If-None-Match`. Errors are JSON: `400 xm/bad-request`,
`409 xm/since-unknown`, `422 xm/format-cannot-carry`, `501 xm/format-not-built`, `500 xm/export-failed`.

## Configuration

### Service

| Env | Default | Meaning |
|---|---|---|
| `METADATA_HTTP_PORT` | `7260` | HTTP port |
| `METADATA_GRPC_PORT` | `7261` | gRPC port |
| `GRPC_REFLECTION_ENABLED` | `false` | gRPC server reflection |
| `METADATA_STRICT_SWAP` | `true` | refuse loads with errors, dropped files or empty content |
| `METADATA_ALLOW_NON_DEFAULT_BRANCH` | `false` | allow refresh to another branch or a commit SHA |
| `METADATA_REFRESH_INTERVAL_SECONDS` | `300` | scheduled reload; `0` = only on request |
| `METADATA_YAML_MAX_INPUT_CODE_POINTS` | `0` | most dialect-YAML code points one `yaml` source may read; `0` = half the heap at about 500 B per code point |
| `OTEL_ENABLED_METADATA` | `false` | OpenTelemetry export |
| `OTEL_EXPORTER_OTLP_ENDPOINT` | `http://localhost:4317` | OTLP endpoint |
| `METADATA_OTEL_PROTOCOL` | `grpc` | OTLP protocol |

The admin token is HOCON only: `metadata.admin.token` (a mounted config file or a `-D` system property).

### Model source

| Env | Default | Meaning |
|---|---|---|
| `METADATA_GIT_REMOTE_URI` | `https://github.com/Collite/ttr-demo.git` | the model repository; empty disables this source |
| `METADATA_GIT_BRANCH` | `master` | its branch; set it with the URI |
| `METADATA_GIT_SUBDIR` | `model` | the model directory inside the repository; set it with the URI |
| `METADATA_GIT_TOKEN` | none | read token for a private repository |
| `METADATA_GIT_USERNAME` | `x-access-token` | user name sent with the token |
| `METADATA_GIT_CHECKOUT_DIR` | `<tmp>/metadata-git/github-model` | clone directory |
| `METADATA_GIT_KIND` | `ttr` | parser: `ttr` (`.ttr`, `.ttrm`) or `yaml` (canonical or dialect YAML) |
| `METADATA_PROFILE` | none | `yaml` only: the profile for a tree without `ttr.yaml` (`<name>/<major>` from the tree's `profiles/`, or a path) |
| `METADATA_GIT_LEXICON_PATH` | `generated/lexicon.tar.zst` | repository-relative lexicon archive; blank disables it |
| `METADATA_GIT_FALLBACK` | none | a source block to serve while this one is unavailable (e.g. `local-model`) |
| `METADATA_TTR_ROOT` | none | directory of the `local-model` filesystem source (enabled only as a fallback or with `-Dmetadata.sources.local-model.enabled=true`) |
| `METADATA_GIT2_REMOTE_URI` | empty | a second repository; empty = no second source |
| `METADATA_GIT2_BRANCH`, `METADATA_GIT2_SUBDIR` | `master`, `model` | its branch and sub-path |
| `METADATA_GIT2_TOKEN` | `METADATA_GIT_TOKEN` | its read token |
| `METADATA_GIT2_USERNAME`, `METADATA_GIT2_CHECKOUT_DIR`, `METADATA_GIT2_KIND`, `METADATA_GIT2_LEXICON_PATH` | as the first source | as the first source |

### Declared sources

To serve more sources, replace the `metadata.sources` object with an ordered list in a HOCON file
(`-Dconfig.file=/etc/metadata/model.conf`), keeping the shipped defaults with an include:

```hocon
include classpath("application.conf")
metadata.sources = [
  { id = estate, type = git, remote-uri = "https://github.com/example/models.git", branch = main,
    subdirectory = model, token = ${?ESTATE_READ_TOKEN} },
  { id = mounted, type = filesystem, path = "/srv/model", subdirectory = extra },
  { id = automation, type = http, url = "https://example.internal/automation.tar.gz",
    token = ${?AUTOMATION_READ_TOKEN}, subdirectory = automation }
]
```

A list replaces the shipped sources, the demo repository and the `METADATA_GIT*` slots included. Each entry needs a
unique `id` (`builtin-stock`, `builtin-stock-roles` and `cn-vocabularies` are reserved); `enabled` defaults to true,
`priority` to 100 and `kind` to `ttr`. `subdirectory` and `profile` must be relative. `fallback` names another entry,
one level deep.

| `type` | Fields |
|---|---|
| `git` | `remote-uri`; optional `branch` (default `main`), `subdirectory`, `local-checkout-dir`, `lexicon-path`, `username`, `password` or `token` |
| `filesystem` | `path`; optional `subdirectory` |
| `http` | `url` returning a gzip tar tree; optional bearer `token`, `subdirectory`, `connect-timeout-ms` (10000), `read-timeout-ms` (30000, a deadline for the whole response; with a length or in chunks, a read that began just before it can last as long again), `max-bytes` (33554432) |

An HTTP source sends its ETag as `If-None-Match` and reuses its cached tree on 304; its version is the SHA-256 of the
bytes. Redirects, links, absolute or traversing paths and oversized archives fail the load. HTTP sources serve no
templates or lexicon and cannot be promotion targets.

A `yaml` source reads every `.yaml`/`.yml` under its root (except `agents/`, `model.ignore` matches and profile
ignores) through `ttr-metadata`'s YAML reader. Dialect files are read through their profile: the file's own header,
else `ttr.yaml`, else the configured `profile`. Setting `profile` on a tree that declares `ttr.yaml` is refused.

### Candidate store

Producers propose concepts, terms and relations as `cn-candidate.v1` documents; a steward rejects or promotes them,
and a promotion is a pull request (or an inbox file) against the model text. Before it goes anywhere, a gate loads the
model before and after the patch; a new error refuses the promotion. The candidate becomes `promoted` when a load of
the promotion source carries the definition. The store is off unless both a database host and a token issuer are set.

**A store that is switched on must answer once before the service is ready.** Until its first answer since the start,
`/ready` gives 503 with the store's error. An empty store has answered. The service asks again by itself, reaching the
database at most every 30 s, so it becomes ready without a restart; then it publishes the registrations. After the first
answer the store no longer matters to `/ready`: when it goes away, the candidate API answers 503 and the model is served
on. **The cost: a restart while the database is down leaves no model until the database is back**, and a resolver that
reads its lexicon archives from this service waits with it. A store that is off never holds the service back.

What the store said last is in `GET /status`, `candidate_store`:

| Field | Meaning |
|---|---|
| `state` | `off` (with `reason`: which setting is missing), `not_asked`, `ready` or `unavailable` |
| `last_answer_at`, `failing_since`, `last_error` | its last answer, and the first failure since then with the latest error |
| `vocabulary_versions` | registrations in the store when they were last read; `null` = never read, `0` = the store is empty |
| `vocabulary_versions_served` | registrations in the served model; fewer than in the store after a refresh means that the model with them was refused |

Reading `/status` asks the store nothing. After the first answer the state changes with the next call of the candidate API
or the next refresh.

| Env | Default | Meaning |
|---|---|---|
| `METADATA_CN_DB_HOST` | empty | the store's Postgres (schema `metadata`, migrated on first use); empty = off |
| `METADATA_CN_DB_PORT`, `METADATA_CN_DB_NAME`, `METADATA_CN_DB_USER`, `METADATA_CN_DB_PASSWORD` | `5432`, `metadata`, `metadata`, empty | its connection |
| `METADATA_CN_AUTH_ISSUER`, `METADATA_CN_AUTH_JWKS_URI`, `METADATA_CN_AUTH_AUDIENCE` | empty | bearer verification (RS256 against the realm's JWKS); no issuer = off |
| `METADATA_CN_STEWARD_ROLE` | `cn-steward` | realm role that rejects and promotes |
| `METADATA_CN_IMPORTER_ROLE` | `cn-importer` | realm role that registers vocabulary versions |
| `METADATA_CN_PRODUCERS` | empty | `producer=principal[\|principal…]`, comma-separated; a principal is a client id or `user:<username>` |
| `METADATA_CN_PROMOTION_SOURCE` | `github-model` | the source a promotion patches; its loads confirm merges |
| `METADATA_CN_PR_TOKEN`, `METADATA_CN_PR_REPOSITORY`, `METADATA_CN_PR_API_URL` | empty, from the source remote, `https://api.github.com` | open GitHub pull requests (contents and pull-request write) |
| `METADATA_CN_INBOX_DIR` | empty | write each promotion's `<id>.diff` and `<id>.md` here (`git apply` at the repository root) |
| `METADATA_CN_NOTIFY_URL` | empty | POST every candidate event here |

The chart exposes these under `metadata.cn`; see the
[values contract](https://github.com/Collite/ttr-server/blob/master/helm/tatrman-server/values-contract.md).
A YAML source whose profile names a dialect cannot be a promotion target (`409 promotion_target_dialect`).

## Build and test

```bash
just build metadata
just test-kt metadata                         # unit tests
./gradlew :services:metadata:componentTest    # component tier (Testcontainers; also in just test-component)
just lint metadata
```

The pinned library version is `tatrman-ttr-metadata` in `gradle/libs.versions.toml`; fixes to model, graph, search
or resolution logic go to that library, not here. General commands: [build and test](../../how-to/build-and-test.md).
Tag lane `metadata/v*` ([release](../../how-to/release.md)).
