# Recipes

Every recipe in the [`justfile`](https://github.com/Collite/ttr-server/blob/master/justfile). `just` with no
arguments lists them. Recipes that take a `module` accept a name (`metadata`) or a path (`services/metadata`); a name is
searched under `services/`, `workers/`, `tools/`, `infra/` and `shared/libs/{kotlin,python}/`.

## Build, lint, test

| Recipe | What it does |
|---|---|
| `build [module]` | Kotlin and Python build: `./gradlew build` (compile, mocked tests, ktlint) and `uv sync --frozen` |
| `test [module]` | Kotlin `./gradlew test` and Python `pytest` |
| `lint [module]` | ktlint and ruff |
| `build-kt [module]` · `test-kt [module]` · `lint-kt [module]` | the Kotlin lane only; `test-kt` runs the mocked unit tests without ktlint or component tests |
| `fmt` | ktlint autoformat, whole repository |
| `build-py [module]` · `test-py [module] [args]` · `lint-py [module]` | the Python lane only; extra `test-py` arguments go to pytest |
| `test-component` | the Testcontainers component tier, `./gradlew componentTest --continue` (needs Docker) |
| `test-component-workflow` · `test-component-rest` | the same tier in the two parts that CI runs side by side (needs Docker) |
| `check` | `lint`, `test`, then `docs-check` |

## Docs and catalog

| Recipe | What it does |
|---|---|
| `docs-gen` | writes the generated catalog files from the code ([the generated catalog](../catalog/README.md)) |
| `docs-check` | fails when a generated catalog file is stale or a unit lacks `docs/unit.toml`, then builds this site with `mkdocs build --strict` |

## Contracts and charts

| Recipe | What it does |
|---|---|
| `proto-baseline` | accepts a wire change: refreshes `shared/proto/compat/wire-baseline.desc` ([change a wire contract](../how-to/change-a-wire-contract.md)) |
| `charts` | lints the umbrella chart, checks its golden output and the render guards (the `helm` CI job) |
| `charts-golden` | regenerates the golden output after an intended chart change |
| `charts-publish` | packages and pushes the umbrella chart to `oci://ghcr.io/collite/charts`; master only, needs `COLLITE_PAT` |

## Release

| Recipe | What it does |
|---|---|
| `publish <what> [release] [major\|minor\|patch\|set X.Y.Z]` | cuts a release tag; `<what>` is an image module, `bundle server-libs`, `wheel <name>`, `alchemy` or `n8n-nodes-tatrman` ([release a unit](../how-to/release.md)) |
| `nlp-backend-image <name> [version] [push]` | builds (and with `push`, pushes) one `nlp-<backend>` image; morphodita and nametag3 need `MODEL_URL` and `MODEL_SHA256` |

## Conformance and evals

| Recipe | What it does |
|---|---|
| `conformance-service-level` | the gating, hermetic conformance suite ([run the conformance suite](../how-to/run-conformance.md)) |
| `conformance-verify-hashes` | checks the pinned corpus files against `conformance/corpus-hashes.sha256` |
| `eval-grounding-build` · `eval-grounding-test` · `eval-grounding` | build the grounding corpora, run their hermetic checks, run the live grounding eval |
| `eval-nlp-emulation-quality [url] [out]` | the live NLP emulation-quality snapshot |
| `rv-drill` | the resolver's learned-overlay drill over `drill/overlay-final.json` |

The evals: [run the evals](../how-to/run-the-evals.md).

## Morphology and morph-studio

| Recipe | What it does |
|---|---|
| `morph-validate [layers]` | validates lexicon layer files (schema, licence boundary, declared patterns) |
| `morph-compile [version] [layers]` | compiles the morphology snapshot into `dist/morph/` |
| `morph-eval [cac] [gate]` | measures a compiled snapshot |
| `run-morph-studio [world]` | runs morph-studio locally for one world |
| `fe-install` · `fe-dev` · `fe-build` · `fe-test` · `fe-api` | the morph-studio frontend: install, dev server, build, component tests, regenerate the API client from the OpenAPI document |

See [run morph-studio](../how-to/run-morph-studio.md).

## Connectors

| Recipe | What it does |
|---|---|
| `om-up` · `om-token` · `om-scan` · `om-test` · `om-image-test [image]` · `om-down` | a disposable local OpenMetadata for the connector's conformance tests ([sync to OpenMetadata](../how-to/sync-to-openmetadata.md)) |
| `lint-n8n` | lint and type-check the n8n nodes (run `pnpm install --frozen-lockfile` in the folder first) |
| `test-n8n-runtime` | test the nodes against a real pinned n8n |
| `build-n8n-image [image] [package_dir]` · `test-n8n-image [image]` · `test-n8n-install-parity <package_dir>` | build and verify the derived n8n image |

## Automation

| Recipe | What it does |
|---|---|
