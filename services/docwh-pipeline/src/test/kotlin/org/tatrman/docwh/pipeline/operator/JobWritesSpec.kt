// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.pipeline.operator

import io.grpc.Status
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.tatrman.docwh.pipeline.Harness
import org.tatrman.docwh.pipeline.v1.EvaluateJobRequest
import org.tatrman.docwh.pipeline.v1.JobRequest
import org.tatrman.docwh.pipeline.v1.JobStatus
import org.tatrman.docwh.pipeline.v1.PromoteJobRequest

/**
 * Approve, evaluate, promote and abort see a job exactly as the direct read does, before
 * the lifecycle validates an argument, moves the job or answers with it.
 */
class JobWritesSpec :
    StringSpec({
        val scoped = Caller("reader", true, { it == "visible" })
        val admin = Caller("admin", true, null)

        /** The four writes on [id]; evaluate carries [verdict] so an invalid one shows visibility comes first. */
        fun writes(
            ops: Operations,
            caller: Caller,
            id: String,
            verdict: String = "go",
        ): List<Pair<String, () -> Any>> {
            val job = JobRequest.newBuilder().setJobId(id).build()
            return listOf(
                "approve" to { ops.approveJob(caller, job) },
                "evaluate" to {
                    ops.evaluateJob(
                        caller,
                        EvaluateJobRequest
                            .newBuilder()
                            .setJobId(id)
                            .setVerdict(verdict)
                            .build(),
                    )
                },
                "promote" to { ops.promoteJob(caller, PromoteJobRequest.newBuilder().setJobId(id).build()) },
                "abort" to { ops.abortJob(caller, job) },
            )
        }

        fun fixture(): Pair<Harness, JobReadFixture> {
            val h = Harness()
            val f = JobReadFixture(h.state, h.catalog)
            f.document("a", "visible")
            f.document("b", "hidden")
            return h to f
        }

        "hidden, mixed and unresolved jobs refuse every write with the absent job's 404 and stay intact" {
            val (h, f) = fixture()
            f.plan("subject-empty", "", kind = org.tatrman.docwh.pipeline.state.PlanRow.KIND_SUBJECT)
            val jobs =
                listOf(
                    f.job("job-hidden", listOf("b" to "v1")),
                    f.job("job-mixed", listOf("a" to "v1", "b" to "v1"), 1),
                    f.job("job-no-plan", emptyList(), 2, subjectPlan = "absent"),
                    f.job("job-no-members", emptyList(), 3, subjectPlan = "subject-empty"),
                    f.job("job-empty", emptyList(), 4),
                )
            val affected = jobs.associate { it.jobId to h.state.tx { affected(it.changeId) } }
            for (verdict in listOf("go", "maybe")) {
                val absent = writes(h.operations, scoped, "missing", verdict)
                val denied = jobs.map { writes(h.operations, scoped, it.jobId, verdict) }
                for ((i, write) in absent.withIndex()) {
                    val expected = shouldThrow<OperationException> { write.second() }
                    expected.code shouldBe Status.Code.NOT_FOUND
                    expected.slug shouldBe "job/not-found"
                    for (job in denied) {
                        val e = shouldThrow<OperationException> { job[i].second() }
                        e.code shouldBe expected.code
                        e.slug shouldBe expected.slug
                        e.message shouldBe expected.message
                    }
                }
            }
            for (job in jobs) {
                h.state.tx { job(job.jobId) } shouldBe job
                h.state.tx { affected(job.changeId) } shouldBe affected.getValue(job.jobId)
            }
        }

        "an unavailable ACL fails closed for a scoped write and leaves the job intact" {
            val (h, f) = fixture()
            val original = f.job("job-visible", listOf("a" to "v1"))
            for ((_, write) in writes(h.operations, Caller("acl-unavailable", true, { false }), original.jobId)) {
                shouldThrow<OperationException> { write() }.slug shouldBe "job/not-found"
            }
            h.state.tx { job(original.jobId) } shouldBe original
        }

        "a fully visible job follows the lifecycle rules: the verdict is checked, evaluate and abort move it" {
            val (h, f) = fixture()
            f.job("job-visible", listOf("a" to "v1"))
            val bad =
                EvaluateJobRequest
                    .newBuilder()
                    .setJobId("job-visible")
                    .setVerdict("maybe")
                    .build()
            shouldThrow<OperationException> { h.operations.evaluateJob(scoped, bad) }.let {
                it.code shouldBe Status.Code.INVALID_ARGUMENT
                it.slug shouldBe "job/verdict"
            }
            val go =
                bad
                    .toBuilder()
                    .setVerdict("no-go")
                    .setReportRef("r-2")
                    .build()
            h.operations.evaluateJob(scoped, go).status shouldBe JobStatus.JOB_EVALUATED
            h.state.tx { job("job-visible") }!!.verdict shouldBe "no-go"
            val promote = PromoteJobRequest.newBuilder().setJobId("job-visible").build()
            shouldThrow<OperationException> { h.operations.promoteJob(scoped, promote) }.slug shouldBe "job/no-go"
            val job = JobRequest.newBuilder().setJobId("job-visible").build()
            h.operations.abortJob(scoped, job).status shouldBe JobStatus.JOB_ABORTED
            shouldThrow<OperationException> { h.operations.approveJob(scoped, job) }.slug shouldBe "job/aborted"
        }

        "all-mart callers keep global writes and the lifecycle's own absent answer" {
            val (h, f) = fixture()
            f.job("job-hidden", listOf("b" to "v1"))
            f.job("job-mixed", listOf("a" to "v1", "b" to "v1"), 1)
            val absent = JobRequest.newBuilder().setJobId("job-missing").build()
            for (caller in listOf(admin, Caller.INTERNAL)) {
                shouldThrow<OperationException> { h.operations.abortJob(caller, absent) }.let {
                    it.code shouldBe Status.Code.NOT_FOUND
                    it.message!! shouldContain "job-missing" // unchanged: the all-mart answer names the id it was given
                }
            }
            h.operations
                .evaluateJob(
                    admin,
                    EvaluateJobRequest
                        .newBuilder()
                        .setJobId("job-hidden")
                        .setVerdict("go")
                        .build(),
                ).status shouldBe JobStatus.JOB_EVALUATED
            h.operations
                .abortJob(
                    Caller.INTERNAL,
                    JobRequest.newBuilder().setJobId("job-mixed").build(),
                ).status shouldBe
                JobStatus.JOB_ABORTED
        }

        "the operator role is checked first: hidden and absent are one 403 without it, and nothing moves" {
            val (h, f) = fixture()
            val original = f.job("job-hidden", listOf("b" to "v1"))
            for (caller in listOf(Caller("reader", false, { true }), Caller("admin", false, null))) {
                for (id in listOf("missing", original.jobId)) {
                    for ((_, write) in writes(h.operations, caller, id)) {
                        shouldThrow<OperationException> { write() }.let {
                            it.code shouldBe Status.Code.PERMISSION_DENIED
                            it.slug shouldBe "auth/operator-required"
                        }
                    }
                }
            }
            h.state.tx { job(original.jobId) } shouldBe original
        }
    })
