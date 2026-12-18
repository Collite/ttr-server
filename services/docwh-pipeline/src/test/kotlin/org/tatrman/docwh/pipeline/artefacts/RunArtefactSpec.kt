// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.pipeline.artefacts

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContainAll
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.tatrman.docwh.pipeline.Harness
import org.tatrman.docwh.pipeline.Registrations
import org.tatrman.docwh.pipeline.TestClock
import org.tatrman.docwh.pipeline.manifest.TestPack
import org.tatrman.docwh.pipeline.plan.Planner
import org.tatrman.docwh.pipeline.state.InMemoryProcessingState
import org.tatrman.docwh.pipeline.state.RunRow
import org.tatrman.docwh.pipeline.state.StepRow
import java.nio.file.Files
import java.time.Instant

/**
 * Processor artefacts preserve the worker and hosted section shapes, run scope, summary verbosity and hot/cold bytes.
 */
class RunArtefactSpec :
    StringSpec({
        fun parse(json: String) = Json.parseToJsonElement(json).jsonObject

        fun JsonObject.obj(key: String) = getValue(key).jsonObject

        fun JsonObject.text(key: String) = getValue(key).jsonPrimitive.content

        fun JsonObject.sections() =
            getValue("turns").jsonArray.single().jsonObject.getValue("sections").jsonArray.map {
                it.jsonObject
            }

        "docproc's link artefact preserves all registered section payloads and numeric ids without a rewrite" {
            val raw = Files.readString(TestPack.fixtures.resolve("runArtefact.processor.json"))
            val doc = parse(raw)
            doc.obj("scope").text("turnId") shouldBe doc.text("protocolId")
            val sections = doc.sections()
            sections.map { it.text("key") } shouldBe
                listOf(
                    "header",
                    "input-bundle",
                    "hints",
                    "nlp-calls",
                    "candidates",
                    "decisions",
                    "outputs",
                    "validators",
                    "errors",
                )
            sections.map { (it.keys - setOf("key", "appliedVerbosity")).single() } shouldBe
                listOf(
                    "processorHeader",
                    "inputBundle",
                    "hints",
                    "nlpCalls",
                    "candidates",
                    "decisions",
                    "outputs",
                    "validators",
                    "errors",
                )
            sections[0]
                .obj("processorHeader")
                .getValue("unitIds")
                .jsonArray
                .single()
                .jsonPrimitive.long shouldBe 1203L
            sections[1].obj("inputBundle").obj("contentHashes").text("1203") shouldBe "sha256:9f86d081884c7d65"
            sections[3]
                .obj("nlpCalls")
                .getValue("used")
                .jsonArray
                .single()
                .jsonObject
                .text("model") shouldBe
                "czech-morfflex2.0"
            sections[4].obj("candidates").getValue("items").jsonArray.single().jsonObject.let {
                it.getValue("annotationId").jsonPrimitive.long shouldBe 7101L
                it
                    .getValue("items")
                    .jsonArray
                    .single()
                    .jsonObject
                    .text("code") shouldBe "HL-1001"
            }
            val state = InMemoryProcessingState()
            val runId = doc.text("protocolId")
            state.tx { putArtefact(runId, raw) }
            state.tx { artefact(runId) } shouldBe raw
        }

        "a hosted run writes its artefact with its completion: the run's scope, one turn, the spine, summary only" {
            val h = Harness()
            val asset = h.register(Registrations.of("sheet-001.en"))
            h.runToEnd()
            val split = h.step(asset.planId, "split")
            val run = h.state.tx { run(split.runId!!)!! }
            run.artefactRef shouldBe "pipeline://run_artefacts/${split.runId}"
            val json = h.state.tx { artefact(split.runId!!)!! }
            val doc = parse(json)
            doc.obj("scope").text("turnId") shouldBe split.runId
            doc
                .getValue("turns")
                .jsonArray
                .single()
                .jsonObject
                .text("turnId") shouldBe split.runId
            val sections = doc.sections()
            sections.map { it.text("key") } shouldBe listOf("header", "input-bundle", "outputs", "validators")
            sections.map { it.text("appliedVerbosity") }.toSet() shouldBe setOf("VERBOSITY_SUMMARY")
            sections[0].obj("processorHeader").let {
                it.text("family") shouldBe "split"
                it.text("host") shouldBe "pipeline"
                it.text("documentId") shouldBe "sheet:HL-1001:en"
                it.text("planId") shouldBe asset.planId
            }
            val children = h.store.sectionsOf("sheet:HL-1001:en").map { it.id }
            sections[2]
                .obj("outputs")
                .getValue("childUnitIds")
                .jsonArray
                .map { it.jsonPrimitive.long } shouldBe
                children
            sections[2].obj("outputs").obj("byType").text("Section") shouldBe children.size.toString()
            doc.obj("receipts").text("generatedBy") shouldBe "docwh-pipeline"
            // ids and counts, never the text the units hold
            h.store.sectionsOf("sheet:HL-1001:en").forEach { json shouldNotContain it.contentText.take(24) }
            // every hosted run of the plan has one (the embed stand-in's too)
            val embeds = h.steps(asset.planId).filter { it.family == "embed-chunks" }
            embeds.mapNotNull { s -> h.state.tx { artefact(s.runId!!) } }.size shouldBe embeds.size
        }

        "a redelivered run keeps its first artefact (ON CONFLICT DO NOTHING)" {
            val state = InMemoryProcessingState()
            state.tx { putArtefact("r/1", """{"protocolId":"first"}""") }
            state.tx { putArtefact("r/1", """{"protocolId":"second"}""") }
            state.tx { artefact("r/1") } shouldBe """{"protocolId":"first"}"""
        }

        "the sweep moves an artefact past hot-days to the cold bucket, the run's ref follows; reads fall back" {
            val clock = TestClock(Instant.parse("2026-10-01T00:00:00Z"))
            val state = InMemoryProcessingState(clock)
            val cold =
                object : ColdArtefacts {
                    override val bucket = "docwh-artefacts"
                    val objects = linkedMapOf<String, String>()

                    override fun put(
                        key: String,
                        json: String,
                    ) {
                        objects[key] = json
                    }

                    override fun get(key: String) = objects[key]
                }
            val runId = "${Planner.stepId("p-1", "split", StepRow.DOCUMENT)}/1"
            state.tx {
                putRun(
                    RunRow(
                        runId,
                        "p-1.split.doc",
                        "p-1",
                        "split",
                        "sha256:s",
                        "d",
                        "ACTIVE",
                        worker = "pipeline",
                        startedAt = now,
                        generation = "g0",
                    ),
                )
                putArtefact(runId, """{"protocolId":"$runId"}""")
            }
            val sweeper = ArtefactSweeper(state, cold, hotDays = 14, clock = clock)
            clock.advance(13 * 86_400)
            sweeper.sweepOnce() shouldBe 0
            clock.advance(2 * 86_400)
            sweeper.sweepOnce() shouldBe 1
            cold.objects.keys shouldBe setOf("$runId.json")
            state.tx { artefact(runId) } shouldBe null
            state.tx { run(runId)!!.artefactRef } shouldBe "s3://docwh-artefacts/$runId.json"
            sweeper.read(runId) shouldBe """{"protocolId":"$runId"}"""
            listOf(sweeper.read("unknown/1")) shouldContainAll listOf(null)
        }
    })
