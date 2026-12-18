// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.service

import io.grpc.inprocess.InProcessChannelBuilder
import io.grpc.inprocess.InProcessServerBuilder
import io.grpc.stub.StreamObserver
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.doubles.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.tatrman.docwh.store.TEST_PROFILE
import org.tatrman.docwh.store.TestCorpus
import org.tatrman.docwh.store.adapters.annotation.NewAnnotation
import org.tatrman.docwh.store.adapters.graph.GraphNodeRef
import org.tatrman.docwh.store.adapters.notebook.NewNotebook
import org.tatrman.docwh.store.adapters.relational.NewSource
import org.tatrman.docwh.store.adapters.relational.NewUnit
import org.tatrman.docwh.store.corpus.SpanRecord
import org.tatrman.docwh.store.corpus.UnitKind
import org.tatrman.docwh.store.corpus.UnitRecord
import org.tatrman.docwh.store.adapters.vector.NodeVectorRecord
import org.tatrman.docwh.store.embeddings.EmbedResult
import org.tatrman.docwh.store.embeddings.EmbeddingsPort
import org.tatrman.docparser.DocumentParser
import org.tatrman.docparser.IngestionConfig
import org.tatrman.docwh.store.retrieval.ConceptSignal
import org.tatrman.docwh.store.retrieval.Fused
import org.tatrman.docwh.store.retrieval.HybridFusion
import org.tatrman.docwh.store.retrieval.ProfileOverrides
import org.tatrman.docwh.store.retrieval.QueryLemmatizer
import org.tatrman.docwh.store.retrieval.RerankPort
import org.tatrman.docwh.store.retrieval.RetrievalLead
import org.tatrman.docwh.store.retrieval.RetrievalProfile
import org.tatrman.docwh.store.retrieval.RetrievalRefusedException
import org.tatrman.docwh.store.retrieval.WeightsOverride
import org.tatrman.docwh.store.retrieval.RetrievedChunk
import org.tatrman.docwh.store.retrieval.SignalNode
import org.tatrman.dx.protocol.RunVisibility
import org.tatrman.docwh.store.clients.GrpcNlpClient
import org.tatrman.docwh.store.clients.NlpQueryLemmatizer
import org.tatrman.docwh.store.corpus.WordLemmaAlignment
import org.tatrman.docwh.store.corpus.WordLemmaSlot
import org.tatrman.docwh.store.corpus.contentHashOf
import org.tatrman.docwh.store.http.toDto
import org.tatrman.docparser.toParts
import org.tatrman.nlp.v1.BatchLemmatizeRequest
import org.tatrman.nlp.v1.BatchLemmatizeResponse
import org.tatrman.nlp.v1.LemmaList
import org.tatrman.nlp.v1.NlpServiceGrpc
import org.tatrman.nlp.v1.WordLemmaAlignment as NlpWordLemmaAlignment
import org.tatrman.nlp.v1.WordLemmaSlot as NlpWordLemmaSlot
import kotlin.time.Duration.Companion.seconds

/**
 * `getContext` v2 over the memory profile with deterministic embeddings: concept-led, chunk-grain,
 * active-run-only retrieval of the profile's chunking family, `parentReturn`, MMR, the rerank slot, the profile's
 * precedence, Czech lemmas, and `findSimilar` by node kind.
 */
class ContextServiceV2Spec :
    FunSpec({
        /** A bag of the fixture's words, plus a floor so no vector is zero: cosine follows shared words. */
        val vocab = listOf("headphones", "broke", "black", "white", "shipping", "days", "weigh", "lamp")
        val embeddings =
            object : EmbeddingsPort {
                override suspend fun embed(texts: List<String>): EmbedResult =
                    EmbedResult(
                        texts.map { t ->
                            val tokens = HybridFusion.tokens(t)
                            FloatArray(vocab.size + 1) { i ->
                                if (i ==
                                    vocab.size
                                ) {
                                    0.05f
                                } else if (vocab[i] in tokens) {
                                    1f
                                } else {
                                    0f
                                }
                            }
                        },
                        "fake",
                        "1",
                        vocab.size + 1,
                    )
            }

        class Fx(
            private val defaults: RetrievalProfile = TEST_PROFILE,
            minScore: Double = 0.0,
            lemmatizer: (suspend (String) -> String?)? = null,
            rerankers: Map<String, RerankPort> = emptyMap(),
            private val conceptFloor: Double = ContextService.DEFAULT_CONCEPT_FLOOR,
            alignedLemmatizer: QueryLemmatizer? = null,
        ) {
            val c = TestCorpus()
            val context =
                c.contextOf(
                    embeddings,
                    defaults,
                    minScore,
                    alignedLemmatizer ?: lemmatizer?.let { l ->
                        QueryLemmatizer { t -> l(t) }
                    },
                    rerankers,
                )
            val pageEmbedding = PageEmbeddingService(c.relational, c.annotations, c.vector, embeddings, c.tx)

            fun mart(
                id: String,
                profile: ProfileOverrides = ProfileOverrides.EMPTY,
            ) = c.notebooks.create(NewNotebook(id, id, "u", retrievalProfile = profile.toJson().toString()))

            /** A source in [mart]: a DOCUMENT root and one SECTION per text, its sections returned. */
            fun doc(
                mart: String,
                vararg sections: String,
                lang: String? = null,
            ): List<UnitRecord> {
                val meta =
                    lang?.let {
                        mapOf(
                            "lang" to
                                org.tatrman.docwh.store.model
                                    .MetadataSingle(it),
                        )
                    } ?: emptyMap()
                val tree =
                    listOf(NewUnit(-1, null, 0, UnitKind.DOCUMENT, "")) +
                        sections.mapIndexed { i, t -> NewUnit(-(i + 2L), -1, i, UnitKind.SECTION, t, meta) }
                return c.ingestion
                    .loadTree(mart, NewSource(title = "Doc of $mart"), tree)
                    .units
                    .filter { it.kind == UnitKind.SECTION }
            }

            /** One chunk run: each (unit, start, end) a `Chunk` of [producer]; the new annotation ids. */
            fun chunks(
                runId: String,
                visibility: RunVisibility,
                producer: String,
                vararg spans: Triple<UnitRecord, Int, Int>,
            ): List<Long> =
                c.annotationLoad
                    .load(
                        runId,
                        visibility,
                        spans.mapIndexed { i, (u, start, end) ->
                            AnnotationInput(
                                NewAnnotation(
                                    u.id,
                                    listOf(SpanRecord(u.id, start, end)),
                                    "Chunk",
                                    """{"ordinal":$i,"strategy":"recursive"}""",
                                    producer,
                                ),
                            )
                        },
                    ).ids

            /** Whole-section chunks of the chunk-recursive family in one ACTIVE run. */
            fun wholeChunks(
                runId: String,
                vararg units: UnitRecord,
            ) = chunks(
                runId,
                RunVisibility.ACTIVE,
                FAMILY,
                *units.map { Triple(it, 0, cp(it.contentText)) }.toTypedArray(),
            )

            fun mention(
                unit: UnitRecord,
                word: String,
                qname: String,
            ): Long {
                val start = cp(unit.contentText.substring(0, unit.contentText.indexOf(word)))
                return c.annotationLoad
                    .load(
                        "mention/${unit.id}/$word",
                        RunVisibility.ACTIVE,
                        listOf(
                            AnnotationInput(
                                NewAnnotation(
                                    unit.id,
                                    listOf(SpanRecord(unit.id, start, start + cp(word))),
                                    "Mention",
                                    """{"concept":"$qname","surface":"$word"}""",
                                    "cz-mentions",
                                ),
                            ),
                        ),
                    ).ids
                    .single()
            }

            /** The live chunk-recursive chunks embedded under the ACTIVE embed run [LIVE_EMBED], and the pages. */
            fun embedAll() =
                runBlocking {
                    c.embedChunks(embeddings, LIVE_EMBED)
                    pageEmbedding.backfillPages()
                }

            /** The pipeline's re-embed of the CANDIDATE chunk run [chunkRun]: its chunks under a CANDIDATE embed run. */
            fun embedCandidate(chunkRun: String) =
                runBlocking {
                    c.embedChunks(
                        embeddings,
                        "embed/$chunkRun",
                        visibility = RunVisibility.CANDIDATE,
                        chunkRun = chunkRun,
                    )
                }

            fun ask(
                mart: String,
                query: String,
                conceptIds: List<String> = emptyList(),
                profile: ProfileOverrides? = null,
                vectorBoost: Boolean = true,
            ) = runBlocking {
                val request = ContextQuery(mart, query, conceptIds, profile = profile, vectorBoost = vectorBoost)
                val signal =
                    if (conceptIds.isEmpty()) {
                        null
                    } else {
                        LegacyConceptWalk(
                            c,
                            defaults,
                        ).signal(request, conceptFloor)
                    }
                context.getContext(request.copy(conceptSignal = signal))
            }
        }

        test(
            "concept-led: the units that MENTION the concept and the pages ABOUT it lead, GRAPH, ahead of recall-only hits; mart-scoped",
        ) {
            val f = Fx()
            f.mart("A")
            f.mart("B")
            f.c.mirror("cn.NegativeReview")
            val (s1, s2, s3) =
                f.doc(
                    "A",
                    "😀 The headphones broke after a week.",
                    "Headphones come in black and white.",
                    "Shipping took two days.",
                )
            val (b1) = f.doc("B", "The headphones broke here too.")
            f.wholeChunks("chunk/A", s1, s2, s3)
            f.wholeChunks("chunk/B", b1)
            f.mention(s1, "broke", "cn.NegativeReview")
            f.mention(b1, "broke", "cn.NegativeReview")
            val page =
                f.c.pageLoad
                    .loadPages(
                        "A",
                        listOf(
                            PageLoad(
                                0,
                                "CONCEPT",
                                "Negative reviews",
                                "Headphones that broke.",
                                listOf(s1.id),
                                ConceptRefInput("concept", "cn.NegativeReview", "Negative", "cn.NegativeReview"),
                            ),
                        ),
                        emptyList(),
                    ).single()
            f.embedAll()

            val r = f.ask("A", "headphones", conceptIds = listOf("cn.NegativeReview"))
            r.grounded shouldBe true
            r.chunks.take(2).map { it.pageId ?: it.unitId } shouldContainExactlyInAnyOrder listOf(page, s1.id)
            r.chunks
                .take(2)
                .map { it.lead }
                .toSet() shouldBe setOf(RetrievalLead.GRAPH)
            val recallOnly = r.chunks.single { it.unitId == s2.id }
            recallOnly.lead shouldNotBe RetrievalLead.GRAPH
            r.chunks.indexOf(recallOnly) shouldBe 2
            // the third section matches nothing: last
            r.chunks.last().unitId shouldBe s3.id
            r.chunks.last().wire().let {
                it["matchKind"] shouldBe JsonPrimitive("vector")
                it["matches"] shouldBe JsonArray(emptyList())
            }
            r.chunks.single { it.unitId == s1.id }.wire().let {
                it["matchKind"] shouldBe JsonPrimitive("keyword")
                it["matches"] shouldBe JsonArray(listOf(match(s1.id, 6, 16, "headphones")))
            }
            r.chunks.single { it.pageId == page }.wire().let {
                it["matchKind"] shouldBe JsonPrimitive("keyword")
                it["matches"] shouldBe JsonArray(emptyList())
            }
            r.chunks.map { it.unitId } shouldNotContain b1.id

            // without the concept, the recall-only section ranks with the mentioning one, and no page answers ahead
            val plain = f.ask("A", "headphones")
            plain.chunks.first { it.unitId == s1.id }.lead shouldNotBe RetrievalLead.GRAPH
        }

        test(
            "a hub concept (below the floor) adds no candidate and lifts a recall hit only as far as recall found it",
        ) {
            // cn.Item is mentioned by 3 of the mart's 6 nodes (two roots, four sections): specificity 0.56 < 0.65. The
            // headphone sections are another document's, so no structural walk from a lamp hit reaches them
            fun mart(floor: Double): Pair<Fx, List<UnitRecord>> {
                val f = Fx(conceptFloor = floor)
                f.mart("A")
                f.c.mirror("cn.Item")
                val (a, h3) = f.doc("A", "The lamp weigh is two kilos.", "The lamp is black.")
                val (h1, h2) = f.doc("A", "The headphones broke after a week.", "Headphones come in black and white.")
                val units = listOf(a, h1, h2, h3)
                f.wholeChunks("chunk/A", *units.toTypedArray())
                f.mention(h1, "headphones", "cn.Item")
                f.mention(h2, "Headphones", "cn.Item")
                f.mention(h3, "lamp", "cn.Item")
                f.embedAll()
                return f to units
            }
            val (f, units) = mart(ContextService.DEFAULT_CONCEPT_FLOOR)
            val (answer, h1, h2, h3) = units

            val r = f.ask("A", "lamp weigh", conceptIds = listOf("cn.Item"), vectorBoost = false)
            // only the keyword hits: the headphone sections cn.Item reaches are no candidates
            r.chunks.map { it.unitId } shouldContainExactly listOf(answer.id, h3.id)
            r.chunks.map { it.lead }.toSet() shouldBe setOf(RetrievalLead.KEYWORD)
            val plain = f.ask("A", "lamp weigh", vectorBoost = false)
            r.chunks[1].score shouldBeGreaterThan plain.chunks.single { it.unitId == h3.id }.score

            // at floor 0 every concept seeds, as before the floor: the walk brings the headphone sections, GRAPH-led
            val (seeding, su) = mart(0.0)
            val all = seeding.ask("A", "lamp weigh", conceptIds = listOf("cn.Item"), vectorBoost = false)
            all.chunks.map { it.unitId }.toSet() shouldBe setOf(su[0].id, su[1].id, su[2].id, su[3].id)
            all.chunks
                .filter { it.unitId == su[1].id || it.unitId == su[2].id }
                .map { it.lead }
                .toSet() shouldBe setOf(RetrievalLead.GRAPH)
            all.chunks.filter { it.unitId in setOf(su[1].id, su[2].id) }.forEach { hit ->
                hit.wire().let {
                    it["matchKind"] shouldBe JsonPrimitive("concept")
                    it["matches"] shouldBe JsonArray(emptyList())
                }
            }
            listOf(h1, h2).forEach { h -> r.chunks.map { it.unitId } shouldNotContain h.id }
        }

        test("graph pages keep the nearest 200 by ID on ties, and keyword recall can still add an excluded page") {
            val f = Fx()
            f.mart("A")
            f.mart("B")
            f.c.mirror("cn.Wide")
            val (section) = f.doc("A", "the concept lives here")
            f.mention(section, "concept", "cn.Wide")
            val concept = ConceptRefInput("concept", "cn.Wide", "Wide", "cn.Wide")
            val ids =
                f.c.pageLoad.loadPages(
                    "A",
                    (0..201).map { i ->
                        if (i == 0) {
                            // The lowest ID is two hops from the concept, via this section.
                            PageLoad(i, "SUMMARY", "Far page", "shippingonly", listOf(section.id))
                        } else {
                            PageLoad(i, "CONCEPT", "Near page $i", "ordinary page", emptyList(), concept)
                        }
                    },
                    emptyList(),
                )
            val foreign =
                f.c.pageLoad
                    .loadPages(
                        "B",
                        listOf(PageLoad(0, "CONCEPT", "Another mart", "private page", emptyList(), concept)),
                        emptyList(),
                    ).single()
            val query =
                ContextQuery(
                    "A",
                    "unmatched query",
                    conceptIds = listOf("cn.Wide"),
                    profile = ProfileOverrides(graphHops = 2, mmr = JsonPrimitive("off")),
                    vectorBoost = false,
                )
            val legacy = LegacyConceptWalk(f.c).signal(query, floor = 0.0)
            val legacyPages = legacy.nodes.filter { it.kind == GraphNodeRef.PAGE }
            legacyPages.filter { it.distance == 1 }.map { it.id }.toSet() shouldBe ids.drop(1).toSet()
            legacyPages.single { it.distance == 2 }.id shouldBe ids.first()
            val suppliedPages =
                ids.map { id ->
                    SignalNode(
                        GraphNodeRef.PAGE,
                        id,
                        0.1,
                        if (id ==
                            ids.first()
                        ) {
                            2
                        } else {
                            1
                        },
                    )
                }

            for (pages in listOf(suppliedPages.reversed(), legacyPages)) {
                // Give both excluded pages a winning score so either ordering regression changes the first result.
                val scored =
                    pages.map {
                        it.copy(
                            score =
                                when (it.id) {
                                    ids.first(), ids.last() -> 1.0
                                    ids[200] -> 0.9
                                    else -> 0.1
                                },
                        )
                    }
                val signal = ConceptSignal(scored + SignalNode(GraphNodeRef.PAGE, foreign, 1.0, 1))
                val request = query.copy(conceptSignal = signal)
                val ranked =
                    f.context
                        .getContext(request)
                        .chunks
                        .map { it.pageId }
                ranked.first() shouldBe ids[200]
                ranked shouldNotContain ids.first()
                ranked shouldNotContain ids.last()
                ranked shouldNotContain foreign
                f.context
                    .getContext(request.copy(includePages = false))
                    .chunks
                    .shouldBeEmpty()
                f.context
                    .getContext(request.copy(query = "shippingonly"))
                    .chunks
                    .first()
                    .pageId shouldBe ids.first()
            }
        }

        test(
            "results are chunks: chunk id, span, unit, the section's NFC text sliced by code points, a #c citation, the mentions in the span",
        ) {
            val f = Fx()
            f.mart("A")
            f.c.mirror("cn.NegativeReview")
            val text = "😀 The headphones broke after a week."
            val (s1) = f.doc("A", text)
            val end = cp(text)
            val (chunk) = f.chunks("chunk/A", RunVisibility.ACTIVE, FAMILY, Triple(s1, 2, end))
            val mention = f.mention(s1, "broke", "cn.NegativeReview")
            f.mention(s1, "😀", "cn.NegativeReview") // before the chunk's span: not the chunk's mention

            val hit = f.ask("A", "headphones", vectorBoost = false).chunks.single()
            hit.chunkId shouldBe chunk
            hit.unitId shouldBe s1.id
            hit.partId shouldBe s1.id
            hit.span shouldBe SpanRecord(s1.id, 2, end)
            // the emoji is one code point and two chars: slicing by chars would keep the space
            hit.text shouldBe "The headphones broke after a week."
            hit.citation.sourceRef shouldBe "docwh://A/${s1.sourceId}/${s1.id}#c2-$end"
            hit.citation.unitId shouldBe s1.id
            hit.mentionIds shouldContainExactly listOf(mention)
        }

        test(
            "only the profile's chunking family and ACTIVE runs surface; a CANDIDATE re-chunk shows once /load/supersede promotes it",
        ) {
            val f = Fx()
            f.mart("A")
            val (s1, s2) = f.doc("A", "Shipping took two days.", "Headphones come in black and white.")
            val (old1, old2) = f.wholeChunks("chunk/v1", s1, s2)
            val (other) = f.chunks("sentence/v1", RunVisibility.ACTIVE, "chunk-sentence", Triple(s1, 0, 8))
            val candidate =
                f.chunks(
                    "chunk/v2",
                    RunVisibility.CANDIDATE,
                    FAMILY,
                    Triple(s1, 0, 8),
                    Triple(s1, 9, cp(s1.contentText)),
                    Triple(s2, 0, cp(s2.contentText)),
                )
            f.embedAll()

            val before = f.ask("A", "shipping").chunks.mapNotNull { it.chunkId }
            before shouldContainExactly listOf(old1, old2)
            before shouldNotContain other

            // the pipeline's re-chunk: the candidate's chunks embedded under a CANDIDATE embed run, and the chunk run
            // promoted together with it
            f.embedCandidate("chunk/v2") shouldBe candidate.size
            f.c.annotationLoad.supersede("chunk/v1", "chunk/v2")
            f.c.annotationLoad.supersede(LIVE_EMBED, "embed/chunk/v2")
            val after = f.ask("A", "shipping").chunks.mapNotNull { it.chunkId }
            after.toSet() shouldBe candidate.toSet()
            after.first() shouldBe candidate.first() // "Shipping took" holds the query's word
        }

        test(
            "a chunk run promoted without its CANDIDATE embed run has no vector, until that run is promoted",
        ) {
            val f = Fx()
            f.mart("A")
            val (s1) = f.doc("A", "Shipping took two days.")
            f.wholeChunks("chunk/v1", s1)
            f.embedAll()
            val (fresh) = f.chunks("chunk/v2", RunVisibility.CANDIDATE, FAMILY, Triple(s1, 0, 8))
            f.embedCandidate("chunk/v2") shouldBe 1
            val query = runBlocking { embeddings.embed(listOf("shipping")) }.vectors.single()

            fun knn() =
                f.c.vector
                    .knn(query, "fake", "1", 10, setOf(NodeVectorRecord.CHUNK), null, null)
                    .map { it.nodeId }
            f.c.annotationLoad.supersede("chunk/v1", "chunk/v2")
            knn() shouldBe emptyList() // the old chunk is superseded, the new one's vector is in a CANDIDATE run
            f.c.annotationLoad.supersede(LIVE_EMBED, "embed/chunk/v2")
            knn() shouldBe listOf(fresh)
        }

        test("a unit without chunks of the family answers with its legacy chunks; one with both, with the family's") {
            val f = Fx()
            f.mart("A")
            val parser = DocumentParser(IngestionConfig(splitterParagraphMinLen = 1, splitterParagraphMaxLen = 200))
            val src =
                f.c.seedV1(
                    "A",
                    parser.parse("Shipping took two days.\n\nShipping was free.".toByteArray(), "text/plain").toParts(),
                    title = "v1",
                )
            val (u1, u2) =
                f.c.relational
                    .unitsOfSource(src.source.id)
                    .filter { it.kind == UnitKind.SECTION }
            val (family) = f.chunks("chunk/v2", RunVisibility.ACTIVE, FAMILY, Triple(u2, 0, 8))

            val r = f.ask("A", "shipping", vectorBoost = false)
            r.chunks.map { it.unitId }.toSet() shouldBe setOf(u1.id, u2.id)
            r.chunks.single { it.unitId == u2.id }.chunkId shouldBe family
            val legacy =
                f.c.annotations
                    .byUnit(u1.id)
                    .single { it.type == "Chunk" }
            legacy.producer shouldBe "legacy-load"
            r.chunks.single { it.unitId == u1.id }.chunkId shouldBe legacy.id
        }

        test("parentReturn returns one chunk per section: the section's whole text, the chunk's span marking it") {
            val f = Fx()
            f.mart("A")
            val text = "😀 The headphones broke after a week. Shipping took two days."
            val (s1) = f.doc("A", text)
            val (first, second) =
                f.chunks("chunk/A", RunVisibility.ACTIVE, FAMILY, Triple(s1, 2, 36), Triple(s1, 37, cp(text)))

            val plain = f.ask("A", "headphones shipping", vectorBoost = false)
            plain.chunks.mapNotNull { it.chunkId }.toSet() shouldBe setOf(first, second)

            plain.chunks.forEach {
                it.wire()["matches"] shouldBe
                    JsonArray(
                        listOf(match(s1.id, 6, 16, "headphones"), match(s1.id, 37, 45, "shipping")),
                    )
            }
            val parent = f.ask("A", "headphones", profile = ProfileOverrides(parentReturn = true), vectorBoost = false)
            val hit = parent.chunks.single()
            hit.chunkId shouldBe first
            hit.text shouldBe text
            hit.span shouldBe SpanRecord(s1.id, 2, 36)
            hit.wire()["matches"] shouldBe JsonArray(listOf(match(s1.id, 6, 16, "headphones")))
        }

        test("SC-C52 limits matches to the first 64 code-point word occurrences, with the term as entered") {
            val f = Fx()
            f.mart("A")
            val (unit) = f.doc("A", "𝟡 " + List(70) { "Lamp" }.joinToString(" "))
            f.wholeChunks("chunk/A", unit)
            val hit = f.ask("A", "lAmP lamp", vectorBoost = false).chunks.single()

            hit.wire()["matches"] shouldBe
                JsonArray(
                    List(64) { i ->
                        val start = 2 + i * 5
                        match(unit.id, start, start + 4, "lAmP")
                    },
                )
        }

        test("SC-C52 uses one aligned query RPC and literal fallback for unknown slots and old rows") {
            val query = "PSY 4 2"
            val requests = mutableListOf<BatchLemmatizeRequest>()
            val name = InProcessServerBuilder.generateName()
            val server =
                InProcessServerBuilder
                    .forName(name)
                    .directExecutor()
                    .addService(
                        object : NlpServiceGrpc.NlpServiceImplBase() {
                            override fun batchLemmatize(
                                request: BatchLemmatizeRequest,
                                observer: StreamObserver<BatchLemmatizeResponse>,
                            ) {
                                requests += request
                                val reply =
                                    BatchLemmatizeResponse
                                        .newBuilder()
                                        .addResults(LemmaList.newBuilder().addAllLemmas(listOf("pes", "4", "2")))
                                if (request.includeWordAlignment) {
                                    reply.addWordAlignments(
                                        NlpWordLemmaAlignment
                                            .newBuilder()
                                            .setVersion(1)
                                            .setContentHash(contentHashOf(query))
                                            .addSlots(
                                                NlpWordLemmaSlot
                                                    .newBuilder()
                                                    .setStart(0)
                                                    .setEnd(3)
                                                    .setLemma("pes"),
                                            ).addSlots(NlpWordLemmaSlot.newBuilder().setStart(4).setEnd(5))
                                            .addSlots(NlpWordLemmaSlot.newBuilder().setStart(6).setEnd(7)),
                                    )
                                }
                                observer.onNext(reply.build())
                                observer.onCompleted()
                            }
                        },
                    ).build()
                    .start()
            val channel = InProcessChannelBuilder.forName(name).directExecutor().build()
            try {
                GrpcNlpClient(channel, ownsChannel = true).use { client ->
                    val f = Fx(alignedLemmatizer = NlpQueryLemmatizer(client, 5.seconds))
                    f.mart("A")
                    val text = "💡 Psům 4,2. Pes!"
                    val (aligned, legacy) = f.doc("A", text, text, lang = "cs")
                    f.wholeChunks("chunk/A", aligned, legacy)
                    val alignment =
                        WordLemmaAlignment(
                            1,
                            aligned.contentHash,
                            listOf(
                                WordLemmaSlot(2, 6, "pes"),
                                WordLemmaSlot(7, 8),
                                WordLemmaSlot(9, 10),
                                WordLemmaSlot(12, 15),
                            ),
                        )
                    f.c.ingestion.loadLemmas(
                        "words/1",
                        listOf(
                            LemmaInput(aligned.id, "pes 4,2 . pes !", "cs", wordLemmaAlignment = alignment),
                            LemmaInput(legacy.id, "pes 4,2 . pes !", "cs"),
                        ),
                    )
                    val hits = f.ask("A", query, vectorBoost = false).chunks.associateBy { it.unitId }
                    requests.single().textsList shouldBe listOf(query)
                    requests.single().includeWordAlignment shouldBe true
                    hits.getValue(aligned.id).wire()["matches"] shouldBe
                        JsonArray(
                            listOf(
                                match(aligned.id, 2, 6, "PSY"),
                                match(aligned.id, 7, 8, "4"),
                                match(aligned.id, 9, 10, "2"),
                            ),
                        )
                    hits.getValue(legacy.id).wire()["matches"] shouldBe
                        JsonArray(listOf(match(legacy.id, 7, 8, "4"), match(legacy.id, 9, 10, "2")))
                }
            } finally {
                server.shutdownNow()
            }
        }

        test("SC-C52 folds a written match without changing its unit offsets or query spelling") {
            val f = Fx()
            f.mart("A")
            val (unit) = f.doc("A", "😀 Straße Lamp")
            f.wholeChunks("chunk/A", unit)
            val hit = f.ask("A", "STRASSE lamp", vectorBoost = false).chunks.single()

            hit.wire()["matches"] shouldBe
                JsonArray(listOf(match(unit.id, 2, 8, "STRASSE"), match(unit.id, 9, 13, "lamp")))
        }

        test("SC-C52 keeps unrelated format characters outside the written query term") {
            val f = Fx()
            f.mart("A")
            val (unit) = f.doc("A", "😀 12 lamp")
            f.wholeChunks("chunk/A", unit)
            val expected = JsonArray(listOf(match(unit.id, 2, 4, "12"), match(unit.id, 5, 9, "lamp")))

            for (query in listOf("Café \u060012 lamp", "Cafe\u0301 \u060012 lamp")) {
                val hit = f.ask("A", query, vectorBoost = false).chunks.single()
                hit.wire()["matches"] shouldBe expected
            }
        }

        test("mmr: 0.5 drops a near-duplicate for a different chunk") {
            val f = Fx()
            f.mart("A")
            val (a, b, c) =
                f.doc(
                    "A",
                    "Headphones come in black and white.",
                    "Headphones come in black and white!",
                    "Headphones weigh little.",
                )
            f.wholeChunks("chunk/A", a, b, c)
            f.embedAll()
            val k2 = ProfileOverrides(k = 2)

            f.ask("A", "headphones black", profile = k2).chunks.map { it.unitId } shouldContainExactly
                listOf(a.id, b.id)
            f.ask("A", "headphones black", profile = k2.copy(mmr = JsonPrimitive(0.5))).chunks.map {
                it.unitId
            } shouldContainExactly
                listOf(a.id, c.id)
        }

        test(
            "rerank: off calls no reranker; an unregistered family is 422 retrieval/rerank-unavailable; a registered one reorders the pool",
        ) {
            var calls = 0
            val reverse =
                RerankPort { _, pool: List<Fused> ->
                    calls++
                    pool.reversed()
                }
            val f = Fx(rerankers = mapOf("cross" to reverse))
            f.mart("A")
            val (a, b) = f.doc("A", "Shipping took two days.", "Shipping")
            f.wholeChunks("chunk/A", a, b)

            val off = f.ask("A", "shipping took", vectorBoost = false)
            calls shouldBe 0
            off.chunks.map { it.unitId } shouldContainExactly listOf(a.id, b.id)

            val refused =
                shouldThrow<RetrievalRefusedException> {
                    f.ask(
                        "A",
                        "shipping",
                        profile = ProfileOverrides(rerank = "colbert"),
                    )
                }
            refused.status shouldBe 422
            refused.slug shouldBe "retrieval/rerank-unavailable"

            val reranked =
                f.ask(
                    "A",
                    "shipping took",
                    profile = ProfileOverrides(rerank = "cross"),
                    vectorBoost = false,
                )
            calls shouldBe 1
            reranked.chunks.map { it.unitId } shouldContainExactly listOf(b.id, a.id)
        }

        test("a call's k wins over the mart's retrieval_profile, which wins over docwh.store.retrieval.*") {
            val f = Fx()
            f.mart("plain")
            f.mart("five", ProfileOverrides(k = 5))
            val texts = (1..10).map { "Shipping note $it." }.toTypedArray()
            listOf("plain", "five").forEach { m -> f.wholeChunks("chunk/$m", *f.doc(m, *texts).toTypedArray()) }

            f.ask("plain", "shipping", vectorBoost = false).chunks.size shouldBe 8
            f.ask("five", "shipping", vectorBoost = false).chunks.size shouldBe 5
            f.ask("five", "shipping", profile = ProfileOverrides(k = 3), vectorBoost = false).chunks.size shouldBe 3
        }

        test("a Czech question finds a section through its lemmas: prodejnách → prodejna") {
            val lemmas = mapOf("prodejnách" to "prodejna")
            val f =
                Fx(lemmatizer = { q ->
                    HybridFusion
                        .tokens(q)
                        .mapNotNull { lemmas[it] }
                        .joinToString(" ")
                        .ifBlank { null }
                })
            val plain = Fx()
            listOf(f, plain).forEach { x ->
                x.mart("A")
                val (u) = x.doc("A", "Byl jsem v prodejně.", lang = "cs")
                x.wholeChunks("chunk/A", u)
                x.c.ingestion.loadLemmas("lemmas/1", listOf(LemmaInput(u.id, "být já v prodejna", "cs", "nlp:test@1")))
            }
            f.ask("A", "prodejnách", vectorBoost = false).chunks.size shouldBe 1
            plain.ask("A", "prodejnách", vectorBoost = false).chunks.shouldBeEmpty()
        }

        test(
            "NO_GROUNDING below min-score — unless a named concept is mentioned in the mart; an unknown mart is empty",
        ) {
            val f = Fx(minScore = 0.99)
            f.mart("A")
            f.c.mirror("cn.NegativeReview")
            val (u) = f.doc("A", "Shipping took two days.")
            f.wholeChunks("chunk/A", u)
            f.mention(u, "took", "cn.NegativeReview")
            f.embedAll()

            val thin = f.ask("A", "lamp")
            thin.grounded shouldBe false
            thin.chunks.shouldBeEmpty()
            f.ask("A", "lamp", conceptIds = listOf("cn.NegativeReview")).chunks.map { it.unitId } shouldContainExactly
                listOf(u.id)
            f.ask("ghost", "shipping").let {
                it.grounded shouldBe false
                it.chunks.shouldBeEmpty()
            }
        }

        test("a hub concept cannot ground an answer on its own; a concept at or above the floor can") {
            val f = Fx(minScore = 0.99)
            f.mart("A")
            f.c.mirror("cn.Item", "cn.HeldOrder")
            // cn.Item: 3 of the mart's 5 nodes (specificity 0.55, a hub); cn.HeldOrder: 1 (1.0)
            val units =
                f.doc(
                    "A",
                    "The lamp is on hold.",
                    "The lamp is black.",
                    "The fan is white.",
                    "Shipping took days.",
                )
            f.wholeChunks("chunk/A", *units.toTypedArray())
            val (held, black, white) = units
            f.mention(held, "lamp", "cn.Item")
            f.mention(black, "lamp", "cn.Item")
            f.mention(white, "fan", "cn.Item")
            f.mention(held, "hold", "cn.HeldOrder")

            // "lamp zebra": half the question's words, a recall relevance of 0.5 — below min-score
            val hub = f.ask("A", "lamp zebra", conceptIds = listOf("cn.Item"), vectorBoost = false)
            hub.grounded shouldBe false
            hub.chunks.shouldBeEmpty()
            val held1 = f.ask("A", "lamp zebra", conceptIds = listOf("cn.HeldOrder"), vectorBoost = false)
            held1.grounded shouldBe true
            held1.chunks.first().unitId shouldBe held.id
        }

        test("a vector plane that fails degrades to keyword + graph, and is counted by the failure's class") {
            val f = Fx()
            f.mart("A")
            val (u) = f.doc("A", "The headphones broke after a week.")
            f.wholeChunks("chunk/A", u)
            f.embedAll()
            val meters = SimpleMeterRegistry()
            val gatewayDown =
                object : EmbeddingsPort {
                    override suspend fun embed(texts: List<String>): EmbedResult = throw IllegalStateException("429")
                }

            val r = runBlocking { f.c.contextOf(gatewayDown, meters = meters).getContext(ContextQuery("A", "broke")) }

            r.chunks.map { it.unitId } shouldContainExactly listOf(u.id)
            r.chunks.single().lead shouldBe RetrievalLead.KEYWORD
            meters.counter(ContextService.VECTOR_FAILURES, "reason", "IllegalStateException").count() shouldBe 1.0
            f.ask("A", "broke") // the working plane counts nothing
            meters.find(ContextService.VECTOR_FAILURES).counters().sumOf { it.count() } shouldBe 1.0
        }

        test("a cancelled retrieval is not a vector failure: the cancellation propagates and nothing is counted") {
            val f = Fx()
            f.mart("A")
            val (u) = f.doc("A", "The headphones broke after a week.")
            f.wholeChunks("chunk/A", u)
            val meters = SimpleMeterRegistry()
            val embedding = CompletableDeferred<Unit>()
            val hanging =
                object : EmbeddingsPort {
                    override suspend fun embed(texts: List<String>): EmbedResult {
                        embedding.complete(Unit)
                        awaitCancellation()
                    }
                }

            runBlocking {
                val call =
                    async(Dispatchers.Default) {
                        f.c.contextOf(hanging, meters = meters).getContext(ContextQuery("A", "broke"))
                    }
                embedding.await() // the vector plane is mid-embed
                call.cancel()
                shouldThrow<CancellationException> { call.await() }
            }
            meters.find(ContextService.VECTOR_FAILURES).counters().sumOf { it.count() } shouldBe 0.0
        }

        test("findSimilar is cosine order whatever the mart's profile, and returns only what the vector plane found") {
            val f = Fx()
            f.mart("A", ProfileOverrides(mmr = JsonPrimitive(0.3), parentReturn = true))
            val (u1, u2) = f.doc("A", "Headphones broke. Headphones broke again.", "Headphones in black.")
            val (c1, c2) =
                f.chunks(
                    "chunk/A",
                    RunVisibility.ACTIVE,
                    FAMILY,
                    Triple(u1, 0, 17),
                    Triple(u1, 18, cp(u1.contentText)),
                )
            val (c3) = f.wholeChunks("chunk/A2", u2)
            f.embedAll()
            // a chunk loaded after the embed: u2's sibling with no vector, which the vector plane cannot have found
            val (late) = f.wholeChunks("chunk/late", u2)

            val similar =
                runBlocking { f.context.findSimilar("A", "headphones broke", nodeKinds = setOf("chunk")) }.chunks
            // MMR (λ 0.3) would push c2, c1's twin, behind c3; parentReturn would drop it; neither applies here
            similar.map { it.chunkId } shouldContainExactly listOf(c1, c2, c3)
            similar.map { it.chunkId } shouldNotContain late
            f
                .ask("A", "headphones broke")
                .chunks
                .map { it.unitId }
                .distinct() shouldBe
                listOf(u1.id, u2.id) // getContext still takes the mart's profile
        }

        test("findSimilar keeps to the node kinds asked: chunk, page, or both") {
            val f = Fx()
            f.mart("A")
            val (u) = f.doc("A", "Headphones broke.")
            f.wholeChunks("chunk/A", u)
            val page =
                f.c.pageLoad
                    .loadPages(
                        "A",
                        listOf(PageLoad(0, "SUMMARY", "Headphones", "Headphones broke.", listOf(u.id))),
                        emptyList(),
                    ).single()
            f.embedAll()

            fun similar(kinds: Set<String>): List<RetrievedChunk> =
                runBlocking {
                    f.context.findSimilar("A", "headphones", nodeKinds = kinds)
                }.chunks
            similar(setOf("chunk")).map { it.unitId } shouldContainExactly listOf(u.id)
            similar(setOf("page")).map { it.pageId } shouldContainExactly listOf(page)
            similar(emptySet()).size shouldBe 2
            similar(setOf("chunk")).single().let {
                it.lead shouldBe RetrievalLead.VECTOR
                it.wire().containsKey("matchKind") shouldBe false
                it.wire().containsKey("matches") shouldBe false
            }
            shouldThrow<IllegalArgumentException> { similar(setOf("unit")) }
        }

        test(
            "findSimilar answers each hit's cosine, not normalized to the best hit; getContext's " +
                "score stays fused and max-normalized",
        ) {
            // integer vectors with integer norms, so each cosine is an exact double: 21/50 and 31/100
            val query = "Which lamp suits a desk?"
            val vectors =
                mapOf(
                    query to floatArrayOf(1f, 0f, 0f, 0f, 0f),
                    "Lamp\n\nA lamp for a desk." to floatArrayOf(21f, 45f, 5f, 3f, 0f),
                    "Fan\n\nA fan for a room." to floatArrayOf(31f, 95f, 3f, 2f, 1f),
                )
            val fixed =
                object : EmbeddingsPort {
                    override suspend fun embed(texts: List<String>) =
                        EmbedResult(texts.map { vectors.getValue(it) }, "fixed", "1", 5)
                }
            val f = Fx()
            f.mart("A")
            val (u) = f.doc("A", "Lamps and fans.")
            val (lamp, fan) =
                f.c.pageLoad.loadPages(
                    "A",
                    listOf(
                        PageLoad(0, "SUMMARY", "Lamp", "A lamp for a desk.", listOf(u.id)),
                        PageLoad(1, "SUMMARY", "Fan", "A fan for a room.", listOf(u.id)),
                    ),
                    emptyList(),
                )
            runBlocking {
                PageEmbeddingService(
                    f.c.relational,
                    f.c.annotations,
                    f.c.vector,
                    fixed,
                    f.c.tx,
                ).backfillPages()
            }
            val context = f.c.contextOf(fixed)

            val similar = runBlocking { context.findSimilar("A", query, nodeKinds = setOf("page")) }.chunks
            similar.map { it.pageId } shouldContainExactly listOf(lamp, fan)
            similar.map { it.score } shouldContainExactly listOf(0.42, 0.31) // not 1.0 and 0.31/0.42
            // getContext on the same pages, vector plane alone: the fused, max-normalized score
            val vectorOnly = ProfileOverrides(weights = WeightsOverride(graph = 0.0, vector = 1.0, keyword = 0.0))
            runBlocking { context.getContext(ContextQuery("A", query, profile = vectorOnly)) }
                .chunks
                .filter { it.pageId != null }
                .map { it.score } shouldContainExactly listOf(1.0, 0.31 / 0.42)
        }
    })

private const val FAMILY = "chunk-recursive"

/** The ACTIVE embed run [ContextServiceV2Spec]'s live chunk vectors are written under. */
private const val LIVE_EMBED = "embed/live"

private fun cp(s: String) = s.codePointCount(0, s.length)

private fun RetrievedChunk.wire() = Json.encodeToJsonElement(toDto()).jsonObject

private fun match(
    unitId: Long,
    start: Int,
    end: Int,
    term: String,
) = buildJsonObject {
    put("unitId", unitId)
    put("start", start)
    put("end", end)
    put("term", term)
}
