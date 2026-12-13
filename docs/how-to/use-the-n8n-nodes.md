# Use the n8n nodes

Install the Tatrman Automation nodes in a self-hosted n8n and run an automation recipe from a workflow. There are two
ways to install: the derived image (the package baked in, outside n8n's data volume) or the npm package installed into
an existing n8n. Node and field reference: [n8n-nodes-tatrman](../reference/units/n8n-nodes-tatrman.md).

## Prerequisites

- n8n 2.44.6 (the version the nodes are built and tested against).
- A read credential for GitHub Packages (`read:packages`) from your secret manager; never bake it into an image layer.
- The base URL of an `automation` service and a bearer token for the identity the workflow should run as.

## Option A: run the derived image

Use the published image `ghcr.io/collite/n8n-tatrman:2.44.6-<package version>` in place of the n8n image. To build and
check it yourself from the repository root (Docker required):

```bash
(cd connectors/n8n-nodes-tatrman && pnpm install --frozen-lockfile)
just build-n8n-image n8n-tatrman:2.44.6-0.2.0
just test-n8n-image n8n-tatrman:2.44.6-0.2.0
```

The package stays in the image, not in the `.n8n` volume. Installing further community packages through this image's
UI is untested.

## Option B: install the npm package

1. Point npm at GitHub Packages for the `@collite` scope and configure your read credential:

    ```bash
    npm config set @collite:registry https://npm.pkg.github.com
    ```

2. Fetch the exact tarball and install it offline into n8n's community-package directory:

    ```bash
    mkdir -p /tmp/n8n-package
    npm pack @collite/n8n-nodes-tatrman@0.2.0 --pack-destination /tmp/n8n-package
    mkdir -p ~/.n8n/nodes
    cd ~/.n8n/nodes
    npm install --offline --ignore-scripts --legacy-peer-deps --no-audit --no-fund \
      /tmp/n8n-package/collite-n8n-nodes-tatrman-0.2.0.tgz
    ```

3. Start n8n with its own SDK on the module path, so the nodes use n8n's `n8n-workflow` and Luxon rather than separate
   copies:

    ```bash
    export NODE_PATH=/usr/local/lib/node_modules/n8n/node_modules
    n8n start
    ```

This is the supported npm setup; plain npm peer auto-installation without `NODE_PATH` is not covered.

## Run a recipe from a workflow

1. In n8n, create a **Tatrman Automation API** credential: Base URL = the automation service origin and gateway prefix,
   without `/automation` or a trailing slash; Token = the bearer. Save it; the test calls `GET /automation/`.
2. Add a **Tatrman Run** node, operation **Open**: choose the recipe and deployment, set Port (for example
   `{"key": 4711}` or `{"none": true}`), and always set an **Idempotency Key** (a stable value per event, so a
   repeated execution replays the same run instead of opening another).
3. Add a **Tatrman Run** node, operation **Evaluate**, with the Run ID from the Open output. It waits for an
   asynchronous evaluation up to Wait Up To (default 600 seconds).
4. Read results with **Routes** (one item per row; read routes before closing), then **Perform** and **Outcome** if
   your workflow delivers actions, and finish with **Close**.

To react to finished runs instead, use a **Tatrman Trigger** node: choose the deployment and the poll times; it emits
each newly closed run. To act on a closed run, open and evaluate a fresh follow-up run: a closed run's routes are
released.

If a gateway sits in front of the automation service, its route timeout must be longer than the nodes' Request
Timeout (default 90 seconds).

## Check it worked

- The credential test succeeds (a wrong token fails it).
- The Open node outputs a `runId`; the Evaluate node outputs a verdict with route counts.
- `GET <base URL>/automation/runs/<runId>` with the same bearer shows the run's status.

## See also

- [Automation overview](../overview/automation.md)
- [automation unit reference](../reference/units/automation.md)
