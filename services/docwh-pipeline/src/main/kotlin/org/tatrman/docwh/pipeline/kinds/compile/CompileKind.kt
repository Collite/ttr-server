// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.pipeline.kinds.compile

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.slf4j.LoggerFactory
import org.tatrman.docwh.pipeline.artefacts.ArtefactCall
import org.tatrman.docwh.pipeline.artefacts.ArtefactInputs
import org.tatrman.docwh.pipeline.artefacts.ArtefactOutputs
import org.tatrman.docwh.pipeline.artefacts.ArtefactParts
import org.tatrman.docwh.pipeline.catalog.AssetCatalog
import org.tatrman.docwh.pipeline.clients.CorpusPageWriter
import org.tatrman.docwh.pipeline.clients.StoreAnnotation
import org.tatrman.docwh.pipeline.clients.StoreClient
import org.tatrman.docwh.pipeline.compile.CallMeter
import org.tatrman.docwh.pipeline.compile.CompileCost
import org.tatrman.docwh.pipeline.compile.ContradictionDetector
import org.tatrman.docwh.pipeline.compile.EdgeDraft
import org.tatrman.docwh.pipeline.compile.Linker
import org.tatrman.docwh.pipeline.compile.PageDraft
import org.tatrman.docwh.pipeline.compile.PartInput
import org.tatrman.docwh.pipeline.compile.SpendBook
import org.tatrman.docwh.pipeline.compile.WikiCompiler
import org.tatrman.docwh.pipeline.kinds.HostedKind
import org.tatrman.docwh.pipeline.kinds.HostedResult
import org.tatrman.docwh.pipeline.kinds.KindRefusedException
import org.tatrman.docwh.pipeline.manifest.ProcessorDef
import org.tatrman.docwh.pipeline.plan.Planner
import org.tatrman.docwh.pipeline.resolve.ConceptIndex
import org.tatrman.docwh.pipeline.resolve.EntityResolver
import org.tatrman.docwh.pipeline.resolve.ExistingEntity
import org.tatrman.docwh.pipeline.resolve.LabelNormalizer
import org.tatrman.docwh.pipeline.resolve.ResolveOutcome
import org.tatrman.docwh.pipeline.resolve.ResolvedPage
import org.tatrman.docwh.store.v1.EdgeKind
import org.tatrman.docwh.store.v1.PageKind
import org.tatrman.dx.protocol.Completion
import org.tatrman.dx.protocol.CompletionStatus
import org.tatrman.dx.protocol.RunVisibility
import org.tatrman.dx.protocol.Usage
import org.tatrman.dx.protocol.WorkItem

/**
 * One LLM call of a compile as its artefact records it: [purpose] `compile` ([OK] or [DEGRADED])
 * or `contradiction` ([OK] or [FAILED]). A token-budget degrade records its `compile` entry with [made] false: no call
 * went out, and the compile still degraded.
 */
class CompileCall(
    val purpose: String,
    val status: String,
    val made: Boolean = true,
    val servedModel: String = "",
    val tokensPrompt: Long = 0,
    val durationMs: Long = 0,
) {
    companion object {
        const val COMPILE = "compile"
        const val CONTRADICTION = "contradiction"
        const val OK = "ok"
        const val DEGRADED = "degraded"

        /** [DEGRADED], the answer cut at the deployment's cap on output tokens. */
        const val DEGRADED_AT_CAP = "degraded (output cap)"
        const val FAILED = "failed"
    }
}

/** What one compile run did, for its completion and its artefact. */
class CompileOutcome(
    val pageIds: List<Long>,
    val drafts: List<ResolvedPage>,
    val edges: List<EdgeDraft>,
    val degraded: Boolean,
    val calls: List<CompileCall>,
    val written: Boolean,
    val inputAnnotationIds: List<Long> = emptyList(),
) {
    /** The calls actually made: the completion's `Usage.llmCalls`. */
    val llmCalls: Int get() = calls.count { it.made }
}

/**
 * The `compile` family as one docwh-pipeline-hosted kind (`kinds/compile/`):
 * the v1 tail `compile · resolve · link · contradiction` as sub-steps, reading **annotated units** instead of raw parts.
 * For a document step:
 * 1. **compile** — the document's sections (`GET /sources/{id}/units?text=true`) and the annotations its manifest
 *    consumes (`GET /annotations?sourceId&types=Section,Mention`, active plus the item's generation) go to the
 *    [WikiCompiler]: each section a part, its mentions listed under it (surface → concept). Over the token budget, or
 *    when the LLM fails or answers nonsense, it degrades to one mechanical SUMMARY page (the corpus stays queryable).
 * 2. **ground** — an ENTITY/CONCEPT draft takes the concept of a mention of the same normalized surface (or member
 *    display), when the mirror holds it (`GET /concepts/{qname}`): `concept_ref.metadataQname` is the mirrored qname,
 *    a candidate's `candidate:<id>` kept as it is (promotion flips the mirror; nothing re-links). docwh-store makes the
 *    page `ABOUT` that concept. A label matching a mirrored concept's label grounds a draft without a mention.
 * 3. **resolve** — [EntityResolver] over a per-run index seeded from the mirror: the pages already `ABOUT` each
 *    grounded concept (`POST /traverse` from it over `ABOUT`, in the document's mart). The concept id merges first, the
 *    normalized label second; a merged draft is not written again (compounding).
 * 4. **link** — [Linker]'s structural edges among the new pages; **contradiction** per concept across the mart: for
 *    each concept this document's drafts are about, the draft is compared ([ContradictionDetector]) with the pages
 *    already `ABOUT` the concept (other documents', other runs'), and a contradicting pair becomes `CONTRADICTS` to
 *    that page by its id ([EdgeDraft.toPageId]) — from the draft's own page when it is new, from the run's new SUMMARY
 *    page when the draft merged into the existing page (compounding writes no second page about a concept).
 * 5. **write** — at ACTIVE only: the pages go through [CorpusPageWriter] with `derived_from` = the section units they
 *    were compiled from, keyed by the step: a step writes its pages once, whatever its attempt — a
 *    redelivery or the next attempt after the store committed is answered the step's first load. The catalogue records
 *    them for the run (a redelivered run answers its recorded pages without compiling). Pages are not run-versioned in
 *    the warehouse, so a CANDIDATE or SHADOW compile computes its pages and writes none (its artefact is its output);
 *    promotion re-dispatches it at ACTIVE ([Planner.ACTIVE_ONLY_KINDS]), a new attempt of a step that wrote nothing.
 *
 * A degraded compile is **SUCCEEDED by design** (step 1: the corpus stays queryable), and so is a compile whose
 * contradiction call failed (step 4 then writes no `CONTRADICTS` edge), so neither the run's status nor its plan shows
 * either. The run's artefact does: `llm-calls[]` holds one entry per call as it went ([CompileCall]):
 * `compile` is `ok` or `degraded` (one entry, also when the token budget degraded it without a call), and
 * each `contradiction` is `ok` or `failed` (the call threw, or its answer was not pairs). Evaluate a compile job by
 * reading those (a 15 s client timeout degraded every live compile of a generation, and every run was
 * SUCCEEDED). A compile answered from an earlier attempt's pages (a redelivery, or the step's retry at ACTIVE) records
 * no `llm-calls` entry: it compiled nothing, and its pages are that attempt's, degraded or not.
 *
 * **The cost limit.** With `budget.max_cost_per_run_usd` in its manifest, a run makes no call that could pass it
 * ([CallMeter], with the deployment's [CompileCost]): the step fails at once, permanent, `compile/cost-limit`, and writes
 * neither pages nor a mechanical summary. What a run spent is in its completion's `Usage`, a failed run's too ([spent]).
 */
class CompileKind(
    private val store: StoreClient,
    private val catalog: AssetCatalog,
    private val writer: CorpusPageWriter,
    private val compiler: WikiCompiler,
    private val contradictions: ContradictionDetector?,
    private val linker: Linker = Linker(),
    private val cost: CompileCost = CompileCost(),
) : HostedKind {
    private val log = LoggerFactory.getLogger(CompileKind::class.java)
    private val book = SpendBook()

    override fun spent(item: WorkItem): Usage? = book.find(item.runId)?.usage

    override fun run(
        item: WorkItem,
        def: ProcessorDef,
    ): HostedResult {
        val started = System.nanoTime()
        val out = compile(item, def)
        val concepts =
            out.drafts
                .mapNotNull {
                    it.draft.conceptRef
                        ?.metadataQname
                        ?.takeIf(String::isNotBlank)
                }.distinct()
                .sorted()
        return HostedResult(
            Completion(
                runId = item.runId,
                stepId = item.stepId,
                status = CompletionStatus.SUCCEEDED,
                usage =
                    (spent(item) ?: Usage()).copy(latencyMs = (System.nanoTime() - started) / 1_000_000),
            ),
            artefact =
                ArtefactParts(
                    inputs = ArtefactInputs(item.unitIds, out.inputAnnotationIds),
                    outputs =
                        ArtefactOutputs(
                            byType = mapOf("page" to out.pageIds.size),
                            pageIds = out.pageIds,
                            concepts = concepts,
                            pagesMerged = out.drafts.count { it.outcome == ResolveOutcome.MERGED },
                        ),
                    llmCalls =
                        out.calls.map {
                            ArtefactCall(
                                purpose = it.purpose,
                                servedModel = it.servedModel,
                                tokensPrompt = it.tokensPrompt.toInt(),
                                durationMs = it.durationMs,
                                status = it.status,
                            )
                        },
                ),
        )
    }

    /** The five sub-steps; public for the spec. */
    fun compile(
        item: WorkItem,
        def: ProcessorDef,
    ): CompileOutcome {
        val doc =
            catalog.document(item.documentId, item.version)
                ?: throw KindRefusedException(
                    "compile/no-document",
                    "${item.documentId}@${item.version} is not catalogued",
                )
        val notebook =
            doc.document.context.martsList
                .singleOrNull() ?: throw KindRefusedException("compile/marts", "one mart")
        // the run records its plan's generation, g0 included; a read adds a candidate generation only
        store.loadAnnotations(item.runId, item.visibility, emptyList(), item.generation.ifEmpty { null })
        val generation = item.generation.takeIf { it.isNotEmpty() && it != Planner.LIVE_GENERATION }
        val recorded = catalog.pagesOfRun(item.runId)
        if (recorded.isNotEmpty()) {
            log.info(
                "{}: wrote {} pages before (a redelivery) — answered, nothing written twice",
                item.runId,
                recorded.size,
            )
            return CompileOutcome(
                recorded,
                drafts = emptyList(),
                edges = emptyList(),
                degraded = false,
                calls = emptyList(),
                written = true,
            )
        }
        val documentUnit =
            item.unitIds.singleOrNull() ?: throw KindRefusedException("compile/unit", "a document step reads one unit")
        val sourceId = store.unit(documentUnit).unit.sourceId
        // At ACTIVE the store is asked for the step's pages before any LLM call — the step's
        // retry after its first attempt wrote them is answered those pages and compiles nothing (the run's catalogue
        // shortcut above misses when the first attempt recorded them under its own run). Step 5's keyed write stays: it
        // answers a load that committed in between, and the drafts that all merged into existing pages.
        if (item.visibility == RunVisibility.ACTIVE) {
            val earlier = runBlocking { writer.writePages(notebook, sourceId, emptyList(), emptyList(), item.stepId) }
            if (earlier.isNotEmpty()) {
                catalog.recordPages(doc.assetId, earlier, item.runId)
                log.info(
                    "{}: the step wrote {} pages before (an earlier attempt) — answered, no compile",
                    item.runId,
                    earlier.size,
                )
                return CompileOutcome(
                    earlier,
                    drafts = emptyList(),
                    edges = emptyList(),
                    degraded = false,
                    calls = emptyList(),
                    written = true,
                )
            }
        }
        val sections = store.unitsOf(sourceId, text = true).units.filter { it.kind == SECTION }
        val mentions =
            store
                .listAnnotations(
                    sourceId = sourceId,
                    types = listOf(MENTION),
                    generation = generation,
                    generationProducers = if (generation == null) emptyList() else item.consume.generationProducers,
                ).filter { mentionKinds(def).let { kinds -> kinds == null || kindOf(it) in kinds } }
        val calls = mutableListOf<CompileCall>()
        val meter = CallMeter(item.runId, def.manifest.budget?.maxCostPerRunUsd, cost, book.of(item.runId))

        // 1. compile
        val byUnit = mentions.groupBy { it.unitId }
        val parts =
            sections.map { s ->
                val hints =
                    byUnit[s.id].orEmpty().joinToString(
                        "\n",
                    ) { m -> "- ${surfaceOf(m)}${conceptOf(m)?.let { " → $it" } ?: ""}" }
                PartInput(s.id, if (hints.isEmpty()) s.contentText else "${s.contentText}\n\nmentions:\n$hints")
            }
        val result = runBlocking { compiler.compile(parts, meter) }
        if (result.llmCalled || result.degraded) {
            calls +=
                callOf(
                    meter,
                    CompileCall.COMPILE,
                    when {
                        result.cutAtCap -> CompileCall.DEGRADED_AT_CAP
                        result.degraded -> CompileCall.DEGRADED
                        else -> CompileCall.OK
                    },
                    made = result.llmCalled,
                )
        }
        val drafts =
            result.pages.map { d ->
                d.copy(
                    derivedFromParts =
                        d.derivedFromParts
                            .filter { p ->
                                sections.any {
                                    it.id ==
                                        p
                                }
                            }.ifEmpty { sections.map { it.id } },
                )
            }

        // 2. ground: a mention's concept by surface (or member display) first, a mirrored concept's label second
        val mirror = HashMap<String, org.tatrman.docwh.pipeline.clients.StoreConcept?>()

        fun mirrored(qname: String) = mirror.getOrPut(qname) { store.concept(qname) }
        val bySurface =
            mentions
                .flatMap { m ->
                    listOfNotNull(surfaceOf(m), memberDisplayOf(m)).map { LabelNormalizer.normalize(it) to m }
                }.filter { (_, m) -> conceptOf(m) != null }
                .groupBy({ it.first }, { conceptOf(it.second)!! })
        val byLabel =
            mentions
                .mapNotNull(::conceptOf)
                .distinct()
                .mapNotNull(::mirrored)
                .flatMap { c -> c.labels.values.map { LabelNormalizer.normalize(it) to c.qname } }
                .toMap()
        val grounded =
            drafts.map { d ->
                val ref = d.conceptRef ?: return@map d
                val label = LabelNormalizer.normalize(ref.displayLabel)
                val qname = bySurface[label]?.firstOrNull { mirrored(it) != null } ?: byLabel[label]
                if (qname == null) d else d.copy(conceptRef = ref.copy(entityId = qname, metadataQname = qname))
            }

        // 3. resolve over the per-run index seeded from the mirror
        val index =
            SeededIndex(
                store,
                notebook,
                grounded
                    .mapNotNull {
                        it.conceptRef?.metadataQname?.takeIf(String::isNotBlank)
                    }.distinct(),
            )
        val resolved = EntityResolver(index).resolve(grounded)
        val fresh = resolved.filter { it.outcome == ResolveOutcome.NEW }

        // 4. link + contradiction per concept: this document's draft about a concept (new or merged) against the
        // pages already ABOUT it; a merged draft is not written, so its claim's edge leaves from the run's new summary
        val edges = linker.link(fresh).toMutableList()
        val summary = fresh.firstOrNull { it.draft.kind == PageKind.SUMMARY }?.draft?.localId
        if (contradictions != null) {
            for ((qname, mine) in resolved
                .groupBy {
                    it.draft.conceptRef
                        ?.metadataQname
                        .orEmpty()
                }.filterKeys { it.isNotBlank() }) {
                val others = index.pagesAbout(qname).map { id -> store.page(id) }
                if (others.isEmpty()) continue
                val asDrafts =
                    others.mapIndexed { i, p ->
                        ResolvedPage(
                            PageDraft(OTHERS_LOCAL_ID + i, PageKind.ENTITY, p.title, p.contentMd, p.derivedFromParts),
                            ResolveOutcome.MERGED,
                            p.id,
                        )
                    }
                val written =
                    mine.associate {
                        it.draft.localId to
                            (if (it.outcome == ResolveOutcome.NEW) it.draft.localId else summary)
                    }
                val detection = runBlocking { contradictions.detect(mine + asDrafts, meter) }
                if (detection.called) {
                    calls +=
                        callOf(
                            meter,
                            CompileCall.CONTRADICTION,
                            if (detection.failed) CompileCall.FAILED else CompileCall.OK,
                        )
                }
                for (e in detection.edges) {
                    val (draft, other) =
                        when {
                            e.fromLocalId < OTHERS_LOCAL_ID && e.toLocalId >= OTHERS_LOCAL_ID ->
                                e.fromLocalId to
                                    e.toLocalId
                            e.toLocalId < OTHERS_LOCAL_ID && e.fromLocalId >= OTHERS_LOCAL_ID ->
                                e.toLocalId to
                                    e.fromLocalId
                            else -> continue // within this document (the link step's) or between two others (not ours)
                        }
                    val from = written[draft] ?: continue // nothing this run writes carries the claim
                    edges += EdgeDraft(from, 0, EdgeKind.CONTRADICTS, toPageId = others[other - OTHERS_LOCAL_ID].id)
                }
            }
        }

        // 5. write, ACTIVE only
        if (item.visibility != RunVisibility.ACTIVE) {
            log.info(
                "{}: {} pages compiled, {} new, not written ({})",
                item.runId,
                resolved.size,
                fresh.size,
                item.visibility,
            )
            return notWritten(resolved, edges, result.degraded, calls, mentions)
        }
        // idempotent by the step — a redelivery, or the step's next attempt, after the store committed is
        // answered the step's first load, whatever this call drafted (the LLM's second answer can differ): they are the
        // step's pages. With nothing fresh the store is still asked: the drafts may have merged into those very pages
        val pageIds = runBlocking { writer.writePages(notebook, sourceId, fresh, edges, item.stepId) }
        if (pageIds.isEmpty()) {
            log.info("{}: {} pages compiled, none new, nothing written", item.runId, resolved.size)
            return notWritten(resolved, edges, result.degraded, calls, mentions)
        }
        catalog.recordPages(doc.assetId, pageIds, item.runId)
        log.info(
            "{}: {} pages written ({} merged, degraded={})",
            item.runId,
            pageIds.size,
            resolved.size - fresh.size,
            result.degraded,
        )
        return CompileOutcome(
            pageIds,
            resolved,
            edges,
            result.degraded,
            calls,
            written = true,
            mentions.map { it.id },
        )
    }

    /** The call [meter] counted last, as the artefact records it. */
    private fun callOf(
        meter: CallMeter,
        purpose: String,
        status: String,
        made: Boolean = true,
    ) = CompileCall(
        purpose,
        status,
        made,
        servedModel = meter.last?.model.orEmpty(),
        tokensPrompt = meter.last?.tokensIn ?: 0,
        durationMs = meter.lastMs,
    )

    private fun notWritten(
        resolved: List<ResolvedPage>,
        edges: List<EdgeDraft>,
        degraded: Boolean,
        calls: List<CompileCall>,
        mentions: List<StoreAnnotation>,
    ) = CompileOutcome(emptyList(), resolved, edges, degraded, calls, written = false, mentions.map { it.id })

    /**
     * The per-run index (v1's `InMemoryConceptIndex` replaced): seeded with the pages already `ABOUT` each of [qnames]
     * in [notebook]'s mart, keyed by concept id and by normalized label; the run's own new entities register into it.
     */
    private class SeededIndex(
        store: StoreClient,
        notebook: String,
        qnames: List<String>,
    ) : ConceptIndex {
        private val about: Map<String, List<Long>> =
            qnames.associateWith { q ->
                store
                    .traverse(q, listOf(EdgeKind.ABOUT.name), 1, notebook)
                    .nodes
                    .filter {
                        it.kind == PAGE &&
                            it.id != 0L
                    }.map { it.id }
            }
        private val byConcept = HashMap<String, ExistingEntity>()
        private val byLabel = HashMap<String, ExistingEntity>()

        init {
            about.forEach { (q, pages) -> pages.firstOrNull()?.let { byConcept[q] = ExistingEntity(q, q, it) } }
        }

        fun pagesAbout(qname: String): List<Long> = about[qname].orEmpty()

        override fun findConcept(qname: String): ExistingEntity? = byConcept[qname]

        override fun findEntity(
            entityType: String,
            displayLabel: String,
        ): ExistingEntity? = byLabel[LabelNormalizer.normalize(displayLabel)]

        override fun register(
            entityType: String,
            displayLabel: String,
            entityId: String,
            pageId: Long?,
        ) {
            val e = ExistingEntity(entityId, displayLabel, pageId)
            byLabel[LabelNormalizer.normalize(displayLabel)] = e
            if (!entityId.startsWith(WIKI)) byConcept.putIfAbsent(entityId, e)
        }
    }

    private fun payload(a: StoreAnnotation): JsonObject =
        runCatching {
            Json
                .parseToJsonElement(
                    a.payloadJson.ifEmpty { "{}" },
                ).jsonObject
        }.getOrDefault(JsonObject(emptyMap()))

    private fun str(
        o: JsonObject?,
        k: String,
    ) = (o?.get(k) as? JsonPrimitive)?.takeIf { it.isString }?.content

    private fun surfaceOf(a: StoreAnnotation) = str(payload(a), "surface").orEmpty()

    private fun conceptOf(a: StoreAnnotation) = str(payload(a), "concept")?.takeIf { it.isNotBlank() }

    private fun kindOf(a: StoreAnnotation) = str(payload(a), "kind")

    private fun memberDisplayOf(a: StoreAnnotation) =
        str(payload(a)["member"] as? JsonObject, "display")?.takeIf {
            it.isNotBlank()
        }

    /** The mention kinds the manifest consumes (`Mention[item]` → {item}); null = any (a bare `Mention`). */
    private fun mentionKinds(def: ProcessorDef): Set<String>? {
        val refs = def.consumes.filter { it.name == MENTION }
        if (refs.isEmpty() || refs.any { it.selector == null }) return null
        return refs.mapNotNull { it.selector }.toSet()
    }

    private companion object {
        const val SECTION = "SECTION"
        const val MENTION = "Mention"
        const val PAGE = "page"
        const val WIKI = "wiki:"

        /** Where the other documents' pages start in a contradiction prompt's local ids. */
        const val OTHERS_LOCAL_ID = 10_000
    }
}
