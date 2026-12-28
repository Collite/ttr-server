# Use the n8n nodes

Install the Tatrman Automation nodes in a self-hosted n8n and start a workflow when an automation run closes. There are two
ways to install: the derived image (the package baked in, outside n8n's data volume) or the npm package installed into
an existing n8n. Node and field reference: [n8n-nodes-tatrman](../reference/units/n8n-nodes-tatrman.md).

## Prerequisites

- n8n 2.44.6 (the version the nodes are built and tested against).
- A read credential for GitHub Packages (`read:packages`) from your secret manager; never bake it into an image layer.
- The base URL of an `automation` service and a bearer token of the identity whose runs the workflow should see.

## Option A: run the derived image

Use the published image `ghcr.io/collite/n8n-tatrman:2.44.6-<package version>` in place of the n8n image. To build and
check it yourself from the repository root (Docker required):

```bash
(cd connectors/n8n-nodes-tatrman && pnpm install --frozen-lockfile)
just build-n8n-image n8n-tatrman:2.44.6-0.3.0
just test-n8n-image n8n-tatrman:2.44.6-0.3.0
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
    npm pack @collite/n8n-nodes-tatrman@0.3.0 --pack-destination /tmp/n8n-package
    mkdir -p ~/.n8n/nodes
    cd ~/.n8n/nodes
    npm install --offline --ignore-scripts --legacy-peer-deps --no-audit --no-fund \
      /tmp/n8n-package/collite-n8n-nodes-tatrman-0.3.0.tgz
    ```

3. Start n8n with its own SDK on the module path, so the nodes use n8n's `n8n-workflow` and Luxon rather than separate
   copies:

    ```bash
    export NODE_PATH=/usr/local/lib/node_modules/n8n/node_modules
    n8n start
    ```

This is the supported npm setup; plain npm peer auto-installation without `NODE_PATH` is not covered.

## Start a workflow when a run closes

1. In n8n, create a **Tatrman Automation API** credential: Base URL = the automation service origin and gateway prefix,
   without `/automation` or a trailing slash; Token = the bearer. Save it; the test calls `GET /automation/`.
2. Add a **Tatrman Trigger** node: choose the deployment and the poll times. It emits each newly closed run once.
3. Read what you need of the run with n8n's HTTP Request node and the same bearer:
   `GET <base URL>/automation/runs/{{ $json._tatrman.run }}` for its status, verdict and actions, and the same path with
   `/batch` or `/routes/<route>` for its rows. The run's protocol, to which `_tatrman.protocolRef` points, is for operators:
   it needs a bearer with a role in the service's `ops.roles`, and any other gets `403 identity`.

The package has no node that opens or drives a run since 0.3.0. Before you upgrade, take every **Tatrman Run** node out of
your workflows.

## Check it worked

- The credential test succeeds (a wrong token fails it).
- After a run of the deployment closes, the next poll emits one item with its `runId`.
- `GET <base URL>/automation/runs/<runId>` with the same bearer shows the run's status.

## See also

- [Automation overview](../overview/automation.md)
- [automation unit reference](../reference/units/automation.md)
