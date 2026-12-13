# n8n-nodes-tatrman

n8n community nodes that drive the `automation` service from an n8n workflow: **Tatrman Run** (open, evaluate, read,
perform and close runs), **Tatrman Trigger** (poll for closed runs) and the **Tatrman Automation API** credential. Every
call carries the credential's bearer, so the door's grants, approvals, dry-run rules and row-level security apply to
that identity. What the service does: [automation overview](../../overview/automation.md). Install and use:
[use the n8n nodes](../../how-to/use-the-n8n-nodes.md).

## Interfaces

| | |
|---|---|
| npm package | `@collite/n8n-nodes-tatrman` (GitHub Packages, restricted), Apache-2.0; n8n nodes API version 1 |
| Image | `ghcr.io/collite/n8n-tatrman:<n8n version>-<package version>`: the pinned n8n image (`ghcr.io/collite/n8n`, a mirror of upstream n8n) with the package installed. Linux/amd64. |
| Runtime | n8n 2.44.6 with its `n8n-workflow` 2.44.2 SDK and Luxon 3.7.2 (exact peer pins); Node.js ≥ 22.16 |
| Consumed | the `automation` run API (`/automation/...`), HTTP with a bearer |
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
| Token | A deployment or service bearer, or a person's bearer for answers and personal queries. |
| Iris BFF URL | Reserved for a future question operation; unused. |

The credential test calls `GET /automation/`. Server `Location` headers are followed only beneath the Base URL.

## Tatrman Run

All fields accept n8n expressions except Operation.

| Operation | Fields | Server route | Output |
|---|---|---|---|
| Open | Recipe, Deployment, Port (JSON object); optional As Of, Bundle, Dry Run, Idempotency Key | `POST /automation/recipes/{r}/runs` | Run id, status, Location; `replayed` marks an earlier closed run |
| Part | Run ID, Part (`candidates`, a context name or `decision`), Request Timeout | `POST …/runs/{id}/parts/{name}` | Part preview and reference |
| Islands | Run ID, Island, Request Timeout | `POST …/runs/{id}/islands/{name}` | Island preview and reference |
| Evaluate | Run ID, Wait Up To, Request Timeout | `POST …/runs/{id}/evaluate`, then polls `GET …/runs/{id}` | Verdict and guards, or the completed run |
| Routes | Run ID, Recipe, Route, Request Timeout | `GET …/runs/{id}/routes/{route}` | One item per row; follows pages |
| Perform | Run ID, Recipe, Action; optional Keys (JSON array), Group (JSON), Callback URL | `POST …/runs/{id}/actions/{a}/perform` | Performed and skipped records |
| Outcome | Run ID, Recipe, Action, Outcomes (JSON array of `{key, status, at, detail?}`, status `delivered`, `failed` or `skipped`) | `POST …/runs/{id}/actions/{a}/outcome` | Acknowledgement |
| Digests | Run ID | `GET …/runs/{id}/digests` (not served: the service serves `…/digest`) | Digest groups |
| Close | Run ID | `POST …/runs/{id}/close` | Final status, batch and protocol reference |
| Answer | Task ID, Answer; optional Note, Rows (JSON array) | `POST /automation/tasks/{id}/answer` (not served by the current service) | Commit or supersession result |
| Task | Task ID | `GET /automation/tasks/{id}` (not served by the current service) | Task snapshot |

Defaults and rules:

- Evaluate's **Wait Up To** defaults to 600 seconds after a `202`; **Request Timeout** defaults to 90 seconds per HTTP
  attempt (also on Part, Islands and Routes). Polling waits at least 15 seconds. A gateway route timeout on this path
  must be longer than Request Timeout.
- Only a literally blank optional field counts as omitted. Keys, Group, Rows or Idempotency Key expressions that resolve
  to undefined, null or an empty string refuse the item before any call. Keys, Rows and Outcomes must be arrays and
  Port an object.
- Omitted Keys on Perform means every candidate; an explicit `[]` performs nothing and emits
  `{performed: [], skipped: []}` without calling the service.
- Routes sends no `limit`, so the service's page size applies.
- Items keep their n8n input pairing. With Continue On Fail an item emits `{error, code?, detail?, runId?, location?,
  description?}`; credentials and raw helper errors are never included.

## Tatrman Trigger

A polling trigger: choose a Deployment and set n8n's Poll Times. Each poll lists the credential holder's closed runs
with `GET /automation/runs?deployment=…&since=…&status=closed`, follows the page cursors, and emits one item per new
run: `{_tatrman: {run, protocolRef}, payload: <the listed run>}`.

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
