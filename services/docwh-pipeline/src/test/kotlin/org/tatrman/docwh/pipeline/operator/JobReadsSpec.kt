// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.pipeline.operator

import io.grpc.Status
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import org.tatrman.docwh.pipeline.Harness
import org.tatrman.docwh.pipeline.catalog.AssetCatalog
import org.tatrman.docwh.pipeline.grpc.PlanProtos
import org.tatrman.docwh.pipeline.manifest.PackState
import org.tatrman.docwh.pipeline.state.PlanRow
import org.tatrman.docwh.pipeline.v1.JobRequest
import org.tatrman.docwh.pipeline.v1.ListJobsRequest

class JobReadsSpec :
    StringSpec({
        fun req(id: String) = JobRequest.newBuilder().setJobId(id).build()
        val scoped = Caller("reader", true, { it == "visible" })
        val admin = Caller("admin", true, null)

        fun denied(
            ops: Operations,
            id: String,
            caller: Caller = scoped,
        ) {
            val absent = shouldThrow<OperationException> { ops.getJob(caller, req("missing")) }
            for (read in listOf<() -> Any>({ ops.getJob(caller, req(id)) }, { ops.getAffectedSet(caller, req(id)) })) {
                val e = shouldThrow<OperationException> { read() }
                e.code shouldBe Status.Code.NOT_FOUND
                e.slug shouldBe absent.slug
                e.message shouldBe absent.message
            }
        }

        "whole jobs preserve their complete authorized bodies and withhold hidden or mixed bodies" {
            val h = Harness()
            val f = JobReadFixture(h.state, h.catalog)
            f.document("a", "visible")
            f.document("b", "hidden")
            val visible = f.job("job-visible", listOf("a" to "v1"))
            f.job("job-hidden", listOf("b" to "v1"), 1)
            f.job("job-mixed", listOf("a" to "v1", "b" to "v1"), 2)
            h.operations.getJob(scoped, req(visible.jobId)) shouldBe
                PlanProtos.job(visible, listOf("family", "downstream"))
            h.operations.getAffectedSet(scoped, req(visible.jobId)).documentIdsList shouldBe listOf("a")
            denied(h.operations, "job-hidden")
            denied(h.operations, "job-mixed")
            h.operations.listJobs(scoped, ListJobsRequest.getDefaultInstance()).jobsList shouldBe
                listOf(PlanProtos.job(visible))
        }

        "filter precedes limit and keeps newest first while admin and internal retain every job" {
            val h = Harness()
            val f = JobReadFixture(h.state, h.catalog)
            f.document("a", "visible")
            f.document("b", "hidden")
            f.job("job-old", listOf("a" to "v1"))
            f.job("job-new", listOf("a" to "v1"), 1)
            f.job("job-hidden", listOf("b" to "v1"), 2)
            val one = ListJobsRequest.newBuilder().setLimit(1).build()
            h.operations
                .listJobs(scoped, one)
                .jobsList
                .map { it.jobId } shouldBe listOf("job-new")
            h.operations
                .listJobs(scoped, ListJobsRequest.getDefaultInstance())
                .jobsList
                .map { it.jobId } shouldBe
                listOf("job-new", "job-old")
            for (caller in listOf(admin, Caller.INTERNAL)) {
                h.operations.listJobs(caller, ListJobsRequest.getDefaultInstance()).jobsCount shouldBe 3
                h.operations.getJob(caller, req("job-hidden")).jobId shouldBe "job-hidden"
            }
        }

        "empty, missing catalogue or exact version, missing subject plan and empty subject membership fail closed" {
            val h = Harness()
            val f = JobReadFixture(h.state, h.catalog)
            f.document("a", "visible", "v2") // never substitute the latest version
            f.plan("subject-empty", "", kind = PlanRow.KIND_SUBJECT)
            f.job("job-empty", emptyList())
            f.job("job-unknown", listOf("missing" to "v1"))
            f.job("job-version", listOf("a" to "v1"))
            f.job("job-no-plan", emptyList(), subjectPlan = "absent")
            f.job("job-no-members", emptyList(), subjectPlan = "subject-empty")
            for (id in listOf("job-empty", "job-unknown", "job-version", "job-no-plan", "job-no-members")) {
                denied(h.operations, id)
                h.operations.getJob(admin, req(id)).jobId shouldBe id
                h.operations.getAffectedSet(Caller.INTERNAL, req(id)).changeId shouldBe "change-$id"
            }
            h.operations.listJobs(scoped, ListJobsRequest.getDefaultInstance()).jobsCount shouldBe 0
        }

        "every subject member is checked even when the affected documents themselves are visible" {
            val h = Harness()
            val f = JobReadFixture(h.state, h.catalog)
            f.document("a", "visible")
            f.document("b", "hidden")
            f.plan("member-a", "a")
            val b = f.plan("member-b", "b")
            f.plan("subject-plan", "", kind = PlanRow.KIND_SUBJECT)
            f.job("job-subject", listOf("a" to "v1"), subjectPlan = "subject-plan")
            denied(h.operations, "job-subject")
            // The plan reader intentionally permits ANY member; the job reader must not reuse it.
            h.operations.visible(scoped, h.state.tx { plan("subject-plan")!! }) shouldBe true
            h.state.tx { putPlan(b.copy(subjectId = "other")) }
            h.operations.getJob(scoped, req("job-subject")).documents shouldBe 73
        }

        "operator role is required before admin or internal visibility, for all three reads" {
            val h = Harness()
            for (caller in listOf(Caller("reader", false, { true }), Caller("admin", false, null))) {
                for (read in listOf<() -> Any>(
                    { h.operations.getJob(caller, req("missing")) },
                    { h.operations.getAffectedSet(caller, req("missing")) },
                    { h.operations.listJobs(caller, ListJobsRequest.getDefaultInstance()) },
                )) {
                    shouldThrow<OperationException> { read() }.code shouldBe Status.Code.PERMISSION_DENIED
                }
            }
        }

        "an absent catalogue adapter and unavailable ACL deny scoped reads without changing jobs" {
            val h = Harness()
            val f = JobReadFixture(h.state, h.catalog)
            f.document("a", "visible")
            val original = f.job("job-visible", listOf("a" to "v1"))
            val noCatalog =
                object : AssetCatalog by h.catalog {
                    override fun document(
                        documentId: String,
                        version: String,
                    ) = null
                }
            val ops = Operations(PackState.Loaded(h.pack), noCatalog, null, h.state, h.lifecycle)
            denied(ops, original.jobId)
            denied(h.operations, original.jobId, Caller("acl-unavailable", true, { false }))
            h.state.tx { job(original.jobId) } shouldBe original
            h.state.tx { affected(original.changeId) }.size shouldBe 1
        }
    })
