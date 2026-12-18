# DocWH wire contracts

The Store and Pipeline schemas carry Server's common `ResponseMessage`
(`org.tatrman.common.v1`, from `:shared:proto`) at field 99 of every response.
This module is separate from `server-proto` so clients can keep their existing
classpath until they migrate. Do not combine the new JAR with another JAR
that defines the same messages.

Run `./gradlew :shared:proto-docwh:check :shared:proto-docwh:jar` from the
repository root. The test compares the generated descriptor set with the
public surface in `src/test/resources/docwh-public-surface.txt`: every field
number, name and type, every enum value and every RPC. A difference requires a
schema review. The module is published as `org.tatrman:proto-docwh` with the server libraries.
