# dx-fixtures

The document extraction fixtures, released as one artefact: the work-item, completion and Store wire samples, the
structural type registry and schemas and the `hartland-mini` pack.
Their one source is `shared/proto/fixtures/dx`; this module ships that tree as resources under `dx-fixtures/`, unchanged,
with `dx-fixtures/INDEX.sha256` listing every file and its sha256.

A repository that tests against these fixtures depends on `org.tatrman:dx-fixtures` and unpacks it, instead of keeping a
copy. Change a fixture here, in the source; a release carries it to the other repositories.

In this repository the tests read the source in place: the Kotlin modules through system properties set by their builds,
`worker-docproc` through `tests/conftest.py`. The worker's packaged `_data/schemas` and `_data/types` are held equal to
the source by `tests/test_pack_mirror.py`.

Run `./gradlew :shared:libs:kotlin:dx-fixtures:test :shared:libs:kotlin:dx-fixtures:ktlintCheck`.
The module is published as `org.tatrman:dx-fixtures` with the server libraries.
