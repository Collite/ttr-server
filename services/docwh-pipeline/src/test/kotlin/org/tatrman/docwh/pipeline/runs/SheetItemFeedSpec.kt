// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.pipeline.runs

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.doubles.shouldBeExactly
import io.kotest.matchers.shouldBe
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import org.tatrman.docwh.pipeline.Harness
import org.tatrman.docwh.pipeline.Registrations
import org.tatrman.docwh.pipeline.manifest.PackLoader
import org.tatrman.docwh.pipeline.manifest.TestPack
import org.tatrman.docwh.pipeline.manifest.TestPack.edit
import org.tatrman.docwh.pipeline.v1.JobStatus
import org.tatrman.docwh.pipeline.v1.PlanStatus
import org.tatrman.docwh.pipeline.v1.StepState
import org.tatrman.dx.protocol.WorkItem
import java.nio.file.Files

/** mini-rag's four item steps: what they may call, and how a corpus that was loaded without them gets them. */
class SheetItemFeedSpec :
    StringSpec({
        val added = listOf("classify-sheet", "sheet-mentions", "link-sheet", "sheet-item")

        /** The pack as it was: mini-rag without its item steps. */
        val before by lazy {
            val root =
                TestPack.copy().edit("pack.yaml") {
                    it.replace(", " + added.joinToString(", ") + "]", "]")
                }
            added.forEach { Files.delete(root.resolve("processors/$it.yaml")) }
            PackLoader.load(root)
        }

        /** The families asked for work, and docproc's answers with the annotations the next `when:` reads. */
        fun Harness.runWithItems(asked: MutableList<Pair<String, String>>) =
            runToEnd { item: WorkItem ->
                asked += item.family to item.planId
                val unit = item.unitIds.first()
                when (item.family) {
                    "classify-sheet" -> store.seed(unit, "SectionKind", """{"kind":"sheet_body"}""")
                    "sheet-mentions" -> store.seed(unit, "Mention", """{"kind":"item"}""")
                }
                docproc(item)
            }

        "no step of a sheet's plan calls a language model, and the linker takes its candidates from the lexicon only" {
            val rag =
                TestPack.pack.feeds
                    .getValue("mini-rag")
                    .processors
            rag.map { it.manifest.kind }.toSet() shouldBe
                setOf("split", "chunk", "lemmatize", "embed", "classify", "nlp-pipeline", "link", "rule")
            rag.filter { it.manifest.host !in setOf("pipeline", "docproc") }.shouldBeEmpty()
            val link = rag.single { it.manifest.kind == "link" }.manifest.engine
            link["candidates"] shouldBe JsonArray(listOf(JsonPrimitive("lexicon")))
            link["pick"] shouldBe JsonPrimitive("rule")
        }

        "the item steps change no other family's version: a loaded corpus opens no job" {
            before.feeds
                .getValue("mini-rag")
                .processors
                .map { it.family } shouldContainExactly
                listOf("split", "chunk-recursive", "chunk-sentence", "lemmatize", "embed-chunks")
            TestPack.pack.processors
                .filterKeys { it !in added }
                .mapValues { it.value.versionHash } shouldBe
                before.processors.mapValues { it.value.versionHash }
            val h1 = Harness(before)
            Reprocessing.sheets(h1)
            Harness(shared = h1).lifecycle.detectChanges().shouldBeEmpty()
        }

        "a new sheet: the item step waits for every section's link and runs once" {
            val h = Harness()
            val asked = mutableListOf<Pair<String, String>>()
            val plan = h.register(Registrations.of("sheet-002.cs")).planId
            h.runWithItems(asked)
            h.plan(plan).status shouldBe PlanStatus.PLAN_COMPLETE
            h.steps(plan).map { it.state }.toSet() shouldBe setOf(StepState.STEP_DONE)
            asked.count { it.first == "sheet-item" } shouldBe 1
            asked.indexOfLast { it.first == "link-sheet" } shouldBe asked.indexOfFirst { it.first == "sheet-item" } - 1
        }

        "a reprocess of lemmatize over mini-rag gives a loaded corpus the item steps — no chunk, no vector, no cost" {
            val h1 = Harness(before)
            Reprocessing.sheets(h1)
            h1.register(Registrations.of("review-001.en"))
            h1.runToEnd()
            val embeds =
                h1.steps(h1.state.tx { document("sheet:HL-1001:en", "1")!!.planId }).filter {
                    it.family ==
                        "embed-chunks"
                }
            val h = Harness(shared = h1)
            val job = h.lifecycle.reprocess("lemmatize", "", """{"feed":"mini-rag"}""", "")
            job.documents shouldBe 2
            job.costEstimateUsd shouldBeExactly 0.0
            h.lifecycle.approve(job.jobId).status shouldBe JobStatus.JOB_RUNNING
            val asked = mutableListOf<Pair<String, String>>()
            h.runWithItems(asked)
            asked.map { it.first }.toSet() shouldBe setOf("lemmatize") + added
            val docs = h.lifecycle.affectedSet(job.jobId).second
            docs.map { it.documentId } shouldContainExactly listOf("sheet:HL-1001:en", "sheet:HL-2040:cs")
            for (doc in docs) {
                val steps = h.steps(doc.planId!!)
                h.plan(doc.planId!!).status shouldBe PlanStatus.PLAN_COMPLETE
                steps
                    .filter { it.family in setOf("split", "chunk-recursive", "chunk-sentence", "embed-chunks") }
                    .all { it.reused } shouldBe true
                asked.filter { it == "sheet-item" to doc.planId } shouldHaveSize 1
            }
            h.steps(docs.first().planId!!).filter { it.family == "embed-chunks" }.map { it.runId } shouldBe
                embeds.map { it.runId }
            h.lifecycle.promoteJob(job.jobId).status shouldBe JobStatus.JOB_PROMOTED
        }
    })
