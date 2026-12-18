// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.pipeline.operator

import io.grpc.Status
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import org.tatrman.docwh.pipeline.Harness
import org.tatrman.docwh.pipeline.catalog.AssetCatalog
import org.tatrman.docwh.pipeline.catalog.CatalogDocument
import org.tatrman.docwh.pipeline.manifest.PackState
import org.tatrman.docwh.pipeline.state.AffectedRow
import org.tatrman.docwh.pipeline.state.ChangeRow
import org.tatrman.docwh.pipeline.state.JobRow
import org.tatrman.docwh.pipeline.state.ProcessingState
import org.tatrman.docwh.pipeline.state.StateTx
import org.tatrman.docwh.pipeline.v1.JobRequest
import org.tatrman.docwh.pipeline.v1.ListJobsRequest

/** Instrument the transaction boundary rather than a particular database pool's timing. */
private class JobReadTrace(
    private val delegate: ProcessingState,
) : ProcessingState by delegate {
    var active = false
    val limits = mutableListOf<Int>()
    var changes = 0
    var affected = 0
    var missingChange = false

    override fun <T> readSnapshot(block: StateTx.() -> T): T =
        delegate.readSnapshot {
            val snapshot = this
            active = true
            try {
                block(
                    object : StateTx by snapshot {
                        override fun jobs(
                            limit: Int,
                            before: JobRow?,
                        ): List<JobRow> {
                            limits += limit
                            return snapshot.jobs(limit, before)
                        }

                        override fun change(changeId: String): ChangeRow? {
                            changes++
                            return if (missingChange) null else snapshot.change(changeId)
                        }

                        override fun affected(changeId: String): List<AffectedRow> {
                            affected++
                            return snapshot.affected(changeId)
                        }
                    },
                )
            } finally {
                active = false
            }
        }
}

class JobReadResourcesSpec :
    StringSpec({
        fun req(id: String) = JobRequest.newBuilder().setJobId(id).build()

        fun list(limit: Int = 100) = ListJobsRequest.newBuilder().setLimit(limit).build()

        fun ops(
            h: Harness,
            state: ProcessingState,
            catalog: AssetCatalog = h.catalog,
        ) = Operations(PackState.Loaded(h.pack), catalog, null, state, h.lifecycle)

        "all-mart lists use the public limit and query neither changes nor affected sets" {
            val h = Harness()
            val f = JobReadFixture(h.state, h.catalog)
            repeat(5) { f.job("job-$it", emptyList(), it.toLong()) }
            for (caller in listOf(Caller.INTERNAL, Caller("admin", true, null))) {
                val trace = JobReadTrace(h.state)
                ops(h, trace).listJobs(caller, list(2)).jobsList.map { it.jobId } shouldBe listOf("job-4", "job-3")
                trace.limits shouldBe listOf(2)
                trace.changes shouldBe 0
                trace.affected shouldBe 0
                ops(h, trace).getJob(caller, req("job-4")).jobId shouldBe "job-4"
                trace.changes shouldBe 1
                trace.affected shouldBe 0
            }
        }

        "catalogue and ACL reads run after the pipeline transaction releases its connection" {
            val h = Harness()
            val f = JobReadFixture(h.state, h.catalog)
            f.document("a", "visible")
            f.job("job-a", listOf("a" to "v1"))
            val trace = JobReadTrace(h.state)
            var catalogCalls = 0
            var aclCalls = 0
            val catalog =
                object : AssetCatalog by h.catalog {
                    override fun document(
                        documentId: String,
                        version: String,
                    ): CatalogDocument? {
                        trace.active shouldBe false
                        catalogCalls++
                        return h.catalog.document(documentId, version)
                    }
                }
            val caller =
                Caller("reader", true, {
                    trace.active shouldBe false
                    aclCalls++
                    true
                })
            val operations = ops(h, trace, catalog)
            operations.getJob(caller, req("job-a")).documents shouldBe 73
            operations.getAffectedSet(caller, req("job-a")).documentIdsList shouldBe listOf("a")
            operations.listJobs(caller, list()).jobsCount shouldBe 1
            catalogCalls shouldBe 3
            aclCalls shouldBe 3
        }

        "scoped paging is bounded and keeps timestamp ties in newest-first id order" {
            val h = Harness()
            val f = JobReadFixture(h.state, h.catalog)
            f.document("a", "visible")
            f.document("b", "hidden")
            for ((id, doc) in listOf(
                "job-6" to "b",
                "job-5" to "b",
                "job-4" to "a",
                "job-3" to "b",
                "job-2" to "a",
                "job-1" to "a",
            )) {
                f.job(id, listOf(doc to "v1"))
            }
            val trace = JobReadTrace(h.state)
            ops(h, trace)
                .listJobs(Caller("reader", true, { it == "visible" }), list(2))
                .jobsList
                .map { it.jobId } shouldBe listOf("job-4", "job-2")
            trace.limits shouldBe listOf(2, 2, 2)
        }

        "a list caches exact document versions and mart decisions within the request only, including denial" {
            val h = Harness()
            val f = JobReadFixture(h.state, h.catalog)
            f.document("a", "visible")
            f.document("b", "visible")
            f.document("a", "hidden", "v2")
            f.job("job-1", listOf("a" to "v1", "b" to "v1"))
            f.job("job-2", listOf("a" to "v1", "b" to "v1"), 1)
            f.job("job-3", listOf("a" to "v2"), 2)
            val lookedUp = mutableListOf<Pair<String, String>>()
            val decisions = mutableListOf<String>()
            val catalog =
                object : AssetCatalog by h.catalog {
                    override fun document(
                        documentId: String,
                        version: String,
                    ): CatalogDocument? {
                        lookedUp += documentId to version
                        return h.catalog.document(documentId, version)
                    }
                }
            val caller =
                Caller("reader", true, { mart ->
                    decisions += mart
                    mart == "visible"
                })
            val operations = ops(h, h.state, catalog)
            repeat(2) {
                lookedUp.clear()
                decisions.clear()
                operations.listJobs(caller, list(1)).jobsList.map { it.jobId } shouldBe listOf("job-2")
                lookedUp.toSet() shouldBe setOf("a" to "v1", "b" to "v1", "a" to "v2")
                lookedUp.size shouldBe 3
                decisions shouldBe listOf("hidden", "visible")
            }
            lookedUp.clear()
            decisions.clear()
            operations
                .listJobs(
                    Caller("offline", true, { mart ->
                        decisions += mart
                        false
                    }),
                    list(1),
                ).jobsCount shouldBe 0
            lookedUp.toSet() shouldBe setOf("a" to "v1", "a" to "v2")
            lookedUp.size shouldBe 2 // short-circuit before the second member once the first is denied
            decisions shouldBe listOf("hidden", "visible")
        }

        "missing changes remain NOT_FOUND for admin and INTERNAL point reads" {
            val h = Harness()
            JobReadFixture(h.state, h.catalog).job("job-corrupt", emptyList())
            val state = JobReadTrace(h.state).apply { missingChange = true }
            val operations = ops(h, state)
            for (caller in listOf(Caller.INTERNAL, Caller("admin", true, null))) {
                shouldThrow<OperationException> { operations.getJob(caller, req("job-corrupt")) }.code shouldBe
                    Status.Code.NOT_FOUND
                shouldThrow<OperationException> { operations.getAffectedSet(caller, req("job-corrupt")) }.code shouldBe
                    Status.Code.NOT_FOUND
            }
        }
    })
