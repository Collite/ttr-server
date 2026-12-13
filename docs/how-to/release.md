# Release a unit

Releases are tags. `just publish` computes the next version, checks that your checkout is exactly what `origin` has,
asks you to confirm, and pushes the tag; the matching workflow builds and publishes. The lanes, registries and gates
are in [release lanes](../reference/release-lanes.md).

## Release an image

1. Merge your change to `master`, then update your checkout: `git checkout master && git pull --ff-only`.
2. Cut the tag (a patch bump by default):

   ```bash
   just publish metadata                 # patch bump; also: minor, major
   just publish metadata set 0.12.0      # an explicit version
   just publish services/query patch     # the path form works too
   just publish connect-openmetadata set 0.1.5
   ```

3. Read the confirmation prompt: it names the artifact and the registry. Confirm.
4. Check it worked: the `release-image` run for the tag is green in Actions, and
   `ghcr.io/collite/<module>:<version>` exists. The scan attaches its report and SBOM to the tag's release.

## Release the library set

```bash
just publish bundle server-libs                    # GitHub Packages only
just publish bundle server-libs release set 0.13.0 # also Maven Central (public, counts against its quota)
```

## Release a wheel

```bash
just publish wheel ttr-nlp                 # a bare tag: builds and checks, uploads nothing
just publish wheel ttr-nlp release set 0.12.0   # PyPI: public and permanent
just publish alchemy                       # short for: wheel ttr-sqlalchemy
```

`just publish nlp` is the nlp service image; `just publish wheel ttr-nlp` is the wheel. The prompt says which.

## Release the n8n nodes

1. Bump `version` in `connectors/n8n-nodes-tatrman/package.json` in a pull request and merge it.
2. From a clean, current `master`: `just publish n8n-nodes-tatrman set <x.y.z>` (the version must equal
   `package.json`; no `release` marker).

## Release other artifacts

- The NLP backends: `just publish nlp-stanza` and `just publish nlp-spacy` have a tag lane. `nlp-morphodita` and
  `nlp-nametag3` bake a model fetched from a URL that is not in this repository; build them with
  `MODEL_URL=… MODEL_SHA256=… just nlp-backend-image <name> <version> push`, or dispatch
  `release-nlp-backends.yml`.
- The Superset image: push a tag `superset/v<superset-version>-ttr<N>` by hand.
- The morphology snapshot: push `morph/v<x.y.z>` (compile and check) or `morph/v<x.y.z>-RELEASE` (publish).
  Rehearse with `just morph-validate` and `just morph-compile`.
- platform-question: push `platform-question/v<x.y.z>`.

## The umbrella chart

The chart has no tag lane. Bump `version` in `helm/tatrman-server/Chart.yaml` in a pull request; after the merge, on
`master`, with `COLLITE_PAT` set to a token with `write:packages`:

```bash
just charts-publish
```

It runs lint and the golden check, packages the chart and pushes it to `oci://ghcr.io/collite/charts`. A chart version
is immutable once pushed. Check it worked:
`helm pull oci://ghcr.io/collite/charts/tatrman-server --version <version>`.

## When `just publish` refuses

| Message | What to do |
|---|---|
| `Working tree is dirty` / `tracked files are modified` | Commit (or drop) your changes: a tag publishes a commit, not your tree. |
| `HEAD … ≠ origin/master`, checkout BEHIND | `git pull --ff-only origin master`, then run again. |
| `HEAD … ≠ origin/master`, checkout AHEAD | Push or merge your commits first; the workflow checks the tag out from the remote. |
| `Version … already used` | Pick the next version; a released tag is never moved. |
| `not a publishable image module` | Add the module to `image_modules` and to `release-image.yml`'s map ([add a unit](add-a-unit.md)). |
