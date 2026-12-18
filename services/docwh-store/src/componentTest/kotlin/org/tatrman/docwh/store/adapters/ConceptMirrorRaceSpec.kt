// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.adapters

import com.zaxxer.hikari.HikariDataSource
import io.kotest.assertions.withClue
import io.kotest.core.annotation.Tags
import io.kotest.core.extensions.ApplyExtension
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlinx.coroutines.runBlocking
import org.tatrman.docwh.store.adapters.annotation.AnnotationFilter
import org.tatrman.docwh.store.adapters.annotation.AnnotationPage
import org.tatrman.docwh.store.adapters.annotation.AnnotationPort
import org.tatrman.docwh.store.adapters.annotation.NewAnnotation
import org.tatrman.docwh.store.adapters.exposed.ExposedAnnotationAdapter
import org.tatrman.docwh.store.adapters.exposed.ExposedConceptAdapter
import org.tatrman.docwh.store.adapters.exposed.ExposedGraphAdapter
import org.tatrman.docwh.store.adapters.exposed.ExposedRelationalAdapter
import org.tatrman.docwh.store.adapters.exposed.ExposedTransactor
import org.tatrman.docwh.store.adapters.graph.GraphEdgeKind
import org.tatrman.docwh.store.adapters.graph.GraphNodeRef
import org.tatrman.docwh.store.adapters.relational.NewSource
import org.tatrman.docwh.store.adapters.relational.NewUnit
import org.tatrman.docwh.store.concepts.ConceptMirror
import org.tatrman.docwh.store.concepts.ConceptSnapshot
import org.tatrman.docwh.store.concepts.ConceptSource
import org.tatrman.docwh.store.concepts.SourcedConcept
import org.tatrman.docwh.store.corpus.SpanRecord
import org.tatrman.docwh.store.corpus.UnitKind
import org.tatrman.docwh.store.service.AnnotationInput
import org.tatrman.docwh.store.service.AnnotationLoadService
import org.tatrman.dx.protocol.RunVisibility

/**
 * The mirror's late link (F3) and a writer that decides by `concepts.existing` race at READ
 * COMMITTED: a refresh adds `cn.X` and lists the active Mentions of it; meanwhile a load (or a promote) of a run that
 * mentions `cn.X` cannot see the uncommitted concept, so it writes no edge, and the refresh's list ran before the load
 * committed. Both commit, `cn.X` is now stored, and no later refresh links it. The mirror's advisory lock makes them
 * take turns: the writer waits for the refresh's commit, then sees `cn.X` and writes the edge itself.
 *
 * Deterministic: the refresh pauses right after its Mentions read, still holding the lock; the writer starts and the
 * spec waits until it either finishes (no lock — the mutant) or waits on an advisory lock (`pg_locks`); then the
 * refresh resumes. Exactly one `MENTIONS` edge either way it is written.
 */
@ApplyExtension(DocwhImageGate::class)
@Tags("component")
class ConceptMirrorRaceSpec :
    FunSpec({
        val pg = DocwhPg.container()
        lateinit var ds: HikariDataSource
        lateinit var tx: ExposedTransactor
        val relational = ExposedRelationalAdapter()
        val annotations = ExposedAnnotationAdapter()
        val concepts = ExposedConceptAdapter()
        val graph = ExposedGraphAdapter()
        lateinit var load: AnnotationLoadService

        beforeSpec {
            pg.start()
            DocwhPg.provision(pg)
            val (d, db) = DocwhPg.appDatabase(pg)
            ds = d
            tx = ExposedTransactor(db)
            load = AnnotationLoadService(relational, annotations, tx, graph, concepts).also { it.upsertEngineTypes() }
        }
        afterSpec {
            ds.close()
            pg.stop()
        }

        /** A source that serves whatever [snapshot] holds now. */
        class Switchable(
            var snapshot: ConceptSnapshot,
        ) : ConceptSource {
            override suspend fun snapshot(snapshotId: String?) = snapshot
        }

        /** The annotation plane, pausing the mirror's late-link read (a `concepts` filter) once [armed], after it ran. */
        class PausingAfterLink(
            val inner: AnnotationPort,
        ) : AnnotationPort by inner {
            @Volatile var armed = false
            val listed = CountDownLatch(1)
            val resume = CountDownLatch(1)

            override fun list(
                filter: AnnotationFilter,
                afterId: Long?,
                pageSize: Int,
            ): AnnotationPage {
                val page = inner.list(filter, afterId, pageSize)
                if (armed && filter.concepts != null && listed.count > 0) {
                    listed.countDown()
                    check(resume.await(30, TimeUnit.SECONDS)) { "the spec never resumed the refresh" }
                }
                return page
            }
        }

        fun unitIn(title: String): Long =
            tx.inTransaction {
                val s = relational.insertSource(NewSource(title = title))
                relational
                    .insertUnits(s.id, listOf(NewUnit(-1, null, 0, UnitKind.SECTION, "Sluchátka jsou skvělá.")))
                    .single()
                    .id
            }

        fun mentionOf(
            unitId: Long,
            qname: String,
        ) = AnnotationInput(
            NewAnnotation(
                unitId,
                listOf(SpanRecord(unitId, 0, 9)),
                "Mention",
                """{"concept":"$qname","surface":"Sluchátka"}""",
                "cz-mentions",
            ),
        )

        /** Backends waiting on an advisory lock right now. */
        fun advisoryWaiters(): Int =
            DocwhPg.connect(pg).use { c ->
                c
                    .createStatement()
                    .executeQuery(
                        "SELECT count(*) FROM pg_locks WHERE locktype = 'advisory' AND NOT granted",
                    ).use {
                        it.next()
                        it.getInt(1)
                    }
            }

        /**
         * Refresh to a snapshot that adds [qname] and run [writer] while the refresh holds its late-link read; the
         * `MENTIONS` edges of [qname] after both committed.
         */
        fun race(
            qname: String,
            snapshotId: String,
            writer: () -> Unit,
        ): Int {
            val source =
                Switchable(ConceptSnapshot("$snapshotId-0", listOf(SourcedConcept("cn.Base", "kind", mapOf()))))
            val pausing = PausingAfterLink(annotations)
            val mirror = ConceptMirror(source, concepts, graph, pausing, relational, tx)
            runBlocking { mirror.refresh() }
            pausing.armed = true
            source.snapshot =
                ConceptSnapshot(
                    snapshotId,
                    listOf(SourcedConcept("cn.Base", "kind", mapOf()), SourcedConcept(qname, "kind", mapOf())),
                )
            var refreshError: Throwable? = null
            var writerError: Throwable? = null
            val refreshing = thread { runCatching { runBlocking { mirror.refresh() } }.onFailure { refreshError = it } }
            check(pausing.listed.await(30, TimeUnit.SECONDS)) { "the refresh never reached its late link" }
            val writing = thread { runCatching(writer).onFailure { writerError = it } }
            // the writer either finishes (nothing serializes it) or queues on the mirror's lock
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
            while (writing.isAlive && advisoryWaiters() == 0 && System.nanoTime() < deadline) Thread.sleep(20)
            pausing.resume.countDown()
            refreshing.join(30_000)
            writing.join(30_000)
            refreshError?.let { throw it }
            writerError?.let { throw it }
            return tx.inTransaction { graph.incoming(GraphNodeRef.concept(qname), setOf(GraphEdgeKind.MENTIONS)) }.size
        }

        test("a load of an ACTIVE run during the refresh that adds its concept: exactly one MENTIONS edge") {
            val unit = unitIn("Recenze A")
            val edges =
                race("cn.RaceLoad", "race-load") {
                    load.load("race/load", RunVisibility.ACTIVE, listOf(mentionOf(unit, "cn.RaceLoad")))
                }
            withClue("the load waits for the refresh's commit, then sees cn.RaceLoad and links its Mention") {
                edges shouldBe 1
            }
        }

        test("a promote during the refresh that adds the concept of the promoted run's Mention: exactly one edge") {
            val unit = unitIn("Recenze B")
            load.load("race/candidate", RunVisibility.CANDIDATE, listOf(mentionOf(unit, "cn.RacePromote")))
            val edges = race("cn.RacePromote", "race-promote") { load.supersede(null, "race/candidate") }
            withClue("the promote waits for the refresh's commit, then sees cn.RacePromote and links its Mention") {
                edges shouldBe 1
            }
        }
    })
