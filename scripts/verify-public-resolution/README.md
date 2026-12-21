# verify-public-resolution

Does every `org.tatrman` artifact on Maven Central resolve for someone who has Maven Central only?

A standalone Gradle build, not part of the repository's build. It reads the group's index on Central, takes each
artifact's newest release, and resolves each **on its own**, files included, with no GitHub Packages and no
credential. It fails with the list of those that do not resolve and the first thing each one is missing.

## When it runs, and who reads it

`.github/workflows/public-resolution.yml` runs it **by hand only**. Publication to Maven Central is paused until a
general release, so a weekly run would be red every week for as long as nothing is published, and a check that is
always red is ignored. Start it before a release to Central, and again after a `-RELEASE`, two hours later: Central's
index lags. Today a run is red: `server-proto`, `meta-client`, `data-formatter` and `transfer-core` 0.11.9 are on
Central but do not resolve there, because `ttr-plan-proto` 0.10.3, which they need, is not.

**A red run is read by whoever started it and by whoever cuts the releases of this repository and of `ttr-core`.** It
means something already public is broken. A version on Central cannot be edited: publish what is missing, or a new
version.

Before a release, `scripts/check_central_deps.py` (in `publish.yml`) asks the same question of the POMs about to be
published. This build asks it of what is there.

## By hand

```bash
./gradlew -p scripts/verify-public-resolution verifyPublicResolution --refresh-dependencies
```

Your own Gradle home may hold copies taken from GitHub Packages. For a proof, run it with a fresh one (`-g` and an
empty folder) or in a clean container.

To try a repair before publishing it, `-PalsoFrom=<maven repository folder>` looks there for `org.tatrman` first.
Such a run says `NOT A PROOF`.
