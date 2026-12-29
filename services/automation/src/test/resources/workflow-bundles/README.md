# Workflow bundles

Bundles of `schemaVersion: 5`, `kind: workflow`, written by hand to the binding the compiler and this service share.
`automation/` is laid out as a commit has it: `release_order` is a chain of calls, `route_order` has an `if`,
`release_all` a loop whose rounds run `release_order`, and `settle_order` ends by running `format_answer`.
`next/format_answer.bundle` is a later version of `format_answer`: another text, so another process key.
The digits of a key are those of its file; `WorkflowBundles.keyOf` computes them for a file that was changed.
`operations.ttrm` has the operations they call. The fingerprints of these in `uses`, and `fingerprints.values`, are the ones
the compiler library computes from it; the other fingerprints stand for nothing. A change there needs the new ones in the manifests.
