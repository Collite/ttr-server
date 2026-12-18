// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.pipeline.artefacts

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.tatrman.docwh.pipeline.manifest.TestPack
import org.tatrman.dx.protocol.Completion
import org.tatrman.dx.protocol.CompletionStatus
import org.tatrman.dx.protocol.InputSelector
import org.tatrman.dx.protocol.RunVisibility
import org.tatrman.dx.protocol.WorkItem
import java.time.Instant

class ProcessorArtefactWireSpec :
    StringSpec({
        val now = Instant.parse("2026-01-02T03:04:05Z")
        val largeId = 9_007_199_254_740_993L
        val def by lazy { TestPack.pack.processors.getValue("split") }
        val item =
            WorkItem(
                stepId = "step",
                attempt = 1,
                runId = "step/1",
                family = "example",
                versionHash = "sha256:example",
                kind = "embed",
                documentId = "document",
                version = "1",
                planId = "plan",
                generation = "generation",
                unitIds = listOf(largeId),
                consume = InputSelector(emptyList(), "active"),
                visibility = RunVisibility.ACTIVE,
                priority = "hi",
                deadlineAt = now.toString(),
            )
        val completion = Completion(item.runId, item.stepId, CompletionStatus.SUCCEEDED)

        "embed evidence uses proto JSON field order, string int64s and defaults" {
            val parts =
                ArtefactParts(
                    inputs =
                        ArtefactInputs(
                            item.unitIds,
                            listOf(largeId + 1),
                            mapOf(
                                largeId.toString() to "sha256:input",
                            ),
                        ),
                    outputs = ArtefactOutputs(pageIds = listOf(largeId + 2), vectors = 2),
                    llmCalls = listOf(ArtefactCall("embed", "embedding", "synthetic", 4, largeId, "ok")),
                )
            val json =
                RunArtefact.json(
                    RunArtefact.build(item.copy(bundleRef = "bundle"), def, completion, parts, now = now),
                )
            val sections =
                Json
                    .parseToJsonElement(json)
                    .jsonObject
                    .getValue("turns")
                    .jsonArray
                    .single()
                    .jsonObject
                    .getValue("sections")
                    .jsonArray
                    .map { it.jsonObject }
            sections.map { it.getValue("key").jsonPrimitive.content } shouldBe
                listOf("header", "input-bundle", "llm-calls", "outputs", "validators")
            sections[1].getValue("inputBundle").toString() shouldBe
                """{"unitIds":["$largeId"],"annotationIds":["${largeId + 1}"],"contentHashes":{"$largeId":"sha256:input"},"bundleRef":"bundle"}"""
            sections[2].getValue("llmCalls").toString() shouldBe
                """{"calls":[{"purpose":"embed","requestedModel":"embedding","servedModel":"synthetic","tokensPrompt":4,"durationMs":"$largeId","status":"ok"}]}"""
            sections[3].getValue("outputs").toString() shouldBe """{"pageIds":["${largeId + 2}"],"vectors":2}"""
        }

        "compile and refused runs preserve present empty sections and omit default fields" {
            val parts =
                ArtefactParts(
                    hints = ArtefactHints(),
                    outputs = ArtefactOutputs(byType = mapOf("page" to 0), concepts = listOf("concept")),
                    llmCalls = listOf(ArtefactCall(purpose = "compile", status = "ok")),
                )
            val json =
                RunArtefact.json(
                    RunArtefact.build(
                        item,
                        def,
                        completion.copy(status = CompletionStatus.FAILED, error = "compile/refused: synthetic"),
                        parts,
                        now = now,
                    ),
                )
            val sections =
                Json
                    .parseToJsonElement(json)
                    .jsonObject
                    .getValue("turns")
                    .jsonArray
                    .single()
                    .jsonObject
                    .getValue("sections")
                    .jsonArray
                    .map { it.jsonObject }
            sections.map { it.getValue("key").jsonPrimitive.content } shouldBe
                listOf("header", "input-bundle", "hints", "llm-calls", "outputs", "validators", "errors")
            sections[2].getValue("hints").toString() shouldBe "{}"
            sections[3].getValue("llmCalls").toString() shouldBe """{"calls":[{"purpose":"compile","status":"ok"}]}"""
            sections[4].getValue("outputs").toString() shouldBe """{"byType":{"page":0},"concepts":["concept"]}"""
            sections[6].getValue("errors").toString() shouldBe
                """{"items":[{"source":"pipeline","code":"compile/refused","message":"compile/refused: synthetic"}]}"""
        }
    })
