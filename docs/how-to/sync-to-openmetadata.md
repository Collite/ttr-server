# Sync a model to OpenMetadata

Project a Tatrman model into an OpenMetadata (OM) catalog with `ttr-connect-openmetadata`: preview the operations,
then sync, and run it again on a schedule. The connector annotates and links the tables OM's scanner already owns; it
never creates or deletes tables. Options, mapping and exit codes: [openmetadata](../reference/units/openmetadata.md).

## Prerequisites

- OM 2.0.6, with its own database connector having **scanned** the tables the model binds (schedule scanning before
  projection).
- An OM bot token in a file, readable by the connector only.
- The `metadata` export route of your Server (for example `https://metadata.example/model/export`), reachable from where
  the connector runs.
- A writable, persistent directory for the state file.
- Either the image `ghcr.io/collite/connect-openmetadata:<version>`, or a checkout with Python ≥ 3.12 and `uv`
  (`cd connectors/openmetadata && uv sync --locked`, then prefix the commands below with `uv run --locked`).

## Steps

1. Check that OM answers and register the connector's custom properties, classification and tags:

    ```bash
    ttr-connect-openmetadata check \
      --om-url https://om.example/api --om-token-file /secrets/token
    ```

2. Preview what a sync would do. `plan` needs no OM credentials and writes nothing:

    ```bash
    ttr-connect-openmetadata plan \
      --export-url https://metadata.example/model/export \
      --world hartland_us --state-file /state/hartland_us-om.json
    ```

    Each stdout line is one operation; warnings (for example a connection without OM locators) go to stderr.

3. Sync:

    ```bash
    ttr-connect-openmetadata sync \
      --export-url https://metadata.example/model/export --world hartland_us \
      --om-url https://om.example/api --om-token-file /secrets/token \
      --state-file /state/hartland_us-om.json
    ```

    Add `--studio-url <origin>` (and `--studio-workspace <name>` when the Studio workspace differs from the world) to
    write **Open … model in Studio** links. With the image, mount the token file and the state directory and pass the
    same arguments to `docker run ghcr.io/collite/connect-openmetadata:<version>`.

4. Schedule step 3 after each OM scan (for example nightly). With unchanged inputs the export read answers `304` and
   the run writes nothing.

## Check it worked

- The sync prints one JSON line, for example `{"snapshot": "…", "created": 42, "updated": 0, "deprecated": 0,
  "linked": 17, "warnings": 0, "not_modified": false}`, and exits `0`.
- A second sync with no changes prints zero counts (`"not_modified": true` when the export answered `304`).
- In OM, glossaries `hartland_us Concepts` and `hartland_us Entities` exist, and bound tables carry the
  `Tatrman.Grounded` tag.
- `WARN state not advanced: N tables not scanned` on stderr means OM has not scanned some bound tables: scan them, and
  the next run catches up.

## Try it on a local catalog

The repository's conformance lane starts a disposable OM 2.0.6 on `127.0.0.1:18585` with PostgreSQL and OpenSearch,
scans a small fixture database with OM's real PostgreSQL connector, and runs the connector against it. It needs Docker
Compose v2, `uv`, `just` and about 6 GiB of free Docker memory. Its `admin`/`admin` login and fixture passwords are
public test data: never expose it.

1. From the repository root, start the catalog and scan the fixture database:

    ```bash
    just om-up
    ```

2. Run the live tests (CLI check, sync, read-back, a no-op second sync, deprecation and restore):

    ```bash
    just om-test
    ```

    `just om-token` prints the local bot token if you want to call the CLI yourself against
    `http://127.0.0.1:18585/api`.

3. Optionally test the built image against the same catalog (after `om-test`, both change the catalog):

    ```bash
    docker build -f connectors/openmetadata/Dockerfile -t connect-openmetadata:ci .
    just om-image-test
    ```

4. Remove the containers and data volumes:

    ```bash
    just om-down
    ```

`om-test` passes when the second sync reports no changes and the state and OM entity versions stay the same. Results
go to `conformance/openmetadata/results/` (`OM_RESULTS_DIR` overrides it; `OM_PORT` or `OM_URL` select another local
port).

## See also

- [openmetadata unit reference](../reference/units/openmetadata.md)
- [OM SDK and server facts](https://github.com/Collite/ttr-server/blob/master/connectors/openmetadata/docs/sdk-facts.md)
