// SPDX-License-Identifier: Apache-2.0
package org.tatrman.resolver.pipeline

import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import org.slf4j.LoggerFactory
import org.tatrman.diagnostics.RgDiagnostics
import org.tatrman.grounding.v1.GroundingContext
import org.tatrman.nlp.v1.AnalyzeRequest
import org.tatrman.nlp.v1.AnalyzeResponse
import org.tatrman.nlp.v1.NlpOp
import org.tatrman.nlp.v1.StatusResponse
import org.tatrman.resolver.client.FuzzyClient
import org.tatrman.resolver.client.GroundingClient
import org.tatrman.resolver.client.NlpClient
import org.tatrman.resolver.client.ScanCapability
import org.tatrman.resolver.model.Reach
import org.tatrman.resolver.model.ResolverEntityType
import org.tatrman.resolver.model.kindsByRef
import org.tatrman.resolver.model.ownersByRef
import org.tatrman.resolver.model.ResolverRegistry
import org.tatrman.resolver.model.ResolverThresholds
import org.tatrman.resolver.registry.SnapshotRegistry
import org.tatrman.resolver.token.KernelQuestion
import org.tatrman.resolver.token.ResumeOption
import org.tatrman.resolver.token.ResumePayload
import org.tatrman.resolver.token.ResumeTokenCodec
import org.tatrman.resolver.token.ResumeTokenException
import org.tatrman.resolver.v1.AwaitingClarification
import org.tatrman.resolver.v1.BindingProvenance
import org.tatrman.resolver.v1.Candidate
import org.tatrman.resolver.v1.Capabilities
import org.tatrman.resolver.v1.ConceptReading
import org.tatrman.resolver.v1.Domain
import org.tatrman.resolver.v1.GateRequest
import org.tatrman.resolver.v1.GateResponse
import org.tatrman.resolver.v1.EntityBinding
import org.tatrman.resolver.v1.Grounding
import org.tatrman.resolver.v1.Option
import org.tatrman.resolver.v1.Registry
import org.tatrman.resolver.v1.ResolveRequest
import org.tatrman.resolver.v1.ResolveResponse
import org.tatrman.resolver.v1.Resolution
import org.tatrman.resolver.v1.ResolutionState
import org.tatrman.resolver.v1.RungLogEntry
import org.tatrman.resolver.v1.Span
import org.tatrman.resolver.v1.Universal
import org.tatrman.resolver.v1.UniversalEntityType
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * The deterministic resolver pipeline (RG-P5): parse → extractUniversal →
 * proposeDomainSpans (anchored, Q-20) → gateSpans (one BatchMatch) → assemble a
 * `Resolution | AwaitingClarification`. ZERO LLM in this module — `NoLlmDependencyTest` guards
 * the classpath.
 *
 * ⚑ **Upstreams are THREE since R1 (ruled 2026-08-28), not two.** This sentence used to read
 * "the only upstreams are nlp and lex-matcher"; the grounding kernel ([GroundingRung]) is the
 * third, and it is OFF by default. The distinction the old wording was really making still
 * holds — none of the three is an LLM client of this module — but a kernel may itself be
 * configured with an LLM fallback, so "no LLM anywhere behind this call" is a deployment
 * property (hartland: `CHRONO_LLM_FALLBACK_ENABLED=false`), not something a classpath test can
 * promise. Stated rather than quietly outgrown.
 *
 * S2 additions: the registry is snapshot-fed ([registry], RS-24) with the caller's
 * per-request `Registry` override winning; a clarification is offered under a
 * signed HMAC resume token and a resume with a matching pin binds at confidence
 * 1.0 with **no re-fuzzy** (RS-26); the capability matrix drives degrade — an
 * unsupported language falls to the fold+fuzzy floor with every binding
 * `degraded=true` + RG-RES-001, and the `capabilities` echo reports what actually
 * backed the resolve (F-T3 honesty, RS-25).
 */
class ResolverPipeline(
    private val nlp: NlpClient,
    private val fuzzy: FuzzyClient,
    private val registry: SnapshotRegistry,
    private val siblings: SiblingCatalog,
    private val tokenCodec: ResumeTokenCodec,
    // The per-language preposition tables the frame-role rules dispatch on (RV-P2.1.T5).
    // Defaulted to the shipped ones so a caller that has no opinion gets working roles;
    // the service passes the estate's, which may replace them (see FrameRolePreps).
    private val preps: FrameRolePreps = FrameRolePreps.shipped(),
    // RV-P2.3 — the `lookup` rung. Injected so a caller can hand it a clock (the budget is
    // wall-clock, and a test that races a real one is a test that flakes) or switch the rung off
    // entirely, which is what an estate with no lexicon to narrow against effectively has.
    private val lookupRounds: LookupRounds = LookupRounds(fuzzy),
    // ✅ R1 — the grounding kernel, and the estate to ask it about. Null client = rung off, which
    // is the default everywhere: it adds an upstream to a hot path, so it is opted into.
    private val grounding: GroundingClient? = null,
    private val defaultPackage: String = "",
    // UD-P3 — which member vocabularies hold place or person names (lex-matcher's entity profiles).
    // Null = the reading is off, and a bare place stays a place exactly as before UD-P3.
    private val namedCategories: NamedCategorySource? = null,
    // OL-C2 — whether the grounder implements `Scan`, read from its `GetStatus` and kept for a TTL. Without the
    // `scan` key `Scan` is not called at all: no `scan_failed`, nothing logged per turn. `Ground` is not gated.
    private val scanCapability: ScanCapability? =
        grounding?.let { kernel -> ScanCapability(DEFAULT_STATUS_TTL) { kernel.getStatus() } },
) {
    private val log = LoggerFactory.getLogger(javaClass)

    private val analyzeOps =
        listOf(NlpOp.TOKENIZE, NlpOp.LEMMATIZE, NlpOp.POS_TAG, NlpOp.DEP_PARSE, NlpOp.NER, NlpOp.DETECT_LANGUAGE)

    /**
     * RV-P2.4 — `resolve.gate:v1`. The re-gate sibling: hypotheses in, gated bindings out.
     *
     * Deliberately NOT a branch of [resolve]: `resolve.bind` stays single-purpose (text → lattice)
     * per Q-13's ruling, and the two share no state because there is none to share — the caller
     * carries the lattice. The estate's declared vocabulary comes from the snapshot registry.
     *
     * ⚑ A per-request `Registry` override is expressible on `Resolve` and NOT on `Gate`: contracts
     * §1 gives `GateRequest` two fields and this list does not own that shape. A caller resolving
     * against an overridden registry and then re-gating gets the estate's snapshot for the second
     * call, which is the conservative direction but worth a ruling if overrides go into real use.
     */
    suspend fun gate(request: GateRequest): GateResponse {
        val current = registry.current()
        return ReGate.run(
            request = request,
            fuzzy = fuzzy,
            entityTypes = current.entityTypes,
            thresholds = current.thresholds,
            snapshotHash = current.snapshotHash,
            maxCandidates = lookupRounds.config.maxCandidates,
            // `hypotheses` is unbounded on the wire, so the fan-out is bounded here — by the same
            // per-round cap the lookup rung gives itself, for the same reason this call already
            // borrows its `maxCandidates`.
            maxConcurrentLookups = lookupRounds.config.maxQueriesPerRound,
            preps = preps,
        )
    }

    suspend fun resolve(request: ResolveRequest): ResolveResponse =
        when {
            request.hasResume() -> resumeResolve(request)
            request.hasFresh() -> freshResolve(request)
            else -> {
                log.info("empty resolve request conversation_id={}", request.conversationId)
                ResolveResponse
                    .newBuilder()
                    .setResolution(Resolution.getDefaultInstance())
                    .setTraceId(request.conversationId)
                    .setCapabilities(Capabilities.getDefaultInstance())
                    .build()
            }
        }

    // --- fresh path ---------------------------------------------------------

    private suspend fun freshResolve(request: ResolveRequest): ResolveResponse {
        val fresh = request.fresh
        val locale = fresh.locale
        val analyzed = nlp.analyze(analyzeRequest(fresh.text, locale))
        val status = runCatching { nlp.getStatus() }.getOrNull()
        val assessment = assess(analyzed, status)
        val literals = Literals.of(fresh.text, analyzed)
        // Scan runs once, before any reader of the parse. Without NER, universals remain off;
        // taking their words out of the mention path would leave neither a value nor a gap.
        val scan =
            if (assessment.csNer && grounding != null && scanCapability?.available() == true) {
                TimeScan.augment(
                    grounding,
                    analyzed,
                    fresh.text,
                    literals,
                    GroundingContext
                        .newBuilder()
                        .setReferenceDatetime(request.context.referenceDatetime)
                        .setLocale(locale)
                        .addAllPriorQuestions(request.context.priorQuestionsList)
                        .build(),
                    request.context.`package`.ifBlank { defaultPackage },
                )
            } else {
                TimeScan.Outcome(analyzed)
            }
        val parse = scan.parse

        val declared =
            if (request.hasRegistry()) {
                fromProto(
                    request.registry,
                    registry.current().thresholds,
                )
            } else {
                registry.current()
            }

        // ttr-server#58 — the operator words no nominal path reaches (an imperative verb, an adjective
        // beside a count), asked about in the operator class BEFORE proposal, because a confirmed one
        // is an anchor and a count beside it is its argument: both are proposal's decisions. The
        // operators found join the registry for this request only, so everything downstream reads an
        // `operator` kind for them; proposal itself keeps the declared list, so no other path starts
        // offering spans to operator categories.
        //
        // …and, on the same round trip, a member's label typed out unquoted that the parse reads as a
        // clause („s důvodem Nedorazilo včas“): asked of the member vocabularies, verbatim, because no
        // proposal path reaches a verb (`MemberPhrases`). Both are lookups before proposal, so they
        // run side by side; either one finding nothing leaves the question as it was.
        // The words in an operator slot, found once: asked about below, and kept out of the mention
        // layer's left-out words (`MentionLayer.Context`).
        val slotWords = OperatorWords.slots(parse, literals)
        val (operatorWords, memberPhrases) =
            coroutineScope {
                val operators =
                    async {
                        OperatorWords.find(fuzzy, parse, literals, declared.thresholds, lookupRounds.config, slotWords)
                    }
                val members =
                    async {
                        MemberPhrases.find(
                            fuzzy,
                            parse,
                            fresh.text,
                            literals,
                            declared.entityTypes,
                            declared.thresholds,
                            lookupRounds.config,
                        )
                    }
                operators.await() to members.await()
            }
        val resolverRegistry =
            if (operatorWords.isEmpty()) {
                declared
            } else {
                declared.copy(
                    entityTypes = declared.entityTypes + OperatorWords.entityTypes(operatorWords, declared.entityTypes),
                )
            }
        // LP §2.4 — a literal is never NER-typed and never grounded. The universal layer is where
        // that has to be said: `"12.5.2024"` in quotes is a string the user wants matched, and a
        // chrono value is precisely what it must NOT become — a date range filter is a different
        // question from a name containing those characters. Dropping the universals here also
        // keeps them out of `GroundingRung`, which grounds what this list holds.
        // The question goes along so a date NER typed in parts („říjnu“ + „2025“) is grounded as the one
        // date the user wrote (`UniversalExtraction.joinCalendarParts`).
        val universals =
            if (assessment.csNer) {
                UniversalExtraction
                    .extractUniversal(
                        parse,
                        fresh.text,
                    ).filterNot { literals.overlaps(it.start, it.end) }
            } else {
                emptyList()
            }
        // MH — the slot is stamped HERE, right after proposal, because this is where the parse is
        // in scope: `GateSpans.gate` receives candidates only (architecture A3). Same list, same
        // order; only `DomainSpanCandidate.slot` is filled.
        val proposed = SpanProposal.proposeDomainSpans(parse, declared.entityTypes, literals, operatorWords)
        val withPhrases = proposed + MemberPhrases.candidates(memberPhrases, proposed, parse)
        // UD-P3 — a place or a person name nothing governs, offered to the member vocabularies whose
        // values the NER finds such names in. LAST, so every slot before it is where it always was,
        // and only where a universal could have a member reading at all: a question with no place in
        // it asks lex-matcher nothing new (I-2).
        val named =
            if (universals.any { it.entityType in UniversalClassifier.DUAL_READING_TYPES }) {
                namedCategories?.current() ?: NamedCategories.NONE
            } else {
                NamedCategories.NONE
            }
        val namedMembers = NamedMembers.candidates(parse, withPhrases, named, declared.entityTypes, literals)
        val candidates =
            SlotHints.stamp(
                parse,
                withPhrases + namedMembers,
                resolverRegistry.entityTypes.kindsByRef(),
                resolverRegistry.entityTypes.ownersByRef(),
                assessment.language,
                preps,
            )
        // The mention layer is derived BEFORE the batch now (RV-P1.6.T6): a mention nothing in the
        // model binds can still be a grounding trigger, and it can only be asked about in the one
        // BatchMatch this pass makes. The gate reads slots [0, candidates), the trigger annotation
        // reads the trailing ones — one round trip, two questions, kept apart.
        //
        // UD-P3 — derived WITHOUT the named-member readings: whether one of them takes its words is
        // known only after the gate, and one that is withdrawn must leave the mentions as they were.
        val mentionable = candidates.filterNot { it.origin == DomainSpanCandidate.Origin.NAMED_MEMBER }
        val mentionContext = MentionLayer.Context(parse, literals, slotWords.map { it.first }.toSet())
        val ungatedMentions = MentionLayer.propose(mentionable, mentionContext)
        // ttr-server#237 — and the determiners and adjectives a gated span left out of its noun's phrase
        // („Měsíční“ in front of the declared `tržby z tržiště`): mentions of their own, for the lattice
        // and the lookup round. Not offered as grounding triggers — see `MentionLayer.leftOutModifiers`.
        val leftOut =
            MentionLayer.leftOutModifiers(mentionable, ungatedMentions, mentionContext, preps, assessment.language)
        // …and a calendar adjective that IS a declared word (`čtvrtletní`) is no trigger either.
        val triggerSpans = GroundingTriggers.spansOf(candidates, ungatedMentions, parse, preps)
        // LP §3 — and the third question on the same pass: which words say HOW a quoted literal
        // restricts its attribute. Anchored on the LITERAL rather than on the mentions, because
        // span proposal does not reach a participle (see `PredicateTriggers`); empty, and
        // therefore free, for every question with no literal in it.
        val predicateWindows = PredicateTriggers.windowsOf(literals, parse)
        // ✅MH-D5 — and a fourth: each mention's dictionary form, where it differs from what was
        // written. LAST, and folded back onto the mentions' own slots by `merge` before anything reads
        // the response, so every offset below is exactly what it was.
        val lemmaPlan = LemmaLookup.plan(candidates, parse)
        // ttr-server#204 — and a fifth: each gated mention as its head, without its determiners and
        // bare adjectives (`the marketplace` → `marketplace`). Read only where the phrase binds
        // nothing. LAST, and taken off the response before anything positional reads it.
        val retryPlan = MentionRetry.plan(parse, candidates, ungatedMentions, preps, assessment.language)
        val batchReq =
            GateSpans
                .buildBatchRequest(
                    candidates,
                    locale.ifBlank { null },
                    resolverRegistry.thresholds.maxOptions,
                ).toBuilder()
                .addAllSpans(GroundingTriggers.queries(triggerSpans, resolverRegistry.thresholds.maxOptions))
                .addAllSpans(PredicateTriggers.queries(predicateWindows, resolverRegistry.thresholds.maxOptions))
                .addAllSpans(LemmaLookup.queries(lemmaPlan, candidates, resolverRegistry.thresholds.maxOptions))
                .addAllSpans(MentionRetry.queries(retryPlan, resolverRegistry.thresholds.maxOptions))
                .build()
        val lemmaOffset = candidates.size + triggerSpans.size + PredicateTriggers.slotCount(predicateWindows)
        val retryOffset = lemmaOffset + lemmaPlan.size
        val rawBatch = fuzzy.batchMatch(batchReq)
        val retryAnswers = MentionRetry.collect(rawBatch, retryPlan, retryOffset)
        val batchResp = LemmaLookup.merge(MentionRetry.strip(rawBatch, retryOffset), lemmaPlan, offset = lemmaOffset)

        fun gateWith(retries: MentionRetry.Answers) =
            GateSpans.gate(
                candidates,
                batchResp,
                resolverRegistry.entityTypes,
                resolverRegistry.thresholds,
                siblings,
                resolverRegistry.snapshotHash,
                retries = retries.byCandidate,
            )
        val firstPass = gateWith(retryAnswers)
        // ttr-server#204 — a head the gate took binds without the words its mention left out, so this
        // is the moment to ask whether the lexicon knows any of them — and the only one: the question
        // is global and reaches the member index, so a phrase that bound as written never pays for
        // it. A known word cancels its retry, and the mention takes its phrase's own verdict.
        val taken = MentionRetry.taken(firstPass.gated, retryAnswers)
        val labels = ValueLabels.Labels(resolverRegistry)
        val known =
            MentionRetry.known(
                fuzzy,
                taken.flatMap { it.asked }.distinct(),
                resolverRegistry.thresholds,
                resolverRegistry.thresholds.maxOptions,
            ) { word, label ->
                taken.filter { word in it.asked }.all { r ->
                    r.mention.gatedEntityRefs.any { label.targetRef in labels.under(it) }
                }
            }
        val cancelled = taken.filter { r -> r.asked.any { it in known } }
        val retries = retryAnswers.without(cancelled)
        val broadPass = if (cancelled.isEmpty()) firstPass else gateWith(retries)
        // ✅ UD (ttr-server#118) — the universal/domain seam, decided HERE because this is the first
        // line that knows both readings' answers: the gate has spoken on every dual reading, and
        // nothing yet has read the universal list. A place the sentence scoped to an entity whose
        // member it is loses its span to that member (the universal is superseded); a dual reading
        // that found no member is withdrawn and the place stands exactly as before. BEFORE grounding,
        // the lattice and the door, so all three read the same survivors — and the `assemble`
        // lambda below closes over them, so every re-assembly the lookup loop makes agrees.
        // ttr-server#152 — and the grain: a date that shares words with a declared phrase the gate
        // confirmed (`month` in `by month`, `quarter in 2025` across `by quarter`) keeps only the
        // words the phrase does not have, so `by month` is a grouping and not also this month.
        val seam = UniversalSeam.supersede(universals, broadPass.gated, parse, fresh.text)
        // UD-P3 — a named member that spoke is one value over its whole extent, which may be wider
        // than the place it took (`Praha` + `DC`): what else was proposed or left over on those words
        // goes. Nothing goes when none spoke.
        val spokenNames = seam.gated.filter { it.candidate.origin == DomainSpanCandidate.Origin.NAMED_MEMBER }
        val gatedSpans = seam.gated.filterNot { NamedMembers.claimedBy(spokenNames, it.candidate) }
        for ((u, g) in seam.superseded) {
            // Ids and counts at INFO, like every other INFO line in this service; the user's words
            // — a person's name, when the universal was a PERSON — only at DEBUG (review-108 F4).
            log.info(
                "seam: {} [{},{}) superseded by {} ({} contenders) conversation_id={}",
                u.entityType.name,
                u.start,
                u.end,
                g.candidate.origin,
                g.contenders.size,
                request.conversationId,
            )
            log.debug("seam: [{},{}) is \"{}\"", u.start, u.end, u.text)
        }
        for ((u, kept) in seam.trimmed) {
            log.info(
                "seam: {} [{},{}) cut to [{},{}) by a grain conversation_id={}",
                u.entityType.name,
                u.start,
                u.end,
                kept.start,
                kept.end,
                request.conversationId,
            )
        }
        val triggers =
            GroundingTriggers.collect(
                triggerSpans,
                batchResp,
                offset = candidates.size,
                thresholds = resolverRegistry.thresholds,
                snapshotHash = resolverRegistry.snapshotHash,
            )
        // ttr-server#227 — a value never carries a model object. A value-shaped word a trigger claims and no
        // member reads is the kernel's mention („v roce 2025“ under `webu` reads as under `po čtvrtletích`),
        // one that reads as an object is a mention of it, and any other value loses its object readings.
        // Settled on the spans, here and after every lookup round, so the lattice, the planner and the door
        // all read the same thing.
        val settle = { spans: List<GatedSpan> -> ValueReadings.settle(spans, triggers) }
        val settledSpans = settle(gatedSpans)
        for ((proposed, settled) in gatedSpans.zip(settledSpans)) {
            if (proposed === settled) continue
            log.info(
                "value-reading: [{},{}) {} conversation_id={}",
                proposed.candidate.start,
                proposed.candidate.end,
                when {
                    settled.candidate.origin == proposed.candidate.origin -> "a value without its model-object readings"
                    settled.contenders.isEmpty() -> "a mention a trigger claims"
                    else -> "a mention of the model object it reads as"
                },
                request.conversationId,
            )
        }
        // A word that nothing has read is asked among the value labels of the entity it belongs to („stížností na
        // kvalitu“, „ztracených zákazníků“). HERE: the gate has said what each governor is bound to, a name of
        // something else has had its turn, and the lattice and the rounds have not begun.
        val leftOver =
            (ungatedMentions + leftOut + MentionRetry.residuesBound(broadPass.gated, retries))
                .filterNot { NamedMembers.claimedBy(spokenNames, it) }
                .map { GatedSpan(it, emptyList(), ambiguous = false) }
        val labelled =
            ValueLabels.find(
                fuzzy,
                ValueLabels.plan(
                    (settledSpans + leftOver).filter {
                        triggers[it.candidate.start to it.candidate.end].isNullOrEmpty()
                    },
                    settledSpans,
                    parse,
                    fresh.text,
                    labels,
                    preps,
                ),
                resolverRegistry,
                lookupRounds.config,
            )
        if (labelled.size > 0) {
            log.info("value-label: {} word(s) read as labels conversation_id={}", labelled.size, request.conversationId)
        }
        val boundSpans = labelled.applyTo(settledSpans)
        // The predicate slots sit AFTER the grounding ones, so the offset is both of the earlier
        // blocks. Stated as a sum rather than a constant because that is the invariant: each
        // question appends its own slots and reads back from where the previous one ended.
        val predicates =
            PredicateTriggers.collect(
                predicateWindows,
                batchResp,
                offset = candidates.size + triggerSpans.size,
                thresholds = resolverRegistry.thresholds,
                parse = parse,
            )
        // ttr-server#206 — a year the NER typed a number ("Store revenue 2025", „Tržby z prodejen za
        // 2025“) was never asked about. It is offered to the kernel as the date it is, and stays one
        // only where the kernel anchors it (`MistypedYears`). Decided HERE, after the gate, because
        // whether the words before a bare year are a measure is the gate's answer.
        val mistypedYears =
            MistypedYears.find(
                seam.universals,
                parse,
                boundSpans,
                resolverRegistry.entityTypes.kindsByRef(),
                preps.temporal(assessment.language),
            )
        // ✅ R1 — ground the time-typed universals ONCE, before the lattice is assembled, and
        // reuse the result across every re-assembly the lookup loop performs below. Doing it here
        // rather than inside LatticeAssembler keeps that object pure and keeps the RPC count at
        // "once per resolve" instead of "once per narrowing round".
        // ttr-server#231 — and keep what the kernel ASKED: a date with several readings is asked about
        // under this service's own token below, not dropped as "not grounded".
        val groundings =
            grounding
                ?.let {
                    GroundingRung.groundAll(
                        client = it,
                        universals = MistypedYears.asDates(seam.universals, mistypedYears),
                        questionText = fresh.text,
                        // The caller's package wins; config is the single-estate fallback (D1).
                        pkg = request.context.`package`.ifBlank { defaultPackage },
                        referenceDatetime = request.context.referenceDatetime,
                        locale = locale,
                        priorQuestions = request.context.priorQuestionsList,
                    )
                } ?: GroundingRung.Outcome()
        // A year the kernel anchored is a date from here on; any other goes back to the number the
        // NER said it was, interval and all. Everything below reads `settled`, never the seam's list,
        // so the lattice and the resolution tell the same story.
        val settled = MistypedYears.settle(seam.universals, mistypedYears, groundings.grounded)
        // …and so does the question: only a span that is still a date can be asked about as one (a
        // year the kernel asked about rather than anchored went back to being a number).
        val dates =
            settled.universals
                .filter { it.entityType == UniversalEntityType.DATE }
                .map { it.start to it.end }
                .toSet()
        val kernelAsks = groundings.asked.filterKeys { it in dates }
        // ttr-server#214 — a period the kernel refused as `no_anchor` is named on the lattice, by the same rule.
        val unanchored = groundings.unanchored.filterTo(mutableSetOf()) { it in dates }
        for ((span, ask) in kernelAsks) {
            log.info(
                "grounding: {} asked about [{},{}) with {} options — asked under the resolver's token conversation_id={}",
                ask.question.kernel,
                span.first,
                span.second,
                ask.options.size,
                request.conversationId,
            )
        }
        for (year in mistypedYears) {
            log.info(
                "mistyped-year: [{},{}) {} conversation_id={}",
                year.first,
                year.second,
                if (year in settled.grounded) "anchored, read as a date" else "not anchored, left as NER typed it",
                request.conversationId,
            )
        }

        // The lattice (RV-P2.1) is annotation, not outcome: it is emitted the same way whether
        // the gate bound everything or is asking a question, because what the core UNDERSTOOD
        // does not change with what it decided.
        val assemble = { gated: List<GatedSpan>, ungated: List<GatedSpan> ->
            LatticeAssembler.assemble(
                parse = parse,
                gate =
                    GateSpans.outcomeOf(
                        gated,
                        resolverRegistry.entityTypes,
                        resolverRegistry.thresholds,
                        siblings,
                        resolverRegistry.snapshotHash,
                    ),
                ungatedMentions = ungated,
                universals = settled.universals,
                entityTypes = resolverRegistry.entityTypes,
                snapshotHash = resolverRegistry.snapshotHash,
                batch = batchResp,
                lang = assessment.language,
                preps = preps,
                degraded = assessment.degradedFloor,
                triggers = triggers,
                grounded = settled.grounded,
                literals = literals,
                predicates = predicates,
                asked = kernelAsks.keys,
                unanchored = unanchored,
            )
        }

        // LP — a leftover mention headed by a word of a literal's `pred:` form is not something the
        // user talked about, it is the comparison: once span proposal stopped folding *začínající*
        // into *prodejny*, an analyser that tags the participle NOUN (MorphoDiTa does) would have
        // proposed it on its own and asked the user what it means. The mention layer runs before the
        // batch and cannot know which words are forms; this is the first line that does.
        val formTokens = predicates.map { it.headToken }.toHashSet()
        // ttr-server#204 — and a word a retry left out that restricts its mention is a mention of its
        // own, unbound: the head bound without it, and nothing downstream may read it as unsaid.
        val ungatedSpans =
            labelled.applyTo(leftOver).filterNot { it.candidate.headToken in formTokens }
        // RV-P2.3 — the narrowing loop, between the broad pass and emit. It re-enters through the
        // same gate and re-assembles from the same internal model, so an emitted lattice is the
        // same KIND of object whether zero rounds ran or five did. Everything after this line is
        // written against the loop's result and cannot tell the difference.
        val rounds =
            lookupRounds.run(
                lattice = assemble(boundSpans, ungatedSpans),
                gated = boundSpans,
                ungated = ungatedSpans,
                entityTypes = resolverRegistry.entityTypes,
                thresholds = resolverRegistry.thresholds,
                reassemble = assemble,
                retries = retries.bySpan,
                settle = settle,
                preps = preps,
            )
        // The door moves with the lattice: a round that bound a span the broad pass missed changes
        // BOTH what the core understood and what it decided, and a caller reading `Resolution` is
        // entitled to the same story as one reading the lattice.
        val outcome =
            GateSpans.outcomeOf(
                rounds.gated,
                resolverRegistry.entityTypes,
                resolverRegistry.thresholds,
                siblings,
                resolverRegistry.snapshotHash,
            )
        val lattice =
            rounds.lattice
                .toBuilder()
                .addAllRungLog(rounds.log)
                .also {
                    if (scan.failed) it.addRungLog(RungLogEntry.newBuilder().setRung("core").setAction("scan_failed"))
                }.build()

        val builder =
            ResolveResponse
                .newBuilder()
                .setParse(parse)
                .setTraceId(parse.traceId.ifBlank { request.conversationId })
                .setElapsedMs(parse.elapsedMs)
                .setCapabilities(capabilities(assessment))
                .setResolutionState(lattice)

        // ttr-server#231 — a kernel's question is asked like the gate's: one `awaiting`, one token. The
        // gate's options keep their place at the front (see `AwaitingClarification` in resolver.proto
        // for why it goes first); the kernel's follow, span by span.
        val gateOptions = (outcome as? Clarify)?.options.orEmpty()
        if (gateOptions.isNotEmpty() || kernelAsks.isNotEmpty()) {
            builder.awaiting =
                awaitingOf(
                    gateOptions,
                    kernelAsks.values.sortedBy { it.start },
                    request.conversationId,
                    parse.traceId,
                    request.callerSubject,
                )
        } else if (outcome is Bound) {
            builder.resolution = resolutionOf(settled.universals, outcome, parse, assessment.degradedFloor)
        }
        return builder.build()
    }

    // --- resume path (RS-26) ------------------------------------------------

    private suspend fun resumeResolve(request: ResolveRequest): ResolveResponse {
        val resume = request.resume
        // A bad token is RG-RES-002 — refuse over guess; the gRPC layer maps the throw.
        val payload = tokenCodec.verify(resume.token).getOrThrow()
        // Subject binding (RG-P6 review C): the token was signed to a specific OBO
        // subject; a different principal (or an empty-subject caller replaying a
        // user's token) is refused even though the HMAC is valid. Empty==empty is the
        // dev-network path where no identity was required at issue OR resume.
        if (payload.subject != request.callerSubject) {
            throw ResumeTokenException(
                "resume token was issued to a different caller than the one resuming it",
            )
        }
        val option =
            payload.options.firstOrNull { it.id == resume.selectedOptionId }
                ?: throw ResumeTokenException(
                    "selected_option_id '${resume.selectedOptionId}' is not in the signed option set",
                )

        // ttr-server#231 — a period a grounding kernel offered is grounded by that kernel, not pinned.
        option.kernelOptionId?.let { return kernelPick(payload, option, it) }

        // A signed pin binds at confidence 1.0 with NO re-fuzzy (fuzzy is not called).
        val binding = pinnedBinding(option)
        return ResolveResponse
            .newBuilder()
            .setTraceId(payload.conversationId)
            .setResolution(
                Resolution
                    .newBuilder()
                    .addBindings(binding)
                    .setConfidence(1.0)
                    .setRationale("resumed via signed pin (${option.id})"),
            ).setCapabilities(Capabilities.newBuilder().setFuzzyReady(true))
            .build()
    }

    /**
     * ttr-server#231 — a pick of a kernel's option: put back to the kernel with the answer, and
     * grounded through the same path an unambiguous date takes.
     *
     * The kernel is asked the SIGNED question ([KernelQuestion]) — never the resume request's
     * context, which may carry a later reference date and earlier questions that now include the
     * one asked. Its OK answer becomes the value's interval and anchor attribution
     * ([LatticeAssembler.groundedValue]), so nothing is asked about the span again.
     *
     * The response settles that one value: the DATE binding in `resolution`, and the value itself in
     * `resolution_state` — the only place an anchor attribution can travel. A caller folds it into
     * its own lattice by span. A kernel that will not ground the pick is a [KernelPickException],
     * not a second question (it would loop) and not a resolution without the period (it would
     * answer a wider question than the user asked).
     */
    private suspend fun kernelPick(
        payload: ResumePayload,
        option: ResumeOption,
        kernelOptionId: String,
    ): ResolveResponse {
        val question =
            payload.kernelQuestions.firstOrNull { option.id in it.optionIds }
                ?: throw ResumeTokenException("option '${option.id}' answers no question the token carries")
        val kernel =
            grounding
                ?: throw KernelPickException(
                    retryable = false,
                    "„${question.spanText}“: no grounding kernel is configured to ground '${option.id}'",
                )
        val grounded =
            when (val pick = GroundingRung.groundPick(kernel, question, kernelOptionId)) {
                is GroundingRung.Pick.Done -> pick.grounded
                is GroundingRung.Pick.Refused ->
                    throw KernelPickException(
                        retryable = false,
                        "„${question.spanText}“: ${question.kernel} did not ground '${option.id}' — ${pick.reason}",
                    )
                is GroundingRung.Pick.Failed ->
                    throw KernelPickException(
                        retryable = true,
                        "„${question.spanText}“: ${question.kernel} could not be asked to ground '${option.id}' — ${pick.cause}",
                    )
            }
        log.info(
            "resume: {} grounded [{},{}) to {} ({}) conversation_id={}",
            question.kernel,
            question.spanStart,
            question.spanEnd,
            option.id,
            if (grounded.anchorAttributeRef.isBlank()) "no anchor column" else "anchored",
            payload.conversationId,
        )
        val at = span(question.spanStart, question.spanEnd, question.spanText)
        val kind = GroundingRung.universalKindOf(question)
        val (value, valueGrounding) = LatticeAssembler.groundedValue(at, kind, grounded)
        val binding =
            EntityBinding
                .newBuilder()
                .setSpan(at)
                .setUniversal(
                    Universal
                        .newBuilder()
                        .setEntityType(
                            enumValues<UniversalEntityType>().firstOrNull { it.name == kind }
                                ?: UniversalEntityType.DATE,
                        ).setRawText(question.spanText)
                        .setNormalizedValue(grounded.normalizedValue)
                        .setSourceEngine(question.kernel),
                ).setProvenance(
                    BindingProvenance
                        .newBuilder()
                        .setVocabularySource("universal:${question.kernel}")
                        .setAlgorithm("hmac-pin")
                        .setScore(1.0),
                ).build()
        return ResolveResponse
            .newBuilder()
            .setTraceId(payload.conversationId)
            .setResolution(
                Resolution
                    .newBuilder()
                    .addBindings(binding)
                    .setConfidence(1.0)
                    .setRationale("resumed via signed pin (${option.id}), grounded by ${question.kernel}"),
            ).setResolutionState(
                ResolutionState
                    .newBuilder()
                    .addValues(value.setId("v1").setGrounding(valueGrounding)),
            ).setCapabilities(Capabilities.newBuilder().setFuzzyReady(true))
            .build()
    }

    private fun pinnedBinding(option: ResumeOption): EntityBinding {
        // CN-P4 (A-CN-70, ⚑R130-b) — a concept pick binds as a broad-pass concept bind does: the domain names the
        // concept's ER landing (the signed entity_type_ref; none when it has no landing), never the `cn.*` ref, and
        // the concept rides in `concepts`.
        val concept = option.conceptQname
        if (concept != null) return pinnedConceptBinding(option, concept)
        // Prefer the signed entity_type_ref (present for MEMBER options too, RG-P6
        // review F); fall back to the VOCABULARY target's ref prefix for older tokens.
        val entityTypeRef = option.entityTypeRef?.ifBlank { null } ?: option.targetRef?.substringBefore('#') ?: ""
        val domain =
            Domain
                .newBuilder()
                .setEntityTypeRef(entityTypeRef)
                .setRawText(option.label)
                .setResolvedLabel(option.label)
        if (option.resolvedId != null) domain.resolvedId = option.resolvedId
        // review-104 F6 — the attribute a member pin is a value of, carried from the signed option.
        option.memberOf?.takeIf { it.isNotBlank() }?.let { domain.memberOf = it }
        if (option.targetRef !=
            null
        ) {
            domain.addCandidates(
                Candidate
                    .newBuilder()
                    .setTargetRef(option.targetRef)
                    .setScore(1.0)
                    .setResolvedLabel(option.label),
            )
        }
        return EntityBinding
            .newBuilder()
            .setDomain(domain)
            .setProvenance(
                BindingProvenance
                    .newBuilder()
                    .setVocabularySource(if (option.resolvedId != null) "MEMBER" else "VOCABULARY")
                    .setAlgorithm("hmac-pin")
                    .setScore(1.0),
            ).build()
    }

    /** [pinnedBinding] for a concept option — see there. */
    private fun pinnedConceptBinding(
        option: ResumeOption,
        concept: String,
    ): EntityBinding {
        val landing = option.entityTypeRef.orEmpty()
        val domain =
            Domain
                .newBuilder()
                .setEntityTypeRef(landing)
                .setRawText(option.label)
                .setResolvedLabel(option.label)
        if (landing.isNotBlank()) {
            domain.addCandidates(
                Candidate
                    .newBuilder()
                    .setTargetRef(landing)
                    .setScore(1.0)
                    .setResolvedLabel(option.label),
            )
        }
        return EntityBinding
            .newBuilder()
            .setDomain(domain)
            .setProvenance(
                BindingProvenance
                    .newBuilder()
                    .setVocabularySource("VOCABULARY")
                    .setAlgorithm("hmac-pin")
                    .setScore(1.0),
            ).addConcepts(
                ConceptReading
                    .newBuilder()
                    .setConceptQname(concept)
                    .setStereotype(option.conceptStereotype.orEmpty())
                    .setVia(option.conceptVia.orEmpty())
                    .addLiftProvenance("term:$concept")
                    .setNote(option.conceptNote.orEmpty()),
            ).build()
    }

    // --- capability assessment (RS-25) --------------------------------------

    /**
     * What actually backed this resolve, honestly (F-T3). A capability counts as
     * available if the matrix advertises it OR the parse itself carried it. An
     * unsupported language (no dep parse AND no NER either way) is the fold+fuzzy
     * floor — every binding is then degraded.
     */
    private data class Assessment(
        val language: String,
        val csNer: Boolean,
        val depParse: Boolean,
        val degradedFloor: Boolean,
    )

    private fun assess(
        parse: AnalyzeResponse,
        status: StatusResponse?,
    ): Assessment {
        val lang = MentionLayer.languageOf(parse)
        val caps = status?.capabilitiesList.orEmpty().filter { it.language.equals(lang, ignoreCase = true) }
        val csNer = caps.any { it.op == NlpOp.NER } || parse.entitiesList.isNotEmpty()
        val depParse = caps.any { it.op == NlpOp.DEP_PARSE } || parse.tokensList.any { it.depHead > 0 }
        return Assessment(lang, csNer, depParse, degradedFloor = !csNer && !depParse)
    }

    private fun capabilities(a: Assessment): Capabilities {
        val builder =
            Capabilities
                .newBuilder()
                .setLanguage(a.language)
                .setCsNer(a.csNer)
                .setDepParse(a.depParse)
                .setFuzzyReady(true)
                .setDegraded(a.degradedFloor)
        if (a.degradedFloor) builder.addDegradedReasons(RgDiagnostics.render("RG-RES-001", "span" to "(all)"))
        return builder.build()
    }

    // --- assembly -----------------------------------------------------------

    private fun analyzeRequest(
        text: String,
        locale: String,
    ): AnalyzeRequest =
        AnalyzeRequest
            .newBuilder()
            .setText(text)
            .setLanguage(locale)
            .addAllOps(analyzeOps)
            .build()

    private fun resolutionOf(
        universals: List<UniversalBinding>,
        bound: Bound,
        parse: AnalyzeResponse,
        degraded: Boolean,
    ): Resolution {
        val nerVersions = parse.usedList.filter { it.op.equals("NER", ignoreCase = true) }
        val builder = Resolution.newBuilder().setConfidence(bound.confidence)
        for (u in universals) builder.addBindings(universalBinding(u, nerVersions, degraded))
        for (b in bound.bindings) builder.addBindings(domainBinding(b, parse, degraded))
        builder.rationale =
            "deterministic bind: ${universals.size} universal, ${bound.bindings.size} domain" +
            if (degraded) " (degraded floor)" else ""
        return builder.build()
    }

    private fun universalBinding(
        u: UniversalBinding,
        nerVersions: List<org.tatrman.nlp.v1.EngineVersion>,
        degraded: Boolean,
    ): EntityBinding =
        EntityBinding
            .newBuilder()
            .setSpan(span(u.start, u.end, u.text))
            .setUniversal(
                Universal
                    .newBuilder()
                    .setEntityType(u.entityType)
                    .setRawText(u.rawText)
                    .setNormalizedValue(u.normalizedValue)
                    .setSourceEngine(u.sourceEngine),
            ).setProvenance(
                BindingProvenance
                    .newBuilder()
                    .setVocabularySource("universal:${u.sourceEngine}")
                    .setAlgorithm("ner")
                    .setScore(1.0)
                    .addAllModelVersions(nerVersions),
            ).setDegraded(degraded)
            .build()

    private fun domainBinding(
        b: DomainBinding,
        parse: AnalyzeResponse,
        degraded: Boolean,
    ): EntityBinding {
        val domain =
            Domain
                .newBuilder()
                .setEntityTypeRef(b.entityTypeRef)
                .setRawText(b.rawText)
                .setResolvedLabel(b.resolvedLabel)
        if (b.resolvedId != null) domain.resolvedId = b.resolvedId
        if (b.memberOf.isNotBlank()) domain.memberOf = b.memberOf
        // Sibling-column expansion (Q-20): the value also points at its sibling column.
        for (sibling in b.siblingRefs) {
            domain.addCandidates(
                Candidate
                    .newBuilder()
                    .setTargetRef(sibling)
                    .setScore(b.score)
                    .setResolvedLabel(b.resolvedLabel),
            )
        }
        if (b.targetRef != null && b.siblingRefs.isEmpty()) {
            domain.addCandidates(
                Candidate
                    .newBuilder()
                    .setTargetRef(b.targetRef)
                    .setScore(b.score)
                    .setResolvedLabel(b.resolvedLabel),
            )
        }
        return EntityBinding
            .newBuilder()
            .setSpan(span(b.span.start, b.span.end, b.rawText))
            .setDomain(domain)
            .setProvenance(
                BindingProvenance
                    .newBuilder()
                    .setVocabularySource(b.vocabularySource)
                    .setAlgorithm(b.algorithm)
                    .setScore(b.score)
                    .setSnapshotHash(b.snapshotHash)
                    .addAllModelVersions(parse.usedList),
            ).setDegraded(degraded)
            // CN-P4 (cn contracts §5) — the concept readings, in the order the lift found them.
            .addAllConcepts(
                b.concepts.map {
                    ConceptReading
                        .newBuilder()
                        .setConceptQname(it.qname)
                        .setStereotype(it.stereotype)
                        .setVia(it.via)
                        .addAllLiftProvenance(it.provenance)
                        .setNote(it.note)
                        .build()
                },
            ).build()
    }

    private fun awaitingOf(
        gateOptions: List<ClarificationOption>,
        kernelAsks: List<GroundingRung.Asked>,
        conversationId: String,
        parseRef: String,
        subject: String,
    ): AwaitingClarification {
        val builder = AwaitingClarification.newBuilder()
        val signedOptions = mutableListOf<ResumeOption>()
        for (o in gateOptions) {
            val opt = Option.newBuilder().setId(o.id).setLabel(o.label)
            if (o.resolvedId != null) opt.resolvedId = o.resolvedId
            if (o.targetRef != null) opt.targetRef = o.targetRef
            if (o.entityTypeRef.isNotBlank()) opt.entityTypeRef = o.entityTypeRef
            // MH: the species, so the door can word the question by KIND. Not signed into the
            // resume token — it is presentation, and a resume must only be able to pick from the
            // identities that were offered.
            if (o.objectKind.isNotBlank()) opt.objectKind = o.objectKind
            // MH tier M: the vocabulary a member option came from — its attribute since MV-T3.
            if (o.memberOf.isNotBlank()) opt.memberOf = o.memberOf
            opt.span = span(o.spanStart, o.spanEnd, o.spanText)
            builder.addOptions(opt)
            // ...and SIGNED since review-104 F6: with `entityTypeRef` naming the entity, the
            // attribute is what tells two members of one entity apart, so it is identity, not
            // presentation, and a resume must rebuild it rather than trust the caller for it.
            signedOptions +=
                ResumeOption(
                    o.id,
                    o.label,
                    o.targetRef,
                    o.resolvedId,
                    o.entityTypeRef,
                    memberOf = o.memberOf.takeIf { it.isNotBlank() },
                    // CN-P4 (⚑R130-b) — the concept a concept option offers, signed with its reading.
                    conceptQname = o.concept?.qname,
                    conceptStereotype = o.concept?.stereotype?.ifBlank { null },
                    conceptVia = o.concept?.via?.ifBlank { null },
                    conceptNote = o.concept?.note?.ifBlank { null },
                )
        }
        // ttr-server#231 — then each kernel question, span by span, its options in the kernel's order.
        // A period is not a member or a model object, so none of the fields a member pick is rebuilt
        // from is set: `object_kind` says what it is, and `grounding` what picking it means.
        val taken = signedOptions.map { it.id }.toMutableSet()
        val kernelQuestions = mutableListOf<KernelQuestion>()
        for (ask in kernelAsks) {
            val ids = mutableListOf<String>()
            for (k in ask.options) {
                // `P:` + the kernel's own id; the span start only when another span already offered it.
                val id = "$PERIOD_PREFIX${k.id}".let { if (it in taken) "$it@${ask.start}" else it }
                taken += id
                ids += id
                builder.addOptions(
                    Option
                        .newBuilder()
                        .setId(id)
                        .setLabel(k.label)
                        .setSpan(span(ask.start, ask.end, ask.text))
                        .setObjectKind(PERIOD_KIND)
                        .setGrounding(
                            Grounding
                                .newBuilder()
                                .setKernel(ask.question.kernel)
                                .setKind(GroundingRung.universalKindOf(ask.question))
                                .setNormalizedValue(k.normalizedValue),
                        ),
                )
                signedOptions += ResumeOption(id, k.label, kernelOptionId = k.id)
            }
            kernelQuestions += ask.question.copy(optionIds = ids)
        }
        // Sign the EXACT offered set (so a resume can only pick from it, RS-26) AND the
        // OBO subject it was issued to (so a leaked token can't be replayed by another
        // principal, RG-P6 review C).
        val payload =
            ResumePayload(
                conversationId = conversationId,
                parseRef = parseRef,
                options = signedOptions,
                issuedAt = System.currentTimeMillis() / 1000,
                keyId = tokenCodec.activeKeyId,
                subject = subject,
                kernelQuestions = kernelQuestions,
            )
        builder.resumeToken = tokenCodec.sign(payload)
        return builder.build()
    }

    private fun span(
        start: Int,
        end: Int,
        text: String,
    ): Span =
        Span
            .newBuilder()
            .setStart(start)
            .setEnd(end)
            .setText(text)
            .build()

    companion object {
        /** ttr-server#231 — the id namespace of a kernel's option (`P:202511`), beside the gate's `M:` / `V:`. */
        const val PERIOD_PREFIX: String = "P:"

        /** ttr-server#231 — `Option.object_kind` of a kernel's option. */
        const val PERIOD_KIND: String = "period"

        /** OL-C2 — `resolver.grounding.status-ttl-seconds`' default: how long a grounder's `scan` answer is kept. */
        val DEFAULT_STATUS_TTL: Duration = 60.seconds

        /** Map the caller-supplied `Registry` proto override into the internal model (RS-24). */
        fun fromProto(
            reg: Registry,
            fallback: ResolverThresholds,
        ): ResolverRegistry {
            val entityTypes =
                reg.entityTypesList.map {
                    ResolverEntityType(
                        it.ref,
                        it.categoriesList.toList(),
                        it.anchorsList.toList(),
                        it.objectKind,
                        it.ownerRef,
                        // MH: the override channel never lags the snapshot channel — a caller
                        // that can state a kind must be able to state the reach that qualifies
                        // it, or a fixture could only ever exercise half of the Binder's rules.
                        it.reachedFromList.map { r -> Reach(r.factRef, r.mandatory) },
                        // LP: the same argument again. Both channels carry the mention facet
                        // since P2b, and this one still has to: a caller that could not say which
                        // column is the name could not exercise the verbatim arm without building
                        // an archive first.
                        it.nameAttributeRef,
                        it.codeAttributeRef,
                        it.codeFormat,
                        // MV: and once more — a caller that could not mark a member vocabulary
                        // could not exercise the governed lookup without building an archive.
                        it.memberVocabulary,
                    )
                }
            val thresholds =
                if (reg.hasThresholds()) {
                    // proto3 scalar default 0 is the "unset" sentinel. A caller may only
                    // move a safety threshold in the CONSERVATIVE direction — raising
                    // `bind`/`ambiguity_gap`/`exact` all make the gate MORE likely to
                    // refuse/clarify. Clamping to `maxOf(override, fallback)` closes the
                    // refuse-over-guess hole where a per-request `bind = 0.1` lowered the
                    // 0.5 floor and let near-junk matches bind (RG-P6 review E). `max_options`
                    // is a display cap, not a safety floor, so it takes any positive value.
                    //
                    // ⚑ RV-P2.2 — `strong` is a safety floor by the same argument and would
                    // belong in this clamp, but it has NO wire field to clamp: `Thresholds` is
                    // the caller-facing proto and adding one is a contract change this list
                    // does not own. It therefore always takes the estate's configured value,
                    // which is the conservative outcome (a caller cannot lower the class floor
                    // because a caller cannot reach it at all). Worth an explicit ruling if a
                    // per-request class floor is ever wanted.
                    val t = reg.thresholds
                    ResolverThresholds(
                        bind = if (t.bind > 0) maxOf(t.bind, fallback.bind) else fallback.bind,
                        ambiguityGap =
                            if (t.ambiguityGap >
                                0
                            ) {
                                maxOf(t.ambiguityGap, fallback.ambiguityGap)
                            } else {
                                fallback.ambiguityGap
                            },
                        exact = if (t.exact > 0) maxOf(t.exact, fallback.exact) else fallback.exact,
                        maxOptions = if (t.maxOptions > 0) t.maxOptions else fallback.maxOptions,
                        strong = fallback.strong,
                    )
                } else {
                    fallback
                }
            return ResolverRegistry(entityTypes, reg.localesList.toList(), thresholds, reg.snapshotHash)
        }
    }
}
