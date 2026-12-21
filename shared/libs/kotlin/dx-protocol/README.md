# dx-protocol

Kotlin work-item and completion JSON, the structural type registry, and the parser
for DocWH pack YAML. The pack YAML tests preserve the manifest cases for scalar
types and invalid input. Production packages, types and encodings retain their
original identities.

Kotlin serialization handles the wire messages. Kaml reads the engine registry.
Classic SnakeYAML 2.5 preserves the authored pack's PyYAML-compatible scalar types
and duplicate-key and unsafe-value refusals; the version is held, and `PackYamlSpec` says by what. Server's YAML Engine stays in its
existing consumers.

`shared/proto/fixtures/dx` is the one source of the DX fixtures: the wire samples, the
registry and schema resources, the `hartland-mini` pack. `dx-fixtures` releases it whole;
the worker's packaged `workers/worker-docproc/src/docproc/_data` is held equal to its
registry and schemas. This module packages only `dx/types` and `dx/schemas` as
production resources.

Run `./gradlew :shared:libs:kotlin:dx-protocol:test :shared:libs:kotlin:dx-protocol:ktlintCheck`.
The module is published as `org.tatrman:dx-protocol` with the server libraries.
