// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.pipeline.operator

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldStartWith
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.tatrman.docwh.pipeline.Harness
import org.tatrman.docwh.pipeline.Registrations
import org.tatrman.docwh.pipeline.catalog.DocumentWithdrawal
import org.tatrman.docwh.pipeline.clients.StoreException
import org.tatrman.docwh.pipeline.manifest.PackLoader
import org.tatrman.docwh.pipeline.manifest.PackState
import org.tatrman.docwh.pipeline.manifest.TestPack
import org.tatrman.docwh.pipeline.plan.Planner
import org.tatrman.docwh.pipeline.state.AffectedRow
import org.tatrman.docwh.pipeline.state.PlanRow
import org.tatrman.docwh.pipeline.state.StepRow
import org.tatrman.docwh.pipeline.v1.JobStatus

/**
 * A withdrawal prepares its subjects' rebuild ([Operations.withdrawDocument]): after the Store step and `done`, one job
 * over every subject of the document, `JOB_ESTIMATED`, from the pack's first subject-level families, never approved
 * here; its id kept on the withdrawal row and answered again on a repeat. An open job that holds one of the subjects'
 * documents refuses it (`job/overlap`), and the withdrawal stays done; `prepareRebuild: false` prepares nothing.
 */
class WithdrawPreparesRebuildSpec :
    StringSpec({
        val person = Caller("ops-person", operator = true, mart = null)
        val subject = "HL-1001"
        val x = "reviews:HL-1001:2026-09" // review-001.en, withdrawn
        val other = "reviews:HL-2040:2026-08" // review-002.cs

        fun ops(h: Harness) =
            Operations(
                PackState.Loaded(h.pack),
                h.catalog,
                h.registration,
                h.state,
                h.lifecycle,
                h.planner,
                h.dispatcher,
                store = h.store,
            )

        /** review-001 and review-002, both members of [subject], run to the end: two live rounds. */
        fun twoMembers(h: Harness) {
            h.register(Registrations.of("review-001.en"))
            h.runToEnd()
            h.register(
                Registrations.of("review-002.cs") { document = document.toBuilder().setSubjectId(subject).build() },
            )
            h.runToEnd()
        }

        fun withdraw(
            h: Harness,
            prepare: Boolean = true,
        ): JsonObject = Json.parseToJsonElement(ops(h).withdrawDocument(person, x, "gdpr", prepare)).jsonObject

        fun JsonObject.rebuild(): JsonObject = this["rebuild"]!!.jsonObject

        fun JsonObject.strings(k: String): List<String> = this[k]!!.jsonArray.map { it.jsonPrimitive.content }

        fun jobs(h: Harness) = h.state.tx { jobs(100) }

        "a member's withdrawal answers an ESTIMATED job over its subjects, from the first subject family, kept" {
            val h = Harness()
            twoMembers(h)
            val r = withdraw(h).rebuild()
            val jobId = r["jobId"]!!.jsonPrimitive.content
            r["status"]!!.jsonPrimitive.content shouldBe "JOB_ESTIMATED"
            r.strings("subjects") shouldBe listOf(subject)
            val job = h.state.tx { job(jobId) }!!
            job.status shouldBe JobStatus.JOB_ESTIMATED
            job.family shouldBe "consolidate-review" // read from the pack: the subject family no other feeds
            Json
                .parseToJsonElement(job.scopeJson!!)
                .jsonObject
                .strings("subjectIds") shouldBe listOf(subject)
            h.lifecycle
                .affectedSet(jobId)
                .first.familiesTransitive shouldContainExactly listOf("consolidate-review", "records-review")
            r["estimate"]!!.jsonObject.strings("families") shouldContainExactly
                listOf("consolidate-review", "records-review")
            h.catalog.withdrawal(x)!!.rebuildJobId shouldBe jobId
            jobs(h).map { it.jobId } shouldBe listOf(jobId)
        }

        "the rebuild a withdrawal prepares carries the estimate's text" {
            val h =
                Harness(
                    PackLoader.load(
                        TestPack.with("processors/consolidate-review.yaml") {
                            it.replace("budget: {", "budget: { max_cost_per_run_usd: 0.01,")
                        },
                    ),
                )
            twoMembers(h)
            val r = withdraw(h).rebuild()
            r["estimate"]!!.jsonObject["detail"]!!.jsonPrimitive.content shouldBe
                h.lifecycle.job(r["jobId"]!!.jsonPrimitive.content).detail
            r["estimate"]!!.jsonObject["detail"]!!.jsonPrimitive.content shouldStartWith "cost up to "
        }

        "a document of no subject prepares nothing" {
            val h = Harness()
            h.register(Registrations.of("review-001.en") { document = document.toBuilder().setSubjectId("").build() })
            h.runToEnd()
            val answer = withdraw(h)
            answer.strings("subjects").shouldBeEmpty()
            answer.rebuild()["skipped"]!!.jsonPrimitive.content shouldBe "no subjects"
            jobs(h).shouldBeEmpty()
            h.catalog.withdrawal(x)!!.rebuildJobId shouldBe null
        }

        "an open job over the subject refuses it (job/overlap) naming it and pendingSubjects; the withdrawal is done" {
            val h = Harness()
            twoMembers(h)
            val open = h.lifecycle.reprocess("consolidate-review", "", """{"subjectIds":["$subject"]}""", "")
            val answer = withdraw(h)
            answer["state"]!!.jsonPrimitive.content shouldBe "done"
            val r = answer.rebuild()
            r["refused"]!!.jsonPrimitive.content shouldBe "job/overlap"
            r.strings("openJobs") shouldBe listOf(open.jobId)
            r.strings("pendingSubjects") shouldBe listOf(subject)
            h.catalog.withdrawal(x)!!.state shouldBe DocumentWithdrawal.DONE
            h.catalog.withdrawal(x)!!.rebuildJobId shouldBe null
            jobs(h).map { it.jobId } shouldBe listOf(open.jobId)
        }

        "an open job over another subject's documents does not block the rebuild" {
            val h = Harness()
            h.register(Registrations.of("review-001.en"))
            h.register(Registrations.of("review-002.cs"))
            h.runToEnd()
            val open = h.lifecycle.reprocess("consolidate-review", "", """{"subjectIds":["HL-2040"]}""", "")
            val r = withdraw(h).rebuild()
            r["status"]!!.jsonPrimitive.content shouldBe "JOB_ESTIMATED"
            r["jobId"]!!.jsonPrimitive.content shouldNotBe open.jobId
            jobs(h).size shouldBe 2
        }

        "prepareRebuild: false prepares nothing and names the pending subjects" {
            val h = Harness()
            twoMembers(h)
            val r = withdraw(h, prepare = false).rebuild()
            r["skipped"]!!.jsonPrimitive.content shouldBe "prepareRebuild=false"
            r.strings("pendingSubjects") shouldBe listOf(subject)
            jobs(h).shouldBeEmpty()
        }

        "a repeat answers the same job and prepares no other; with none prepared it answers already withdrawn" {
            val h = Harness()
            twoMembers(h)
            val first = withdraw(h).rebuild()["jobId"]!!.jsonPrimitive.content
            val again = withdraw(h)
            again["alreadyWithdrawn"]!!.jsonPrimitive.boolean shouldBe true
            again.rebuild()["jobId"]!!.jsonPrimitive.content shouldBe first
            again.rebuild()["status"]!!.jsonPrimitive.content shouldBe "JOB_ESTIMATED"
            jobs(h).map { it.jobId } shouldBe listOf(first)

            val h2 = Harness()
            twoMembers(h2)
            withdraw(h2, prepare = false)
            val r = withdraw(h2).rebuild()
            r["skipped"]!!.jsonPrimitive.content shouldBe "already withdrawn"
            r.strings("pendingSubjects") shouldBe listOf(subject)
            jobs(h2).shouldBeEmpty()
        }

        "a Store failure prepares nothing (no job without a withdrawal); the call that finishes it prepares the job" {
            val h = Harness()
            twoMembers(h)
            h.store.failNext = StoreException(503, "store/unavailable", "down")
            shouldThrow<OperationException> { withdraw(h) }.slug shouldBe "store/unavailable"
            h.catalog.withdrawal(x)!!.state shouldBe DocumentWithdrawal.PENDING
            jobs(h).shouldBeEmpty()
            val r = withdraw(h).rebuild()
            jobs(h).map { it.jobId } shouldBe listOf(r["jobId"]!!.jsonPrimitive.content)
        }

        "the job, approved and run, plans the subject without the withdrawn member; its promotion retires both rounds" {
            val h = Harness()
            twoMembers(h)
            val scope = StepRow.subject(subject)
            val earlier =
                (1..2).map {
                    h
                        .step(
                            Planner.subjectPlanId(subject, Planner.LIVE_GENERATION, it),
                            "consolidate-review",
                            scope,
                        ).runId!!
                }
            val jobId = withdraw(h).rebuild()["jobId"]!!.jsonPrimitive.content
            val job = h.lifecycle.approve(jobId)
            val rows =
                h.state
                    .tx { affected(job.changeId) }
                    .filter { !it.isSubject }
                    .associate { it.documentId to it.state }
            rows shouldBe mapOf(other to AffectedRow.PLANNED) // the withdrawn member is not in the job
            h.runToEnd()
            h.lifecycle.promoteJob(jobId).status shouldBe JobStatus.JOB_PROMOTED
            val rebuilt =
                h.state
                    .tx { plansOfSubject(subject, job.generation, PlanRow.KIND_SUBJECT) }
                    .maxBy { it.createdAt }
            h.state.tx { Planner.membersOf(this, rebuilt) }.map { it.documentId } shouldBe listOf(other)
            h.store
                .runStates(earlier)
                .values
                .map { it.state }
                .distinct() shouldBe listOf("SUPERSEDED")
        }
    })
