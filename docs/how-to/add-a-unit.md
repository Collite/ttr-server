# Add a unit

A unit is a directory under one of the catalog roots (`services/`, `workers/`, `tools/`, `connectors/`, `infra/`,
`shared/libs/kotlin/`, `shared/libs/python/`, `shared/proto*`). This guide adds a Kotlin service with an image and a
chart; skip the steps that do not apply to a library or a Python unit.

## 1. Create the module

1. Create `services/<name>/` with a `build.gradle.kts`. Copy the shape of a small service such as `services/chrono`
   (Ktor, Jib, ktlint, the shared bootstrap libraries).
2. Include it in `settings.gradle.kts`: `include(":services:<name>")`.
3. Give every source file the SPDX header: `bash scripts/add-spdx.sh`, then check with `bash scripts/check-spdx.sh`.
4. Keep the dependency rules: depend on `org.tatrman:*` and third-party artifacts only
   (`bash scripts/check-dependency-rules.sh`).
5. Build it: `just build <name>`.

A Python unit has a `pyproject.toml` and a `uv.lock` instead; add it to the loops in the `lint-py`, `build-py` and
`test-py` recipes of the `justfile`, and add a CI job in `.github/workflows/ci.yml` modelled on the `nlp` job.

## 2. Make it releasable as an image

1. Add the image name to `image_modules` at the top of the `justfile`.
2. Add the same name and its path to the module map in `.github/workflows/release-image.yml`; the two lists are kept
   in step.
3. Check: `just publish <name>` gets as far as the confirmation prompt (answer no).

## 3. Give it a chart

1. Create `services/<name>/k8s/` with a `Chart.yaml` that depends on the library chart
   (`repository: "file://../../../shared/charts/tatrman-service"`) and a `values.yaml`. Copy `services/chrono/k8s`.
   The library chart's values are in [library chart](../reference/library-chart.md).
2. Add the subchart to `helm/tatrman-server/Chart.yaml` (`repository: "file://../../services/<name>/k8s"`,
   `condition: <key>.enabled`) and its key to `helm/tatrman-server/values.yaml`.
3. Add a row for the key to the chart's
   [values contract](https://github.com/Collite/ttr-server/blob/master/helm/tatrman-server/values-contract.md).
4. Run `scripts/helm-deps.sh`, then `just charts-golden`, review the golden diff, and `just charts`.

## 4. Document it and add it to the catalog

1. Write `services/<name>/docs/unit.toml` with one sentence:

   ```toml
   description = "What the unit does, in one sentence."
   ```

   Add `lifecycle`, `owner`, `type` or `title` only when they differ from the repository default. Relations are read
   from the code; writing one here is refused.
2. Run `just docs-gen` and commit what it writes (the unit's `docs/catalog-info.yaml`, the root `catalog-info.yaml`,
   `docs/catalog/units.md`).
3. Write the unit page `docs/reference/units/<name>.md` (interfaces, HTTP routes, configuration, build and test) and
   add it to the nav in `mkdocs.yml`; add its row to [configuration](../reference/configuration.md).
4. Write a short `services/<name>/README.md`: one paragraph and a link to the unit page.

## Check it worked

```bash
just build <name>
just docs-check     # the catalog is current and the site builds with --strict
just charts
```

How the generated catalog works and what `docs-check` reports: [the generated catalog](../catalog/README.md).
