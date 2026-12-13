# Change a wire contract

The gRPC contracts are the `*.v1` protos under `shared/proto/src/main/proto/org/tatrman/`. They are published as
`org.tatrman:server-proto` and consumed by other repositories, so a change must be additive: new messages, new fields
with new numbers, new enum values, new RPCs. (The LLM gateway's `shared/proto-llm` is a separate module and is not
covered by the baseline below.)

`shared/proto/compat/wire-baseline.desc` records every message, field number, type and enum value that has shipped.
`ProtoCompatSpec` diffs the current protos against it on every `./gradlew build` and fails on anything that is not
purely additive: a removed field, a re-used field number, a renamed field (proto3 JSON is name-keyed), a moved enum
value.

## Make an additive change

1. Edit the `.proto` file. Give a new field the next free number; never reuse a number or a name.
2. Build: `./gradlew :shared:proto:check`. It passes for an additive change.
3. Accept the change into the baseline, in the same commit as the proto change:

   ```bash
   just proto-baseline        # ./gradlew :shared:proto:refreshProtoBaseline
   git status shared/proto/compat/
   ```

4. Commit the proto, the regenerated baseline and the code that uses the new field together.

## A breaking change

A breaking change to a `*.v1` contract is a core change: open a design discussion first (see
[CONTRIBUTING.md](https://github.com/Collite/ttr-server/blob/master/CONTRIBUTING.md)). The usual path is a new
field or a new RPC beside the old one, and the old one retired later.

## Check it worked

`./gradlew build` is green, and `git status` shows the baseline changed only when you meant to accept a change.
Consumers get the new contract with the next `server-libs` release ([release](release.md#release-the-library-set)).
