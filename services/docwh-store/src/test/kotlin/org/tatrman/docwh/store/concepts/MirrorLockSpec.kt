// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.concepts

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import org.tatrman.docwh.store.TestCorpus
import org.tatrman.docwh.store.adapters.annotation.NewAnnotation
import org.tatrman.docwh.store.adapters.concept.ConceptPort
import org.tatrman.docwh.store.adapters.relational.NewSource
import org.tatrman.docwh.store.corpus.ConceptRecord
import org.tatrman.docwh.store.corpus.SpanRecord
import org.tatrman.docwh.store.insertSections
import org.tatrman.docwh.store.service.AnnotationInput
import org.tatrman.docwh.store.service.AnnotationLoadService
import org.tatrman.docwh.store.service.ConceptRefInput
import org.tatrman.docwh.store.service.PageLoad
import org.tatrman.docwh.store.service.PageLoadService
import org.tatrman.dx.protocol.RunVisibility

/**
 * Who takes the mirror's lock, and before what: a refresh that writes takes it exclusively before it
 * reads what the store holds; the annotation load, the promote and the page load take it shared before they ask which
 * concepts are mirrored. The race itself is proven on Postgres (`ConceptMirrorRaceSpec`); this pins the order on
 * every writer, where the memory profile's no-op lock cannot show it.
 */
class MirrorLockSpec :
    FunSpec({
        /** The memory concept port, recording the lock and the reads the lock must come before. */
        class Recording(
            val inner: ConceptPort,
        ) : ConceptPort by inner {
            val calls = mutableListOf<String>()

            override fun lockMirror(exclusive: Boolean) {
                calls += if (exclusive) "lock-exclusive" else "lock-shared"
            }

            override fun existing(qnames: Collection<String>): Set<String> {
                calls += "existing"
                return inner.existing(qnames)
            }

            override fun all(): List<ConceptRecord> {
                calls += "all"
                return inner.all()
            }
        }

        class Fixed(
            var snapshot: ConceptSnapshot,
        ) : ConceptSource {
            override suspend fun snapshot(snapshotId: String?) = snapshot
        }

        fun mention(unitId: Long) =
            AnnotationInput(
                NewAnnotation(
                    unitId,
                    listOf(SpanRecord(unitId, 0, 9)),
                    "Mention",
                    """{"concept":"cn.Review","surface":"Sluchátka"}""",
                    "cz-mentions",
                ),
            )

        test("a refresh that writes locks exclusively before its first read of the store; an unchanged one never") {
            val c = TestCorpus()
            val port = Recording(c.concepts)
            val source = Fixed(ConceptSnapshot("snap-1", listOf(SourcedConcept("cn.Review", "kind", mapOf()))))
            val mirror = ConceptMirror(source, port, c.graph, c.annotations, c.relational, c.tx)
            mirror.refresh()
            port.calls.take(2) shouldBe listOf("lock-exclusive", "all")
            port.calls.clear()
            mirror.refresh().unchanged shouldBe true
            port.calls shouldBe listOf("all")
        }

        test("the load, the promote and the page load lock shared before `existing`; nothing to link, no lock") {
            val c = TestCorpus()
            c.notebook("A")
            c.mirror("cn.Review")
            val port = Recording(c.concepts)
            val load = AnnotationLoadService(c.relational, c.annotations, c.tx, c.graph, port)
            val pages = PageLoadService(c.relational, c.graph, c.notebooks, c.tx, port)
            val s = c.relational.insertSource(NewSource(title = "Recenze"))
            val u = c.relational.insertSections(s.id, "Sluchátka jsou skvělá.").single()

            load.load("lock/active", RunVisibility.ACTIVE, listOf(mention(u.id)))
            port.calls shouldBe listOf("lock-shared", "existing")

            port.calls.clear()
            load.load("lock/candidate", RunVisibility.CANDIDATE, listOf(mention(u.id)))
            load.supersede("lock/active", "lock/candidate")
            port.calls shouldBe listOf("lock-shared", "existing", "lock-shared", "existing", "existing")

            port.calls.clear()
            pages.loadPages(
                "A",
                listOf(
                    PageLoad(
                        0,
                        "CONCEPT",
                        "R",
                        "# R",
                        emptyList(),
                        ConceptRefInput("concept", "cn.Review", "R", "cn.Review"),
                    ),
                ),
                emptyList(),
            )
            port.calls shouldBe listOf("lock-shared", "existing")

            port.calls.clear()
            pages.loadPages("A", listOf(PageLoad(0, "SUMMARY", "S", "# S", emptyList())), emptyList())
            port.calls shouldBe listOf("existing")
        }
    })
