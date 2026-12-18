# dx-protocol

Kotlin work-item and completion JSON, the structural type registry, and the parser
for DocWH pack YAML. The pack YAML tests preserve the manifest cases for scalar
types and invalid input. Production packages, types and encodings retain their
original identities.

Kotlin serialization handles the wire messages. Kaml reads the engine registry.
Classic SnakeYAML 2.4 preserves the authored pack's PyYAML-compatible scalar types
and duplicate-key and unsafe-value refusals. Server's YAML Engine stays in its
existing consumers.

`shared/proto/fixtures/dx` contains four synthetic JSON samples and the registry
and schema resources used by these modules. Compare the samples with
`workers/worker-docproc/tests/fixtures/contracts` and the registry and schemas
with `workers/worker-docproc/src/docproc/_data`. This module packages only
`dx/types` and `dx/schemas` as production resources.

Run `./gradlew :shared:libs:kotlin:dx-protocol:test :shared:libs:kotlin:dx-protocol:ktlintCheck`.
The module is published as `org.tatrman:dx-protocol` with the server libraries.
