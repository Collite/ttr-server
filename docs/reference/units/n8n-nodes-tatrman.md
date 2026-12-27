# n8n-nodes-tatrman

n8n community nodes for the `automation` service: **Tatrman Trigger** (poll for closed runs) and the **Tatrman Automation
API** credential. Every call carries the credential's bearer, so the trigger lists only the runs of that identity. What the
service does: [automation overview](../../overview/automation.md). Install and use:
[use the n8n nodes](../../how-to/use-the-n8n-nodes.md).

**Since 0.3.0 the package has no Tatrman Run node.** It opened, evaluated and closed runs through calls that the service
[no longer serves](automation.md#no-longer-served) since its version 0.12.0. A workflow that still holds the node cannot
run with this package; take the node out first. With an older package the node answers `404` from a service of that
version.

## Interfaces

| | |
|---|---|
| npm package | `@collite/n8n-nodes-tatrman` (GitHub Packages, restricted), Apache-2.0; n8n nodes API version 1 |
| Image | `ghcr.io/collite/n8n-tatrman:<n8n version>-<package version>`: the pinned n8n image (`ghcr.io/collite/n8n`, a mirror of upstream n8n) with the package installed. Linux/amd64. |
| Runtime | n8n 2.44.6 with its `n8n-workflow` 2.44.2 SDK and Luxon 3.7.2 (exact peer pins); Node.js ≥ 22.16 |
| Consumed | `GET /automation/` and `GET /automation/runs` of the `automation` service, HTTP with a bearer |
| Helm value key | none: the nodes are not part of the umbrella chart |

The Dockerfile's `FROM` line is the single source of the n8n version. In the image the package lives under
`/opt/tatrman-nodes` (root-owned, outside the persistent `.n8n` volume); the entrypoint links it into
`.n8n/nodes/node_modules/@collite` and refuses to replace an existing npm install. `N8N_CUSTOM_EXTENSIONS` must not
point at the package.

## Configuration

The nodes are configured per workflow through the **Tatrman Automation API** credential; they read no environment
variables. The image sets `NODE_PATH=/usr/local/lib/node_modules/n8n/node_modules` so the nodes use n8n's own SDK.

| Credential field | Meaning |
|---|---|
| Base URL | The automation service origin and any gateway prefix, without `/automation` and without a trailing slash. |
| Token | A service or a person's bearer. |
| Iris BFF URL | Reserved for a future question operation; unused. |

The credential test calls `GET /automation/`. The nodes send only `GET` requests, wait at most 90 seconds for each and
follow no redirect.

## Tatrman Trigger

A polling trigger: choose a Deployment and set n8n's Poll Times. Each poll lists the credential holder's closed runs
with `GET /automation/runs?deployment=…&since=…&status=closed`, follows the page cursors, and emits one item per new
run: `{_tatrman: {run, protocolRef}, payload: <the listed run>}`. `protocolRef` is only the
path of the run's protocol: to read it, a bearer needs a role in the service's `ops.roles`.

`since` is an exclusive lower bound on the run's **start** time; it defaults to the first poll, and a value without an
offset uses the workflow time zone. The saved watermark advances only after every page succeeds, and a five-minute
overlap is deduplicated; a run that closes after its start time has left that overlap can be missed. Changing the
deployment or Since starts a new watermark.

## Build and test

In `connectors/n8n-nodes-tatrman` (a standalone pnpm project with its own lockfile):

```bash
pnpm install --frozen-lockfile
pnpm typecheck && pnpm lint && pnpm test && pnpm build
pnpm scan          # n8n community-package scanner rules over source and shipped JS
```

From the repository root (Docker for the image recipes):

```bash
just lint-n8n
just build-n8n-image                       # image from the packed package, default tag n8n-tatrman:local
just test-n8n-image                        # checks the built image and runs a persisted workflow against a fake service
just test-n8n-runtime                      # build-n8n-image + test-n8n-image
just test-n8n-install-parity <dir>         # installs the one packed .tgz in <dir> with npm in a fresh runtime
```

The tests use fake automation responses; no live service is contacted. `scan` keeps two package-metadata exceptions,
listed in `scripts/scan.mjs`: the Apache-2.0 licence and the exact SDK peer pin.

Releases come from tags `n8n-nodes-tatrman/v<x.y.z>` through the `n8n-nodes.yml` workflow, which publishes the npm
package and the image: [release](../../how-to/release.md) and [release lanes](../release-lanes.md).
