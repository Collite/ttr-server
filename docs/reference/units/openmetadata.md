# openmetadata

`ttr-connect-openmetadata`: a standalone Python connector that projects a Tatrman model into an OpenMetadata (OM)
catalog. It reads the model export of `metadata` (tier 1 `graph.json`, tier 0 `defs.json`, conceptual tier `cn.ttl` in
the `owl` profile) and writes glossary terms, metrics, properties, tags and links. The model stays the source of the
definitions; the catalog receives projections. Tables and columns are owned by OM's own scanner: the connector links
and annotates them, never creates or deletes them. How to run it: [sync to OpenMetadata](../../how-to/sync-to-openmetadata.md).

## Interfaces

| | |
|---|---|
| CLI | `ttr-connect-openmetadata {plan,sync,check}` (package version 0.1.5, Python ≥ 3.12) |
| Consumed | the model export over HTTP (`metadata`'s `/model/export` route) or a directory; the OM REST API (OM 2.0.6, SDK `openmetadata-ingestion==2.0.6`) |
| Image | `ghcr.io/collite/connect-openmetadata` (entrypoint: the CLI; since 0.1.5 our own `python:3.13-slim` base with the packages of `connectors/openmetadata/uv.lock`, user `openmetadata`, uid and gid 1000; SDK `openmetadata-ingestion` 2.0.6.0, equal to the server) |
| Helm value key | none: the connector is a batch job, not part of the umbrella chart |

SDK and server facts the connector relies on (generated fields, pinned endpoints, glossary name uniqueness, metric
column assets) are recorded in
[`sdk-facts.md`](https://github.com/Collite/ttr-server/blob/master/connectors/openmetadata/docs/sdk-facts.md).

## Commands

| Command | What it does |
|---|---|
| `plan` | Reads the export and prints one typed operation per JSON line on stdout (warnings on stderr). Never calls OM, never writes the state file. |
| `sync` | Probes OM's version, reads the export (conditionally, with the saved state), runs `check`, then creates and updates entities, prunes stale owned-term links (with `--studio-url`), finalizes term relations, links assets and applies deprecations. Prints one JSON summary line. `--dry-run` does what `plan` does. |
| `check` | Checks OM health and ensures the custom-property, classification and tag registry (writes what is missing). Prints the summary counters with an empty snapshot. |

**Exit codes:** `0` success (also a `304` not-modified sync), `1` OM, credential or state-write failure, `2` export or
state read failure (also argument errors), `3` mapping failure.

**Summary line:** `{snapshot, created, updated, deprecated, linked, warnings, not_modified}`. The counts are actions,
not unique entities. A repeat sync against an unchanged export and catalog makes no PUT or PATCH calls.

## Configuration

The connector is configured by command-line options only; it reads no environment variables (the live tests read
`OM_URL` and `OM_TOKEN`).

| Option | Commands | Meaning |
|---|---|---|
| `--export-dir <dir>` / `--export-url <url>` | plan, sync | The export: a directory holding `graph.json`, `defs.json`, `cn.ttl` and `.snapshot`, or the full export route URL without query parameters (30-second timeout). One is required. |
| `--world <name>` | plan, sync | Defaults to the export's world and must match it. |
| `--studio-url <origin>` | plan, sync | Studio HTTP(S) origin: adds `ttrStudioLink`, a native `hyperlink-cp` property opening the whole model at `<origin>/m/<workspace>/s/db`, `/er` or `/md`. Strictly validated (no credentials, query, fragment, path or non-ASCII host). |
| `--studio-workspace <name>` | plan, sync | The workspace in those links; defaults to the export world. Requires `--studio-url`. |
| `--cn-path glossary\|owl` | plan, sync | Conceptual tier: `glossary` (default) writes terms directly; `owl` first imports the Turtle into OM and falls back to the glossary path on a content error. |
| `--cn-name-mode label\|qname` | plan, sync | Glossary term names from labels (default) or canonical qnames (for models whose concepts share a label up to case). Keep it stable per catalog. |
| `--state-file <path>` | plan, sync | The sync state (below). |
| `--deprecate-missing` / `--no-deprecate-missing` | plan, sync | Deprecate objects gone from the export (default on). |
| `--om-url <url>` / `--om-token-file <path>` | sync, check | OM API base (for example `http://localhost:8585/api`) and a file holding the bot token. Required except for `sync --dry-run`. |
| `--dry-run` | sync | No OM credentials, SDK, writes or state change. |

## Mapping

| Model input | In OM |
|---|---|
| CN concepts | Terms of glossary `<world> Concepts`, with IRI, multilingual synonyms, `is_a` parent and related terms; `ttrQname` |
| ER entity / attribute | Root / child term of glossary `<world> Entities`; ER relations become related terms |
| MD dimension / hierarchy | Entities terms with `ttrKind` |
| MD measure | Metric with the aggregation (SUM, COUNT, AVERAGE, else OTHER), expression and `ttrAdditivity` |
| DB table / view, column | Properties, description and tag `Tatrman.Grounded` (when bound) on the existing scanned table or column |
| Bindings | Term-to-table/column links; metrics link the parent table natively and keep exact column FQNs in `ttrColumnAssets` |
| Registry | Classification `Tatrman` with tags `Grounded` and `Deprecated`; string properties `ttrQname`, `ttrUrl`, `ttrKind`, `ttrIri`, `ttrAdditivity`, `ttrColumnAssets`; `ttrStudioLink` |

Table FQNs come from each `defs.json` connection's `locators.openmetadata.service` and database, plus the model's
schema and table (`locators.openmetadata.schema` overrides the schema in OM addresses only). A connection without
those locators gets a warning and no links. A table or column OM has not scanned is skipped with a warning.
Display names prefer English; existing unrelated properties, tags, related terms and asset links are kept. FQN
collisions, ambiguous bindings, multiple CN parents and cycles fail the run.

## State and deprecation

The state file holds the export `snapshot`, the projected qnames (`ids`), the OM version, the world and an options
fingerprint (world, Studio origin and workspace, CN path and name mode, deprecation mode, connector version, OM
version). Only an exact match allows a conditional (`If-None-Match`) export read; anything else forces a full sync.
The file is written atomically, and only after every operation succeeded. Unscanned tables or columns keep the state
from advancing (`WARN state not advanced: N tables not scanned`), so the next run re-plans.

Objects missing from the export are **deprecated, never deleted**: a term gets `entityStatus: Deprecated`, a metric the
`Tatrman.Deprecated` tag, a table or column loses `Tatrman.Grounded`. A reappearing term returns to Draft. OM writes are
not a transaction; a failed run leaves partial changes for an idempotent retry. REST calls time out after 30 seconds
and retry 5xx answers up to three times; 4xx and transport errors are not retried. Status changes are conditional
(`If-Match`) so OM's approval workflow is not re-triggered.

## Build and test

In `connectors/openmetadata`:

```bash
uv sync --locked
make check                    # ruff, mypy, pytest (offline: HTTP is mocked)
uv build
```

From the repository root, the live conformance lane runs the CLI against a disposable local OM 2.0.6 (Docker Compose,
about 6 GiB of Docker memory): `just om-up`, `just om-test`, `just om-image-test`, `just om-down` (`just om-token` prints
the local bot token, `just om-scan` reruns the scanner). Steps: [sync to OpenMetadata](../../how-to/sync-to-openmetadata.md#try-it-on-a-local-catalog).
Lane details:
[`conformance/openmetadata/README.md`](https://github.com/Collite/ttr-server/blob/master/conformance/openmetadata/README.md).

The export fixture in `tests/fixtures/export` is copied from ttr-core's `xm-goldens` at a pinned commit:
`make sync-fixtures CORE=<ttr-core checkout>`, then `uv run --locked pytest tests/test_mapping.py --update-goldens`
and review the golden diff.

Build the image from the repository root:
`docker build -f connectors/openmetadata/Dockerfile -t connect-openmetadata:dev .`. Images publish from tags
`connect-openmetadata/v<x.y.z>`: [release](../../how-to/release.md).
