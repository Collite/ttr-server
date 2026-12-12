# The generated catalog

The Backstage catalog of this repository is written by `scripts/catalog_gen.py` (Python standard library only).
Nobody edits the output. Everything that can be read from the code is read from the code.

## What is generated

| File | Holds |
|---|---|
| `<unit>/docs/catalog-info.yaml` | the unit's Component, then the API entities it defines |
| `catalog-info.yaml` (repo root) | the System `ttr-server` (with the TechDocs reference) and one Location naming every file above |
| `docs/catalog/units.md` | one row per unit, and a "Not derived" list of what could not be read |

A unit is a directory matched by `[units] roots` in `docs/catalog/catalog.toml` and not in `exclude`.
Relations are read: a `<Svc>CoroutineImplBase` or `<Svc>Servicer` subclass provides the API of its proto package, a
`<Svc>...Stub` consumes it, Gradle `project(":...")` and uv `path` sources are `dependsOn`, and an `org.tatrman` library
from the version catalog is a `dependsOn` on the repo that publishes it. Test source sets and test configurations are
skipped. An API entity exists per proto package, per committed `openapi.json` and per unit that calls `addTool`.

## Add a unit

1. Create the directory under one of the roots.
2. Write `<unit>/docs/unit.toml`: `description = "One sentence."`. Add `lifecycle`, `owner`, `type` or `title` only
   when they differ from the repo default. Nothing else is accepted; a relation written here is refused.
3. `just docs-gen`, review the diff, commit it with the unit.

## What `just docs-check` says

It runs `python3 scripts/catalog_gen.py --check` and fails, with the diff and the fix, when:

- a committed generated file differs from what the generator writes: run `just docs-gen` and commit the result;
- a unit has no `docs/unit.toml`: write it (step 2 above);
- `unit.toml` holds a relation or an unknown key: remove it, the relation is read from the code;
- a reference leaves this repo and `ttr-core`: this repo is public, so the generator refuses it;
- a Location target is missing, or a generated file belongs to no unit: run `just docs-gen`.

An edge that is wrong in the output is fixed in the code it was read from, never in the catalog.
`just check` runs `lint`, `test` and `docs-check`. CI runs the generator's own specs
(`python3 -m unittest discover -s scripts/tests -p 'test_catalog_gen.py'`) and `docs-check` on every pull request.
