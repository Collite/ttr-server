// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.adapters

import com.zaxxer.hikari.HikariDataSource
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.annotation.Tags
import io.kotest.core.extensions.ApplyExtension
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.longs.shouldBeLessThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import org.tatrman.docwh.store.adapters.age.AgeGraphAdapter
import org.tatrman.docwh.store.adapters.age.AgeSession
import org.tatrman.docwh.store.adapters.annotation.NewAnnotation
import org.tatrman.docwh.store.adapters.exposed.ExposedAnnotationAdapter
import org.tatrman.docwh.store.adapters.exposed.ExposedConceptAdapter
import org.tatrman.docwh.store.adapters.exposed.ExposedNotebookAdapter
import org.tatrman.docwh.store.adapters.exposed.ExposedRelationalAdapter
import org.tatrman.docwh.store.adapters.exposed.ExposedTransactor
import org.tatrman.docwh.store.adapters.graph.GraphConcept
import org.tatrman.docwh.store.adapters.graph.GraphEdgeKind
import org.tatrman.docwh.store.adapters.graph.GraphNodeRef
import org.tatrman.docwh.store.adapters.notebook.NewNotebook
import org.tatrman.docwh.store.adapters.relational.NewPage
import org.tatrman.docwh.store.adapters.relational.NewSource
import org.tatrman.docwh.store.adapters.relational.NewUnit
import org.tatrman.docwh.store.concepts.ConceptMirror
import org.tatrman.docwh.store.concepts.ConceptSnapshot
import org.tatrman.docwh.store.concepts.ConceptSource
import org.tatrman.docwh.store.concepts.SourcedConcept
import org.tatrman.docwh.store.corpus.ConceptRecord
import org.tatrman.docwh.store.corpus.ConceptStatus
import org.tatrman.docwh.store.corpus.SpanRecord
import org.tatrman.docwh.store.corpus.UnitKind
import org.tatrman.docwh.store.service.AnnotationInput
import org.tatrman.docwh.store.service.AnnotationLoadService
import org.tatrman.docwh.store.service.BrowseService
import org.tatrman.docwh.store.service.ConceptRefInput
import org.tatrman.docwh.store.service.LoadRefusedException
import org.tatrman.docwh.store.service.PageLoad
import org.tatrman.docwh.store.service.PageLoadService
import org.tatrman.docwh.store.service.ReadScope
import org.tatrman.docwh.store.service.TraverseInput
import org.tatrman.dx.protocol.RunVisibility

/**
 * `MENTIONS` written by the annotation load on the AGE arm, in the transaction of the rows: an ACTIVE
 * load links its mentions (with their span), a refused batch and a failing transaction leave the graph as it was, and
 * a promote moves the edges from the old run to the new — `relateAll` and `unrelateAll` on AGE, inside Exposed's
 * transaction. the mirror links a concept it learns late, and `/traverse`'s width bound holds on
 * AGE, where the widest walk it allows runs as one `UNION` query (F4).
 */
@ApplyExtension(DocwhImageGate::class)
@Tags("component")
class AgeMentionsSpec :
    FunSpec({
        val pg = DocwhPg.container()
        lateinit var ds: HikariDataSource
        lateinit var tx: ExposedTransactor
        val relational = ExposedRelationalAdapter()
        val annotations = ExposedAnnotationAdapter()
        val concepts = ExposedConceptAdapter()
        val graph = AgeGraphAdapter(AgeSession())
        lateinit var load: AnnotationLoadService
        val review = GraphNodeRef.concept("cn.Review")
        var unitId = 0L

        beforeSpec {
            pg.start()
            DocwhPg.provision(pg)
            val (d, db) = DocwhPg.appDatabase(pg)
            ds = d
            tx = ExposedTransactor(db)
            load = AnnotationLoadService(relational, annotations, tx, graph, concepts).also { it.upsertEngineTypes() }
            tx.inTransaction {
                concepts.upsert(
                    listOf(ConceptRecord("cn.Review", "event", mapOf("en" to "review"), ConceptStatus.PROMOTED, "s1")),
                )
                graph.upsertConcept(GraphConcept("cn.Review", "event", mapOf("en" to "review"), "PROMOTED", "s1"))
                val s = relational.insertSource(NewSource(title = "Recenze"))
                unitId =
                    relational
                        .insertUnits(
                            s.id,
                            listOf(NewUnit(-1, null, 0, UnitKind.SECTION, "Sluchátka jsou skvělá.")),
                        ).single()
                        .id
            }
        }
        afterSpec {
            ds.close()
            pg.stop()
        }

        fun mention(
            start: Int,
            concept: String = "cn.Review",
        ) = AnnotationInput(
            NewAnnotation(
                unitId,
                listOf(SpanRecord(unitId, start, start + 3)),
                "Mention",
                """{"concept":"$concept","surface":"x"}""",
                "cz-mentions",
                confidence = 0.75,
            ),
        )

        fun linked() =
            tx
                .inTransaction {
                    graph.incoming(
                        review,
                        setOf(GraphEdgeKind.MENTIONS),
                    )
                }.map { it.properties["annotation_id"] }

        test("an ACTIVE load writes one MENTIONS edge per mention, with its span, in the load's transaction") {
            val r = load.load("age/1", RunVisibility.ACTIVE, listOf(mention(0), mention(4)))
            r.mentionsLinked shouldBe 2
            val edges = tx.inTransaction { graph.incoming(review, setOf(GraphEdgeKind.MENTIONS)) }
            edges.map { it.from }.toSet() shouldBe setOf(GraphNodeRef(GraphNodeRef.UNIT, unitId))
            edges.map { it.properties } shouldContainExactlyInAnyOrder
                r.ids.mapIndexed { i, id ->
                    mapOf(
                        "annotation_id" to id,
                        "span_unit_id" to unitId,
                        "span_start" to (i * 4).toLong(),
                        "span_end" to (i * 4 + 3).toLong(),
                        "confidence" to 0.75,
                        "producer" to "cz-mentions",
                    )
                }
        }

        test("a refused batch, and a transaction that fails after the load, leave no edge") {
            val before = linked()
            shouldThrow<LoadRefusedException> {
                // a Mention without its surface
                val invalid = mention(0).let { it.copy(annotation = it.annotation.copy(payloadJson = "{}")) }
                load.load("age/2", RunVisibility.ACTIVE, listOf(mention(0), invalid))
            }
            linked() shouldBe before
            shouldThrow<IllegalStateException> {
                tx.inTransaction {
                    load.load("age/3", RunVisibility.ACTIVE, listOf(mention(8)))
                    error("the caller's transaction fails after the load")
                }
            }
            linked() shouldBe before
            tx.inTransaction { annotations.runState("age/3") } shouldBe null
        }

        test("a promote moves the edges from the old run to the new one") {
            val old = load.load("age/c1", RunVisibility.CANDIDATE, listOf(mention(10)))
            linked().contains(old.ids.single()) shouldBe false
            load.supersede(null, "age/c1")
            linked().contains(old.ids.single()) shouldBe true
            val new = load.load("age/c2", RunVisibility.CANDIDATE, listOf(mention(12)))
            load.supersede("age/c1", "age/c2")
            linked().contains(old.ids.single()) shouldBe false
            linked().contains(new.ids.single()) shouldBe true
        }

        test("an unknown concept: no edge and no node on AGE") {
            val r = load.load("age/4", RunVisibility.ACTIVE, listOf(mention(0, "cn.Ghost")))
            r.mentionsLinked shouldBe 0
            tx.inTransaction { graph.concept("cn.Ghost") } shouldBe null
            tx.inTransaction { graph.allNodes() }.filter { it.qname == "cn.Ghost" }.shouldBeEmpty()
        }

        test("a refresh that brings a concept links its active mentions and pages on AGE") {
            val notebooks = ExposedNotebookAdapter()
            tx.inTransaction { notebooks.create(NewNotebook("nb-late", "Mart", "u")) }
            val r = load.load("age/late", RunVisibility.ACTIVE, listOf(mention(0, "cn.LateAge")))
            r.mentionsLinked shouldBe 0
            load.load("age/late-candidate", RunVisibility.CANDIDATE, listOf(mention(4, "cn.LateAge")))
            val page =
                PageLoadService(relational, graph, notebooks, tx, concepts)
                    .loadPages(
                        "nb-late",
                        listOf(
                            PageLoad(
                                0,
                                "CONCEPT",
                                "Late",
                                "# Late",
                                listOf(unitId),
                                ConceptRefInput("concept", "cn.LateAge", "Late", "cn.LateAge"),
                            ),
                        ),
                        emptyList(),
                    ).single()
            val source =
                object : ConceptSource {
                    override suspend fun snapshot(snapshotId: String?) =
                        ConceptSnapshot(
                            "age-late-1",
                            listOf(
                                SourcedConcept("cn.Review", "event", mapOf("en" to "review")),
                                SourcedConcept("cn.LateAge", "phase", mapOf("en" to "late")),
                            ),
                        )
                }
            ConceptMirror(source, concepts, graph, annotations, relational, tx).refresh().linked shouldBe 2
            val late = GraphNodeRef.concept("cn.LateAge")
            tx.inTransaction { graph.incoming(late, setOf(GraphEdgeKind.MENTIONS)) }.map { it.properties } shouldBe
                listOf(
                    mapOf(
                        "annotation_id" to r.ids.single(),
                        "span_unit_id" to unitId,
                        "span_start" to 0L,
                        "span_end" to 3L,
                        "confidence" to 0.75,
                        "producer" to "cz-mentions",
                    ),
                )
            tx.inTransaction { graph.incoming(late, setOf(GraphEdgeKind.ABOUT)) }.map { it.from } shouldBe
                listOf(GraphNodeRef(GraphNodeRef.PAGE, page))
        }

        test("the width bound refuses on AGE as on memory; the widest walk it allows runs") {
            val browse = BrowseService(relational, ExposedNotebookAdapter(), graph, concepts, tx)
            val page =
                tx.inTransaction { relational.insertPages(listOf(NewPage("SUMMARY", "Wide", "w"))) }.single().id
            shouldThrow<LoadRefusedException> {
                browse.traverse(TraverseInput(page, null, emptySet(), 3), ReadScope.Service)
            }.slug shouldBe "traverse/too-wide"
            // a concept over every kind at 3 hops: 521 UNION branches in one cypher() call — ~0.5 s without JIT,
            // ~6.5 s when Postgres JIT-compiles them (the bound is loose: a regression, not a benchmark)
            val t0 = System.nanoTime()
            val view = browse.traverse(TraverseInput(null, "cn.Review", emptySet(), 3), ReadScope.Service)
            val ms = (System.nanoTime() - t0) / 1_000_000
            println("concept, every kind, 3 hops on AGE: $ms ms")
            view.nodes.map { it.node } shouldContain GraphNodeRef(GraphNodeRef.UNIT, unitId)
            withClue("the widest allowed walk took $ms ms — is the walk JIT-compiled again?") {
                ms shouldBeLessThan
                    5_000L
            }
        }

        test("the age arm's pool runs without JIT — on a never-used connection, and after a rollback") {
            fun jit() =
                TransactionManager.current().exec("SELECT current_setting('jit')") { rs ->
                    rs.next()
                    rs.getString(1)
                }
            // the server ships jit = on: the superuser's plain connection reads the server's setting
            DocwhPg.connect(pg).use { c ->
                c.createStatement().executeQuery("SELECT current_setting('jit')").use { rs ->
                    rs.next()
                    rs.getString(1) shouldBe "on"
                }
            }
            // a pool of ONE connection: the second transaction gets the connection the first rolled back on
            val one = DocwhPg.pool(pg, maximumPoolSize = 1)
            try {
                val oneTx = ExposedTransactor(Database.connect(one))
                oneTx.inTransaction { jit() } shouldBe "off"
                shouldThrow<IllegalStateException> {
                    oneTx.inTransaction {
                        TransactionManager.current().exec("SET LOCAL jit = on")
                        error("roll back")
                    }
                }
                oneTx.inTransaction { jit() } shouldBe "off"
            } finally {
                one.close()
            }
        }

        test("a LOAD 'age' the role may not run is the probe's answer, and the transaction lives on") {
            // the app role is not a superuser, so LOAD 'age' outside $libdir/plugins is refused (AgeSession's KDoc)
            tx.inTransaction {
                val failure = AgeSession().probe(loadAge = true)!!
                failure.load shouldBe true
                failure.message shouldContain "age"
                AgeSession().probe() shouldBe null // the preloaded AGE answers, in the same transaction
                concepts.get("cn.Review")!!.qname shouldBe "cn.Review"
            }
        }
    })
