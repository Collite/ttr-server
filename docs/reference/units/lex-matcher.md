# lex-matcher

The vocabulary matcher: given a term and a category, it returns the best-matching vocabulary entries through an
algorithm cascade (`TATRMAN`, `LEVENSHTEIN`, `JARO_WINKLER`) tuned for Czech diacritics and morphology. It serves two
layers: the **declared** layer (the estate's compiled lexicon archives) and the **member** layer (the distinct values
of the estate's member vocabularies). It sits in the [understanding layer](../../overview/understanding.md#lex-matcher).
The proto package and the Kotlin package keep the older name `fuzzy` (`org.tatrman.fuzzy`).

## Interfaces

| Interface | Port | What |
|---|---|---|
| HTTP | 7265 | health, readiness, status, `/match`, `/refresh` |
| gRPC | 7266 | `org.tatrman.fuzzy.v1.FuzzyService`: `Match`, `BatchMatch` (N spans × M categories in one call), `GetStatus` (categories, staleness, entity profiles, `engine_version`), `Lookup` (one scoped term, for the resolver's lookup rung) ([gRPC services](../apis.md#grpc-services)) |

Image `ghcr.io/collite/lex-matcher`, umbrella chart key `fuzzy`. Consumers: the [resolver](resolver.md) (`BatchMatch`,
`Lookup`, `GetStatus`) and [lex-matcher-mcp](lex-matcher-mcp.md) (`Match`). It calls [nlp](nlp.md) over gRPC for
lemmas (`BatchLemmatize`) and entity profiles (`Analyze`), and metadata (`ListMemberVocabularies`) for the member
layer.

## Behaviour

### Member layer (loader)

- **`static`** (default): an in-repo JSON catalog; no external dependency.
- **`metadata`** (`FUZZY_LOADER_SOURCE=metadata`): metadata lists one member vocabulary per indexed attribute, keyed
  by the attribute's ref (`er.<ns>.<entity>.<attribute>`), each with its match method and a read plan rendered for
  the warehouse's dialect. The loader runs the plans against the warehouse (`FUZZY_DB_TYPE`, `FUZZY_PG_*` or
  `FUZZY_MSSQL_*`) and keeps each vocabulary's distinct values, stamped with the method, so an `EXACT` code is matched
  exactly. A vocabulary metadata cannot plan is listed in `GetStatus` warnings (`RG-FUZ-001` no single key,
  `RG-FUZ-003` no read plan) and keeps its previous load; no listing at all (`RG-FUZ-004`) keeps the previous member
  layer. A first boot with no listing still serves its declared layer and retries within seconds.

Both layers refresh every `FUZZY_REFRESH_INTERVAL_SECONDS`, or on `POST /refresh`. Only while no member layer has ever loaded
does the service try again sooner: after 5, 10, 20 seconds and so on, up to the interval. So when the members load and
an archive does not, for example because metadata was restarting, the archive's words are missing until the next
interval although the pod is ready; `/status` shows it, and `POST /refresh` reads it at once. A refresh that fails altogether is repeated after the
interval too, and `/status` keeps its error.

### Declared layer (lexicon archives)

The compiled lexicon archive (`kind: "lexicon"`), the same file the resolver mounts. Empty means no declared layer.
`FUZZY_LEXICON_ARCHIVE_PATHS` loads several archives as one layer: a form two packages declare gets both readings,
the stdlib rows every archive embeds are served once. The first archive is the primary (a broken one keeps the
loaded layer); a broken later archive is served from its last good copy or skipped with an ERROR. When the list is
set, `FUZZY_LEXICON_ARCHIVE_PATH` is not added to it. `FUZZY_LEXICON_ARCHIVE_URLS` reads the archives from metadata
URLs instead of mounted files. `FUZZY_OVERLAY_ARCHIVE_PATH` adds a learned overlay archive (`kind: "overlay"`).

A `TOKENS` hit must beat the next target by `uniqueness-margin-floor` to be auto-bindable; below it the candidate is
still returned, flagged `auto_bindable=false`.

### Entity profile

After each refresh the matcher runs nlp's NER over every member vocabulary's values and reports, per category, which
kinds of names it found: `GetStatus` → `CategoryStatus.entity_profile`, with the values profiled, a count per NER kind
(label and code, e.g. `LOCATION` / `cnec:gu`) and the NER model. The resolver uses it to decide which vocabularies
may claim a place or person name that nothing in the question scopes (see
[resolver slots](../../overview/resolver-slots-and-equivalence.md#when-the-value-is-also-a-place-or-a-person)).

- Values go to nlp `Analyze` (NER only) many at a time, one per line inside a carrier phrase in `FUZZY_NLP_LANG`, at
  most `chunk-chars` characters per call.
- The pass runs after the refresh has published, smallest vocabularies first, publishing each profile as it is
  measured.
- Profiles are cached in memory per category, by content version and NER identity. A restart reads every vocabulary
  again.
- nlp off or failing leaves a category without a profile (a WARN), and the resolver treats it as holding no names.

### TATRMAN scorer and retrieval

| Setting | Values | Default | Meaning |
|---|---|---|---|
| `fuzzy.match.version` | `v1`, `v2` | `v2` | `v2`: per-token kinds (`exact`, `typo`, `prefix`), a candidate-coverage tie-break at ε = 0.01, order bonus over matched positions, per-token provenance (`method` `TATRMAN_V2`); scores partial names. `v1`: the byte-pinned earlier scorer (`method` `TATRMAN`). |
| `fuzzy.token-based.retrieval` | `index-first`, `legacy` | `index-first` | `index-first` resolves each query token against the interned token vocabulary, picks candidates from postings, then exact-rescores the top few hundred; same scores, faster. `legacy` scores every candidate sharing an exact token. |
| `fuzzy.match.v2.normalize.mode` | `scale`, `cap`, `off` | `scale` | keeps a row whose tokens are not all `exact` under 1.0, so ≥ 1.0 always means "ordered exact". `scale`: `min(ceiling, S / S_perfect(n))`; `cap`: `min(S, ceiling)`; `off`: unnormalised. |
| `fuzzy.match.v2.normalize.ceiling` | `0 < c < 1.0` | `0.99` | |

`v2` requires `index-first` and refuses to start on `legacy`; rolling back is `FUZZY_MATCH_VERSION=v1` (with
`FUZZY_TOKEN_BASED_RETRIEVAL=legacy` if wanted). A blank value runs the shipped default, never the library's. A value
that does not parse stops the service with a message naming the key. `FUZZY_TOKEN_BASED_IDF_ENABLED` applies to `v1`
only. The library default in `lex-matcher-core` (`FuzzyMatcher(matchVersion = …)`) is `V1`.

The effective values are logged at startup, and the version is echoed in `FuzzyStatusResponse.engine_version`.

## HTTP routes

| Method | Path | Purpose |
|---|---|---|
| `GET` | `/health` | liveness, `{"status":"UP"}` |
| `GET` | `/ready` | 200 when there is a catalog to serve, else 503 with the reason; see below |
| `GET` | `/status` | what each layer loaded, what is missing, since when and why; see below |
| `POST` | `/match` | `{query, category?, algorithm = "TATRMAN", limit = 10, algorithms?}`; secured when `SECURITY_ENABLED` |
| `POST` | `/refresh` | reload both layers now; admin only (an `admin` role or an admin API key) |

`/ready` answers 200 after the first refresh, also when one of the two layers is missing: each is served without the other.
There is one exception. With an archive configured, and neither an archive nor the member vocabularies ever loaded, there
is nothing to serve, and it stays 503 until one of them has loaded and its words are served. After that a failed refresh never closes it. With
`FUZZY_REFRESH_INTERVAL_SECONDS=0` the service reads nothing by itself: the pod answers 503 until the first `POST /refresh`,
which must go to the pod itself because its Service sends an unready pod nothing. That first refresh then opens it, also with
nothing loaded, because nothing would try again.

`/status` answers from memory:

| Field | Meaning |
|---|---|
| `ready`, `refresh_interval_seconds` | as `/ready` answers; the setting |
| `last_refresh_at`, `last_refresh_error` | the last refresh that finished; why a later one did not |
| `members` | `source`, `state` (`not_loaded`, `loaded`), `loaded_at`, `failing_since`, `vocabularies`, `values`, `warnings` as in `GetStatus` |
| `lexicon` | `state` (`not_configured`, `not_loaded`, `partial` when a further archive is not served, `loaded`), `loaded_at`, `archives_configured`, `archives_served`, `targets` with declared words, `served`, `skipped`, `failing` |
| `overlay_version` | the learned overlay's version, or empty |

`skipped` names each archive whose words are not served, `failing` each one that the last read could not read and that is
served from its last good copy, if it has one; both with the reason and `since`. An archive without entries is `loaded`.
An empty string means never. The learned overlay and nlp do not decide `/ready`.

## Configuration

| Variable | Default | Meaning |
|---|---|---|
| `FUZZY_HTTP_PORT` | `7265` | HTTP port |
| `FUZZY_GRPC_PORT` | `7266` | gRPC port |
| `GRPC_REFLECTION_ENABLED` | `false` | gRPC reflection |
| `SECURITY_ENABLED`, `API_KEYS` | `false`, none | API-key security on `/match` |
| `FUZZY_ADMIN_API_KEYS` | empty | API keys allowed on `/refresh` |
| `KEYCLOAK_URL`, `KEYCLOAK_REALM`, `FUZZY_KEYCLOAK_CLIENT_ID`, `FUZZY_KEYCLOAK_CLIENT_SECRET`, `SECURITY_SERVICE_NAME` | none, `fuzzy` | identity-provider settings |
| `FUZZY_REFRESH_INTERVAL_SECONDS` | `3600` | refresh interval of both layers; 0 is only `POST /refresh` |
| `FUZZY_LOADER_SOURCE` | `static` | `static` or `metadata` |
| `FUZZY_METADATA_HOST`, `FUZZY_METADATA_PORT` | `metadata`, `7261` | metadata gRPC target |
| `FUZZY_METADATA_TIMEOUT_MS`, `FUZZY_METADATA_NAMESPACE` | `10000`, empty | |
| `FUZZY_DB_TYPE` | unset | `postgres` or `mssql`; read only with the `metadata` loader |
| `FUZZY_PG_HOST`, `_PORT`, `_DATABASE`, `_USER`, `_PASSWORD` | `localhost`, `5432`, `warehouse` | Postgres warehouse |
| `FUZZY_MSSQL_HOST`, `_PORT`, `_DATABASE`, `_USER`, `_PASSWORD` | `localhost`, `1433`, `warehouse` | SQL Server warehouse |
| `FUZZY_LEXICON_ARCHIVE_PATH` | empty | one lexicon archive |
| `FUZZY_LEXICON_ARCHIVE_PATHS` | empty | comma-separated archives, primary first |
| `FUZZY_LEXICON_ARCHIVE_URLS` | empty | archive URLs on metadata, primary first |
| `FUZZY_OVERLAY_ARCHIVE_PATH` | empty | learned overlay archive |
| `FUZZY_LEXICON_UNIQUENESS_MARGIN_FLOOR` | `0.05` | auto-bind margin; must be > 0.01 |
| `FUZZY_LEXICON_MIN_IN_CLASS_SCORE` | `0.0` | floor on the declared score; 0 is off |
| `FUZZY_MATCH_VERSION` | `v2` | scorer |
| `FUZZY_TOKEN_BASED_RETRIEVAL` | `index-first` | retrieval |
| `FUZZY_TOKEN_BASED_IDF_ENABLED` | `true` | IDF weighting (`v1` only) |
| `FUZZY_V2_NORMALIZE_MODE`, `FUZZY_V2_NORMALIZE_CEILING` | `scale`, `0.99` | `v2` normalisation |
| `FUZZY_NLP_ENABLED` | `true` | lemmatise through nlp; unreachable nlp falls back to folded-surface matching |
| `NLP_SERVICE_GRPC_HOST`, `NLP_SERVICE_GRPC_PORT` | `nlp`, `7271` | nlp gRPC target |
| `FUZZY_NLP_TIMEOUT_MS`, `FUZZY_NLP_LANG` | `5000`, `cs` | |
| `FUZZY_ENTITY_PROFILE_ENABLED` | `true` | entity profiles (needs `FUZZY_NLP_ENABLED`) |
| `FUZZY_ENTITY_PROFILE_CHUNK_CHARS` | `8000` | characters per NER call |
| `FUZZY_ENTITY_PROFILE_MAX_MEMBERS` | `0` | 0 profiles every vocabulary; N skips larger ones |
| `FUZZY_ENTITY_PROFILE_TIMEOUT_MS` | `60000` | per call |
| `OTEL_ENABLED_FUZZY`, `OTEL_EXPORTER_OTLP_ENDPOINT` | `false`, `http://localhost:4317` | tracing |

## Build and test

```bash
just build-kt lex-matcher
just test-kt lex-matcher
```

The service-level conformance corpora (`MatchQualityCorpusTest`, `LexiconConformanceTest`, `CnConformanceTest`) run
in `just conformance-service-level`. Tag lane `lex-matcher/v<x.y.z>` (`release-image.yml`). See
[build and test](../../how-to/build-and-test.md) and [release](../../how-to/release.md).
