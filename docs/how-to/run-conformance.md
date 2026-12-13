# Run the conformance suite

The service-level conformance suite proves the deterministic behaviour of the understanding layer has not regressed:
the resolver, the vocabulary matcher, grounding and the showcase agent's conversations. It is hermetic (no deployed
service, no LLM) and gating: the CI job `conformance` runs it on every pull request.

## Run it

1. Make sure the Kotlin build works ([build and test](build-and-test.md)) and `uv` is installed.
2. Run:

   ```bash
   just conformance-service-level
   ```

   The recipe runs, in order:

   - `just conformance-verify-hashes`: every pinned corpus file matches `conformance/corpus-hashes.sha256`;
   - the resolver's conformance specs (`./gradlew :services:resolver:test --tests '<Spec>'`, one spec per call): the
     span-gating parity corpus, the `calls:` seeds, refusal over guess, the gate pair, the lattice goldens, the named
     regressions and the concept-layer specs;
   - the lex-matcher's corpora: match quality, the declared lexicon layer, the concept layer and the learned overlay;
   - `just eval-grounding-test`: the grounding corpora are valid and the report logic is right;
   - `just test-py services/golem-py`: the recorded conversations in `conformance/conversations/` driven through the
     showcase agent.

## Check it worked

The recipe ends without a failed task. A failing Gradle spec names its corpus case; the report is under
`services/<unit>/build/reports/tests/test/`.

## Change a corpus

A corpus file is pinned by its content hash, so any edit, even whitespace, fails the gate until you mean it:

1. Edit the corpus or fixture.
2. Update its line in `conformance/corpus-hashes.sha256` (`shasum -a 256 <file>`), in the same commit.
3. Run `just conformance-service-level`.

The corpora, their schemas and their provenance are described in
[conformance/README.md](https://github.com/Collite/ttr-server/blob/master/conformance/README.md) and
[conformance/conversations/SCHEMA.md](https://github.com/Collite/ttr-server/blob/master/conformance/conversations/SCHEMA.md).

## Live evaluations

The live, non-gating evaluations (the grounding eval against a running stack, the NLP emulation quality, the
morphology eval) are in [run the evals](run-the-evals.md).
