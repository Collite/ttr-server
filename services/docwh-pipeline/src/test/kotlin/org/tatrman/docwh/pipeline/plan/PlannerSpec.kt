// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.pipeline.plan

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.longs.shouldBeLessThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import org.tatrman.docwh.pipeline.FakeStore
import org.tatrman.docwh.pipeline.Harness
import org.tatrman.docwh.pipeline.Registrations
import org.tatrman.docwh.pipeline.clients.StoreException
import org.tatrman.docwh.pipeline.kinds.HostedKind
import org.tatrman.docwh.pipeline.kinds.HostedResult
import org.tatrman.docwh.pipeline.manifest.Pack
import org.tatrman.docwh.pipeline.manifest.PackLoader
import org.tatrman.docwh.pipeline.manifest.TestPack
import org.tatrman.docwh.pipeline.manifest.TestPack.cloneFamily
import org.tatrman.docwh.pipeline.manifest.TestPack.edit
import org.tatrman.docwh.pipeline.state.InMemoryProcessingState
import org.tatrman.docwh.pipeline.state.StateTx
import org.tatrman.docwh.pipeline.InterceptedState
import org.tatrman.docwh.pipeline.state.PlanRow
import org.tatrman.docwh.pipeline.state.StepRow
import org.tatrman.docwh.pipeline.v1.PlanStatus
import org.tatrman.docwh.pipeline.v1.StepState
import org.tatrman.dx.protocol.WorkItem
import org.tatrman.pgmq.Queues

/**
 * The planner over the PX pack: split first, the lazy `unit: section` expansion, the join
 * barrier, the lazy `when:`, SHADOW mentors, the plan hash, and the subject plan with its debounce.
 */
class PlannerSpec :
    StringSpec({
        val sheet = Registrations.of("sheet-001.en").document
        val review = Registrations.of("review-001.en").document

        /** The planner alone over the in-memory state: plan [doc] in [feed]; the split "completes" with [sections]. */
        class Bare(
            val pack: Pack = TestPack.pack,
        ) {
            val state = InMemoryProcessingState()
            val store = FakeStore()
            val planner = Planner(pack, store)

            fun plan(
                doc: org.tatrman.docwh.pipeline.v1.SourceDocument,
                feed: String = doc.feed,
            ): PlanResult = state.tx { planner.planDocument(this, doc, "a-1", pack.feeds.getValue(feed)) }

            fun steps(planId: String) = state.tx { steps(planId) }

            fun step(id: String) = state.tx { step(id)!! }

            /** [s] finished in [state] — what the completion consumer does after its run bookkeeping. */
            fun finish(
                s: StepRow,
                to: StepState = StepState.STEP_DONE,
                children: List<Long> = emptyList(),
            ): List<StepRow> {
                val current = step(s.stepId)
                return state.tx { planner.onStepFinished(this, current, to, children) }
            }

            /** The split's completion: its effects (the tree's ids on the plan), then the planner's expansion. */
            fun split(
                planId: String,
                sections: List<Long>,
            ): List<StepRow> {
                state.tx { putPlan(plan(planId)!!.copy(sourceId = 1, documentUnitId = 100)) }
                return finish(step(Planner.stepId(planId, "split", StepRow.DOCUMENT)), children = sections)
            }
        }

        "register(sheet-001, mini-rag): one split step READY, every other WAITING, the plan PLANNING" {
            val b = Bare()
            val r = b.plan(sheet)
            r.ready.map { it.family } shouldBe listOf("split")
            r.plan.status shouldBe PlanStatus.PLAN_PLANNING
            val steps = b.steps(r.plan.planId).associateBy { it.family }
            steps.keys shouldBe
                b.pack.feeds
                    .getValue("mini-rag")
                    .processors
                    .map { it.family }
                    .toSet()
            steps.getValue("split").state shouldBe StepState.STEP_READY
            (steps - "split").values.map { it.state }.toSet() shouldBe setOf(StepState.STEP_WAITING)
            (steps - "split" - "sheet-item").values.map { it.unitScope }.toSet() shouldBe setOf(StepRow.SECTION_PENDING)
            steps.getValue("sheet-item").unitScope shouldBe StepRow.DOCUMENT
            steps.getValue("embed-chunks").dependsOn shouldBe listOf("split", "chunk-recursive")
        }

        "after split's completion (3 sections) each section-level family is one step per section" {
            val b = Bare()
            val planId = b.plan(sheet).plan.planId
            val ready = b.split(planId, listOf(101, 102, 103))
            ready.map { it.family to it.unitScope } shouldContainExactlyInAnyOrder
                listOf("chunk-recursive", "chunk-sentence", "lemmatize", "classify-sheet").flatMap { f ->
                    listOf(101L, 102L, 103L).map {
                        f to
                            "section:$it"
                    }
                }
            val steps = b.steps(planId)
            steps.none { it.unitScope == StepRow.SECTION_PENDING } shouldBe true
            // embed-chunks (unit: section as the PX manifest writes it) waits for its own section's chunk-recursive only
            steps
                .filter {
                    it.family == "embed-chunks"
                }.map { it.unitScope to it.remaining } shouldContainExactlyInAnyOrder
                listOf("section:101" to 1, "section:102" to 1, "section:103" to 1)
            b.state.tx { plan(planId)!! }.status shouldBe PlanStatus.PLAN_RUNNING
        }

        "a unit: document embed waits behind a barrier of the chunking it selects: remaining = 3, not 6" {
            val pack =
                PackLoader.load(
                    TestPack.with("processors/embed-chunks.yaml") {
                        it.replace("unit: section", "unit: document")
                    },
                )
            val b = Bare(pack)
            val planId = b.plan(sheet).plan.planId
            b.split(planId, listOf(101, 102, 103))
            val embed = b.step(Planner.stepId(planId, "embed-chunks", StepRow.DOCUMENT))
            embed.state shouldBe StepState.STEP_WAITING
            embed.remaining shouldBe 3 // Chunk[chunk-recursive]'s three section steps — not chunk-sentence's
            val chunks = b.steps(planId).filter { it.family == "chunk-recursive" }
            b.finish(chunks[0]) shouldBe emptyList()
            b.finish(chunks[1]) shouldBe emptyList()
            b.step(embed.stepId).remaining shouldBe 1
            // chunk-sentence finishing does not touch it
            b.steps(planId).filter { it.family == "chunk-sentence" }.forEach { b.finish(it) }
            b.step(embed.stepId).remaining shouldBe 1
            b.finish(chunks[2]).map { it.stepId } shouldBe listOf(embed.stepId)
            b.step(embed.stepId).state shouldBe StepState.STEP_READY
        }

        "when: is evaluated lazily — only once the types it reads have their producers done for that unit" {
            val b = Bare()
            val planId = b.plan(review).plan.planId
            b.split(planId, listOf(201, 202))

            fun sectionStep(
                family: String,
                unit: Long,
            ) = b.step(Planner.stepId(planId, family, StepRow.section(unit)))
            // cz-mentions reads SectionKind: WAITING behind classify-sections, its predicate not read yet
            sectionStep("cz-mentions", 201).state shouldBe StepState.STEP_WAITING
            b.store.calls shouldNotContain "listAnnotations"
            b.store.seed(201, "SectionKind", """{"kind":"review_body"}""")
            b.store.seed(202, "SectionKind", """{"kind":"product_spec"}""")
            b.finish(sectionStep("classify-sections", 201)).map { it.family }.toSet() shouldBe
                setOf("cz-mentions", "llm-mentions")
            b.store.calls.count { it == "listAnnotations" } shouldBe 2 // cz-mentions(201), llm-mentions(201)
            // a false predicate SKIPS — and the skip is an answer: link-mentions(202) decides on it, review-extract too
            b.finish(sectionStep("classify-sections", 202)) shouldBe emptyList()
            sectionStep("cz-mentions", 202).state shouldBe StepState.STEP_SKIPPED
            sectionStep("cz-mentions", 202).error shouldBe "when: false"
            sectionStep("link-mentions", 202).state shouldBe StepState.STEP_SKIPPED // exists(Mention[item]): none
            sectionStep("review-extract", 202).state shouldBe StepState.STEP_SKIPPED
            // normalize-review (unit: document) waited on import + classify-sections ×2 + link-mentions ×2; the skipped
            // import (no bundle staged here), both classifications and link-mentions(202)'s skip each released one
            val normalize = b.step(Planner.stepId(planId, "normalize-review", StepRow.DOCUMENT))
            normalize.dependsOn shouldBe listOf("split", "import", "classify-sections", "link-mentions")
            normalize.remaining shouldBe 1 // link-mentions(201)
        }

        "a mentor or an auditor is planned SHADOW and gates nobody" {
            val b = Bare()
            val planId = b.plan(review).plan.planId
            b.split(planId, listOf(201))
            val steps = b.steps(planId)
            steps.filter { it.family in setOf("llm-mentions", "review-extract") }.map { it.visibility }.toSet() shouldBe
                setOf("SHADOW")
            steps
                .filter {
                    it.family !in
                        setOf(
                            "llm-mentions",
                            "review-extract",
                        )
                }.map { it.visibility }
                .toSet() shouldBe
                setOf("ACTIVE")
            steps.flatMap { it.dependsOn }.toSet().let {
                it shouldNotContain "llm-mentions"
                it shouldNotContain "review-extract"
            }
        }

        "plan_hash = sha256 over the ordered (family, version_hash, unit) list, the same in a fresh planner" {
            val first = Bare().plan(sheet).plan
            val second = Bare().plan(sheet).plan
            first.planHash shouldBe second.planHash
            val graph = TestPack.pack.feeds.getValue("mini-rag")
            first.planHash shouldBe
                "sha256:" +
                Planner.sha256Hex(
                    graph.processors.joinToString(
                        "\n",
                    ) { "${it.family}\t${it.versionHash}\t${it.manifest.graph.unit}" },
                )
            first.registryVersion shouldBe graph.registryVersion
        }

        "a when: dependency honours the producer selector — the other chunker's step is no source" {
            val root =
                TestPack
                    .copy()
                    .cloneFamily("chunk-sentence", "chunker")
                    .edit("pack.yaml") {
                        it
                            .replace("lemmatize, embed-chunks,", "lemmatize, embed-chunks, chunker,")
                            .replace("    - embed-chunks\n", "    - embed-chunks\n    - chunker\n")
                    }.edit("processors/lemmatize.yaml") { it.replace("when: \"\"", "when: \"exists(Chunk[chunker])\"") }
            val b = Bare(PackLoader.load(root))
            val planId = b.plan(sheet).plan.planId
            b.steps(planId).single { it.family == "lemmatize" }.dependsOn shouldBe listOf("split", "chunker")
        }

        "a feed this release cannot plan is named, and why" {
            val chunkUnit =
                PackLoader.load(
                    TestPack.with("processors/lemmatize.yaml") {
                        it.replace("unit: section", "unit: chunk")
                    },
                )
            Planner(chunkUnit, FakeStore()).unplannable(chunkUnit.feeds.getValue("mini-rag"))!! shouldContain
                "lemmatize has unit: chunk"
            Planner(TestPack.pack, FakeStore()).unplannable(TestPack.pack.feeds.getValue("mini-extract")) shouldBe null
        }

        // ── the subject, end to end in the harness (hosted split, docproc stand-ins) ─────────────────────────────

        /** Every docproc family of mini-extract answers; the annotations the predicates read are seeded as they would land. */
        fun Harness.runDocproc(): Int {
            fun seedOn(
                item: WorkItem,
                type: String,
                payload: String,
            ) = item.unitIds.forEach { store.seed(it, type, payload) }
            var n = 0
            n +=
                work("import") { item ->
                    seedOn(item, "Import.review", """{"recorded":true,"source":"json-reviews"}""")
                    Harness.succeeded(item)
                }
            n +=
                work("classify-sections") { item ->
                    seedOn(item, "SectionKind", """{"kind":"review_body"}""")
                    Harness.succeeded(item)
                }
            n +=
                work("cz-mentions") { item ->
                    seedOn(item, "Mention", """{"kind":"item"}""")
                    Harness.succeeded(item)
                }
            for (f in listOf(
                "chunk-recursive",
                "chunk-sentence",
                "lemmatize",
                "llm-mentions",
                "link-mentions",
                "normalize-review",
                "review-extract",
            )) {
                n += work(f)
            }
            return n
        }

        fun Harness.settle() {
            while (true) {
                drainHosted()
                val n = runDocproc()
                drain()
                if (n == 0) return
            }
        }

        fun subjectHarness() =
            Harness(
                extraKinds =
                    mapOf(
                        "embed" to HostedKind { i, _ -> HostedResult(Harness.succeeded(i)) },
                        "compile" to HostedKind { i, _ -> HostedResult(Harness.succeeded(i)) },
                    ),
            )

        "a section is classified once import has answered: its label reads the connector's fact" {
            val h = subjectHarness()
            val planId = h.register(Registrations.of("review-001.en")).planId
            h.drainHosted()

            fun labels() = h.steps(planId).filter { it.family == "classify-sections" }.map { it.state }
            h.step(planId, "import").state shouldBe StepState.STEP_QUEUED
            labels() shouldBe listOf(StepState.STEP_WAITING, StepState.STEP_WAITING)
            h.work("import")
            h.drain()
            labels() shouldBe listOf(StepState.STEP_QUEUED, StepState.STEP_QUEUED)
        }

        "a document registered without facts: import is skipped, and its sections are classified" {
            val h = subjectHarness()
            val planId = h.register(Registrations.of("claim-002.en")).planId
            h.drainHosted()
            h.step(planId, "import").state shouldBe StepState.STEP_SKIPPED
            val labels = h.steps(planId).filter { it.family == "classify-sections" }
            labels shouldHaveSize 4
            labels.map { it.state }.toSet() shouldBe setOf(StepState.STEP_QUEUED)
        }

        "two documents of one subject: ONE consolidate step, fired only when both documents' steps are done" {
            val h = subjectHarness()
            h.register(Registrations.of("review-001.en"))
            h.clock.advance(5)
            val b =
                h.register(
                    Registrations.of("review-002.cs") {
                        document =
                            document.toBuilder().setSubjectId("HL-1001").build()
                    },
                )
            val subject = Planner.subjectPlanId("HL-1001", Planner.LIVE_GENERATION, 1)
            // both split, no docproc step done yet: the debounce passes, the step stays WAITING — re-armed by a
            // debounce, so waiting rows do not pin the head of the due queue
            h.drainHosted()
            h.clock.advance(60)
            h.dispatcher.tick(h.state)
            h.step(subject, "consolidate-review", StepRow.subject("HL-1001")).let {
                it.state shouldBe StepState.STEP_WAITING
                it.notBefore shouldBe h.clock.now.plusSeconds(30)
            }
            h.settle()
            h.plan(b.planId).status shouldBe PlanStatus.PLAN_COMPLETE
            h.dispatcher.tick(h.state)
            h.step(subject, "consolidate-review", StepRow.subject("HL-1001")).state shouldBe StepState.STEP_WAITING
            h.clock.advance(31)
            h.dispatcher.tick(h.state)
            h.step(subject, "consolidate-review", StepRow.subject("HL-1001")).state shouldBe StepState.STEP_QUEUED
            val items = h.queued("consolidate-review")
            items shouldHaveSize 1
            items.single().unitIds shouldHaveSize 2 // both documents' DOCUMENT units
            h.state.tx { plansOfSubject("HL-1001", Planner.LIVE_GENERATION, "subject") } shouldHaveSize 1
            // records-review follows consolidate within the subject plan
            h.work("consolidate-review")
            h.drain()
            h.step(subject, "records-review", StepRow.subject("HL-1001")).state shouldBe StepState.STEP_QUEUED
        }

        "a subject dispatch reads each member's status through documentWithdrawn (the locked read): one withdrawn " +
            "meanwhile is left out of the work item" {
                val h = subjectHarness()
                val x = h.register(Registrations.of("review-001.en"))
                h.clock.advance(5)
                val b =
                    h.register(
                        Registrations.of("review-002.cs") {
                            document =
                                document.toBuilder().setSubjectId("HL-1001").build()
                        },
                    )
                val subject = Planner.subjectPlanId("HL-1001", Planner.LIVE_GENERATION, 1)
                h.drainHosted()
                h.settle()
                h.clock.advance(31)
                val xDoc = h.plan(x.planId).documentId
                val asked = mutableListOf<String>()
                // X's withdrawal committed while the dispatch waited on its row: only the locked read can see it
                val withdrawnMeanwhile =
                    InterceptedState(h.state) { tx ->
                        object : StateTx by tx {
                            override fun documentWithdrawn(documentId: String): Boolean {
                                asked += documentId
                                return documentId == xDoc || tx.documentWithdrawn(documentId)
                            }
                        }
                    }
                h.dispatcher.tick(withdrawnMeanwhile)
                h.step(subject, "consolidate-review", StepRow.subject("HL-1001")).state shouldBe StepState.STEP_QUEUED
                asked shouldContain xDoc
                h.queued("consolidate-review").single().unitIds shouldBe listOf(h.plan(b.planId).documentUnitId!!)
            }

        "a third document within the debounce re-arms not_before: still one step" {
            val h = subjectHarness()
            val subject = Planner.subjectPlanId("HL-1001", Planner.LIVE_GENERATION, 1)
            val scope = StepRow.subject("HL-1001")

            fun of(id: String) =
                Registrations.of("review-002.cs") {
                    document =
                        document
                            .toBuilder()
                            .setSubjectId("HL-1001")
                            .setDocumentId(id)
                            .build()
                }
            h.register(Registrations.of("review-001.en"))
            val armed = h.step(subject, "consolidate-review", scope).notBefore!!
            h.clock.advance(10)
            h.register(of("reviews:HL-1001:2026-10"))
            h.clock.advance(20)
            h.register(of("reviews:HL-1001:2026-11")) // the third, 20 s after the second: re-arms again
            h.step(subject, "consolidate-review", scope).notBefore shouldBe armed.plusSeconds(30)
            h.settle()
            h.clock.advance(15) // past the second document's debounce, inside the third's
            h.dispatcher.tick(h.state)
            h.step(subject, "consolidate-review", scope).state shouldBe StepState.STEP_WAITING
            h.clock.advance(16)
            h.dispatcher.tick(h.state)
            h.queued("consolidate-review").single().unitIds shouldHaveSize 3
            h.state.tx { plansOfSubject("HL-1001", Planner.LIVE_GENERATION, "subject") } shouldHaveSize 1
        }

        "a document arriving after the round was dispatched opens the next round over the whole subject" {
            val h = subjectHarness()
            h.register(Registrations.of("review-001.en"))
            h.settle()
            h.clock.advance(31)
            h.dispatcher.tick(h.state)
            h.queued("consolidate-review") shouldHaveSize 1
            h.register(
                Registrations.of("review-002.cs") {
                    document =
                        document.toBuilder().setSubjectId("HL-1001").build()
                },
            )
            val rounds = h.state.tx { plansOfSubject("HL-1001", Planner.LIVE_GENERATION, "subject") }
            rounds.map { it.planId } shouldBe listOf("subject:HL-1001/g0", "subject:HL-1001/g0/r2")
        }

        // ── Subject members, failures, rounds ───────────────────────────────────────────────────────

        fun review(
            id: String,
            version: String = "1",
        ) = Registrations.of("review-002.cs") {
            document =
                document
                    .toBuilder()
                    .setSubjectId("HL-1001")
                    .setDocumentId(id)
                    .setVersion(version)
                    .build()
        }

        fun reviewOneV(version: String) =
            Registrations.of("review-001.en") { document = document.toBuilder().setVersion(version).build() }

        val scope = StepRow.subject("HL-1001")
        val round1 = Planner.subjectPlanId("HL-1001", Planner.LIVE_GENERATION, 1)
        val round2 = Planner.subjectPlanId("HL-1001", Planner.LIVE_GENERATION, 2)
        val refused = StoreException(422, "unit/tree", "refused")

        "a member whose split FAILED fails the subject step, naming it; the next document opens round 2" {
            val h = subjectHarness()
            val one = h.register(Registrations.of("review-001.en"))
            h.store.failTimes(3, refused) // the split's three attempts (retries: 2)
            h.drainHosted()
            h.step(one.planId, "split").state shouldBe StepState.STEP_FAILED
            h.register(review("review-002"))
            h.settle()
            h.clock.advance(31)
            h.dispatcher.tick(h.state)
            h.step(round1, "consolidate-review", scope).let {
                it.state shouldBe StepState.STEP_FAILED
                it.error shouldBe "${one.document.documentId}@1: split failed"
            }
            h.plan(round1).status shouldBe PlanStatus.PLAN_PARTIAL
            h.register(review("review-003"))
            h.state.tx { plansOfSubject("HL-1001", Planner.LIVE_GENERATION, "subject") }.map { it.planId } shouldBe
                listOf(round1, round2)
        }

        "a subject step reading round 1's consolidation does not wait for round 2's member" {
            val h = subjectHarness()
            h.register(Registrations.of("review-001.en"))
            h.settle()
            h.clock.advance(31)
            h.dispatcher.tick(h.state)
            h.step(round1, "consolidate-review", scope).state shouldBe StepState.STEP_QUEUED
            // arrives after round 1 was dispatched: it opens round 2, its split has not run
            val three = h.register(review("review-003"))
            h.work("consolidate-review")
            h.drain()
            h.step(round1, "records-review", scope).state shouldBe StepState.STEP_QUEUED
            // round 2 consolidates the newcomer, over the whole subject
            h.settle()
            h.clock.advance(31)
            h.dispatcher.tick(h.state)
            h.step(round2, "consolidate-review", scope).state shouldBe StepState.STEP_QUEUED
            h.queued("consolidate-review").single { it.planId == round2 }.unitIds shouldContain
                h.plan(three.planId).documentUnitId!!
            h.state
                .tx { stepsInState(StepState.STEP_WAITING, 10_000) }
                .filter { it.remaining == 0 && it.notBefore == null } shouldBe emptyList()
        }

        "a barrier-free subject step left undecided gets not_before = now, and the tick picks it up" {
            val h = subjectHarness()
            val subject = Planner.subjectPlanId("HL-9", Planner.LIVE_GENERATION, 1)
            val at = h.clock.now

            fun row(
                family: String,
                state: StepState,
                remaining: Int,
                deps: List<String>,
            ) = StepRow(
                stepId = Planner.stepId(subject, family, StepRow.subject("HL-9")),
                planId = subject,
                family = family,
                versionHash = "v",
                unitScope = StepRow.subject("HL-9"),
                unitId = null,
                state = state,
                remaining = remaining,
                dependsOn = deps,
                whenExpr = "",
                runId = if (state == StepState.STEP_QUEUED) "$family/1" else null,
                visibility = "ACTIVE",
                updatedAt = at,
            )
            val plan =
                PlanRow(
                    planId = subject,
                    kind = PlanRow.KIND_SUBJECT,
                    documentId = "",
                    version = "",
                    subjectId = "HL-9",
                    feed = "mini-extract",
                    generation = Planner.LIVE_GENERATION,
                    round = 1,
                    status = PlanStatus.PLAN_RUNNING,
                    registryVersion = "r",
                    planHash = "h",
                    createdAt = at,
                )
            val consolidate = row("consolidate-review", StepState.STEP_QUEUED, 0, listOf("split", "normalize-review"))
            val records = row("records-review", StepState.STEP_WAITING, 1, listOf("split", "consolidate-review"))
            h.state.tx {
                putPlan(plan)
                putStep(consolidate)
                putStep(records)
            }
            // no member plan yet: the decision is "still waiting" — the row must not be stranded at 0
            h.state.tx { h.planner.onStepFinished(this, consolidate, StepState.STEP_DONE) } shouldBe emptyList()
            h.state.tx { step(records.stepId)!! }.let {
                it.state shouldBe StepState.STEP_WAITING
                it.remaining shouldBe 0
                it.notBefore shouldBe at
            }
            h.state.tx {
                putPlan(
                    plan.copy(
                        planId = "p-member",
                        kind = PlanRow.KIND_DOCUMENT,
                        documentId = "d",
                        version = "1",
                        round = 1,
                        documentUnitId = 77,
                    ),
                )
            }
            h.dispatcher.tick(h.state)
            h.state.tx { step(records.stepId)!! }.state shouldBe StepState.STEP_QUEUED
            h.queued("records-review").single().unitIds shouldBe listOf(77L)
        }

        "the members are the newest version of each document — v1 neither gates nor feeds the subject step" {
            val h = subjectHarness()
            val v1 = h.register(reviewOneV("1"))
            h.drainHosted()
            // v1 split; its docproc work is never answered (hidden for the spec's length)
            h.pack.feeds
                .getValue("mini-extract")
                .processors
                .flatMap { listOf(Queues.work(it.family, hi = true), Queues.work(it.family)) }
                .forEach { h.state.read(it, 1_000_000, 1_000) }
            h.clock.advance(1) // v2 is newer by created_at
            val v2 = h.register(reviewOneV("2"))
            val two = h.register(review("review-002"))
            h.settle()
            h.clock.advance(31)
            h.dispatcher.tick(h.state)
            h.step(round1, "consolidate-review", scope).state shouldBe StepState.STEP_QUEUED
            h.queued("consolidate-review").single().unitIds shouldContainExactlyInAnyOrder
                listOf(h.plan(v2.planId).documentUnitId!!, h.plan(two.planId).documentUnitId!!)
            h.plan(v1.planId).documentUnitId shouldNotBe null
        }

        "a FAILED split of an older version does not block the subject" {
            val h = subjectHarness()
            val v1 = h.register(reviewOneV("1"))
            h.store.failTimes(3, refused)
            h.drainHosted()
            h.step(v1.planId, "split").state shouldBe StepState.STEP_FAILED
            h.clock.advance(1)
            h.register(reviewOneV("2"))
            h.register(review("review-002"))
            h.settle()
            h.clock.advance(31)
            h.dispatcher.tick(h.state)
            h.step(round1, "consolidate-review", scope).state shouldBe StepState.STEP_QUEUED
        }

        "a completion reads its plan's steps a fixed number of times, any plan size" {
            /** The `steps(planId)` reads one section completion makes, in a plan of [n] sections. */
            fun readsPerCompletion(n: Int): List<Int> {
                val state =
                    InMemoryProcessingState(
                        org.tatrman.docwh.pipeline
                            .TestClock(),
                    )
                val planner = Planner(TestPack.pack, FakeStore())
                val doc = Registrations.of("sheet-001.en").document
                val graph = TestPack.pack.feeds.getValue(doc.feed)
                val split = state.tx { planner.planDocument(this, doc, "a-1", graph) }.ready.single()
                state.tx { planner.onStepFinished(this, split, StepState.STEP_DONE, (1..n).map { 9000L + it }) }
                var reads = 0
                val counting =
                    org.tatrman.docwh.pipeline.InterceptedState(state) { tx ->
                        object : org.tatrman.docwh.pipeline.state.StateTx by tx {
                            override fun steps(planId: String): List<StepRow> = tx.steps(planId).also { reads++ }
                        }
                    }
                val chunks = state.tx { steps(split.planId) }.filter { it.family == "chunk-recursive" }
                chunks shouldHaveSize n
                return chunks.map { c ->
                    reads = 0
                    counting.tx { planner.onStepFinished(this, c, StepState.STEP_DONE) }
                    reads
                }
            }
            val small = readsPerCompletion(3)
            val large = readsPerCompletion(300)
            // the cascade reads the steps once, the status refresh once: not once per finished source or section
            large.toSet() shouldBe small.toSet()
            large.max() shouldBe 2
            // and 300 sections' completions stay well inside a generous bound (the blocked fixpoint is skipped)
            val started = System.nanoTime()
            readsPerCompletion(300)
            (System.nanoTime() - started) / 1_000_000 shouldBeLessThan 5_000L
        }
    })
