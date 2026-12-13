<!-- SPDX-License-Identifier: Apache-2.0 -->
# Publishing

The release lanes of this repository and how to cut a release are documented in the docs site:

- [Release lanes](docs/reference/release-lanes.md): tags, artifacts, registries, workflows, gates, image scan and SBOM.
- [Release a unit](docs/how-to/release.md): `just publish`, the umbrella chart, and what to do when a release refuses.

## Release records

The sections below are records of individual releases, kept here until they move out of the repository.

## `n8n-nodes-tatrman` released from this repository

| Version | npm package | Image | Digest |
|---|---|---|---|
| 0.1.1 (tag `n8n-nodes-tatrman/v0.1.1` on `0af5fba8`, 2026-11-18, run [44356569760](https://github.com/Collite/ttr-server/actions/runs/44356569760)) | `@collite/n8n-nodes-tatrman@0.1.1` | `ghcr.io/collite/n8n-tatrman:2.44.6-0.1.1` | `sha256:632b5f44ce45d9948b2ad4f6cf25dc71d9f43d932937cb3823a08935f71824e7` |

## `golem-py/v*` — the golem-py CLI image

The first internal cut is `golem-py/v0.11.0` (OL W1c·S3b). After independent source review
and merge, tag the reviewed merge SHA and push that tag to run `release-image.yml`. Verify
the workflow's tag and checkout SHA, and compare the push digest with the GHCR digest for
`ghcr.io/collite/golem-py:0.11.0`. Use the verified digest for the
[certification Job](services/golem-py/k8s/certification-job.yaml).
The [certification PR](https://github.com/Collite/ttr-server/pull/463) records the source SHA,
tag, release CI run and digest together with the live verification.


## TS-P0 internal release — 2026-11-08

Source: master `8d506b7208fbcaf5a0370641eab9fb67a2e99fd7` (S0.3,
[ttr-server#380](https://github.com/Collite/ttr-server/pull/380), review-230 re-review 2 PASS).
Versions are selected by the tags below; `gradle.properties` keeps its local-development default.
The library cut advances the 0.11 line from `server-libs/v0.11.35` to `server-libs/v0.11.36`.

`server-libs/v0.12.1`–`v0.12.4` (MW-P1, 2026-11-01) are numbered higher but were
cut from earlier source (`v0.12.4` at `ae1ca313`, an ancestor of `8d506b72`) and have
no `Scan`. Version 0.11.36 contains everything in 0.12.4 plus `Scan`, but Gradle's
highest-version resolution selects 0.12.4 when the dependency graph also requests
that version, losing `Scan`. Per ✅D-MW-71, the next shared `server-libs` cut is
`v0.12.5+` from master, carrying `Scan` and restoring version-number order; MW owns
that cut after TC-ap-P2. A consumer whose graph may contain 0.12.x waits for that
cut rather than forcing 0.11.36; a consumer with no 0.12.x in its graph may pin
0.11.36 meanwhile. TS makes no additional library cut (✅R239-A).

The images replace chrono and grounding-mcp 0.11.30, built by the
[`server-libs/v0.11.30` run 40215659266](https://github.com/Collite/ttr-server/actions/runs/40215659266)
from `d0f56fc5`; 0.11.31 is the next free version on GHCR, despite the gaps in the
per-service Git tags.

| Tag | Published artifact | Release CI |
|---|---|---|
| `server-libs/v0.11.36` | `org.tatrman:server-proto:0.11.36` and the standard server library set, GitHub Packages | [42505408371](https://github.com/Collite/ttr-server/actions/runs/42505408371) |
| `chrono/v0.11.31` | `ghcr.io/collite/chrono:0.11.31` | [42505408429](https://github.com/Collite/ttr-server/actions/runs/42505408429) |
| `grounding-mcp/v0.11.31` | `ghcr.io/collite/grounding-mcp:0.11.31` | [42505408428](https://github.com/Collite/ttr-server/actions/runs/42505408428) |

Both images contain `linux/amd64` and `linux/arm64` manifests:

| Image | Manifest-list digest |
|---|---|
| `chrono:0.11.31` | `sha256:fa6d431c3f28fedf5f1f620b59e46e521ef4796300b3eacfd1f711e76ad029f6` |
| `grounding-mcp:0.11.31` | `sha256:ac2b8907fe4367f1273a3c126aafd926db2d656f14a38b2465c63a7bf5f4d1a9` |

This cut ships `GroundingService.Scan`, its request/response/span messages, chrono's
reviewed time recognition and span scanner, and grounding-mcp's `scan_time` tool.
`Ground` and `GetStatus` keep their existing wire shape. Consumer adoption and cluster
rolls belong to later TS stages. The historical consumer source for this cut is
`chrono/v0.11.31` at the source SHA above, superseded by `chrono/v0.11.32`
([release evidence below](#ts-s06-internal-year-range-release--chrono-01132-2026-11-12)).

### Clean-resolution check

Verified on `bp-dsk` in a disposable pod with an empty Gradle/Maven cache and a
fresh Docker daemon (no preloaded images):

- Gradle 9.3.0 / JDK 21, standalone consumer depending on
  `org.tatrman:server-proto:0.11.36`: `gradle --no-daemon --max-workers=2 run resolvedArtifacts`
  passed; 22 dependency artifacts resolved from GitHub Packages plus Maven Central
  (with `org.tatrman` excluded from Central). The Java probe compiled and ran
  `ScanRequest` / `ScanResponse` / `TimeSpan` construction and checked
  `GroundingServiceGrpc.getScanMethod()` against `org.tatrman.grounding.v1.GroundingService/Scan`.
- `docker pull ghcr.io/collite/chrono:0.11.31` and
  `docker pull ghcr.io/collite/grounding-mcp:0.11.31` both passed anonymously,
  returning the manifest-list digests above. Both lists advertise amd64 and arm64;
  these pulls verified the bp-dsk host's amd64 images.

The resolved `server-proto` JAR SHA-256 is
`6cdb13c3f300e3a19a8fac0eea340e33454e1cfc8620779f953af5e358181652`.
It brings `org.tatrman:ttr-plan-proto:0.14.1`, inherited from master. Consumer pin
adoption belongs to the later consumer stages.

## TS S0.6 internal year-range release — chrono 0.11.32, 2026-11-12

The immutable tag `chrono/v0.11.32` points to the exact reviewed S0.5 source
`cc62a65989744f6e5503c56ad47eff1e44c9ac62` (source tree identical to repair
`f40233ea`, [#389](https://github.com/Collite/ttr-server/pull/389), review-248
re-review 1 PASS), reachable from master through merge
`5e061fa4b7cb8c967411c97e1844577bf32d7e60`. The tag deliberately excludes later
unrelated implementation changes. Source CI
[43209232305](https://github.com/Collite/ttr-server/actions/runs/43209232305) is green;
bp-dsk and the independent reviewer ran chrono 822 / grounding-mcp 17 tests and
eval 23 checks, all passing. Version 0.11.32 was absent from both remote tags and
GHCR before this cut.

| Tag | Published artifact | Release CI |
|---|---|---|
| `chrono/v0.11.32` | `ghcr.io/collite/chrono:0.11.32` | [43257949667](https://github.com/Collite/ttr-server/actions/runs/43257949667), green on `cc62a659` |

Manifest-list digest:
`sha256:4bf66802cc0fb49fcb6ded5a08de60b9742dd178d4b046979350d676d338c15b`.
The list contains `linux/amd64` and `linux/arm64`; the clean pull below verified
amd64. This release ships calendar-year ranges and the review-248 S1–S6 repairs,
as described in CHANGELOG's versioned 0.11.32 section.

No `grounding-mcp/v0.11.32` companion is required:
`git diff grounding-mcp/v0.11.31 chrono/v0.11.32 -- services/grounding-mcp shared/`
is empty, including MCP tests and shared code, from the 0.11.31 build source
`8d506b72` to `cc62a659`. S0.5 changed chrono implementation, tests and fixtures;
eval tooling, tests and fixtures; conformance corpus checksums; and documentation.
The MCP image remains 0.11.31. There is no shared server-libs publication,
dependency pin change or cluster roll in S0.6; the earlier S0.4 library evidence and version-resolution
warning above still apply.

### Clean-resolution and tagged-corpus checks

On `bp-dsk`, a disposable `docker:27-dind` pod, `ttr-server/ts-s06-clean-pull`,
started with an empty `/var/lib/docker` volume and no registry credentials.
Commands used explicit `kubectl --context bp-dsk -n ttr-server exec`:

- `test -z "$(docker image ls -aq)"` and
  `test ! -e /root/.docker/config.json` passed before the pull.
- `docker pull ghcr.io/collite/chrono:0.11.32` resolved anonymously to the digest
  above; `docker image inspect` confirmed that digest and `amd64`.
- `docker manifest inspect ghcr.io/collite/chrono:0.11.32` independently confirmed
  both platform entries. `docker create` followed by
  `docker cp released-chrono:/app/classes/org/tatrman/chrono/recognize/YearRanges.class`
  confirmed the range implementation class is present without starting the service.
- A `git archive chrono/v0.11.32` of the tagged chrono and eval fixtures was
  transferred into the pod and checked with Python: Ground 138 rows, planner Scan 109 rows, eval 228
  cases. All 11 successful year-range Ground rows assert `intervalEnd: 2026-01-01`.
  Eval SHA-256 is
  `3f10d9773215b0af0cb52860c45c46a47ee2ad4d438594c705d530560d2d52b9`,
  matching the source's conformance manifest.

The disposable pod was deleted after verification. No deployed workload changed.
This verified tag supersedes 0.11.31 as the source for later consumer stages.

## OL W1a·S1 internal release — the `scan` capability, 2026-11-16

The three immutable tags point to merge `91543b66d3d15236ecdcfdd61218530de7fd2e07`
of [#419](https://github.com/Collite/ttr-server/pull/419) (review-315, repair re-review
PASS; PR CI [43888468009](https://github.com/Collite/ttr-server/actions/runs/43888468009)
green on head `864fdb9b`). The next free versions were checked against the remote tags and GHCR before
the cut: chrono and the resolver had reached 0.11.37 (the resolver's 0.11.33–0.11.37 exist on GHCR only,
from dispatch builds), and grounding-mcp 0.11.31.

| Tag | Published artifact | Release CI |
|---|---|---|
| `chrono/v0.11.38` | `ghcr.io/collite/chrono:0.11.38` | [43899729726](https://github.com/Collite/ttr-server/actions/runs/43899729726), green on `91543b66` |
| `resolver/v0.11.38` | `ghcr.io/collite/resolver:0.11.38` | [43899735548](https://github.com/Collite/ttr-server/actions/runs/43899735548), green on `91543b66` |
| `grounding-mcp/v0.11.32` | `ghcr.io/collite/grounding-mcp:0.11.32` | [43899741417](https://github.com/Collite/ttr-server/actions/runs/43899741417), green on `91543b66` |

Manifest-list digests (each lists `linux/amd64` and `linux/arm64`):

| Image | Digest |
|---|---|
| `chrono:0.11.38` | `sha256:36cfde368261a81995f2c5e90575e47d2a10d10a492be6cd162af9fcc3f3e848` |
| `resolver:0.11.38` | `sha256:1298ee2742582a7e1cc974bd23d416ab9ba76bd546100a9ed4cea2eeb4b1b481` |
| `grounding-mcp:0.11.32` | `sha256:e97a65b6334ab3b9b17d1312701444fa9a15dc61506b6cf21d4b1b980cc7a599` |

chrono's `GetStatus` declares `capabilities["scan"] = "true"` (OL-C1). The resolver calls
`Scan` only when its grounder declares that capability, and grounding-mcp's `scan_time`
answers `not_available` when the grounder does not (OL-C2, OL-C4). Roll order (OL-C5): roll chrono
before or together with the resolver and grounding-mcp. A reader that rolls first sees no `scan`
key in the older chrono's status, so it stops calling Scan until chrono rolls; `Ground` is
unaffected. No library cut, no pin change and no cluster roll in this stage.

### Released-image check

The chrono image was pulled by digest on a developer Mac (`linux/arm64`) and started with
`GRPC_REFLECTION_ENABLED=true` and no metadata service. Then
`grpcurl -plaintext -d '{}' localhost:17220 org.tatrman.grounding.v1.GroundingService/GetStatus`
answered:

```json
{
  "service": "chrono",
  "capabilities": {
    "lexicon_slice": "",
    "lexicon_slice_terms": "0",
    "llm_fallback": "false",
    "metadata": "down",
    "scan": "true"
  }
}
```

The probe container was removed afterwards. No deployed workload changed.

## OL W3·S3 internal release — basic chrono 0.11.39

`chrono/v0.11.39` ships `ghcr.io/collite/chrono:0.11.39`, the basic image for
grounding supplied time spans. The tag is cut from the reviewed merge.

The release build's expected `linux/arm64` and `linux/amd64` manifest-list digest
is `sha256:a6212e4f6bf5de1db64fb56b877e76aa70a1724c3c30b7e60cc4df1b447d2e07`,
measured with the release Jib configuration against an isolated registry and the
Temurin base index `sha256:9f830bc7322308fd07174c034657b856eb21787f2118691b869e64b16db6851d`.
Verify the published digest against the tagged release run and registry manifest.

## OL W3·S1 internal release — the grounding kernel, `server-libs` 0.12.6, 2026-11-17

The tag `server-libs/v0.12.6` points to merge `906c9ef45c6ff55b32e3731aa1ffed4ade866eff`
of [#426](https://github.com/Collite/ttr-server/pull/426) (review-326 PASS; PR CI
[43920455982](https://github.com/Collite/ttr-server/actions/runs/43920455982) green on head `13648419`).
The 0.12 line is deliberate (D-42): `server-libs/v0.12.5` already exists and `ttr-platform`'s engine line
pins `tatrman-server-engine = 0.12.5` (OL-C44), so a 0.11.x cut would be numbered below the version its
consumer reads. 0.12.6 was the next free patch, checked against the remote tags and GitHub Packages before
the cut. Bare tag: GitHub Packages only, no Maven Central.

| Tag | Published artifacts | Release CI |
|---|---|---|
| `server-libs/v0.12.6` | the 16-library set at `0.12.6`, GitHub Packages `Collite/ttr-server`, including the first `org.tatrman:grounding-core:0.12.6` and `org.tatrman:grounding-lexicon:0.12.6` | [44023204274](https://github.com/Collite/ttr-server/actions/runs/44023204274), `gate` + `publish` green on `906c9ef4` |

The grounding kernel's POMs depend on `server-proto` and `text` at 0.12.6, and `grounding-lexicon` also on
ttr-core's `ttr-lexicon` / `ttr-snapshot` 0.22.3. No code, API or pin changed, and no image was released.

### Consumer-resolution check

[`scripts/verify-grounding-kernel`](./scripts/verify-grounding-kernel/) on the `packages` lane, where the
set's modules are exclusive to GitHub Packages `Collite/ttr-server` and Maven Local is not asked:

```bash
./gradlew -p scripts/verify-grounding-kernel -PkernelLane=packages -PkernelVersion=0.12.6 \
  dependencies --configuration compileClasspath --refresh-dependencies
```

```
+--- org.tatrman:grounding-core:0.12.6
|    +--- org.tatrman:server-proto:0.12.6
|    |    +--- org.tatrman:ttr-plan-proto:0.14.1
|    +--- org.tatrman:text:0.12.6
\--- org.tatrman:grounding-lexicon:0.12.6
     +--- org.tatrman:ttr-lexicon:0.22.3
     +--- org.tatrman:text:0.12.6 (*)
```

(`org.tatrman` lines only.) `clean build` on the same lane compiled both consumer classes.

## OL W1b·S1 internal release — the `ttrnlp.stages` group, 2026-11-17

`nlp/v0.11.6` points to merge `d6e11b8372c7eb4ee1c1751967b85554ede10ce3` of
[#430](https://github.com/Collite/ttr-server/pull/430) (review-335: one repair round, then PASS; PR CI
[44069877169](https://github.com/Collite/ttr-server/actions/runs/44069877169) green on head `97fc2d39`).
The next free version was checked against the remote `nlp/v*` tags and GHCR before the cut: both ended at 0.11.5.

| Tag | Published artifact | Release CI |
|---|---|---|
| `nlp/v0.11.6` | `ghcr.io/collite/nlp:0.11.6` | [44084166582](https://github.com/Collite/ttr-server/actions/runs/44084166582), green on `d6e11b83` |

Manifest-list digest: `nlp:0.11.6` → `sha256:3c4e15f1011f99bf06fd7cd62c8eed148bc06b2f36c3268d2b58efee3a22a0e1`
(`linux/amd64`, plus its attestation manifest).

The rule engine now reaches the loader and the runner through the `ttrnlp.stages` entry-point group (OL-C6…C10);
pipelines take `stages:`, and `rules:` stays as an alias. Pipeline config, traces and `nlp.v1` are unchanged.
No library cut, no pin change and no cluster roll in this stage.

### Released-image check

The image was pulled by digest and run on a developer Mac (`--platform linux/amd64`) with bp-dsk's nlp
values: `NLP_LANE=option`; `NLP_PIPELINES` with the gazetteer-only `hartland-mini-mentions` pipeline;
`/etc/nlp/packs` mounted with only the `nlp-packs` ConfigMap's README; and `/etc/nlp/lists` mounted with the four
`estate/nlp-lists/*.list.yaml`. Boot log: `packs loaded: state_id=03570ff8a2a062d6 packs=0 lists=4 pipelines=1`.
`grpcurl -plaintext -emit-defaults … org.tatrman.nlp.v1.NlpService/GetStatus` answered `ready: true`, plus:

```json
{"stateId": "03570ff8a2a062d6", "packsLoaded": 0, "listsLoaded": 4, "diagnostics": []}
```

`installed_stages()` in the container returned `['rules']`. The container was removed afterwards.


## OL W4 S2 open NLP release procedure

Source baseline `85ab8bfe` is the last verified open master with the bundled
provider. After independent source review and ordinary merge, use the reviewed
merge for the separately authorized wheel and image tags.

- The bare `python-nlp/v0.11.0` tag runs `publish-python.yml`. It builds and
  checks the open wheel and attaches the distribution as an Actions artifact
  in this public repository. The PyPI job is gated by the `-RELEASE` marker.
  Existing PyPI `0.10.1` stays available.
- The authorized `nlp/v*` tag runs `release-image.yml` and publishes to
  `ghcr.io/collite/nlp`. Verify the source ref and both workflow results,
  pull the published image by digest, and use the bp-dsk list inputs locally.
  Check free Lookup, zero loaded packs, and `NLS-PACK-006` for a pipeline
  naming the absent stage. Record the actual digest and commands in the
  source PR and OL status after the release.
