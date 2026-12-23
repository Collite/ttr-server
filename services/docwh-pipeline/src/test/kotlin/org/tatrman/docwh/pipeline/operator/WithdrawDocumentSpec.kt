// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.pipeline.operator

import io.grpc.Status
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.tatrman.docwh.pipeline.Harness
import org.tatrman.docwh.pipeline.Registrations
import org.tatrman.docwh.pipeline.catalog.AssetRefusedException
import org.tatrman.docwh.pipeline.catalog.DocumentWithdrawal
import org.tatrman.docwh.pipeline.clients.StoreException
import org.tatrman.docwh.pipeline.manifest.PackState
import org.tatrman.docwh.pipeline.plan.Planner
import org.tatrman.docwh.pipeline.runs.Reprocessing
import org.tatrman.docwh.pipeline.state.AffectedRow
import org.tatrman.docwh.pipeline.state.DocumentState
import org.tatrman.docwh.pipeline.state.PlanRow
import org.tatrman.docwh.pipeline.state.RunRow
import org.tatrman.docwh.pipeline.v1.PlanStatus
import org.tatrman.docwh.pipeline.v1.RetryPlanRequest
import org.tatrman.docwh.pipeline.v1.RetryStepRequest
import org.tatrman.docwh.pipeline.v1.StepState
import java.time.Instant

/**
 * The operator's withdrawal of a registered document (`POST /v1/documents/{id}/withdraw`, [Operations.withdrawDocument])
 * and what refuses it afterwards: who may (a person with docwh-operator who sees it, never the service identity), the
 * order (the in-flight check under the row lock, the catalogue, the pipeline, the Store, `done`), a Store failure left
 * `pending` and finished by the same call, a `done` one answered without the Store, and the four guards after it.
 */
class WithdrawDocumentSpec :
    StringSpec({
        val person = Caller("ops-person", operator = true, mart = null)

        /** The harness's Operations with the planner, the dispatcher and the Store the withdrawal needs. */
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

        /** Two documents run to the end; answers the first's id (the one withdrawn) and the second's. */
        fun twoDone(h: Harness): Pair<String, String> {
            val assets = Reprocessing.sheets(h)
            val ids =
                assets.map { a ->
                    h.state
                        .tx { documents() }
                        .first { it.planId == a.planId }
                        .documentId
                }
            return ids[0] to ids[1]
        }

        fun refused(block: () -> Any): OperationException = shouldThrow<OperationException> { block() }

        "who: the service token, a non-operator, an unseen document, a blank reason, an unknown id; nothing written" {
            val h = Harness()
            val (x, _) = twoDone(h)
            val o = ops(h)
            refused { o.withdrawDocument(Caller.INTERNAL, x, "gdpr") }.let {
                it.code shouldBe Status.Code.PERMISSION_DENIED
                it.slug shouldBe "auth/person-required"
            }
            refused { o.withdrawDocument(Caller("reader", operator = false, mart = null), x, "gdpr") }.slug shouldBe
                "auth/operator-required"
            refused { o.withdrawDocument(Caller("scoped", operator = true, mart = { false }), x, "gdpr") }.let {
                it.code shouldBe Status.Code.PERMISSION_DENIED
                it.slug shouldBe "document/not-visible"
            }
            refused { o.withdrawDocument(person, x, "  ") }.code shouldBe Status.Code.INVALID_ARGUMENT
            refused { o.withdrawDocument(person, "no-such-document", "gdpr") }.code shouldBe Status.Code.NOT_FOUND
            h.catalog.withdrawal(x) shouldBe null
            h.state
                .tx { documentsOf(x) }
                .map { it.status }
                .toSet() shouldBe setOf("planned")
            h.store.calls
                .filter { it.startsWith("withdraw") }
                .shouldBeEmpty()
        }

        "a run in flight refuses it (409, naming the run), nothing written; once it has ended it goes on" {
            val h = Harness()
            val (x, _) = twoDone(h)
            val doc = h.state.tx { documentsOf(x) }.single()
            val connectorStatus =
                h.catalog
                    .versionsOf(x)
                    .map { it.document.status }
                    .toSet()
            val run =
                RunRow(
                    "flight/1",
                    "flight",
                    doc.planId,
                    "chunk-recursive",
                    "hash",
                    x,
                    Planner.ACTIVE,
                    worker = "docproc",
                    startedAt = Instant.EPOCH,
                    generation = "g0",
                )
            h.state.tx { putRun(run) }
            refused { ops(h).withdrawDocument(person, x, "gdpr") }.let {
                it.code shouldBe Status.Code.FAILED_PRECONDITION
                it.slug shouldBe "document/runs-in-flight"
                it.message shouldContain "flight/1"
            }
            h.catalog.withdrawal(x) shouldBe null
            h.catalog
                .versionsOf(x)
                .map { it.document.status }
                .toSet() shouldBe connectorStatus
            h.state
                .tx { documentsOf(x) }
                .map { it.status }
                .toSet() shouldBe setOf("planned")
            h.store.calls
                .filter { it.startsWith("withdraw") }
                .shouldBeEmpty()

            h.state.tx { putRun(run.copy(status = org.tatrman.dx.protocol.CompletionStatus.SUCCEEDED)) }
            ops(h).withdrawDocument(person, x, "gdpr")
            h.catalog.withdrawal(x)!!.state shouldBe DocumentWithdrawal.DONE
        }

        "a run in flight of its subject refuses it (409 naming it); another subject's run does not" {
            val h = Harness()
            val (x, _) = twoDone(h)
            val doc = h.state.tx { documentsOf(x) }.single()
            val subject = "subject-of-x"
            h.state.tx { putDocument(doc.copy(subjectId = subject)) }
            val at = Instant.parse("2026-12-21T12:00:00Z")

            fun subjectPlan(
                id: String,
                of: String,
            ) = PlanRow(
                id,
                PlanRow.KIND_SUBJECT,
                "",
                "",
                of,
                "feed",
                "g9",
                1,
                PlanStatus.PLAN_RUNNING,
                "r",
                "h",
                createdAt = at,
            )
            h.state.tx {
                putPlan(subjectPlan("subject:$subject/g9", subject))
                putPlan(subjectPlan("subject:elsewhere/g9", "elsewhere"))
                for ((run, plan) in listOf("s-run/1" to "subject:$subject/g9", "other/1" to "subject:elsewhere/g9")) {
                    putRun(
                        RunRow(
                            run,
                            "step-$run",
                            plan,
                            "consolidate-review",
                            "hash",
                            "",
                            Planner.ACTIVE,
                            worker = "docproc",
                            startedAt = Instant.EPOCH,
                            generation = "g9",
                        ),
                    )
                }
            }
            refused { ops(h).withdrawDocument(person, x, "gdpr") }.let {
                it.slug shouldBe "document/runs-in-flight"
                it.message shouldContain "s-run/1"
                (it.message ?: "").contains("other/1") shouldBe false
            }
            h.catalog.withdrawal(x) shouldBe null
        }

        "the order: both DBs withdrawn, the Store once, the row done; the answer keeps and is not reversible" {
            val h = Harness()
            val (x, y) = twoDone(h)
            val before = h.catalog.versionsOf(x).associate { it.document.version to it.document.status }
            val sourcesOfX =
                h.store.sources
                    .filterValues { it.source.metadata["documentId"]?.single == x }
                    .keys
            val answer =
                Json
                    .parseToJsonElement(
                        ops(h).withdrawDocument(person, x, " a data subject's request "),
                    ).jsonObject

            answer["state"]!!.jsonPrimitive.content shouldBe "done"
            answer["alreadyWithdrawn"]!!.jsonPrimitive.boolean shouldBe false
            answer["statusBefore"]!!.jsonObject.mapValues { it.value.jsonPrimitive.content } shouldBe before
            answer["reversible"]!!.jsonPrimitive.boolean shouldBe false
            answer["kept"]!!.jsonArray.map { it.jsonPrimitive.content } shouldContainExactly WITHDRAWAL_KEPT
            WITHDRAWAL_KEPT.last() shouldContain "subject's next round"
            answer["subjects"]!!.jsonArray.map { it.jsonPrimitive.content } shouldBe
                h.catalog
                    .versionsOf(x)
                    .map { it.document.subjectId }
                    .filter { it.isNotEmpty() }
                    .distinct()
                    .sorted()
            answer["withdrawnBy"]!!.jsonPrimitive.content shouldBe "ops-person"
            answer["reason"]!!.jsonPrimitive.content shouldBe "a data subject's request"
            answer["removed"]!!
                .jsonObject["sourceIds"]!!
                .jsonArray
                .map { it.jsonPrimitive.content.toLong() }
                .toSet() shouldBe
                sourcesOfX

            h.store.calls.filter { it.startsWith("withdraw") } shouldBe listOf("withdraw:$x")
            h.catalog.withdrawal(x)!!.state shouldBe DocumentWithdrawal.DONE
            h.catalog
                .versionsOf(x)
                .map { it.document.status }
                .toSet() shouldBe setOf(DocumentWithdrawal.WITHDRAWN)
            h.state
                .tx { documentsOf(x) }
                .map { it.status }
                .toSet() shouldBe setOf(DocumentState.WITHDRAWN)
            // the other document is untouched, and the catalogue keeps X's rows
            h.catalog.withdrawal(y) shouldBe null
            h.state
                .tx { documentsOf(y) }
                .map { it.status }
                .toSet() shouldBe setOf("planned")
            h.catalog.versionsOf(x).size shouldBe 1
        }

        "a Store failure: 502, stays pending; the same call finishes it; a done one skips the Store" {
            val h = Harness()
            val (x, _) = twoDone(h)
            h.store.failNext = StoreException(503, "store/unavailable", "down")
            refused { ops(h).withdrawDocument(person, x, "gdpr") }.let {
                it.slug shouldBe "store/unavailable"
                it.http shouldBe 502
            }
            h.catalog.withdrawal(x)!!.state shouldBe DocumentWithdrawal.PENDING
            h.state
                .tx { documentsOf(x) }
                .map { it.status }
                .toSet() shouldBe setOf(DocumentState.WITHDRAWN)

            val second = Json.parseToJsonElement(ops(h).withdrawDocument(person, x, "a later reason")).jsonObject
            second["state"]!!.jsonPrimitive.content shouldBe "done"
            second["reason"]!!.jsonPrimitive.content shouldBe "gdpr" // the first request's reason stays
            second["statusBefore"]!!.jsonObject.values.map { it.jsonPrimitive.content } shouldNotContain
                DocumentState.WITHDRAWN
            h.store.calls.count { it.startsWith("withdraw") } shouldBe 2

            val third = Json.parseToJsonElement(ops(h).withdrawDocument(person, x, "gdpr")).jsonObject
            third["alreadyWithdrawn"]!!.jsonPrimitive.boolean shouldBe true
            h.store.calls.count { it.startsWith("withdraw") } shouldBe 2
        }

        "a step retry and a plan retry of a withdrawn document are refused, 409 document/withdrawn" {
            val h = Harness()
            val (x, _) = twoDone(h)
            val planId =
                h.state
                    .tx { documentsOf(x) }
                    .single()
                    .planId
            val step = h.steps(planId).first()
            ops(h).withdrawDocument(person, x, "gdpr")
            h.state.tx { putStep(step.copy(state = StepState.STEP_FAILED)) }
            refused { ops(h).retryStep(person, RetryStepRequest.newBuilder().setStepId(step.stepId).build()) }.let {
                it.code shouldBe Status.Code.FAILED_PRECONDITION
                it.slug shouldBe "document/withdrawn"
            }
            refused { ops(h).retryPlan(person, RetryPlanRequest.newBuilder().setPlanId(planId).build()) }.slug shouldBe
                "document/withdrawn"
        }

        "a run start of a withdrawn document's step fails the step (document/withdrawn) and sends nothing" {
            val h = Harness()
            val (x, _) = twoDone(h)
            val planId =
                h.state
                    .tx { documentsOf(x) }
                    .single()
                    .planId
            val step = h.steps(planId).last()
            ops(h).withdrawDocument(person, x, "gdpr")
            val runs =
                h.state
                    .tx {
                        runs(
                            org.tatrman.docwh.pipeline.state
                                .RunQuery(documentId = x, limit = 1000),
                        )
                    }.size
            h.state.tx { putStep(step.copy(state = StepState.STEP_READY, runId = null)) }
            h.state.tx { h.dispatcher.dispatch(this, listOf(step(step.stepId)!!)) }
            h.state.tx { step(step.stepId)!! }.let {
                it.state shouldBe StepState.STEP_FAILED
                it.error shouldBe "document/withdrawn"
            }
            h.state
                .tx {
                    runs(
                        org.tatrman.docwh.pipeline.state
                            .RunQuery(documentId = x, limit = 1000),
                    )
                }.size shouldBe
                runs
        }

        "RegisterAsset refuses the withdrawn document: the same bytes, a new version, and recovery's lost plan" {
            val h = Harness()
            val (x, _) = twoDone(h)
            ops(h).withdrawDocument(person, x, "gdpr")
            shouldThrow<AssetRefusedException> { h.register(Registrations.of("sheet-001.en")) }.let {
                it.slug shouldBe "asset/withdrawn"
                it.status shouldBe Status.Code.FAILED_PRECONDITION
            }
            shouldThrow<AssetRefusedException> {
                h.register(
                    Registrations.of("sheet-001.en") {
                        document =
                            document.toBuilder().setVersion("v-next").build()
                    },
                )
            }.slug shouldBe "asset/withdrawn"
            h.catalog.versionsOf(x).size shouldBe 1
            // the pipeline DB lost: only the other document is planned again
            val lost = Harness(shared = h, lostState = true)
            lost.recovery.run().planned shouldBe 1
            lost.state.tx { documentsOf(x) }.shouldBeEmpty()
        }

        "a job estimated before the withdrawal marks the document skipped at its approval and plans the other" {
            val h = Harness()
            val (x, y) = twoDone(h)
            val v2 = Harness(Reprocessing.chunkV2, shared = h)
            val estimated = v2.lifecycle.reprocess("chunk-recursive", "2", null, "")
            estimated.documents shouldBe 2
            ops(h).withdrawDocument(person, x, "gdpr")
            val job = v2.lifecycle.approve(estimated.jobId)
            val rows = v2.state.tx { affected(job.changeId) }.associateBy { it.documentId }
            rows.getValue(x).state shouldBe AffectedRow.SKIPPED
            rows.getValue(y).state shouldBe AffectedRow.PLANNED
        }

        "membersOf leaves a withdrawn document out of its subject" {
            val h = Harness()
            val at = Instant.parse("2026-12-21T12:00:00Z")

            fun plan(
                id: String,
                doc: String,
                kind: String = PlanRow.KIND_DOCUMENT,
            ) = PlanRow(id, kind, doc, "v1", "s", "feed", "g1", 1, PlanStatus.PLAN_COMPLETE, "r", "h", createdAt = at)
            val subject = plan("subject:s/g1", "", PlanRow.KIND_SUBJECT)
            h.state.tx {
                putPlan(subject)
                for (d in listOf("a", "b")) {
                    putPlan(plan("plan-$d", d))
                    putDocument(DocumentState(d, "v1", "feed", "s", "asset-$d", "plan-$d", "h", "planned", at))
                }
            }
            h.state.tx { Planner.membersOf(this, subject) }.map { it.documentId } shouldBe listOf("a", "b")
            h.state.tx { putDocument(documentsOf("a").single().copy(status = DocumentState.WITHDRAWN)) }
            h.state.tx { Planner.membersOf(this, subject) }.map { it.documentId } shouldBe listOf("b")
        }
    })
