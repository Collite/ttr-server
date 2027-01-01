# Resolver: slots, equivalence and homonymy

How the resolver's Binder decides between readings when one word names two things. It is the detail behind the
deterministic resolution step on the [understanding layer](understanding.md) page. The per-language data it reads
(prepositions, count heads) lives in
[`frame-roles.conf`](https://github.com/Collite/ttr-server/blob/master/services/resolver/src/main/resources/frame-roles.conf).
The settings are on the [resolver unit page](../reference/units/resolver.md#configuration).

## The problem

One word, two objects. A **channel is named after the thing that composes it**: the Stores channel is made of
stores. So on a modelled estate the bare word `prodejna` / `stores` is claimed twice:

```
'prodejna' [cs]  ->  er.entity.store        (the DIMENSION: six rows, countable, groupable)
                 ->  er.entity.store_sales  (the FACT the Stores-channel vocabulary is pinned to)
```

Neither owns the other, so the declared-containment collapse does not apply, and both are `V:` identities inside
the Binder's tie band. On that evidence alone the verdict is `Ambiguous`, which means a clarification. The rules
below add more evidence.

The collision is systematic: wherever a structural discriminator's member coincides with a dimension (channel,
warehouse-as-place vs warehouse-as-fulfilment, region-as-org vs region-as-geography) the bare word is claimed twice.

## Rule 1: the slot decides a cross-kind tie

The two candidates differ in `object_kind` (`entity` vs `entity_with_measures`), and the sentence says which kind
it wants.

`SlotHints.stamp` runs in the pipeline right after span proposal, where the parse is in scope (`GateSpans.gate`
receives candidates only), and stamps `DomainSpanCandidate.slot`. The Binder reads `candidate.slot`. A re-gate has
no parse, gets `SlotHint.NONE`, and both rules are no-ops there by construction.

| slot | signal | prefers |
|---|---|---|
| `COUNT_HEAD` | a count quantifier on or beside the head (`kolik`, `how many`, `number of`) | `entity` |
| `GROUP_BY` | a grouping preposition (`podle`, `by`) | `entity`, `attribute` |
| `GOVERNED_VALUE` | the span governs a value (`prodejna Nashville`) | `entity` |
| `FILTER` + measure-capable head | a filter preposition under a measure (`tržby z prodejen`) | `entity_with_measures`, `measure` |
| `FILTER` without | the same shape under a plain entity head (`vratky z prodejen`) | *(nothing; see rule 2)* |
| `COORD_WITH` | a `conj` sibling (`srovnej prodejny a web`) | the sibling's kinds |
| `SUBJECT`, `NONE` | none | *(nothing)* |

It is a **preference**, not an admissibility filter: dis-preferred kinds are dropped only when a preferred candidate
remains. It never empties the band, never promotes anything from below it, and never touches an `M:` row (a data
value is a different species). A tie between two objects of the **same** kind is genuine homonymy and still refuses.

## Rule 2: declared reachability decides whether two readings are the same rows

The slot says which kind. This rule asks whether the two readings select the same rows, and answers from
declarations.

The lexicon archive carries, per entity, the facts that relate **to** it and whether the relation is mandatory
(`targets[ref].reachedFrom`, schema `ttr-lexicon-compiled/v3`, derived from `def relation` + `cardinality.to`). With
**D** the dimension, **F** the fact the channel term is pinned to, and **H** the fact the clause is about
(`SlotHint.headRefs`):

| | condition | outcome |
|---|---|---|
| 1 | H is outside D's reach and is not F | neither reading is about this clause: say nothing |
| 2 | H **is** F and the reach is **mandatory** | the readings select the same rows: bind **D** (group-by and member filters stay possible) and record F as an equivalent reading |
| 3 | H is reachable from D but is a **different** fact | the channel term is pinned to the wrong fact: bind **D** |
| 4 | H **is** F but the reach is **nullable** | the join drops rows the restriction keeps: the readings **differ**, admit both and ask |

Case 4 dominates 2 and 3 for a pair: an estate declaring both a mandatory and a nullable relation between one pair
contradicts itself, and refuse-over-guess decides. With no `headRefs` (a bare word, a fragment, a re-gate) nothing
fires, so a one-word question keeps asking.

Case 3 is why the two rules work together: on its own the slot rule prefers the only measure-capable candidate, and
under a returns head that candidate is the wrong fact.

## What comes out

- **`Binding.equivalents`**: `[{ref, rule}]`, `rule = "reach-equal"`. The reading rule 2 suppressed, so an answer
  can say *"read as the Store dimension; on this model that is the same rows as the Stores channel"*. It is
  **disclosure**: a consumer may surface it and must not re-plan on it. The claim is **equal by declaration**: two
  readings can be declared equal and still differ on dirty data (an orphan foreign key no constraint enforces).
- **`Option.object_kind`** on a clarification option: the option's species, so a residual question can be worded
  *"the stores (a dimension), or the Stores channel (sales)?"*.

## Why a rule looks inert: the tie never formed

The two rules decide whenever the tie reaches them. "The rule did not fire" usually means "the tie never formed".
Common causes:

- **The anchor index is keyed on unlemmatised anchors, while the matcher is queried with the surface text.** Span
  proposal finds the anchor through the token's lemma, so the span is proposed and scoped, but `prodejen` (gen. pl.)
  does not `EXACT`-match the stored `prodejna`, so no candidate reaches the tie band. In English the plural anchor
  `stores` is indexed under `stores` while the token `stores` lemmatises to `store`.
- **A multi-word `TOKENS` alias captures a single token.** If `'tržba z prodejen'` is a `TOKENS` alias of the revenue
  measure, a bare `prodejen` matches it at `1.0` and binds the measure.
- **With no bare anchor for the clause head, `headRefs` is empty**, so the reachability rule has no H and the slot
  rule falls back to asking. This is common where measures such as `tržby` exist only inside phrases.

Check, in order: the archive has a row whose *stored term* equals the surface being asked; the anchor's key is
reachable from the token's lemma; the clause head bound something.

## Rule 3: the governor decides a member-vs-member tie

The rules above are about `V:` identities: which object a word names. A second homonymy is about data values:

```
'TN'  ->  er.entity.store.state              (a member: the store's state)
      ->  er.entity.customer_address.state   (a member: the customer's state)
      ->  er.entity.warehouse.state          (a member: the warehouse's state)
```

Three `M:` identities, each its own primary key. The slot rule never touches an `M:` row and the reachability rule is
about facts, so on their evidence this is a same-kind tie that refuses.

The sentence adds the **governor**: the noun the value hangs off.

| the sentence | what happens |
|---|---|
| `stores in TN` | the governor `er.entity.store` owns the attribute holding the member: **bind** |
| `customers in TN` | `customer` holds no `state`, but `customer_address` does and declares `Reach(customer)`: one declared hop, **bind** |
| `sales in TN` | a fact governor never selects among member owners: **ask**, each option naming its owner |
| `TN` | no governor: **ask** |

`keep = members.filter { E(m) == G || G ∈ reach(E(m)) || E(m) == owners[G] }`, where `E(m)` is the entity owning the
attribute whose vocabulary produced the member. One survivor binds; several ask; **none is a no-op** (a governor that
reaches no owner has said nothing). `mandatory` is not consulted: a nullable relation still names the owner the user
meant.

### How a value reaches the gate

- **A multi-owner anchor emits one candidate**, gated to the union of the value-bearing owners. `SpanProposal`
  proposes spans; it does not decide whose member a word is.
- **A governed value is also proposed openly** (`Origin.OPEN_VALUE`). `sales in TN` gates `TN` to a fact, which has no
  member vocabulary. Both questions ride one batch, and `GateSpans.resolveOpenSiblings` collapses the pair to
  whichever answered, governed first.

On an archive-backed estate the open sibling is the load-bearing path. lex-matcher keys member vocabulary on the
column's category and matches categories by exact key, while the resolver's registry gives an entity
`categories = [its own ref]`, so a value gated to an entity never meets that entity's members. The governed lookup
succeeds only where the anchor's own type carries the column categories.

**`Option.member_of`** names the owner on a member option, so the residual question reads *"the store's state, the
customer's, or the warehouse's?"*. It is blank for a vocabulary option, which names its object through `target_ref`.

## When the value is also a place or a person

The NER layer types some words **universal**: a place, a person, a date, an amount, a number
(`UniversalClassifier`). A universal span is grounded by a grounding service and kept out of every domain proposal
path. That is right for `Paris` in *"sales since we opened in Paris"*, and wrong for `TN` in *"stores in TN"*, where
the word is a member of the store's state column that the NER calls a place.

**A place or person name that the sentence scopes to a declared entity is looked up as that entity's member first;
the NER reading stands only when no member matches.**

- **The scope is the governor.** The span must be the governed argument of a value-bearing anchor (`stores in TN`,
  `prodejny v Nashvillu`). `SpanProposal` gives it the governed pair over the entity's extent, marked as a dual
  reading of that entity (`DomainSpanCandidate.dualReadingOf`). Only `LOCATION` and `PERSON` get one: dates and
  amounts belong to grounding, numbers to the literal path.
- **A measure governs a place for its fact.** In *"marketplace revenue for Memphis DC"* the place is the argument of a
  measure, which holds no values. The governor is the measure's declared owner, the fact (`catalog_sales`). A
  multi-word anchor (`marketplace revenue`, `tržby z tržiště`) governs a place too. Neither governs an ordinary value.
- **Only a member the governor reaches.** A hit counts only when its entity is the governor, the governor's entity,
  or an entity that declares a relation from it (`reachedFrom`). `stores in Dallas` does not bind the warehouse
  "Dallas DC"; `marketplace revenue for Dallas DC` does, because the warehouse declares a relation from
  `catalog_sales`.
- **A member decides.** Right after the broad-pass gate, `UniversalSeam.supersede` reads what each dual reading found.
  A member row (bound, or a tie among members, which rule 3 then asks by owner) removes the universal: never
  grounded, never assembled, never reported, and the span carries one `LITERAL` finding. A declared row alone does
  not count.
- **No member, no change.** A dual reading that found no member is withdrawn, and the place stands, grounded and with
  its G3 gap.
- **The name runs as far as the parse says.** The reading takes in the words the parse attaches to the name right
  after it: NameTag types only `Praha` in *"tržby pro Praha DC"*, and `DC` is its `nmod`, so the member looked up is
  `Praha DC`. The run stops at the first word that does not continue the name and never extends to the left.
- **Paired by the entity, not by position.** A dual reading removes only the universal whose offsets are the entity
  it read; a candidate that merely overlaps a universal never removes it.

**Not scoped: asked only of the vocabularies that hold such names.** A bare place (*"how many weeks did Brno DC have
no stock"*), an unanchored one, or a pre-modifier of the anchor (`Nashville stores`) has no governor. Asking every
vocabulary would let a lone city find anything sharing a word with it (`Paris` → the return reason "Parts missing").
Instead the data decides:

- **lex-matcher measures which vocabularies hold names.** After each refresh it runs NER over every member
  vocabulary's values and reports, per vocabulary, how many values carry an entity of each kind (`GetStatus` →
  `CategoryStatus.entity_profile`). See the [lex-matcher unit page](../reference/units/lex-matcher.md#entity-profile).
- **The resolver asks only those.** A universal `LOCATION` or `PERSON` that no governed dual reading reads gets one
  more dual reading, origin `NAMED_MEMBER`, scoped to the member vocabularies whose values are typed the same way
  (`NamedMembers`).
- **The whole name speaks; a declined or partial name only where the sentence reaches it.** A member counts when its
  value is the span, modulo case, diacritics and spacing; a TOKENS or TYPOS hit alone does not. Czech names decline,
  so the span's dictionary form is compared too:
  - the whole name through its lemmas (*Ostravě* → the store "Ostrava") counts when the question names no model
    object, or one it names reaches the member's entity;
  - part of a name (*Brně* inside "Brno DC") counts only when a model object the question names reaches the member's
    entity. A member the question's objects reach outranks one they do not.
- **The same seam decides.** A member that answered supersedes the place, and its whole extent is one value. Several
  vocabularies holding the exact name is a tie among members, and asks.

The resolver reads the profile from `GetStatus` at most once per `status-ttl-seconds`, and only for a question with
a place or a person in it. No profile means no `NAMED_MEMBER` reading.

**A coarse `MISC` is a name.** NameTag's own code rides in `normalized_value` as `cnec:<code>` and decides alone (`n*`
a number, `o*` an object). Without a code (Stanza, spaCy, the LLM-emulated NER) `MISC` means "named, but not a person,
place, date or organisation", so it is domain-eligible and goes to the vocabulary gate like an `ORG`, unless its text
is a number (a digit and no letter), which stays universal `MISC`.

Each supersession is logged once at INFO, with ids and counts only
(`seam: LOCATION [10,12) superseded by GOVERNED_VALUE (1 contenders) conversation_id=…`, or `… by NAMED_MEMBER …`),
and the span's text at DEBUG. No proto or lattice field records it.

## Operator words: a command verb, a count adjective

The archive declares no operator anchors, and the mention layer takes nouns only. So **the resolver asks the matcher
about the words in two operator slots, in the operator class only, before it proposes spans.**

- **Command:** a verb in the imperative (`Mood=Imp`): `Show`, `Compare`, `Ukaž`. A root verb that is not a command
  (*"Which stores show growth?"*) is not asked about.
- **Count:** an adjective beside a number that counts a noun after both: `nejlepších 10 prodejen`,
  `10 nejlepších prodejen`, `the 10 largest stores`. The adjective must hang from the number or the counted noun.

A word the matcher confirms becomes an anchor of that operator for this question: one mention bound to `op:…`. A count
beside a count word is that operator's argument (`10` → `op:top-n`, no gap). **A word the matcher does not confirm
leaves no trace**, so `dalších 10 prodejen` and `Buy a car` read unchanged.

The lookup is one `Lookup` per slot word (at most 4), issued concurrently, with `target_classes = [OPERATOR]`, under
the lookup rung's budget. Only operator rows are accepted. A matcher slower than the budget (250 ms by default) loses
every operator word and every lookup round; on an estate where lex-matcher lemmatizes each query through nlp, raise
`RESOLVER_LOOKUP_BUDGET_MS`.

The words come from the estate's compiled lexicon, and by default from the lexicon stdlib's skills in ttr-core
([`lexicon-stdlib/skills`](https://github.com/Collite/ttr-core/tree/master/packages/kotlin/ttr-lexicon-compile/src/main/resources/lexicon-stdlib/skills)).
A word missing there is not found here.

## A declared phrase as the user writes it, and the distributive `po`

**A declared word matches the token's lemma or its surface.** A phrase written as the user writes it (`po měsících`,
by month) is a declaration too, so it forms even when the parser lemmatises it to `po měsíc`. Lemma-form declarations
(`tržba z tržiště`) match exactly.

**Czech `po` is "per X" or "after X", and two signals decide which** (for a mention that is neither a grounding
trigger nor a member). `distributive-preps` in `frame-roles.conf` lists the preposition (`cs = ["po"]`); it stays in
`filter-preps` too.

- **A, the declaration:** the estate wrote the preposition into the phrase (`po měsících` → the month attribute) and
  no value hangs on the mention. A says GROUPING or nothing, needs no morphology, and holds without diacritics.
- **B, the grammar:** the governed noun's `Number` feature. Plural reads per-X (GROUPING), singular reads after-X
  (FILTER). B says nothing when the tagger gives no number.

| A | B | role |
|---|---|---|
| GROUPING | GROUPING or silent | GROUPING |
| silent | GROUPING / FILTER | B's |
| silent | silent | FILTER |
| GROUPING | FILTER | **both GROUPING and FILTER**: undecided |

No other rule produces both roles on one mention, so the pair is a signal: the resolver did not guess, and a consumer
should hand the sentence to a reader that can weigh it. A grounding trigger under `po` (*"po roce 2020"*) keeps FILTER.

**A word in front of a declared phrase is a mention of its own.** In *„Měsíční tržby z tržiště v roce 2025“* the
phrase is `tržby z tržiště`; „Měsíční“ is in no span.

- **Which words.** Those the mention retry may leave out of a phrase (`SpanProposal.detachable`): a head's
  determiners, its bare adjectives and their conjuncts. A word that restricts nothing (`silent-modifiers`,
  `count-heads`) is dropped. Every other one, hanging from a word a gated span covers and in no span itself, is an
  unbound mention (`MentionLayer.leftOutModifiers`).
- **What it may bind** (`MentionLayer.bindsModifier`): an operator (*Průměrné* → the average), or, for a calendar
  adjective, an attribute (which then reads as GROUPING), and only through a row that is the word's whole form. An
  adjective reading as any other attribute stays a G1 gap.
- A calendar adjective in an adjective's place (`amod`, or a conjunct of one) is read by surface and lemma
  (`grain-adjectives` holds Czech stems). It is never offered to the grounding triggers (*Čtvrtletní* is not a
  period), and a left-out mention is never the SUBJECT.

## A mention is also looked up by its dictionary form

The broad pass asks the matcher about the words the user wrote. A term authored `EXACT` is held to its exact form,
and an estate declares an object by its citation form (`produkt`, `portfolio`, `klient`). So the resolver also asks
about the dictionary form.

**What is asked.** For an anchor phrase, the span's tokens minus its determiners. When exactly one content word is
left and its lemma folds differently from what was written, that lemma is asked about in the mention's own
categories, as one more slot of the same `BatchMatch`. The rows are folded back onto the mention's slot. A phrase of
several content words asks nothing: an adjective agrees with its head's gender (*nulové zásoby* → *nulová zásoba*)
and a governed dependent keeps its case, so a token-wise lemma is not the citation form.

**What a dictionary-form row may do:**

| | |
|---|---|
| rows admitted | declared or learned, method `EXACT` or `TYPOS(n)`, with no normalisation profile |
| rows not admitted | member rows (the matcher lemmatises a member query itself); TOKENS rows; profile rows; a row the written form already reached |
| score | minus 0.1, wider than the 0.05 tie band: an equally good written row wins outright |
| class | at most `DECLARED_ALIAS` (`LEARNED_ALIAS` for a learned row), never `EXACT` |
| provenance | `norm = "lemma"` with no `algorithm`, and `producer.algorithm` ends in `+lemma` |

The lookup rung (`LookupRounds`) still asks with the written form; it runs only on gaps the broad pass left.

## A word is looked up among the value labels of its entity

A model names the stored values of an attribute with labels (`valueLabels`: the complaint type `Kvalita`), and a
question names them in the case it needs: *stížností na kvalitu*, *ztracených zákazníků*. A label is an everyday word, so
it is asked only under the entity that the question names with it (`ValueLabels`).

**Which words.** One that nothing else has read after the gate, and that hangs from a bound word: as its value
(*stížností na kvalitu*) or as an adjective in front of it (*ztracených zákazníků*).

**Which labels.** Those of what the bound word names:

| the word is bound to | the labels asked |
|---|---|
| an entity | those of all its attributes |
| an attribute | its own |
| a measure | those of the entity it is counted over |
| an operator | none |

**What is asked**, the first that is found counts:

1. the whole phrase as written, with and without its preposition: *čerpací stanice*, *po splatnosti*;
2. the word as written, and its base form. The base form keeps the negation, so *neúspěšných* asks for `neúspěšný` and
   never for `úspěšný`. A comparative or a superlative has none. The rows of a base form follow the table above.

**What wins over a label.** A name of something else, in either form. But a whole label of several words wins over a shorter
name inside it: *zákazníků vlastních prodejen* is the customer's label `Vlastní prodejny`, and *prodejen* is not bound a second
time. One text on two attributes of the entity is a
tie, and the options say which attribute each is of (`entity_type_ref`).

**Where no value label is bound**, by this lookup or by a lookup round, in its written form neither (`LabelRefusal`). A
label restricts to what it names, and here the question asks for something else:

| | for example |
|---|---|
| under a negated verb (`NegatedVerb`) | *nebylo doručeno*, *není otevřených*, *stížností na doručení nemáme* |
| in an exclusion, with all that hangs below it | *bez kvality*, *kromě portálu*, *s výjimkou hypermarketů*, *ne na kvalitu*, *jiné než na cenu*, *bez aktivních zákazníků* |
| as what to group by | *podle telefonu* |
| as an everyday word before a noun | *jiné stížnosti*, label `Jiné` |

The word stays unbound. Names of entities, attributes and measures are bound as ever. The words are lists per language in
`frame-roles.conf`: `excluding-words`, `than-words`, `other-words` and `grouping-preps`.

- Only the verb that the word belongs to counts: *Nevím, kolik máme stížností na doručení* binds *doručení*.
- Where the parse is unsure the word is left unbound: *nemá fakturu po splatnosti* leaves *po splatnosti* open too.
- The re-gate (`resolve.gate`) reads the same rules for a word that is handed back without a target, and answers
  `NOT_A_LABEL_HERE`. A caller that proposes the label itself has read the whole sentence, and it is bound. The opposite of the word,
  or another degree of it (*aktivnějších* with `Aktivní`), is refused in both cases. In the second case only the word and the label's
  text are compared, so a degree with another stem (*malých* with `Menší`) is not seen.

**The label's own base form.** The resolver sends the words of a phrase with what the parse says of each
(`SpanQuery.word_forms`), and lex-matcher compares them with the label, word by word and in order: *čerpacích stanic* meets
`Čerpací stanice`, *otevřených faktur* meets `Otevřená`. Two words are equal when lemma, negation and degree are:
*nedoručených* meets `Nedoručená` and never `Doručená`. Only declared labels with the method `EXACT` or `TYPOS` and without a matching
profile take part.

Where the comparison is not sure, the label is met only as it is written. A word with a digit (*7,5*) or with a sign that says
something (*A+*, *<*, *%*) is compared as written. A word of several parts (*zaplaceno/doručeno*) has a base form only when none of
the parts is negated or compared. Brackets, quotes and the marks of a sentence do not count.

It needs an engine that tags its words, MorphoDiTa for Czech: lex-matcher asks nlp for it when it loads the labels
(`BatchLemmatize` with `include_features`). Without it, labels are met as they are written and by the word's base form alone.
When nlp does not tell them at that moment, lex-matcher asks it with a few words at every refresh, and loads the labels again
once it answers.

**Not found yet:** a label whose adjective has an adverb in front (*částečně zaplacených faktur*), a label of several words with
more words hanging from it (*zákazníků vlastních prodejen v Praze*), and one that stands alone, without its entity, in another
case (*Kolik distribučních center máme?*).

## When an input is absent

Every input these rules read is defaulted and absent-tolerant, so an estate that declared nothing gets the plain
behaviour:

| input absent | effect |
|---|---|
| pre-v3 archive (no `reachedFrom`) | reachability rule inert; the slot rule still works |
| no `object_kind` (no mention facet declared) | both object rules inert |
| no `count-heads` in an override `frame-roles.conf` | `COUNT_HEAD` never fires |
| no `distributive-preps` in an override config | `po` is FILTER |
| a re-gate (no parse) | `SlotHint.NONE`: both object rules inert |
| `Registry` override without `reached_from` | reachability rule inert |
| no `owner_ref` on the member's attribute | rule 3 inert: `E(m)` cannot be resolved, so the tie asks |
| a value with no governor, or a fact governor | rule 3 inert: it asks, by owner |
| lookup rung off (`RESOLVER_LOOKUP_BUDGET_MS=0`), or no `Lookup` on the matcher | operator words are not asked about; with the rung off, value labels neither |
| no NER entity on a governed argument | seam inert: no dual reading |
| no `excluding-words`, `than-words` or `other-words` in an override `frame-roles.conf` | the shipped lists are read |
| no value labels in the archive, or a `Registry` override | no word is looked up among labels |
| no entity profile on `GetStatus` (`fuzzy.entity-profile.enabled=false`, nlp off) | no `NAMED_MEMBER` reading |
| `resolver.named-members.enabled=false` | the same, whatever lex-matcher reports |

`reachedFrom` is a defaulted field inside `targets`, so a v2 archive decodes in a v3 reader and a v3 archive is read
by an older reader as a v2 one.
