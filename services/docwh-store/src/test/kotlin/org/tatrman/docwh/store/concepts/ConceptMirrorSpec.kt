// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.concepts

import io.kotest.assertions.throwables.shouldThrow
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldStartWith
import org.tatrman.docwh.store.TestCorpus
import org.tatrman.docwh.store.adapters.annotation.NewAnnotation
import org.tatrman.docwh.store.adapters.relational.NewSource
import org.tatrman.docwh.store.adapters.graph.GraphEdgeKind
import org.tatrman.docwh.store.adapters.graph.GraphNodeRef
import org.tatrman.docwh.store.adapters.relational.RelationalPort
import org.tatrman.docwh.store.corpus.ConceptStatus
import org.tatrman.docwh.store.corpus.SpanRecord
import org.tatrman.docwh.store.insertSections
import org.tatrman.docwh.store.service.AnnotationInput
import org.tatrman.docwh.store.service.ConceptRefInput
import org.tatrman.docwh.store.service.PageLoad
import org.tatrman.dx.protocol.RunVisibility
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.readLines
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds

/**
 * The concept mirror over a lexicon archive v6 packed by the REAL producer (`LexiconBuild`, the path
 * `ttr lexicon build` takes) from the `hartland-mini` pack's `model/`, the way lex-matcher's `LexiconArchiveSourceTest`
 * holds its reader to the producer's layout rather than to a copy of it.
 */
class ConceptMirrorSpec :
    FunSpec({
        val pack = File(requireNotNull(System.getProperty("dx.pack.dir"))).toPath()

        fun archive(edit: (Path) -> Unit = {}): Path = MiniArchive.pack(pack, edit)

        fun mirror(
            c: TestCorpus,
            path: Path,
        ) = c.mirrorOf(LexiconArchiveConceptSource(path))

        test("the mirror upserts the model's concepts: kind = the stereotype, labels cs/en, IS_A from a phase's of:") {
            val c = TestCorpus()
            val r = mirror(c, archive()).refresh()
            r.unchanged shouldBe false
            r.snapshotId shouldStartWith "sha256:"
            r.kept shouldBe 0

            val review = c.concepts.get("cn.Review").shouldNotBeNull()
            review.kind shouldBe "event"
            review.status shouldBe ConceptStatus.PROMOTED
            review.snapshotId shouldBe r.snapshotId
            // the archive keeps the term forms normalized (lowercase) — the mirror's interim labels until metadata serves them
            review.labels shouldBe mapOf("cs" to "recenze produktu", "en" to "product review")
            // a concept the estate wrote no term for has no label in the archive
            c.concepts
                .get("cn.Item")
                .shouldNotBeNull()
                .labels shouldBe emptyMap()

            val negative = c.concepts.get("cn.NegativeReview").shouldNotBeNull()
            negative.kind shouldBe "phase"
            negative.labels["en"] shouldBe "negative review"
            c.graph
                .neighbors(
                    GraphNodeRef.concept("cn.NegativeReview"),
                    setOf(GraphEdgeKind.IS_A),
                ).map { it.to } shouldBe
                listOf(GraphNodeRef.concept("cn.Review"))
            // a kind has no of:, so no IS_A
            c.graph.neighbors(GraphNodeRef.concept("cn.Item"), setOf(GraphEdgeKind.IS_A)).shouldBeEmpty()
            // the node carries the mirror's attributes on the memory arm too
            c.graph.concept("cn.NegativeReview")!!.kind shouldBe "phase"
            r.upserted shouldBe c.concepts.all().size
        }

        test("a second refresh of the same snapshot is a no-op") {
            val c = TestCorpus()
            val m = mirror(c, archive())
            val first = m.refresh()
            val again = m.refresh()
            again.unchanged shouldBe true
            again.upserted shouldBe 0
            again.snapshotId shouldBe first.snapshotId
        }

        test("a new snapshot updates labels and drops nothing: a concept gone from the model keeps its row") {
            val c = TestCorpus()
            val path = archive()
            val first = mirror(c, path).refresh()
            val changed =
                archive { model ->
                    val terms = model.resolve("lexicon-cs.ttrm")
                    terms.writeText(terms.readText().replace("Recenze produktu", "Hodnocení produktu"))
                    val cn = model.resolve("cn.ttrm")
                    cn.writeText(cn.readLines().filterNot { it.startsWith("def kind ProductSheet") }.joinToString("\n"))
                }
            Files.copy(changed, path, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
            val second = mirror(c, path).refresh()
            second.unchanged shouldBe false
            second.snapshotId shouldNotBe first.snapshotId
            second.kept shouldBe 1
            c.concepts.get("cn.Review")!!.labels["cs"] shouldBe "hodnocení produktu"
            c.concepts.get("cn.Review")!!.snapshotId shouldBe second.snapshotId
            val gone = c.concepts.get("cn.ProductSheet").shouldNotBeNull()
            gone.snapshotId shouldBe first.snapshotId
            gone.status shouldBe ConceptStatus.PROMOTED
        }

        test("a refresh that fails writes nothing; a source that cannot serve the asked snapshot says so") {
            val c = TestCorpus()
            val path = archive()
            shouldThrow<ConceptSourceException> {
                mirror(c, path).refresh("sha256:" + "f".repeat(64))
            }.message shouldContain "not sha256:ffff"
            shouldThrow<ConceptSourceException> {
                mirror(c, path.resolveSibling("missing.tar.zst")).refresh()
            }.message shouldContain "unreadable"
            val notAnArchive = Files.createTempFile("broken", ".tar.zst").also { it.writeText("not zstd") }
            shouldThrow<ConceptSourceException> { mirror(c, notAnArchive).refresh() }
            c.concepts.all().shouldBeEmpty()
            c.concepts.lastSnapshotId().shouldBeNull()
        }

        test("an IS_A to a concept the mirror does not hold is skipped, never an invented node") {
            val c = TestCorpus()
            val source =
                object : ConceptSource {
                    override suspend fun snapshot(snapshotId: String?) =
                        ConceptSnapshot(
                            "snap-1",
                            listOf(
                                SourcedConcept("cn.Late", "phase", mapOf("en" to "late"), isA = listOf("cn.Nowhere")),
                            ),
                        )
                }
            val r = c.mirrorOf(source).refresh()
            r.skippedEdges shouldBe 1
            c.graph.allNodes() shouldContainExactly listOf(GraphNodeRef.concept("cn.Late"))
        }

        /** A source that serves whatever [snapshot] holds now. */
        class Switchable(
            var snapshot: ConceptSnapshot,
        ) : ConceptSource {
            override suspend fun snapshot(snapshotId: String?) = snapshot
        }

        fun concept(
            qname: String,
            vararg isA: String,
        ) = SourcedConcept(qname, "phase", mapOf("en" to qname.removePrefix("cn.")), isA = isA.toList())

        fun isA(
            c: TestCorpus,
            qname: String,
        ) = c.graph.neighbors(GraphNodeRef.concept(qname), setOf(GraphEdgeKind.IS_A)).map { it.to.qname }

        test("a concept in the snapshot has exactly its IS_A edges; one gone from it keeps its own") {
            val c = TestCorpus()
            val source =
                Switchable(
                    ConceptSnapshot(
                        "snap-1",
                        listOf(
                            concept("cn.Review"),
                            concept("cn.Feedback"),
                            concept("cn.NegativeReview", "cn.Review"),
                            concept("cn.OldReview", "cn.Review"),
                        ),
                    ),
                )
            val m = c.mirrorOf(source)
            m.refresh().removedEdges shouldBe 0
            isA(c, "cn.NegativeReview") shouldBe listOf("cn.Review")

            // the model moves NegativeReview under Feedback and drops OldReview
            source.snapshot =
                ConceptSnapshot(
                    "snap-2",
                    listOf(concept("cn.Review"), concept("cn.Feedback"), concept("cn.NegativeReview", "cn.Feedback")),
                )
            val r = m.refresh()
            r.removedEdges shouldBe 1
            r.kept shouldBe 1
            isA(c, "cn.NegativeReview") shouldBe listOf("cn.Feedback")
            // a concept gone from the model keeps its row and its snapshot-1 edge
            isA(c, "cn.OldReview") shouldBe listOf("cn.Review")
            c.concepts.get("cn.OldReview")!!.snapshotId shouldBe "snap-1"
            // a third snapshot with the same edges removes nothing and adds no second edge
            source.snapshot = source.snapshot.copy(snapshotId = "snap-3")
            m.refresh().removedEdges shouldBe 0
            isA(c, "cn.NegativeReview") shouldBe listOf("cn.Feedback")
        }

        test("a concept new to the mirror gets the MENTIONS of active runs and the ABOUT of pages") {
            val c = TestCorpus()
            c.notebook("A")
            val s = c.relational.insertSource(NewSource(title = "Recenze"))
            val u = c.relational.insertSections(s.id, "Sluchátka jsou skvělá.").single()

            val mention =
                AnnotationInput(
                    NewAnnotation(
                        u.id,
                        listOf(SpanRecord(u.id, 0, 9)),
                        "Mention",
                        """{"concept":"cn.Late","surface":"Sluchátka"}""",
                        "cz-mentions",
                        confidence = 0.5,
                    ),
                )

            val source = Switchable(ConceptSnapshot("snap-1", listOf(concept("cn.Review"))))
            val m = c.mirrorOf(source)
            m.refresh()
            // loaded before the mirror holds cn.Late: an active run, a candidate, and a run a promote superseded
            val active = c.annotationLoad.load("late/active", RunVisibility.ACTIVE, listOf(mention))
            active.notices.map { it.code } shouldBe listOf("annotation/concept-unknown")
            c.annotationLoad.load("late/candidate", RunVisibility.CANDIDATE, listOf(mention))
            c.annotationLoad.load("late/old", RunVisibility.ACTIVE, listOf(mention))
            val promoted = c.annotationLoad.load("late/new", RunVisibility.CANDIDATE, listOf(mention))
            c.annotationLoad.supersede("late/old", "late/new")
            val page =
                c.pageLoad
                    .loadPages(
                        "A",
                        listOf(
                            PageLoad(
                                0,
                                "CONCEPT",
                                "Late",
                                "# Late",
                                listOf(u.id),
                                ConceptRefInput("concept", "cn.Late", "Late", "cn.Late"),
                            ),
                        ),
                        emptyList(),
                    ).single()
            val late = GraphNodeRef.concept("cn.Late")
            c.graph.incoming(late, emptySet()).shouldBeEmpty()

            source.snapshot = ConceptSnapshot("snap-2", listOf(concept("cn.Review"), concept("cn.Late")))
            val r = m.refresh()
            r.linked shouldBe 3 // two active mentions + one page
            c.graph.incoming(late, setOf(GraphEdgeKind.MENTIONS)).map { it.properties } shouldContainExactlyInAnyOrder
                listOf(active.ids.single(), promoted.ids.single()).map { id ->
                    mapOf(
                        "annotation_id" to id,
                        "span_unit_id" to u.id,
                        "span_start" to 0L,
                        "span_end" to 9L,
                        "confidence" to 0.5,
                        "producer" to "cz-mentions",
                    )
                }
            c.graph.incoming(late, setOf(GraphEdgeKind.ABOUT)).map { it.from } shouldBe
                listOf(GraphNodeRef(GraphNodeRef.PAGE, page))

            // the same snapshot again, and a new one that still has cn.Late, link nothing more
            m.refresh().linked shouldBe 0
            source.snapshot = source.snapshot.copy(snapshotId = "snap-3")
            m.refresh().linked shouldBe 0
            c.graph.incoming(late, emptySet()).size shouldBe 3
        }

        test("a refresh adding LINK_CHUNK + 1 concepts links pages a chunk at a time, in one refresh") {
            /** The memory relational plane, recording how many qnames each `pagesAbout` read binds. */
            class Counting(
                val inner: RelationalPort,
            ) : RelationalPort by inner {
                val bound = mutableListOf<Int>()

                override fun pagesAbout(qnames: Collection<String>): List<Pair<Long, String>> {
                    bound += qnames.size
                    return inner.pagesAbout(qnames)
                }
            }
            val c = TestCorpus()
            c.notebook("A")
            val many = List(ConceptMirror.LINK_CHUNK + 1) { concept("cn.C$it") }
            val last = many.last().qname
            val page =
                c.pageLoad
                    .loadPages(
                        "A",
                        listOf(
                            PageLoad(
                                0,
                                "CONCEPT",
                                "Last",
                                "# Last",
                                emptyList(),
                                ConceptRefInput("concept", last, "L", last),
                            ),
                        ),
                        emptyList(),
                    ).single()
            val relational = Counting(c.relational)
            val r =
                ConceptMirror(
                    Switchable(ConceptSnapshot("snap-1", many)),
                    c.concepts,
                    c.graph,
                    c.annotations,
                    relational,
                    c.tx,
                ).refresh()
            r.linked shouldBe 1
            c.graph.incoming(GraphNodeRef.concept(last), setOf(GraphEdgeKind.ABOUT)).map { it.from } shouldBe
                listOf(GraphNodeRef(GraphNodeRef.PAGE, page))
            relational.bound shouldBe listOf(ConceptMirror.LINK_CHUNK, 1) // never one bound value per new qname
        }

        test("the poll runs its first refresh at once, in its own scope — the caller is not held") {
            val c = TestCorpus()
            val asked = CompletableDeferred<Unit>()
            val gate = CompletableDeferred<Unit>()
            val blocking =
                object : ConceptSource {
                    override suspend fun snapshot(snapshotId: String?): ConceptSnapshot {
                        asked.complete(Unit)
                        gate.await()
                        return ConceptSnapshot("snap-1", listOf(concept("cn.Review")))
                    }
                }
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                // the caller (main, before the probe server) gets its job back while the source still blocks
                val job = c.mirrorOf(blocking).poll(scope, 1.hours)
                job.isActive shouldBe true
                withTimeout(5.seconds) { asked.await() } // the first tick, not an hour later
                c.concepts.get("cn.Review").shouldBeNull()
                gate.complete(Unit)
                withTimeout(5.seconds) {
                    while (c.concepts.get("cn.Review") == null) delay(10)
                }
            } finally {
                scope.cancel()
            }
        }
    })
