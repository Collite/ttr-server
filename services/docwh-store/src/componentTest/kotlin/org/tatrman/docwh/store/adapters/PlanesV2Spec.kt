// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.adapters

import com.typesafe.config.ConfigFactory
import com.zaxxer.hikari.HikariDataSource
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.annotation.Tags
import io.kotest.core.extensions.ApplyExtension
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.doubles.plusOrMinus
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import org.tatrman.docwh.store.CorpusServices
import org.tatrman.docwh.store.CorpusStores
import org.tatrman.docwh.store.adapters.annotation.AnnotationFilter
import org.tatrman.docwh.store.adapters.annotation.NewAnnotation
import org.tatrman.docwh.store.adapters.annotation.TypeSelector
import org.tatrman.docwh.store.adapters.exposed.ExposedAnnotationAdapter
import org.tatrman.docwh.store.adapters.exposed.ExposedConceptAdapter
import org.tatrman.docwh.store.adapters.exposed.ExposedGraphAdapter
import org.tatrman.docwh.store.adapters.exposed.ExposedNotebookAdapter
import org.tatrman.docwh.store.adapters.exposed.ExposedRelationalAdapter
import org.tatrman.docwh.store.adapters.exposed.ExposedTransactor
import org.tatrman.docwh.store.adapters.exposed.PgVectorAdapter
import org.tatrman.docwh.store.adapters.exposed.PostgresFullTextAdapter
import org.tatrman.docwh.store.adapters.fulltext.FullTextQuery
import org.tatrman.docwh.store.adapters.notebook.NewNotebook
import org.tatrman.docwh.store.adapters.relational.NewPage
import org.tatrman.docwh.store.adapters.relational.NewSource
import org.tatrman.docwh.store.adapters.relational.NewUnit
import org.tatrman.docwh.store.adapters.vector.NodeVectorRecord
import org.tatrman.docwh.store.apiModule
import org.tatrman.docwh.store.corpus.SpanRecord
import org.tatrman.docwh.store.corpus.UnitKind
import org.tatrman.docwh.store.corpus.UnitRecord
import org.tatrman.docwh.store.corpus.WordLemmaAlignment
import org.tatrman.docwh.store.corpus.WordLemmaSlot
import org.tatrman.docwh.store.embeddings.EmbedResult
import org.tatrman.docwh.store.embeddings.EmbeddingsPort
import org.tatrman.docwh.store.model.MetadataSingle
import org.tatrman.docwh.store.retrieval.QueryLemmas
import org.tatrman.docwh.store.retrieval.QueryLemmatizer
import org.tatrman.docwh.store.service.AnnotationInput
import org.tatrman.docwh.store.service.AnnotationLoadService
import org.tatrman.docwh.store.service.DocumentQueryService
import org.tatrman.docwh.store.service.IngestionService
import org.tatrman.docwh.store.service.LemmaInput
import org.tatrman.docwh.store.service.QuerySpec
import org.tatrman.dx.protocol.RunVisibility

/**
 * The v2 planes as Postgres runs them on the `docwh-postgres` image:
 *  - V7/V8: a unit's full text follows its language (Czech over its text and lemmas, English stemmed), pages are searchable, a
 *    mart's `retrieval_profile` defaults to `{}`, a vector's node kind is `chunk` or `page`;
 *  - full text: `prodejnách` (lemmatized `prodejna`) finds a Czech unit whose lemmas hold it, `stores` finds `store`,
 *    and retrieval's any-term query finds what the all-terms one does not;
 *  - pgvector: a chunk answers only while its run and its vector's run are ACTIVE and it is unsuperseded, of an asked
 *    family, in the mart; a page while its vector's run is ACTIVE and it is in the mart; the producers are bound;
 *  - the worklists (`unitsNeedingLemmas`, also to relemmatize; `legacyPageIdsAfter`; the annotation filter's unit ids) and a
 *    concept-led `getContext` + `/load/vectors` through the routes `main` serves.
 */
@ApplyExtension(DocwhImageGate::class)
@Tags("component")
class PlanesV2Spec :
    FunSpec({
        val pg = DocwhPg.container()
        lateinit var ds: HikariDataSource
        lateinit var tx: ExposedTransactor
        val relational = ExposedRelationalAdapter()
        val annotations = ExposedAnnotationAdapter()
        val notebooks = ExposedNotebookAdapter()
        val graph = ExposedGraphAdapter()
        val fullText = PostgresFullTextAdapter()
        val vector = PgVectorAdapter()
        lateinit var load: AnnotationLoadService
        lateinit var ingestion: IngestionService

        beforeSpec {
            pg.start()
            DocwhPg.provision(pg)
            val (d, db) = DocwhPg.appDatabase(pg)
            ds = d
            tx = ExposedTransactor(db)
            load =
                AnnotationLoadService(
                    relational,
                    annotations,
                    tx,
                    graph,
                    ExposedConceptAdapter(),
                ).also { it.upsertEngineTypes() }
            ingestion = IngestionService(relational, fullText, notebooks, graph, annotations, tx)
        }
        afterSpec {
            ds.close()
            pg.stop()
        }

        fun mart(id: String) = tx.inTransaction { notebooks.get(id) ?: notebooks.create(NewNotebook(id, id, "u")) }

        fun doc(
            mart: String,
            vararg sections: Pair<String, String?>,
        ): List<UnitRecord> {
            mart(mart)
            val tree =
                listOf(NewUnit(-1, null, 0, UnitKind.DOCUMENT, "")) +
                    sections.mapIndexed { i, (t, lang) ->
                        NewUnit(
                            -(i + 2L),
                            -1,
                            i,
                            UnitKind.SECTION,
                            t,
                            lang?.let { mapOf("lang" to MetadataSingle(it)) } ?: emptyMap(),
                        )
                    }
            return ingestion.loadTree(mart, NewSource(title = "D"), tree).units.filter { it.kind == UnitKind.SECTION }
        }

        fun chunk(
            run: String,
            visibility: RunVisibility,
            unit: UnitRecord,
            producer: String = "chunk-recursive",
            end: Int = 4,
        ): Long =
            load
                .load(
                    run,
                    visibility,
                    listOf(
                        AnnotationInput(
                            NewAnnotation(
                                unit.id,
                                listOf(SpanRecord(unit.id, 0, end)),
                                "Chunk",
                                """{"ordinal":0,"strategy":"s"}""",
                                producer,
                            ),
                        ),
                    ),
                ).ids
                .single()

        fun v(seed: Int) = FloatArray(1536).also { it[seed] = 1f }

        fun search(
            text: String,
            lemmas: String? = null,
            anyTerm: Boolean = false,
        ) = tx
            .read {
                fullText.search(FullTextQuery(text = text, lemmas = lemmas, anyTerm = anyTerm, limit = 20), null)
            }.map { it.partId }

        test(
            "V7/V8: Czech units index their text and lemmas, English ones stem — prodejnách (lemma prodejna), prodejně and store find theirs",
        ) {
            val (cz) = doc("ft", "Byl jsem v prodejně." to "cs")
            val (en) = doc("ft", "Both stores open at nine." to "en")
            val (none) = doc("ft", "Prodejna bez jazyka." to null)
            ingestion.loadLemmas("lemmas/ft", listOf(LemmaInput(cz.id, "být já v prodejna", "cs", "nlp:test@1")))

            // the lemma matches the Czech unit's lemmas — and, as written, the unit with no language that holds it
            search("prodejnách", lemmas = "prodejna").toSet() shouldBe setOf(cz.id, none.id)
            search("prodejnách").shouldBeEmpty()
            // only the English stemmer makes "stores" a "store"
            search("store") shouldContainExactly listOf(en.id)
            // a unit with no language keeps V2's rule, its words as written; the Czech one matches the base form
            search("prodejna").toSet() shouldBe setOf(none.id, cz.id)
            // V8: a lemmatized Czech unit still matches its own words as written
            search("prodejně") shouldContainExactly listOf(cz.id)
            // a word the text does not hold ("byla") is found through the lemma branch only — nlp down, nothing
            search("prodejně byla").shouldBeEmpty()
            search("prodejně byla", lemmas = "prodejna být") shouldContainExactly listOf(cz.id)
        }

        test("Postgres keeps keyword ranks and scores when nullable word slots are stored and read back") {
            val (unit, other) = doc("aligned-ft", "😤 Psům 4,2." to "cs", "Druhý pes." to "cs")
            val raw = LemmaInput(unit.id, "pes 4,2 .", "cs")
            ingestion.loadLemmas("aligned-ft/legacy", listOf(raw)) shouldBe (1 to 0)
            val queries =
                listOf(
                    FullTextQuery(text = "psí", lemmas = "pes", anyTerm = true),
                    FullTextQuery(text = "psům"),
                    FullTextQuery(text = "4,2"),
                )

            fun results() = tx.read { queries.map { fullText.search(it, setOf(unit.sourceId)) } }
            val before = results()
            before.first().map { it.partId }.toSet() shouldBe setOf(unit.id, other.id)

            val slots = listOf(WordLemmaSlot(2, 6, "pes"), WordLemmaSlot(7, 8), WordLemmaSlot(9, 10))
            val alignment = WordLemmaAlignment(1, unit.contentHash, slots)
            ingestion.loadLemmas("aligned-ft/new", listOf(raw.copy(wordLemmaAlignment = alignment))) shouldBe (1 to 0)
            val loaded = tx.read { relational.unitsByIds(listOf(unit.id)).single() }
            loaded.wordLemmaAlignment shouldBe alignment // already loaded, even outside a database transaction
            loaded.contentLemmas shouldBe raw.contentLemmas
            loaded.metadata.keys shouldBe setOf("lang", "lemmaRunId")

            // Store 0.11.19 reads and forwards the entire metadata map. Inspect the stored row through its projection.
            ds.connection.use { connection ->
                connection.prepareStatement("SELECT content_lemmas, metadata FROM units WHERE id = ?").use { read ->
                    read.setLong(1, unit.id)
                    read.executeQuery().use { row ->
                        row.next() shouldBe true
                        row.getString("content_lemmas") shouldBe raw.contentLemmas
                        Json.parseToJsonElement(row.getString("metadata")) shouldBe
                            buildJsonObject {
                                put("lang", buildJsonObject { put("value", "cs") })
                                put("lemmaRunId", buildJsonObject { put("value", "aligned-ft/new") })
                            }
                    }
                }
            }
            results() shouldBe before
        }

        test("Postgres keeps one coherent lemma update on concurrent delivery and rolls back a rejected batch") {
            val (unit, other) = doc("aligned-replay", "Psům." to "cs", "Kočkám." to "cs")
            val first =
                LemmaInput(
                    unit.id,
                    "pes .",
                    "cs",
                    wordLemmaAlignment = WordLemmaAlignment(1, unit.contentHash, listOf(WordLemmaSlot(0, 4, "pes"))),
                )
            val second = first.copy(contentLemmas = "psům .", wordLemmaAlignment = null)
            val writes =
                coroutineScope {
                    listOf(first, second)
                        .map { payload ->
                            async(Dispatchers.IO) { ingestion.loadLemmas("aligned-replay/r", listOf(payload)) }
                        }.awaitAll()
                }
            writes.toSet() shouldBe setOf(1 to 0, 0 to 1)
            val winner = if (writes.first() == (1 to 0)) first else second

            fun loaded() = tx.read { relational.getUnit(unit.id)!! }
            loaded().let {
                it.wordLemmaAlignment shouldBe winner.wordLemmaAlignment
                it.contentLemmas shouldBe winner.contentLemmas
            }
            val bad = first.copy(unitId = other.id)
            shouldThrow<org.tatrman.docwh.store.service.LoadRefusedException> {
                ingestion.loadLemmas("aligned-replay/rejected", listOf(first.copy(contentLemmas = "změněno"), bad))
            }.slug shouldBe "lemmas/alignment"
            loaded().contentLemmas shouldBe winner.contentLemmas
            loaded().wordLemmaAlignment shouldBe winner.wordLemmaAlignment
            tx.read { relational.getUnit(other.id) } shouldBe other
        }

        test(
            "V8 /query: the text as written or lemmatized, every word in one branch; nlp down → as written, counted",
        ) {
            val (cz) = doc("q8", "Byl jsem v prodejně." to "cs")
            ingestion.loadLemmas("lemmas/q8", listOf(LemmaInput(cz.id, "být já v prodejna", "cs", "nlp:test@1")))
            val meters = SimpleMeterRegistry()
            val nlp = mapOf("prodejnách" to "prodejna", "prodejnách zavřeno" to "prodejna zavřít")

            fun service(lemmatizer: QueryLemmatizer?) =
                DocumentQueryService(relational, fullText, notebooks, tx, lemmatizer, meters)

            fun lookups(result: String) = meters.counter(QueryLemmas.LOOKUPS, "result", result).count()
            val up = service { nlp[it] }
            val down = service { throw IllegalStateException("nlp: deadline exceeded") }

            up.query(QuerySpec("q8", text = "prodejnách")).map { it.id } shouldContainExactly listOf(cz.id)
            up.query(QuerySpec("q8", text = "prodejně")).map { it.id } shouldContainExactly listOf(cz.id)
            // all-terms per branch is kept: "zavřeno" is in neither the text nor the lemmas
            up.query(QuerySpec("q8", text = "prodejnách zavřeno")).shouldBeEmpty()
            lookups("ok") shouldBe 2.0
            lookups("unavailable") shouldBe 1.0 // "prodejně" has no entry in the fake nlp: null is unavailable

            down.query(QuerySpec("q8", text = "prodejnách")).shouldBeEmpty()
            down.query(QuerySpec("q8", text = "prodejně")).map { it.id } shouldContainExactly listOf(cz.id)
            lookups("unavailable") shouldBe 3.0
            service(null).query(QuerySpec("q8", text = "prodejně")).map { it.id } shouldContainExactly listOf(cz.id)
            lookups("unconfigured") shouldBe 1.0
        }

        test(
            "retrieval's any-term query finds a section holding some of the question's words; /query's all-terms one does not",
        ) {
            val (u) = doc("any", "Shipping took two days." to "en")
            search("how long did shipping take").shouldBeEmpty()
            search("how long did shipping take", anyTerm = true) shouldContainExactly listOf(u.id)
        }

        test("V7: pages are searchable by title and body; a page id filter keeps to the mart") {
            val (p1, p2) =
                tx.inTransaction {
                    relational.insertPages(
                        listOf(
                            NewPage(kind = "SUMMARY", title = "Warranty claims", contentMd = "Two cracked hinges."),
                            NewPage(kind = "SUMMARY", title = "Other", contentMd = "Hinges again."),
                        ),
                    )
                }
            tx
                .read {
                    fullText.searchPages(
                        FullTextQuery(text = "warranty"),
                        null,
                    )
                }.map { it.pageId } shouldContainExactly
                listOf(p1.id)
            tx
                .read {
                    fullText.searchPages(
                        FullTextQuery(text = "hinges"),
                        setOf(p2.id),
                    )
                }.map { it.pageId } shouldContainExactly
                listOf(p2.id)
            tx.read { relational.legacyPageIdsAfter(p1.id, 10) } shouldContainExactly listOf(p2.id)
            // a page a keyed /load/pages wrote (the pipeline's compile) is not the backfill's
            tx.inTransaction { relational.recordPageLoad("p-1.compile.doc", 0, p2.id) }
            tx.read { relational.legacyPageIdsAfter(null, 10) } shouldContainExactly listOf(p1.id)
            tx.read { relational.pagesByIds(listOf(p2.id, p1.id)) }.map { it.id } shouldContainExactly
                listOf(p1.id, p2.id)
        }

        test(
            "V7: a mart's retrieval_profile defaults to {} and is replaced whole; a vector's node kind is chunk or page",
        ) {
            mart("profiled")
            tx.read { notebooks.get("profiled")!!.retrievalProfile } shouldBe "{}"
            tx.inTransaction { notebooks.setRetrievalProfile("profiled", """{"k": 3}""") } shouldBe true
            Json.parseToJsonElement(tx.read { notebooks.get("profiled")!!.retrievalProfile }) shouldBe
                Json.parseToJsonElement("""{"k":3}""")
            tx.inTransaction { notebooks.setRetrievalProfile("ghost", "{}") } shouldBe false
            shouldThrow<Exception> {
                DocwhPg.connect(pg, DocwhPg.APP_DB, DocwhPg.APP_ROLE).use { c ->
                    c.createStatement().execute(
                        "INSERT INTO doc_vectors(node_kind, node_id, model_id, model_version, embedding, run_id) " +
                            "VALUES ('unit', 1, 'm', '1', array_fill(0::real, ARRAY[1536])::vector, 'r')",
                    )
                }
            }.message shouldContain "doc_vectors_node_kind_check"
        }

        test(
            "pgvector: ACTIVE runs only, unsuperseded chunks of an asked family in the mart, pages in the mart; producers bound",
        ) {
            val (u) = doc("vec", "Alpha beta." to null)
            val (w) = doc("vec-other", "Gamma." to null)
            val active = chunk("vec/chunks", RunVisibility.ACTIVE, u)
            val candidate = chunk("vec/rechunk", RunVisibility.CANDIDATE, u)
            val sentence = chunk("vec/sentence", RunVisibility.ACTIVE, u, producer = "chunk-sentence")
            val elsewhere = chunk("vec/other", RunVisibility.ACTIVE, w)
            val page =
                tx.inTransaction {
                    relational.insertPages(listOf(NewPage(kind = "SUMMARY", title = "P", contentMd = "p"))).single()
                }
            load.load("vec/embed-pages", RunVisibility.ACTIVE, emptyList())
            load.load("vec/embed-next", RunVisibility.CANDIDATE, emptyList())
            tx.inTransaction {
                vector.upsert(
                    listOf(
                        NodeVectorRecord(NodeVectorRecord.CHUNK, active, v(0), "m", "1", "vec/chunks"),
                        NodeVectorRecord(NodeVectorRecord.CHUNK, candidate, v(0), "m", "1", "vec/rechunk"),
                        NodeVectorRecord(NodeVectorRecord.CHUNK, sentence, v(0), "m", "1", "vec/sentence"),
                        NodeVectorRecord(NodeVectorRecord.CHUNK, elsewhere, v(0), "m", "1", "vec/other"),
                        NodeVectorRecord(NodeVectorRecord.PAGE, page.id, v(0), "m", "1", "vec/embed-pages"),
                        NodeVectorRecord(NodeVectorRecord.CHUNK, active, v(1), "m", "2", "vec/embed-next"),
                        // a candidate chunk under an ACTIVE embed run: the chunk's own run keeps it out
                        NodeVectorRecord(NodeVectorRecord.CHUNK, candidate, v(0), "m", "3", "vec/embed-pages"),
                    ),
                )
            }
            val family = setOf("chunk-recursive")

            fun knn(
                kinds: Set<String> = NodeVectorRecord.KINDS,
                sources: Set<Long>? = setOf(u.sourceId),
                pages: Set<Long>? = setOf(page.id),
                producers: Set<String>? = family,
                version: String = "1",
            ) = tx
                .read { vector.knn(v(0), "m", version, 10, kinds, sources, pages, producers) }
                .map {
                    it.nodeKind to
                        it.nodeId
                }.toSet()

            knn() shouldBe setOf("chunk" to active, "page" to page.id)
            knn(producers = null) shouldBe setOf("chunk" to active, "chunk" to sentence, "page" to page.id)
            knn(sources = null, pages = emptySet()) shouldBe setOf("chunk" to active, "chunk" to elsewhere)
            knn(kinds = setOf("page")) shouldBe setOf("page" to page.id)
            knn(version = "2").shouldBeEmpty() // the candidate embed run
            knn(version = "3").shouldBeEmpty() // the candidate chunk run
            knn(producers = setOf("x' OR '1'='1")).filter { it.first == "chunk" }.shouldBeEmpty()
            tx
                .read {
                    vector.knn(
                        v(0),
                        "m",
                        "1",
                        10,
                        NodeVectorRecord.KINDS,
                        setOf(u.sourceId),
                        setOf(page.id),
                        family,
                    )
                }.single { it.nodeKind == "chunk" }
                .let {
                    it.unitId shouldBe u.id
                    it.sourceId shouldBe u.sourceId
                    it.score shouldBe (1.0 plusOrMinus 1e-9)
                }
            // an ACTIVE run's vectors, unless the caller names a run
            tx.read { vector.vectorsOf(NodeVectorRecord.CHUNK, listOf(active, candidate), "m", "1") }.keys shouldBe
                setOf(active)
            tx
                .read {
                    vector.vectorsOf(NodeVectorRecord.CHUNK, listOf(active, candidate), "m", "1", "vec/rechunk")
                }.keys shouldBe setOf(candidate)
            tx.read { vector.vectorsOf(NodeVectorRecord.CHUNK, listOf(active), "m", "1") }.getValue(active)[0] shouldBe
                1f
            tx.read { vector.embedded(NodeVectorRecord.PAGE, listOf(page.id, page.id + 1000)) } shouldBe setOf(page.id)

            load.supersede("vec/chunks", "vec/rechunk")
            knn() shouldBe setOf("chunk" to candidate, "page" to page.id)
        }

        test(
            "a CANDIDATE re-embed of a live chunk sits beside its vector — knn keeps the live one until promotion",
        ) {
            val (u) = doc("vec-f3", "Alpha beta." to null)
            val c = chunk("f3/chunks", RunVisibility.ACTIVE, u)
            load.load("f3/embed-1", RunVisibility.ACTIVE, emptyList())
            load.load("f3/embed-2", RunVisibility.CANDIDATE, emptyList())
            tx.inTransaction {
                vector.upsert(listOf(NodeVectorRecord(NodeVectorRecord.CHUNK, c, v(0), "m", "1", "f3/embed-1")))
                // the candidate embed run re-embeds the reused chunk: it used to take the row over (run_id = EXCLUDED)
                vector.upsert(listOf(NodeVectorRecord(NodeVectorRecord.CHUNK, c, v(1), "m", "1", "f3/embed-2")))
                // and a redelivery of the candidate run upserts its own row
                vector.upsert(listOf(NodeVectorRecord(NodeVectorRecord.CHUNK, c, v(1), "m", "1", "f3/embed-2")))
            }

            fun hits() =
                tx.read { vector.knn(v(0), "m", "1", 10, setOf(NodeVectorRecord.CHUNK), setOf(u.sourceId), null, null) }

            hits().single().let {
                it.nodeId shouldBe c
                it.score shouldBe (1.0 plusOrMinus 1e-9) // the live vector, v(0)
            }
            tx.read { vector.embedded(NodeVectorRecord.CHUNK, listOf(c)) } shouldBe setOf(c)
            tx.read { vector.vectorsOf(NodeVectorRecord.CHUNK, listOf(c), "m", "1") }.getValue(c)[0] shouldBe 1f
            load.supersede("f3/embed-1", "f3/embed-2")
            hits().single().let {
                it.nodeId shouldBe c
                it.score shouldBe (0.0 plusOrMinus 1e-9) // the promoted vector, v(1)
            }
            tx.read { vector.vectorsOf(NodeVectorRecord.CHUNK, listOf(c), "m", "1") }.getValue(c)[1] shouldBe 1f
            // the superseded run's vector stays stored (the artefact sweep's), out of every read
            DocwhPg.connect(pg, DocwhPg.APP_DB, DocwhPg.APP_ROLE).use { con ->
                con.createStatement().executeQuery("SELECT count(*) FROM doc_vectors WHERE node_id = $c").use {
                    it.next()
                    it.getLong(1) shouldBe 2
                }
            }
        }

        test("two ACTIVE runs' vectors of one node are one hit; a candidate's alone is not embedded") {
            val (u) = doc("vec-f3b", "Gamma delta." to null)
            val c = chunk("f3b/chunks", RunVisibility.ACTIVE, u)
            val d = chunk("f3b/other", RunVisibility.ACTIVE, u)
            load.load("f3b/embed", RunVisibility.ACTIVE, emptyList())
            load.load("f3b/embed-next", RunVisibility.CANDIDATE, emptyList())
            tx.inTransaction {
                vector.upsert(
                    listOf(
                        // the legacy embed under the chunk's own run, and the embed family under its own: both ACTIVE
                        NodeVectorRecord(NodeVectorRecord.CHUNK, c, v(0), "m", "1", "f3b/chunks"),
                        NodeVectorRecord(NodeVectorRecord.CHUNK, c, v(0), "m", "1", "f3b/embed"),
                        NodeVectorRecord(NodeVectorRecord.CHUNK, d, v(2), "m", "1", "f3b/embed-next"),
                    ),
                )
            }
            tx
                .read { vector.knn(v(0), "m", "1", 10, setOf(NodeVectorRecord.CHUNK), setOf(u.sourceId), null, null) }
                .map { it.nodeId } shouldBe listOf(c)
            tx.read { vector.embedded(NodeVectorRecord.CHUNK, listOf(c, d)) } shouldBe setOf(c)
        }

        test("a step's pages are answered in load order on a repeat that drafts others") {
            mart("pages-r3")
            val pages =
                org.tatrman.docwh.store.service.PageLoadService(
                    relational,
                    graph,
                    notebooks,
                    tx,
                    ExposedConceptAdapter(),
                )
            val drafts =
                listOf(
                    org.tatrman.docwh.store.service
                        .PageLoad(0, "SUMMARY", "Overview", "...", emptyList()),
                    org.tatrman.docwh.store.service
                        .PageLoad(1, "ENTITY", "Kaufland", "# K", emptyList()),
                )
            val first = pages.loadPages("pages-r3", drafts, emptyList(), "p-r3.compile.doc")
            first.size shouldBe 2
            // the redelivery's LLM drafted one page, worded differently: nothing is written, the first load answers
            pages.loadPages(
                "pages-r3",
                drafts.take(1).map { it.copy(title = "Summary") },
                emptyList(),
                "p-r3.compile.doc",
            ) shouldBe
                first
            // R4: the step's next attempt, its drafts all merged: no pages sent, the first load answers
            pages.loadPages("pages-r3", emptyList(), emptyList(), "p-r3.compile.doc") shouldBe first
            tx.read { relational.pagesOfLoad("p-r3.compile.doc") } shouldBe first
            tx.read { notebooks.memberCount("pages-r3") } shouldBe 2
        }

        test("the worklists: units awaiting lemmas, an annotation filter by unit ids") {
            val (cz, en, none) = doc("work", "Ahoj." to "cs", "Hello." to "en", "Bez." to null)
            val (done) = doc("work", "Hotovo." to "cs")
            ingestion.loadLemmas("lemmas/work", listOf(LemmaInput(done.id, "hotovo", "cs", "nlp:test@1")))
            // nlp found no lemmas for it: lemmatized all the same, never asked again
            val (nothing) = doc("work", "!!!" to "cs")
            ingestion.loadLemmas("lemmas/work-empty", listOf(LemmaInput(nothing.id, "", "cs", "nlp:test@1")))
            val src = setOf(cz.sourceId, done.sourceId, nothing.sourceId)
            tx
                .read {
                    relational.unitsNeedingLemmas(
                        src,
                        unlabeled = false,
                        limit = 100,
                    )
                }.map { it.id } shouldContainExactly
                listOf(cz.id)
            tx
                .read {
                    relational.unitsNeedingLemmas(
                        src,
                        unlabeled = true,
                        limit = 100,
                    )
                }.map { it.id } shouldContainExactly
                listOf(cz.id, none.id)
            tx
                .read {
                    relational.unitsNeedingLemmas(
                        src,
                        unlabeled = true,
                        limit = 1,
                    )
                }.map { it.id } shouldContainExactly
                listOf(cz.id)
            // relemmatize: the units with lemmas too, except those the run itself wrote
            tx
                .read {
                    relational.unitsNeedingLemmas(src, unlabeled = false, limit = 100, redoExceptRun = "lemmas/work")
                }.map { it.id } shouldContainExactly
                listOf(cz.id, nothing.id)
            tx
                .read {
                    relational.unitsNeedingLemmas(src, unlabeled = true, limit = 100, redoExceptRun = "lemmas/work")
                }.map { it.id } shouldContainExactly
                listOf(cz.id, none.id, nothing.id)

            val a = chunk("work/chunks", RunVisibility.ACTIVE, cz)
            chunk("work/chunks-en", RunVisibility.ACTIVE, en)
            tx
                .read {
                    annotations.list(
                        AnnotationFilter(
                            allowedSourceIds = null,
                            types = listOf(TypeSelector("Chunk")),
                            unitIds = setOf(cz.id),
                        ),
                        null,
                        10,
                    )
                }.annotations
                .map { it.id } shouldContainExactly listOf(a)
            tx
                .read {
                    annotations.list(AnnotationFilter(allowedSourceIds = null, unitIds = emptySet()), null, 10)
                }.annotations
                .shouldBeEmpty()
        }

        test(
            "through the routes main serves: a concept-led getContext over chunks, and /load/vectors feeding findSimilar",
        ) {
            val embeddings =
                object : EmbeddingsPort {
                    override suspend fun embed(texts: List<String>) = EmbedResult(texts.map { v(7) }, "fake", "1", 1536)
                }
            val config =
                ConfigFactory
                    .parseString(
                        """
                        docwh.store.storage.profile = postgres
                        docwh.store.db.url = "${DocwhPg.url(pg, DocwhPg.APP_DB)}"
                        docwh.store.db.user = ${DocwhPg.APP_ROLE}
                        docwh.store.db.password = ${DocwhPg.APP_ROLE}
                        docwh.store.service-token = svc
                        """.trimIndent(),
                    ).withFallback(ConfigFactory.load())
            val s = CorpusStores.fromConfig(config)
            val stores =
                CorpusStores(
                    s.relational,
                    s.annotations,
                    s.fullText,
                    s.notebooks,
                    s.graph,
                    s.vector,
                    embeddings,
                    s.embedConfig,
                    s.transactor,
                    s.profile,
                    s.concepts,
                )
            val services = CorpusServices.of(stores, config)
            services.conceptMirror shouldBe null
            stores.transactor.inTransaction {
                stores.concepts.upsert(
                    listOf(
                        org.tatrman.docwh.store.corpus.ConceptRecord(
                            "cn.Hinge",
                            "kind",
                            mapOf("en" to "Hinge"),
                            org.tatrman.docwh.store.corpus.ConceptStatus.PROMOTED,
                            "s1",
                        ),
                    ),
                )
                stores.graph.upsertConcept(
                    org.tatrman.docwh.store.adapters.graph
                        .GraphConcept("cn.Hinge"),
                )
            }
            val (hinge, other) = doc("route", "The hinge cracked." to "en", "Nothing to see." to "en")
            val c1 = chunk("route/chunks", RunVisibility.ACTIVE, hinge, end = 18)
            chunk("route/chunks-2", RunVisibility.ACTIVE, other)
            val mention =
                load
                    .load(
                        "route/mentions",
                        RunVisibility.ACTIVE,
                        listOf(
                            AnnotationInput(
                                NewAnnotation(
                                    hinge.id,
                                    listOf(SpanRecord(hinge.id, 4, 9)),
                                    "Mention",
                                    """{"concept":"cn.Hinge","surface":"hinge"}""",
                                    "m",
                                ),
                            ),
                        ),
                    ).ids
                    .single()
            load.load("route/embed", RunVisibility.ACTIVE, emptyList())

            suspend fun HttpClient.json(
                path: String,
                body: String,
            ): HttpResponse =
                post(path) {
                    contentType(ContentType.Application.Json)
                    header(HttpHeaders.Authorization, "Bearer svc")
                    setBody(body)
                }
            testApplication {
                application { apiModule(services) }
                val r =
                    client.json(
                        "/getContext",
                        """{"notebookId":"route","query":"nothing here","conceptSignal":{"nodes":[{"kind":"unit","id":${hinge.id},"score":1.0,"distance":1}]},"vectorBoost":false}""",
                    )
                r.status shouldBe HttpStatusCode.OK
                val first =
                    Json
                        .parseToJsonElement(r.bodyAsText())
                        .jsonObject["chunks"]!!
                        .jsonArray
                        .first()
                        .jsonObject
                first["chunkId"]!!.jsonPrimitive.long shouldBe c1
                first["lead"]!!.jsonPrimitive.content shouldBe "GRAPH"
                first["mentionIds"]!!.jsonArray.map { it.jsonPrimitive.long } shouldBe listOf(mention)
                first["citation"]!!.jsonObject["sourceRef"]!!.jsonPrimitive.content shouldBe
                    "docwh://route/${hinge.sourceId}/${hinge.id}#c0-18"

                val vec = (0 until 1536).joinToString(",", "[", "]") { if (it == 7) "1" else "0" }
                val one =
                    """{"nodeKind":"chunk","nodeId":$c1,"vector":$vec,"modelId":"fake","modelVersion":"1","runId":"route/embed"}"""
                // two vectors for one key are a 422 before the INSERT … ON CONFLICT can fail on them
                client.json("/load/vectors", """{"vectors":[$one,$one]}""").let {
                    it.status shouldBe HttpStatusCode.UnprocessableEntity
                    it.bodyAsText() shouldContain "vectors/duplicate"
                }
                client
                    .json(
                        "/load/vectors",
                        """{"vectors":[{"nodeKind":"chunk","nodeId":$c1,"vector":$vec,"modelId":"fake","modelVersion":"1","runId":"route/embed"}]}""",
                    ).status shouldBe HttpStatusCode.OK
                val similar =
                    client.json(
                        "/findSimilar",
                        """{"notebookId":"route","query":"anything","nodeKinds":["chunk"]}""",
                    )
                Json.parseToJsonElement(similar.bodyAsText()).jsonObject["chunks"]!!.jsonArray.map {
                    it.jsonObject["chunkId"]!!.jsonPrimitive.long
                } shouldBe
                    listOf(c1)
            }
        }
    })
