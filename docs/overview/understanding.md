# Understanding layer

The understanding layer turns a user's words into model terms before anything reaches the query path. An agent
(the LLM) handles intent; everything from the words to the bindings is deterministic, carries provenance, and refuses
rather than guesses. The layer has five parts: NLP analysis, vocabulary matching, deterministic resolution, grounding
of time, places and money, and the morphology lexicon that feeds Czech lemmas into all of them. golem-py shows how an
agent drives the layer. See [architecture](architecture.md) for where the layer sits among the other units.

```mermaid
flowchart LR
    agent["agent (e.g. golem-py)"]
    subgraph doors["MCP doors"]
        nmcp["nlp-mcp"]
        lmcp["lex-matcher-mcp"]
        gmcp["grounding-mcp"]
    end
    subgraph core["deterministic core"]
        resolver["resolver<br/>zero LLM"]
        nlp["nlp front"]
        lex["lex-matcher"]
        chrono["chrono"]
        geo["geo"]
        money["money"]
    end
    backends["engine backends<br/>Stanza · spaCy · MorphoDiTa · NameTag 3"]
    meta["metadata"]
    archive[("lexicon archive")]
    snapshot[("morph/v* snapshot<br/>+ world overlay")]
    studio["morph-studio"]

    agent -->|resolve.bind:v1 / Resolve, Gate| resolver
    agent --> nmcp & lmcp & gmcp
    nmcp --> nlp
    lmcp --> lex
    gmcp --> chrono & geo & money
    resolver -->|Analyze| nlp
    resolver -->|BatchMatch, Lookup| lex
    resolver -->|GetStatus, Scan, Ground| chrono
    nlp --> backends
    lex -->|BatchLemmatize, NER| nlp
    lex -->|member vocabularies| meta
    chrono & geo & money -->|date, place, amount columns| meta
    archive --> resolver & lex
    snapshot --> nlp
    nlp -->|misses| studio
    studio -->|overlay, ReloadPacks| nlp
```

## nlp

The [nlp](../reference/units/nlp.md) front analyses text: tokens, lemmas, part of speech, dependency parse, named
entities and language. Its gRPC contract is the interface; HTTP is a dev and health mirror.

- **The front is engine-free.** Every model-bearing engine runs as an HTTP backend in its own image (Stanza, spaCy,
  MorphoDiTa, NameTag 3); only language detection runs in-process. Each backend is launched with an explicit model id
  and every response says which engine, model and version answered. Models change by image, never silently.
- **Lanes decide which engines exist.** The `default` lane uses permissively licensed engines only; the `option` lane
  adds the UFAL stack, whose model licence is a per-deployment decision. An op the active lane cannot route is
  skipped with an explicit diagnostic, and every other op still runs: honest degrade, never a silent one.
- **Pipelines** run engine ops, then gazetteer lists, then installed stages, and answer with an annotated document.
  Lists and stage sources are each world's content, mounted per deployment; one bad file and nothing loads, and a
  refused reload leaves the previous snapshot serving.
- **The wheel/engine fence.** The open [ttr-nlp](../reference/units/ttr-nlp.md) wheel holds the annotation model,
  gazetteers, the morphology runtime, stage discovery and the clients; it is model-free, which is what lets the
  engine-free front run it in-process. Stages plug in through an entry-point group. The rule engine stage (`rules`) is
  a commercial module, `nlp-rules`, and is not part of this repository; without it a pipeline naming that stage fails
  validation and the rest of the front works unchanged.

[nlp-mcp](../reference/units/nlp-mcp.md) exposes `Analyze` as one MCP tool.

## lex-matcher

[lex-matcher](../reference/units/lex-matcher.md) matches a term against the estate's vocabulary and returns scored
candidates. It serves two layers from one service:

- the **declared layer**: the estate's compiled lexicon archives (the words the model declares for its entities,
  attributes, measures and operators);
- the **member layer**: the distinct values of the estate's member vocabularies, read from the warehouse through read
  plans that metadata renders. The matcher composes no SQL of its own.

Matching is Czech-aware: lemmas come from nlp, diacritics fold, and the TATRMAN scorer handles typos, prefixes and
partial names. Scores are calibrated so that ≥ 1.0 means "ordered exact". After each refresh lex-matcher also measures
which member vocabularies hold names of places and people (entity profiles), which the resolver uses to scope bare
names. Everything degrades: nlp down means folded-surface matching, not an outage.

[lex-matcher-mcp](../reference/units/lex-matcher-mcp.md) exposes `Match` as one MCP tool.

## resolver

The [resolver](../reference/units/resolver.md) is the determinism line. It turns the parse and the vocabulary into a
resolution lattice: bindings with provenance, gaps it could not close, and clarifications with options. It contains
no LLM; a build guard fails if any LLM client reaches its classpath.

- **Refusal over guess.** An ambiguous or below-threshold span returns a clarification, never a guessed binding.
  Evidence classes decide what may bind unattended: a weak hit never binds and is never offered.
- **Proposer, not binder.** An agent may propose hypotheses, but they come back through the resolver's `Gate` and only
  what survives the same evidence gate becomes a binding.
- **Readings are decided from declarations.** When one word names two objects, the sentence's slot, the model's
  declared reachability and the governing noun decide, as described in
  [resolver slots and equivalence](resolver-slots-and-equivalence.md).
- **Stateless resume.** A clarification carries a signed resume token bound to the caller; the agent cannot fabricate
  "the user chose X".

## Grounding

A grounding service turns a typed span into something a query can use: an interval, a place or an amount, plus a
filter-and-join recipe over the columns metadata says carry dates, locations or amounts. Three services share one
contract, `grounding.v1`:

| Service | Grounds | Example |
|---|---|---|
| [chrono](../reference/units/chrono.md) | time (`DATE_TIME`) | `2025`, `Q2`, `minulý měsíc` |
| [geo](../reference/units/geo.md) | location (`LOCATION`) | `within 20 km of Dallas DC` |
| [money](../reference/units/money.md) | money (`MONEY`) | `over 5 000 EUR` |

Each has `Ground` and `GetStatus`. Recognition is rule-based in Czech and English; an LLM fallback exists for spans the
rules cannot read, is off by default, and every result says whether rules or the fallback produced it. An ambiguous
span asks; a span with no anchor column is ungroundable, never invented.

**`Scan` is an optional capability.** `Scan` finds the time phrases in a whole question, so no rule about which words
are a time phrase lives outside the time service. A grounder that implements it declares
`capabilities["scan"] = "true"` in `GetStatus`; callers (the resolver, grounding-mcp's `scan_time`) read that first and
call `Scan` only then. The chrono in this repository does not declare it: the resolver then grounds only the spans NER
typed. geo and money never scan.

[grounding-mcp](../reference/units/grounding-mcp.md) exposes the three services as MCP tools.

## Morphology

Czech inflects heavily, so the layer carries its own curated lexicon instead of relying on a statistical lemmatizer
alone.

- **[ttr-morph](../reference/units/ttr-morph.md)** is the editorial side: a paradigm engine whose language lives in
  data tables, importers that accept a scraped table only when a pattern reproduces it, and a compiler that writes the
  `morph/v*` snapshot with share-alike sources in separable member files.
- **`ttrnlp.morph`** in the wheel is the runtime side: lookups over the compiled snapshot, in-process in the nlp front.
  A pipeline marked `morph: true` takes tokens and lemmas from the lexicon instead of an engine.
- **[morph-studio](../reference/units/morph-studio.md)** closes the loop for one world: the front posts the words it
  missed, the studio's cascade proposes an analysis (a deterministic guesser, optionally an LLM asked only to pick a
  pattern), a reviewer verifies, and the studio writes the world's overlay and asks the front to reload. Only verified
  entries are exported; an auto-validated proper noun may go live provisionally, marked as such.

## golem-py, the showcase agent

[golem-py](../reference/units/golem-py.md) is a small reference agent that shows the intended division of labour. It
calls the resolver, reads the gaps the deterministic core left, and decides: climb an escalation ladder, ask one
question, answer, or refuse with the lattice attached. The shipped ladder has zero rungs enabled, so out of the box it
proposes nothing and either answers from the resolver's bindings, asks once, or refuses. With an LLM lane configured,
one LLM call writes the final `SELECT` over the bound entities, the code checks it, and the query service runs it
under the caller's row rules. It never binds anything itself.
