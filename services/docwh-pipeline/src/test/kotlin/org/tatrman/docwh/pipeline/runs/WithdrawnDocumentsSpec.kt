// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.pipeline.runs

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.doubles.plusOrMinus
import io.kotest.matchers.shouldBe
import org.tatrman.docwh.pipeline.Harness
import org.tatrman.docwh.pipeline.Registrations
import org.tatrman.docwh.pipeline.manifest.PackState
import org.tatrman.docwh.pipeline.operator.Caller
import org.tatrman.docwh.pipeline.operator.Operations
import org.tatrman.docwh.pipeline.v1.JobStatus

/**
 * A withdrawn document is in no change and no estimate ([AffectedSets.newestVersions]): its plan keeps the versions it
 * ran with for good, so a detected change that counted it would open one more job at every start.
 */
class WithdrawnDocumentsSpec :
    StringSpec({
        val copy = "reviews:HL-1001:2026-09" // review-001.en, the one withdrawn
        val original = "reviews:HL-2040:2026-08" // review-002.cs, put on the same subject
        val subject = "HL-1001"

        /** Two reviews of one subject, run to the end. */
        fun twoMembers(): Harness {
            val h = Harness()
            h.register(Registrations.of("review-001.en"))
            h.runToEnd()
            h.register(
                Registrations.of("review-002.cs") { document = document.toBuilder().setSubjectId(subject).build() },
            )
            h.runToEnd()
            return h
        }

        fun withdraw(
            h: Harness,
            documentId: String = copy,
        ) = Operations(
            PackState.Loaded(h.pack),
            h.catalog,
            h.registration,
            h.state,
            h.lifecycle,
            h.planner,
            h.dispatcher,
            store = h.store,
        ).withdrawDocument(Caller("ops-person", operator = true, mart = null), documentId, "a test copy", false)

        fun Harness.documentsOf(jobId: String): List<String> =
            lifecycle
                .affectedSet(jobId)
                .second
                .filter { !it.isSubject }
                .map { it.documentId }

        "a pack change counts and prices the live documents only" {
            val h1 = twoMembers()
            // what the change costs when the document was never there
            val alone = Harness()
            alone.register(
                Registrations.of("review-002.cs") { document = document.toBuilder().setSubjectId(subject).build() },
            )
            alone.runToEnd()
            val pack = Reprocessing.bumped("classify-sections")
            val expected =
                Harness(pack, shared = alone)
                    .lifecycle
                    .detectChanges()
                    .single()
                    .costEstimateUsd
            withdraw(h1)

            val h = Harness(pack, shared = h1)
            val job = h.lifecycle.detectChanges().single()
            job.documents shouldBe 1
            job.costEstimateUsd shouldBe (expected plusOrMinus 1e-9)
            h.documentsOf(job.jobId) shouldContainExactly listOf(original)
        }

        "after the change's job is promoted, the next start opens no other" {
            val h1 = twoMembers()
            withdraw(h1)
            val pack = Reprocessing.bumped("classify-sections")
            val h = Harness(pack, shared = h1)
            val job = h.lifecycle.detectChanges().single()
            h.lifecycle.approve(job.jobId)
            h.runToEnd()
            h.lifecycle.promoteJob(job.jobId).status shouldBe JobStatus.JOB_PROMOTED
            Harness(pack, shared = h1).lifecycle.detectChanges().shouldBeEmpty()
        }

        "a change only withdrawn documents are behind opens no job" {
            val h1 = twoMembers()
            withdraw(h1, copy)
            withdraw(h1, original)
            Harness(Reprocessing.bumped("classify-sections"), shared = h1).lifecycle.detectChanges().shouldBeEmpty()
        }

        "an explicit reprocess leaves it out, asked for by family, by its subject or by its own id" {
            val h = twoMembers()
            withdraw(h)
            for ((scope, documents) in listOf(
                null to listOf(original),
                """{"subjectIds":["$subject"]}""" to listOf(original),
                """{"documentIds":["$copy"]}""" to emptyList(),
            )) {
                val job = h.lifecycle.reprocess("consolidate-review", "", scope, "")
                h.documentsOf(job.jobId) shouldContainExactly documents
                job.documents shouldBe documents.size.toLong()
                h.lifecycle.abort(job.jobId)
            }
        }
    })
