# Release lanes

Every artifact this repository ships is tag-driven: pushing a tag is the release action, and no workflow publishes
from a branch. `just publish` cuts the tags (see [release a unit](../how-to/release.md)).

## Lanes

| Tag | Artifact | Registry | Workflow | Gate |
|---|---|---|---|---|
| `server-libs/v<x.y.z>` | the twenty-two `org.tatrman:*` Kotlin libraries | GitHub Packages | `publish.yml` | every tag |
| `server-libs/v<x.y.z>-RELEASE` | the same set | GitHub Packages and Maven Central | `publish.yml` | the `-RELEASE` marker |
| `<module>/v<x.y.z>` | one container image | `ghcr.io/collite/<module>` | `release-image.yml` | every tag |
| `superset/v<superset>-ttr<N>` | the Superset image with `ttr-sqlalchemy` | `ghcr.io/collite/superset` | `release-image.yml` | every tag; the version must be `<x.y.z>-ttr<N>` |
| `docwh-postgres/v<x.y.z>` | the document warehouse's PostgreSQL 18 image with pgvector and Apache AGE, tagged `18-<x.y.z>` | `ghcr.io/collite/docwh-postgres` | `release-image.yml` | every tag; the version must be `<x.y.z>` |
| *(manual dispatch)* | the four `nlp-<backend>` images | `ghcr.io/collite/nlp-*` | `release-nlp-backends.yml` | a person dispatches it |
| `python-nlp/v<x.y.z>[-RELEASE]` | the `ttr-nlp` wheel | build artifact; PyPI on `-RELEASE` | `publish-python.yml` | `-RELEASE` and the `pypi` environment |
| `python-sqlalchemy/v<x.y.z>[-RELEASE]` | the `ttr-sqlalchemy` wheel | build artifact; PyPI on `-RELEASE` | `publish-python.yml` | as `python-nlp` |
| `n8n-nodes-tatrman/v<x.y.z>` | `@collite/n8n-nodes-tatrman` and the image `n8n-tatrman:<n8n>-<x.y.z>` | GitHub Packages (npm), `ghcr.io/collite/n8n-tatrman` | `n8n-nodes.yml` | every tag; the version must equal `package.json` |
| `platform-question/v<x.y.z>` | the platform-question contract and Camunda template archive | GitHub release asset | `platform-question.yml` | every tag, after validation |
| `morph/v<x.y.z>[-RELEASE]` | the Czech morphology snapshot, its separable members and notice | build artifact; on `-RELEASE` GitHub release assets and `ghcr.io/collite/nlp-morph-tools` | `publish-morph.yml` | every tag compiles and checks; `-RELEASE` publishes and starts `export-lists.yml` |
| *(manual dispatch)* | the n8n base mirror `n8n:<n8n>` | `ghcr.io/collite/n8n` | `n8n-base-mirror.yml` | the version must equal the `Dockerfile` pin |
| *(recipe, no tag)* | the umbrella chart `tatrman-server` | `oci://ghcr.io/collite/charts` | `just charts-publish` | lint and golden output; master only |

Every image these lanes build says what it was built from, in `org.opencontainers.image.source` (this repository) and
`org.opencontainers.image.revision` (the commit). For the Jib images the root `build.gradle.kts` sets both, and CI
builds each image and reads them back (`./gradlew checkImageLabels`); for the Dockerfile images each release workflow
and local image recipe passes them to the build. An image released before this carries neither.

The image modules `release-image.yml` builds are the `image_modules` list at the top of the `justfile`; the two lists
are kept in step. Kotlin images are built with Jib, Python images from their `Dockerfile`. `superset` and
`docwh-postgres` are released by tag only and are in neither list. The `docwh-postgres` image tag carries the PostgreSQL
major, which CloudNativePG reads: `docwh-postgres/v0.12.0` publishes `docwh-postgres:18-0.12.0`. To build it locally, or
to give it to the Store's database tests, see [its
README](https://github.com/Collite/ttr-server/tree/master/images/docwh-postgres).

The document-warehouse services release as three images: `docwh-store` (`services/docwh-store`, ports 7260 and 7261),
`docwh-pipeline` (`services/docwh-pipeline`, 7280 and 7281) and `docwh-mcp` (`tools/docwh-mcp`, 7262). Each module
carries its Helm chart in `<module>/k8s` on the `tatrman-service` library chart, read by git tag
`<module>/v<x.y.z>`. The database image and the domain-pack images are not built here.

Their first release from this repository is `0.12.0`, set explicitly for each module:
`just publish docwh-store set 0.12.0`, and the same for `docwh-pipeline` and `docwh-mcp`. The three image packages
already hold `0.11` versions from an earlier build, while this repository has no tag for them yet, so the default
patch bump would cut `0.0.1`: a version below the ones the packages hold.

## The `-RELEASE` marker

A public registry (Maven Central, PyPI) is reached only by a tag that carries `-RELEASE`. The marker is stripped
before the version reaches a registry: `python-nlp/v0.1.0-RELEASE` publishes `0.1.0`. A bare tag runs the whole build
and its content checks without spending a public version number. One version line per prefix: a `-RELEASE` tag always
takes a new number.

## Which lane a consumer reads

Maven Central is an output of the ecosystem, never an input. Every build in the ecosystem resolves `org.tatrman:*`
from GitHub Packages only: `settings.gradle.kts` excludes the group from Maven Central, so the two lanes cannot race
and no build comes to depend on a public release by accident. The one exception is
[`scripts/verify-public-resolution`](https://github.com/Collite/ttr-server/tree/master/scripts/verify-public-resolution),
a standalone build whose only repository is Maven Central. A workflow started by hand runs it (publication to Central is paused
until a general release, so it is not scheduled): every `org.tatrman` artifact on Central, at its newest release,
resolved on its own without credentials.

Because no build of ours reads Central, a `server-libs` `-RELEASE` tag is checked before it publishes anything:
every `org.tatrman` dependency of the libraries, direct or not, must be among them or already on Central
(`scripts/check_central_deps.py`). The run fails and names what is missing. Nothing has been published at that
point; release the named artifacts to Central first (they come from `ttr-core`), or depend on versions that are there.

## The `server-libs` set

One `server-libs/v<x.y.z>` tag publishes all twenty-two libraries listed in `publishableLibs` and `pomMeta` in the root
`build.gradle.kts`: `server-proto`, `otel-config`, `logging-config`, `ktor-configurator`, `db-common`,
`data-formatter`, `lex-matcher-core`, `text`, `fuzzy-common`, `whois-common`, `keycloak-auth`, `meta-client`,
`llm-client`, `transfer-core`, `grounding-core`, `grounding-lexicon`, and the document warehouse libraries
`proto-docwh`, `dx-protocol`, `dx-fixtures`, `pgmq-client`, `doc-parser`, `docwh-operator-auth`. What each one is: [libraries](libraries.md).
Before publishing, `publish.yml` runs the retired-persona name gate and the dependency rules. The CI `build` job
checks the grounding kernel from a consumer's side on every pull request: it publishes `server-proto`, `text`,
`grounding-core` and `grounding-lexicon` to Maven Local and compiles
[`scripts/verify-grounding-kernel`](https://github.com/Collite/ttr-server/tree/master/scripts/verify-grounding-kernel)
against them.

## The wheels

The wheels publish to PyPI through Trusted Publishing (OIDC); there is no API token in the repository. The version
comes from the tag: `pyproject.toml` keeps `version = "0.0.0"` and the workflow injects the tag's version at build
time. The trusted-publisher registration on PyPI names the repository `Collite/ttr-server`, the workflow file
`publish-python.yml` and the environment `pypi`; renaming the file or the environment breaks publishing until it is
registered again.

## The n8n nodes

The tag publishes the npm package and the derived image from one checked tarball; `<n8n>` is the base pinned in
`connectors/n8n-nodes-tatrman/Dockerfile`. The workflow refuses a tag that differs from the package version before any
registry write. If the image was pushed but the npm publication failed, dispatch `n8n-nodes.yml` with
`release_tag=n8n-nodes-tatrman/v<x.y.z>` to republish npm only. A new n8n base: dispatch `n8n-base-mirror.yml` with the
new version on a ref whose `Dockerfile` pins it, then release.

## Image scan and SBOM

Every image `release-image.yml` pushes is scanned right after by `scan-image.yml`:

- Trivy reads `ghcr.io/collite/<module>:<version>` (linux/amd64), OS and application packages.
- A tag push attaches a report of the HIGH and CRITICAL findings (`<module>-<version>.vulnerabilities.txt`) and a
  CycloneDX SBOM (`<module>-<version>.sbom.cdx.json`) to the tag's GitHub release, creating the release (not marked
  latest) if needed. A dispatched build keeps both as a run artifact for 90 days.
- A CRITICAL finding turns the run red unless an allow-list lists it with a `statement` (the reason and who accepted
  it) and preferably an `expired_at`. The image is already pushed: red means "do not pin this version".
- There are two allow-lists. `.trivyignore.yaml` at the repository root applies to every image the lane scans, because
  Trivy's entries have no image scope: list a finding there only when its statement is true for every image that
  carries it. `images/<image>/trivyignore.yaml` applies to the scan of that one image, together with the root file; use
  it for a finding accepted for one image, and scope an entry to its package with `purls`. The scan merges the two
  files for the report and the gate, and fails when an entry in either has no statement. The directory is named after
  the image (`docwh-postgres`, `superset`); an image built from a module (`services/nlp`, `workers/worker-docproc`) has
  no such directory until one is added on purpose, so it uses the root file only.
- Any image in GHCR can be scanned by hand: Actions, *Scan image*, *Run workflow*, with the image name and version.
