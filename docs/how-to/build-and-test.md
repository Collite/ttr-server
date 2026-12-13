# Build and test

How to build and test this repository on your machine, all of it or one unit.

## Prerequisites

| Tool | Version | Used by |
|---|---|---|
| JDK | 21 (the Gradle toolchain) | every Kotlin unit |
| Gradle | the wrapper, `./gradlew` | Kotlin build; no local install needed |
| [uv](https://docs.astral.sh/uv/) | current | every Python unit (CI uses Python 3.13) |
| [just](https://github.com/casey/just) | current | the recipes in the `justfile` |
| Docker | a running daemon | the component tests, image builds |
| Node 24 with npm / pnpm | — | only `services/morph-studio/frontend` (npm) and `connectors/n8n-nodes-tatrman` (pnpm) |

## 1. Give Gradle a GitHub Packages token

The Kotlin build reads the `org.tatrman:*` toolchain artifacts from GitHub Packages
(`maven.pkg.github.com/Collite/ttr-core`), never from Maven Central. GitHub Packages needs authentication even for
public packages. Create a classic personal access token with only `read:packages` and put it in
`~/.gradle/gradle.properties` (never in the repository):

```properties
gpr.user=<your-github-username>
gpr.token=<a classic PAT with read:packages>
```

`GITHUB_ACTOR` and `GITHUB_TOKEN` in the environment work instead; that is what CI uses.

## 2. Build and test everything

```bash
just build        # Kotlin: ./gradlew build (compile, the mocked test gate, ktlint); Python: uv sync --frozen per unit
just test         # Kotlin: ./gradlew test; Python: pytest per unit
just lint         # Kotlin: ktlint; Python: ruff
```

`./gradlew build` alone builds and tests every Kotlin unit; it is what the CI `build` job runs.

## 3. Build or test one unit

Every recipe takes a unit by name or by path:

```bash
just build metadata              # or: just build services/metadata
just test-kt translate           # Kotlin unit tests only (no ktlint, no component tests)
just lint-kt query               # ktlint for one unit
just test-py services/nlp        # pytest for one Python unit
just test-py workers/worker-polars -m component   # extra arguments go to pytest
just lint-py nlp                 # ruff for one Python unit
just fmt                         # ktlint autoformat, whole repository
```

A name is searched under `services/`, `workers/`, `tools/`, `infra/` and `shared/libs/{kotlin,python}/`. Connectors
are reached by path (`just test-py connectors/openmetadata`).

## 4. Run the component tests

The component tier runs Kotlin specs against real dependencies in Testcontainers (PostgreSQL, Redis, WireMock;
MSSQL only on an amd64 CI runner). It is kept out of `./gradlew test` on purpose.

```bash
just test-component   # ./gradlew componentTest --continue; needs Docker
```

On Apple Silicon the MSSQL spec reports *skipped*.

## 5. Run the repository gates

```bash
just check                               # lint, test, then docs-check
bash scripts/check-spdx.sh               # every source file carries an SPDX header (scripts/add-spdx.sh adds them)
bash scripts/check-dependency-rules.sh   # module dependency rules
just docs-check                          # the generated catalog is current and the docs site builds strictly
just charts                              # the umbrella chart lints and its golden output is current
```

## Check it worked

`just build` and `just test` end without a failed task. A Kotlin test report is in
`<unit>/build/reports/tests/test/index.html`. If Gradle cannot resolve `org.tatrman:ttr-*`, the token of step 1 is
missing or lacks `read:packages`.

## See also

- [Run the CI](run-the-ci.md): what each workflow checks and how to reproduce it.
- [Recipes](../reference/recipes.md): every `just` recipe.
