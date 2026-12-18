// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.adapters

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeSortedWith
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import org.tatrman.docwh.store.adapters.annotation.AnnotationFilter
import org.tatrman.docwh.store.adapters.annotation.AnnotationPort
import org.tatrman.docwh.store.adapters.annotation.NewAnnotation
import org.tatrman.docwh.store.adapters.annotation.TypeSelector
import org.tatrman.docwh.store.adapters.relational.NewSource
import org.tatrman.docwh.store.adapters.relational.NewUnit
import org.tatrman.docwh.store.adapters.relational.RelationalPort
import org.tatrman.docwh.store.corpus.RunState
import org.tatrman.docwh.store.corpus.SpanRecord
import org.tatrman.docwh.store.corpus.UnitKind
import org.tatrman.docwh.store.corpus.UnitRecord
import org.tatrman.docwh.store.tx.Transactor
import java.util.UUID

/** One adapter pair under the contract: its relational plane (for units), its annotation plane, its transaction. */
class AnnotationArm(
    val relational: RelationalPort,
    val annotations: AnnotationPort,
    val tx: Transactor,
)

/**
 * The `AnnotationPort` contract, written once and run on both adapters: `AnnotationPortContractSpec`
 * (in-memory, the unit gate) and `ExposedAnnotationAdapterSpec` (Postgres, componentTest). Every case makes its own
 * source and run ids, so the arms may share one database across cases. The engine registry is the arm's to upsert.
 */
fun FunSpec.annotationPortContract(
    label: String,
    arm: () -> AnnotationArm,
) {
    fun run() = "run-${UUID.randomUUID()}"

    fun AnnotationArm.sections(n: Int): List<UnitRecord> =
        tx.inTransaction {
            val s = relational.insertSource(NewSource(title = "contract"))
            val tree =
                listOf(NewUnit(-1, null, 0, UnitKind.DOCUMENT, "")) +
                    (0 until n).map { NewUnit(-(it + 2L), -1, it, UnitKind.SECTION, "section $it text") }
            relational.insertUnits(s.id, tree).drop(1)
        }

    fun mention(
        unit: UnitRecord,
        surface: String = "section",
        kind: String? = null,
        producer: String = "cz-mentions",
    ) = NewAnnotation(
        unitId = unit.id,
        spans = listOf(SpanRecord(unit.id, 0, 7)),
        type = "Mention",
        payloadJson = if (kind == null) """{"surface":"$surface"}""" else """{"surface":"$surface","kind":"$kind"}""",
        producer = producer,
        producerVersion = "sha256:abc",
        confidence = 0.9,
    )

    fun verdict(unit: UnitRecord) =
        NewAnnotation(
            unitId = unit.id,
            spans = emptyList(),
            type = "Verdict",
            payloadJson = """{"rule":"r","ok":true,"message":"m"}""",
            producer = "cz-mentions",
        )

    fun AnnotationArm.all(filter: AnnotationFilter): List<Long> =
        tx.read {
            val out = mutableListOf<Long>()
            var after: Long? = null
            do {
                val page = annotations.list(filter, after, 50)
                out += page.annotations.map { it.id }
                after = page.nextAfterId
            } while (after != null)
            out
        }

    test("[$label] a load of 200 annotations in one transaction returns ids in input order; get reads each back") {
        val a = arm()
        val (u1, u2) = a.sections(2)
        val runId = run()
        val batch = (0 until 200).map { i -> mention(if (i % 2 == 0) u1 else u2, surface = "s$i") }
        val ids = a.tx.inTransaction { a.annotations.load(runId, RunState.ACTIVE, batch) }
        ids.size shouldBe 200
        ids.toSet().size shouldBe 200
        ids shouldBeSortedWith compareBy { it } // ids are taken in input order
        a.tx.read {
            val first = a.annotations.get(ids[0]).shouldNotBeNull()
            first.unitId shouldBe u1.id
            first.type shouldBe "Mention"
            first.payloadJson shouldBe """{"surface":"s0"}"""
            first.spans shouldContainExactly listOf(SpanRecord(u1.id, 0, 7))
            first.producer shouldBe "cz-mentions"
            first.producerVersion shouldBe "sha256:abc"
            first.runId shouldBe runId
            first.confidence shouldBe 0.9
            first.supersededBy.shouldBeNull()
            a.annotations.get(ids[199])!!.payloadJson shouldBe """{"surface":"s199"}"""
            a.annotations.runState(runId) shouldBe RunState.ACTIVE
        }
    }

    test("[$label] lineage: derived_from_local is stored as the ids this load assigns, after the stored derived_from") {
        val a = arm()
        val (u) = a.sections(1)
        val earlier = a.tx.inTransaction { a.annotations.load(run(), RunState.ACTIVE, listOf(verdict(u))) }.single()
        val ids =
            a.tx.inTransaction {
                a.annotations.load(
                    run(),
                    RunState.ACTIVE,
                    listOf(
                        mention(u),
                        verdict(u).copy(derivedFromLocal = listOf(0)),
                        mention(u).copy(derivedFrom = listOf(earlier), derivedFromLocal = listOf(1, 0)),
                    ),
                )
            }
        a.tx.read {
            a.annotations.get(ids[0])!!.derivedFrom shouldBe emptyList()
            a.annotations.get(ids[1])!!.derivedFrom shouldBe listOf(ids[0])
            a.annotations.get(ids[2])!!.derivedFrom shouldBe listOf(earlier, ids[1], ids[0])
        }
    }

    test("[$label] a payload is stored compact with sorted keys, whatever order it came in") {
        val a = arm()
        val (u) = a.sections(1)
        val id =
            a.tx
                .inTransaction {
                    a.annotations.load(
                        run(),
                        RunState.ACTIVE,
                        listOf(mention(u).copy(payloadJson = """{ "surface" : "x", "kind": "item" }""")),
                    )
                }.single()
        a.tx.read { a.annotations.get(id)!!.payloadJson } shouldBe """{"kind":"item","surface":"x"}"""
    }

    test("[$label] numbers are kept as jsonb spells them: 1e-05 is 0.00001, 1.5e3 is 1500, 1.50 stays 1.50") {
        val a = arm()
        val (u) = a.sections(1)
        val payload = """{"surface":"x","score":1e-05,"n":1.5e3,"m":1.50,"i":42,"big":12345678901234567890}"""
        val id =
            a.tx
                .inTransaction {
                    a.annotations.load(run(), RunState.ACTIVE, listOf(mention(u).copy(payloadJson = payload)))
                }.single()
        a.tx.read { a.annotations.get(id)!!.payloadJson } shouldBe
            """{"big":12345678901234567890,"i":42,"m":1.50,"n":1500,"score":0.00001,"surface":"x"}"""
    }

    test("[$label] list filters by unit, types, producers and run, and pages by an after-id") {
        val a = arm()
        val (u1, u2) = a.sections(2)
        val runA = run()
        val runB = run()
        a.tx.inTransaction {
            a.annotations.load(
                runA,
                RunState.ACTIVE,
                (0 until 120).map { mention(u1, producer = if (it % 3 == 0) "p1" else "p2") } + verdict(u1),
            )
            a.annotations.load(runB, RunState.ACTIVE, listOf(mention(u2), verdict(u2)))
        }
        val byUnit = a.all(AnnotationFilter(allowedSourceIds = null, unitId = u1.id))
        byUnit.size shouldBe 121
        byUnit shouldBeSortedWith compareBy { it }
        a
            .all(
                AnnotationFilter(allowedSourceIds = null, unitId = u1.id, types = listOf(TypeSelector("Verdict"))),
            ).size shouldBe
            1
        a.all(AnnotationFilter(allowedSourceIds = null, unitId = u1.id, producers = listOf("p1"))).size shouldBe 40
        a.all(AnnotationFilter(allowedSourceIds = null, runId = runB)).size shouldBe 2
        // both units hang under one source
        a.all(AnnotationFilter(allowedSourceIds = null, sourceId = u1.sourceId)).size shouldBe 123

        val first =
            a.tx.read {
                a.annotations.list(
                    AnnotationFilter(allowedSourceIds = null, unitId = u1.id),
                    null,
                    50,
                )
            }
        first.annotations.size shouldBe 50
        first.nextAfterId shouldBe first.annotations.last().id
        val last =
            a.tx.read {
                a.annotations.list(
                    AnnotationFilter(allowedSourceIds = null, unitId = u1.id),
                    byUnit[119],
                    50,
                )
            }
        last.annotations.map { it.id } shouldContainExactly listOf(byUnit[120])
        last.nextAfterId.shouldBeNull()
    }

    test("[$label] a selector Mention[item] matches the payload kind") {
        val a = arm()
        val (u) = a.sections(1)
        a.tx.inTransaction {
            a.annotations.load(
                run(),
                RunState.ACTIVE,
                listOf(mention(u, kind = "item"), mention(u, kind = "customer"), mention(u)),
            )
        }
        a
            .all(
                AnnotationFilter(
                    allowedSourceIds = null,
                    unitId = u.id,
                    types = listOf(TypeSelector("Mention", "item")),
                ),
            ).size shouldBe
            1
        a
            .all(
                AnnotationFilter(allowedSourceIds = null, unitId = u.id, types = listOf(TypeSelector("Mention"))),
            ).size shouldBe
            3
    }

    test("[$label] activeOnly hides CANDIDATE and SHADOW runs and superseded annotations; off, it shows them") {
        val a = arm()
        val (u) = a.sections(1)
        a.tx.inTransaction {
            a.annotations.load(run(), RunState.CANDIDATE, listOf(mention(u)))
            a.annotations.load(run(), RunState.SHADOW, listOf(mention(u)))
            a.annotations.load(run(), RunState.ACTIVE, listOf(mention(u)))
        }
        a.all(AnnotationFilter(allowedSourceIds = null, unitId = u.id)).size shouldBe 1
        a.all(AnnotationFilter(allowedSourceIds = null, unitId = u.id, activeOnly = false)).size shouldBe 3
    }

    test("[$label] a generation's reads see the active set plus that generation's runs, never another's") {
        val a = arm()
        val (u) = a.sections(1)
        val active = a.tx.inTransaction { a.annotations.load(run(), RunState.ACTIVE, listOf(mention(u))) }
        val mine =
            a.tx.inTransaction {
                a.annotations.load(
                    run(),
                    RunState.CANDIDATE,
                    listOf(mention(u)),
                    generation = "g-2",
                )
            }
        a.tx.inTransaction { a.annotations.load(run(), RunState.CANDIDATE, listOf(mention(u)), generation = "g-3") }
        a.all(AnnotationFilter(allowedSourceIds = null, unitId = u.id)) shouldContainExactly active
        a.all(AnnotationFilter(allowedSourceIds = null, unitId = u.id, generation = "g-2")) shouldContainExactly
            active + mine
        a.all(AnnotationFilter(allowedSourceIds = null, unitId = u.id, activeOnly = false)).size shouldBe 3
    }

    test("[$label] generationProducers hide the live output of a family the generation re-runs") {
        val a = arm()
        val (u1, u2) = a.sections(2)
        val liveChunks =
            a.tx.inTransaction {
                a.annotations.load(run(), RunState.ACTIVE, listOf(mention(u1, producer = "chunk-recursive")))
            }
        val liveOther =
            a.tx.inTransaction {
                a.annotations.load(
                    run(),
                    RunState.ACTIVE,
                    listOf(mention(u1, producer = "cz-mentions")),
                )
            }
        val candidate =
            a.tx.inTransaction {
                a.annotations.load(
                    run(),
                    RunState.CANDIDATE,
                    listOf(mention(u1, producer = "chunk-recursive")),
                    generation = "g1",
                )
            }
        // an empty candidate run on u2 still hides u2's live chunks: the family was re-run there and found nothing
        val liveU2 =
            a.tx.inTransaction {
                a.annotations.load(run(), RunState.ACTIVE, listOf(mention(u2, producer = "chunk-recursive")))
            }
        a.tx.inTransaction { a.annotations.load(run(), RunState.CANDIDATE, emptyList(), generation = "g1") }

        fun read(
            unit: UnitRecord,
            producers: Set<String>,
        ) = a.all(
            AnnotationFilter(
                allowedSourceIds = null,
                unitId = unit.id,
                generation = "g1",
                generationProducers = producers,
            ),
        )
        read(u1, setOf("chunk-recursive")) shouldContainExactly liveOther + candidate
        read(u1, emptySet()) shouldContainExactly liveChunks + liveOther + candidate // same live and candidate union
        read(u2, setOf("chunk-recursive")) shouldContainExactly emptyList()
        read(u2, emptySet()) shouldContainExactly liveU2
        // without a generation the producers change nothing: the live read
        a.all(
            AnnotationFilter(allowedSourceIds = null, unitId = u1.id, generationProducers = setOf("chunk-recursive")),
        ) shouldContainExactly
            liveChunks + liveOther
    }

    test("[$label] runStates answers each recorded run's state and generation, SUPERSEDED included") {
        val a = arm()
        val (u) = a.sections(1)
        val old = run()
        val new = run()
        val shadow = run()
        a.tx.inTransaction { a.annotations.load(old, RunState.ACTIVE, listOf(mention(u))) }
        a.tx.inTransaction { a.annotations.load(new, RunState.CANDIDATE, listOf(mention(u)), generation = "g4") }
        a.tx.inTransaction { a.annotations.load(shadow, RunState.SHADOW, emptyList()) }
        a.tx.inTransaction { a.annotations.supersede(old, new) }
        val states = a.tx.read { a.annotations.runStates(listOf(old, new, shadow, "never-loaded")) }
        states.mapValues { (_, r) -> r.state to r.generation } shouldBe
            mapOf(
                old to (RunState.SUPERSEDED to null),
                new to (RunState.ACTIVE to "g4"),
                shadow to (RunState.SHADOW to null),
            )
        a.tx.read { a.annotations.runStates(emptyList()) } shouldBe emptyMap()
    }

    test(
        "[$label] supersede links each old annotation to the new one with the same (unit, type, producer) and flips both runs",
    ) {
        val a = arm()
        val (u1, u2) = a.sections(2)
        val old = run()
        val new = run()
        val oldIds =
            a.tx.inTransaction {
                a.annotations.load(old, RunState.ACTIVE, listOf(mention(u1), verdict(u1), mention(u2)))
            }
        // the re-run replaces the u1 mention and verdict; nothing replaces the u2 mention
        val newIds =
            a.tx.inTransaction {
                a.annotations.load(
                    new,
                    RunState.CANDIDATE,
                    listOf(mention(u1), verdict(u1)),
                )
            }
        a.tx.inTransaction { a.annotations.supersede(old, new) }
        a.tx.read {
            a.annotations.get(oldIds[0])!!.supersededBy shouldBe newIds[0]
            a.annotations.get(oldIds[1])!!.supersededBy shouldBe newIds[1]
            a.annotations
                .get(oldIds[2])!!
                .supersededBy
                .shouldBeNull()
            a.annotations.runState(old) shouldBe RunState.SUPERSEDED
            a.annotations.runState(new) shouldBe RunState.ACTIVE
        }
        // immutable: the old rows are all still there, the active view is the new run's
        a.all(AnnotationFilter(allowedSourceIds = null, unitId = u1.id, activeOnly = false)).size shouldBe 4
        a.all(AnnotationFilter(allowedSourceIds = null, unitId = u1.id)) shouldContainExactly newIds
    }

    test("[$label] SUPERSEDED is terminal: re-promoting a superseded run, or superseding it again, throws") {
        val a = arm()
        val (u) = a.sections(1)
        val (runA, runB, runC) = listOf(run(), run(), run())
        a.tx.inTransaction { a.annotations.load(runA, RunState.ACTIVE, listOf(mention(u))) }
        val b = a.tx.inTransaction { a.annotations.load(runB, RunState.CANDIDATE, listOf(mention(u))) }
        a.tx.inTransaction { a.annotations.load(runC, RunState.CANDIDATE, listOf(mention(u))) }
        a.tx.inTransaction { a.annotations.supersede(runA, runB) }
        shouldThrow<IllegalStateException> { a.tx.inTransaction { a.annotations.supersede(runB, runA) } }
        shouldThrow<IllegalStateException> { a.tx.inTransaction { a.annotations.supersede(runA, runC) } }
        // B's rows are still the active set, and no run moved
        a.all(AnnotationFilter(allowedSourceIds = null, unitId = u.id)) shouldContainExactly b
        a.tx.read {
            a.annotations.runState(runA) shouldBe RunState.SUPERSEDED
            a.annotations.runState(runB) shouldBe RunState.ACTIVE
            a.annotations.runState(runC) shouldBe RunState.CANDIDATE
        }
    }

    test("[$label] supersede without an old run promotes only") {
        val a = arm()
        val (u) = a.sections(1)
        val candidate = run()
        a.tx.inTransaction { a.annotations.load(candidate, RunState.CANDIDATE, listOf(mention(u))) }
        a.all(AnnotationFilter(allowedSourceIds = null, unitId = u.id)).size shouldBe 0
        a.tx.inTransaction { a.annotations.supersede(null, candidate) }
        a.all(AnnotationFilter(allowedSourceIds = null, unitId = u.id)).size shouldBe 1
    }

    test("[$label] a second load of the same run writes nothing and returns the run's ids") {
        val a = arm()
        val (u) = a.sections(1)
        val runId = run()
        val ids = a.tx.inTransaction { a.annotations.load(runId, RunState.ACTIVE, listOf(mention(u), verdict(u))) }
        val again =
            a.tx.inTransaction {
                a.annotations.load(runId, RunState.CANDIDATE, listOf(mention(u), mention(u), mention(u)))
            }
        again shouldContainExactly ids
        a.all(AnnotationFilter(allowedSourceIds = null, unitId = u.id, activeOnly = false)) shouldContainExactly ids
        a.tx.read { a.annotations.runState(runId) } shouldBe RunState.ACTIVE
    }

    test("[$label] the mart filter keeps the annotations whose unit's source is in the mart") {
        val a = arm()
        val (inMart) = a.sections(1)
        val (outside) = a.sections(1)
        val runId = run()
        a.tx.inTransaction { a.annotations.load(runId, RunState.ACTIVE, listOf(mention(inMart), mention(outside))) }
        val ids = a.all(AnnotationFilter(allowedSourceIds = setOf(inMart.sourceId), runId = runId))
        ids.size shouldBe 1
        a.tx.read { a.annotations.get(ids.single())!!.unitId } shouldBe inMart.id
        a.all(AnnotationFilter(allowedSourceIds = emptySet(), runId = runId)).size shouldBe 0
    }

    test("[$label] lineage and existence: derived_from is stored; existing() names the ids that exist") {
        val a = arm()
        val (u) = a.sections(1)
        val base = a.tx.inTransaction { a.annotations.load(run(), RunState.ACTIVE, listOf(mention(u))) }.single()
        val derived =
            a.tx
                .inTransaction {
                    a.annotations.load(run(), RunState.ACTIVE, listOf(verdict(u).copy(derivedFrom = listOf(base))))
                }.single()
        a.tx.read {
            a.annotations.get(derived)!!.derivedFrom shouldContainExactly listOf(base)
            a.annotations.existing(listOf(base, derived, Long.MAX_VALUE)) shouldBe setOf(base, derived)
            a.annotations.byUnit(u.id).map { it.id } shouldContainExactly listOf(base, derived)
        }
    }
}
