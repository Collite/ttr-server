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

## A breaking change

`just docs-check` also runs `scripts/proto_breaking.sh`. The in-build gate (`ProtoCompatSpec` in
`./gradlew :shared:proto:check`) compares the protos with the committed `compat/wire-baseline.desc`, and
`just proto-baseline` refreshes that file in the same commit as a change. The script compares the protos of
`shared/proto` and `shared/proto-llm` with the baseline as it was committed at the newest `server-libs/v*` tag
reachable from HEAD. A break since that tag stays red even after the baseline was refreshed:

```
shared/proto: breaking since server-libs/v0.14.0: org/tatrman/common/v1/response_message.proto: ResponseMessage.source_file (#4) was removed
shared/proto: to accept a break, add its line to shared/proto/compat/accepted-breaks.txt:
    server-libs/v0.14.0 | org/tatrman/common/v1/response_message.proto: ResponseMessage.source_file (#4) was removed | <flag id>
```

Fix the change, or accept the break: copy the printed line into `<root>/compat/accepted-breaks.txt` and put the
flag id in its last field. The stage that adds the line raises that flag as Tier B and continues. After the next
tag the line names an old tag and the check fails with "remove the stale line" until it is deleted. When no tag
is reachable (a clone without tags), or the tag holds no baseline for a root, the check says so and passes.
`shared/proto-llm` writes its baseline with `./gradlew :shared:proto-llm:refreshProtoBaseline`.

## OpenAPI drift

Every HTTP service commits its `openapi.json` and a test that fails when the file and the code disagree. A
service that declares its spec in code dumps it in the test and compares (`services/morph-studio/tests/test_openapi.py`).
A Ktor service whose file is written by hand compares the file with the routes of the running application:
`OpenApiDrift` in `shared/libs/kotlin/component-testkit` (package `org.tatrman.testkit.openapi`) reads the
routing tree of an `Application` booted in `testApplication`, never the sources. `llm-gateway` is the example:

- `services/llm-gateway/src/test/kotlin/org/tatrman/llmgateway/OpenApiDriftSpec.kt` boots the gateway without
  stores and runs in `just docs-check`;
- an operation the service mounts only under a condition carries `"x-requires": ["postgres", "admin"]` in the
  file; `OpenApiDriftComponentSpec` (component tier) boots with those conditions and checks them too;
- the test task declares `docs/openapi/openapi.json` as an input, so an edit to the file re-runs the spec.

The check prints one line per disagreement, for example after `/v1/embeddings` was renamed in the file by hand:

```
POST /v1/embeddings is served but missing from docs/openapi/openapi.json: add it
POST /v1/embedding is in docs/openapi/openapi.json but the service does not serve it: remove it
```

The third kind is an `x-requires` mark on a route that is served without its conditions: remove the mark.
