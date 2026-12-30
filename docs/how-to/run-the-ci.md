# Run the CI

What each GitHub Actions workflow checks, and how to reproduce it on your machine before you push. Commands run from
the repository root unless a folder is named.

## `ci.yml`: every pull request and push to master

`ci.yml` runs on every pull request and push to `master`, on manual dispatch, nightly at 03:00 UTC and weekly on
Monday at 05:00 UTC (the OpenMetadata conformance).

| Job | What it checks | Reproduce locally |
|---|---|---|
| `build` | `./gradlew build`: compile, the mocked unit tests, ktlint and the wire-compatibility gate for every Kotlin unit; then the grounding kernel from a consumer's side | `./gradlew build`; the consumer check: the `publishToMavenLocal` tasks of the job, then `./gradlew -p scripts/verify-grounding-kernel build` |
| `component-test-workflow`, `component-test-rest` | the Testcontainers tier of the Kotlin units in two parts that run side by side: the specs of `automation`'s package `workflow` whose names begin A to P, and every other spec; the document store's database cases are skipped here and run in `docwh-store-db` | `just test-component` for both, or `just test-component-workflow` and `just test-component-rest` (need Docker) |
| `component-test` | fails unless both parts succeeded, and shows their numbers of cases | read the two parts |
| `docwh-store-db` | builds `images/docwh-postgres` (amd64, no push) and runs the document store's database cases strictly, so a missing image fails instead of skipping | `docker build -t local-docwh-postgres:dev images/docwh-postgres`, then `just test-docwh-store-db local-docwh-postgres:dev` (needs Docker) |
| `conformance` | the gating service-level conformance corpora (resolver, fuzzy match, grounding) and their content hashes | `just conformance-service-level` ([run the conformance suite](run-conformance.md)) |
| `docs-check` | the specs of the catalog generator and of the download retries, the generated catalog is current, every unit has `docs/unit.toml`, the docs site builds with `mkdocs build --strict` | `python3 -m unittest discover -s scripts/tests -p 'test_catalog_gen.py'` and `just docs-check` (needs `uv`) |
| `golem-py`, `nlp`, `morph-studio`, `ttr-nlp`, `ttr-morph`, `ttr-sqlalchemy`, `worker-docproc`, `worker-polars` | ruff, mypy where configured, pytest; the two wheels are also built and checked | in the unit's folder: `uv run ruff check .`, `uv run mypy`, `uv run pytest -q`; or `just lint-py <unit>` and `just test-py <unit>`. `worker-polars` needs `./gradlew :shared:proto:preparePythonPackage` first |
| `connect-openmetadata` | ruff, mypy, pytest of `connectors/openmetadata`, only when it changed | in `connectors/openmetadata`: `uv sync --locked`, then `uv run --locked ruff check .`, `mypy`, `pytest -q` |
| `om-conformance` | the connector against a disposable local OpenMetadata, when it changed and weekly | `just om-up`, `just om-test`, `just om-image-test`, then `just om-down` ([sync to OpenMetadata](sync-to-openmetadata.md)) |
| `morph-studio-frontend` | type-check, unit tests and build of the Vue frontend | `just fe-install`, then `just fe-test` and `just fe-build` |
| `superset-image` | the Superset image builds, only when `images/superset` changed | `docker build -t superset-ttr:ci images/superset` |
| `dependency-rules` | no dependency on closed or foreign namespaces in build files and protos | `bash scripts/check-dependency-rules.sh` |
| `dco` | every commit of the pull request has a `Signed-off-by` trailer | sign off with `git commit -s`; fix a missing one with `git commit --amend -s` or `git rebase --signoff` |
| `spdx` | the SPDX header on every source file, plus the self-tests of the guard scripts and of the metadata certification script | `bash scripts/check-spdx.sh` (`bash scripts/add-spdx.sh` adds headers) |
| `helm` | the umbrella chart lints, its golden output is current, the render guards refuse bad values | `just charts` |
| `helm-install` | the `values-kind-ci.yaml` subset installs on a kind cluster and becomes Ready; the published metadata image answers over gRPC | see [run locally](run-locally.md#install-a-subset-in-a-local-kind-cluster); runs nightly, on dispatch, or on a pull request labelled `chart-install` |

## Failed downloads and the dependency cache

The steps that run Gradle go through `scripts/ci_download_retry.py`. It repeats a step, at most three times, only when
every failure in Gradle's report is a failed download: after one minute, then after five more. The log says when the next
run starts. A failed test or a compile error stays red after one run. Below that, `gradle.properties` makes Gradle itself try a busy registry six times instead of three, and the wrapper tries its
own download again. The standalone build `scripts/verify-grounding-kernel` does not read that file, so there only the
script helps. To reproduce a step, run the command without the script.

The jobs that run Gradle have a time limit (90 minutes for `build`, 75 for each part of the component tier, 40 for `docwh-store-db`,
30 for `conformance`, 20 for the others), because a build that hangs does not fail by itself. It must leave room for
the longest step to run three times, with the waits. A `build` job that runs into it prints a
thread dump of its Java processes in the step "thread dump of a cancelled build".

Every job reads the dependency cache through `.github/actions/gradle-dependencies`, and only the `build` job on
`master` writes it, because that job resolves the most. The cache holds downloaded dependencies, the Gradle
distribution and Gradle's folder for that version (compiled build scripts, unpacked plugins), never the output of a
task. Its key changes with the version catalog, the wrapper and the build scripts, and a new Gradle version starts
without an entry. With a new key a job starts from an older entry of the same Gradle version, except the `build` job on
`master`, so that the entry it writes holds nothing old. If that job did restore something old,
it saves nothing and ends red. GitHub removes an entry that nothing has read for seven days, or the ones read longest ago when the
repository is over its limit. A job that finds no entry downloads what it needs.

A job that finds the entry for exactly its dependency files runs Gradle offline, so no registry of libraries can turn it
red. Only `build` always runs online. If a job fails with "No cached version … available for offline mode", it needs a
library that `build` never downloads. Such a change passes its own pull request, because a new library also changes the
key; the first red run comes after the merge. Make `build` download the library before it saves the cache, with a Gradle
task such as `componentTestDependencies`. The task belongs in a `.gradle.kts` file: that changes the key, and without a
new key `build` finds the old entry and saves nothing. If only a workflow changes, raise `v1` in the `key` and the
`restore-keys` of `.github/actions/gradle-dependencies`. `--offline` shows the same failure locally, unless your own Gradle cache already
holds the library.

## Release and maintenance workflows

| Workflow | Trigger | What it does |
|---|---|---|
| `publish.yml` | tag `server-libs/v*` | the retired-persona name gate, the dependency rules, then publishes the library set |
| `publish-python.yml` | tags `python-nlp/v*`, `python-sqlalchemy/v*` | builds the wheel; PyPI on `-RELEASE` |
| `publish-morph.yml` | tag `morph/v*`, dispatch | compiles and checks the morphology snapshot; publishes on `-RELEASE` |
| `release-image.yml` | tags `<module>/v*` (not the lanes above), dispatch | builds and pushes `ghcr.io/collite/<module>`, then calls `scan-image.yml` |
| `scan-image.yml` | called by `release-image.yml`, dispatch | Trivy scan and SBOM of an image |
| `release-nlp-backends.yml` | dispatch | builds the four `nlp-*` backend images |
| `n8n-nodes.yml` | pull requests and pushes touching the n8n connector, tag `n8n-nodes-tatrman/v*`, dispatch | checks the n8n nodes; on a tag publishes the npm package and image |
| `platform-question.yml` | pushes and pull requests touching the connector, tag `platform-question/v*` | validates the contract; on a tag releases the archive |
| `export-lists.yml` | dispatch (started by `publish-morph.yml`) | re-exports the gazetteer lists from a snapshot |
| `gradle-retry.yml` | changes to `gradle.properties`, the Gradle wrapper or the retry scripts | `python3 scripts/check_gradle_retry.py`: Gradle still retries as configured, and the script still recognises a failed download |
| `mirror-base-images.yml` | weekly, dispatch | mirrors upstream base images to GHCR |
| `n8n-base-mirror.yml` | dispatch | mirrors the pinned n8n base image |
| `actionlint.yml` | pull requests and master pushes that change anything under `.github/` | reads every workflow with actionlint and its `run:` scripts with shellcheck, and checks each call of a local action against the inputs and outputs the action declares (the inside of an `action.yml` is not read); the version and the sha256 of its release archive are two lines of the file, taken from the release page when it is bumped; `.github/actionlint.yaml` lists what is left alone, one file and one rule at a time, with its reason; to run it by hand: `actionlint`, which needs a `.git` directory at the root |
| `validate-central-token.yml` | dispatch | checks that the Maven Central token works |

The lanes these publish to are in [release lanes](../reference/release-lanes.md). The `release-private-*.yml` and
`rehome-images.yml` workflows are one-off manual jobs and not part of the release process.

## Before you push

```bash
./gradlew build
just test-component          # if you touched a Kotlin unit with component specs
just lint-py <unit> && just test-py <unit>   # if you touched a Python unit
just docs-check
just charts                  # if you touched a chart
bash scripts/check-spdx.sh
```
