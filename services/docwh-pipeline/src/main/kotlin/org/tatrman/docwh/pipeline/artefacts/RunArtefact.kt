// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.pipeline.artefacts

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import org.tatrman.docwh.pipeline.manifest.ProcessorDef
import org.tatrman.dx.protocol.Completion
import org.tatrman.dx.protocol.WorkItem
import java.time.Instant

data class ArtefactInputs(
    val unitIds: List<Long>,
    val annotationIds: List<Long> = emptyList(),
    val contentHashes: Map<String, String> = emptyMap(),
)

data class ArtefactHints(
    val annotationIds: List<Long> = emptyList(),
    val types: List<String> = emptyList(),
)

data class ArtefactOutputs(
    val byType: Map<String, Int> = emptyMap(),
    val pageIds: List<Long> = emptyList(),
    val vectors: Int = 0,
    val concepts: List<String> = emptyList(),
    val pagesMerged: Int = 0,
)

data class ArtefactCall(
    val purpose: String,
    val requestedModel: String = "",
    val servedModel: String = "",
    val tokensPrompt: Int = 0,
    val durationMs: Long = 0,
    val status: String = "",
)

/** Hosted evidence beyond the header and the completion's outputs. Null leaves an optional section absent. */
class ArtefactParts(
    val inputs: ArtefactInputs? = null,
    val hints: ArtefactHints? = null,
    val outputs: ArtefactOutputs = ArtefactOutputs(),
    val llmCalls: List<ArtefactCall>? = null,
)

/**
 * The hosted processor subset of the existing protocol/v1.0 JSON. Emit proto JSON defaults and 64-bit values as before.
 * Other workers write their own artefacts directly. The state and operator read paths preserve those JSON documents.
 */
object RunArtefact {
    const val SCHEMA_VERSION = "protocol/v1.0"
    const val HOT = "pipeline://run_artefacts/"

    fun ref(runId: String) = HOT + runId

    fun build(
        item: WorkItem,
        def: ProcessorDef,
        completion: Completion,
        parts: ArtefactParts = ArtefactParts(),
        unitScope: String = "",
        now: Instant = Instant.now(),
    ): JsonObject =
        buildJsonObject {
            putText("protocolId", item.runId)
            putText("sessionId", item.planId)
            putJsonObject("scope") { put("turnId", item.runId) }
            putJsonObject("header") {
                put("title", "Processor ${item.family}")
                put("turnCountInScope", 1)
            }
            putJsonArray("turns") {
                add(
                    buildJsonObject {
                        putText("turnId", item.runId)
                        put("seq", 1)
                        putJsonArray("sections") {
                            add(header(item, def, unitScope))
                            add(inputs(item, parts.inputs ?: ArtefactInputs(item.unitIds)))
                            parts.hints?.let { add(hints(it)) }
                            parts.llmCalls?.let { add(calls(it)) }
                            add(outputs(completion, parts.outputs))
                            add(
                                section("validators", "validators") {
                                    putTexts("verdictIds", completion.verdictIds)
                                    putTexts("postConditions", def.manifest.postConditions)
                                },
                            )
                            completion.error?.let { add(errors(def.host, it)) }
                        }
                    },
                )
            }
            putJsonObject("receipts") {
                putJsonArray("sources") {
                    add(
                        buildJsonObject {
                            putText("source", def.host)
                            put("status", "ok")
                            put("detail", completion.status.name)
                        },
                    )
                }
                put("generatedBy", "docwh-pipeline")
            }
            put("schemaVersion", SCHEMA_VERSION)
            put("generatedAt", now.toString())
        }

    fun json(doc: JsonObject): String = doc.toString()

    private fun header(
        item: WorkItem,
        def: ProcessorDef,
        unitScope: String,
    ): JsonObject =
        section("header", "processorHeader") {
            putText("family", item.family)
            putText("versionHash", item.versionHash)
            putText("kind", item.kind)
            putText("host", def.host)
            putText("documentId", item.documentId)
            putIds("unitIds", item.unitIds)
            putText("generation", item.generation)
            put("visibility", item.visibility.name)
            putText("unitScope", unitScope)
            putText("runId", item.runId)
            putText("planId", item.planId)
            putText("stepId", item.stepId)
        }

    private fun inputs(
        item: WorkItem,
        inputs: ArtefactInputs,
    ): JsonObject =
        section("input-bundle", "inputBundle") {
            putIds("unitIds", inputs.unitIds)
            putIds("annotationIds", inputs.annotationIds)
            if (inputs.contentHashes.isNotEmpty()) {
                putJsonObject("contentHashes") { inputs.contentHashes.forEach { (id, hash) -> put(id, hash) } }
            }
            putText("bundleRef", item.bundleRef.orEmpty())
        }

    private fun hints(hints: ArtefactHints): JsonObject =
        section("hints", "hints") {
            putIds("annotationIds", hints.annotationIds)
            putTexts("types", hints.types)
        }

    private fun calls(calls: List<ArtefactCall>): JsonObject =
        section("llm-calls", "llmCalls") {
            if (calls.isNotEmpty()) {
                putJsonArray("calls") {
                    calls.forEach { call ->
                        add(
                            buildJsonObject {
                                putText("purpose", call.purpose)
                                putText("requestedModel", call.requestedModel)
                                putText("servedModel", call.servedModel)
                                if (call.tokensPrompt != 0) put("tokensPrompt", call.tokensPrompt.toUInt().toLong())
                                if (call.durationMs != 0L) put("durationMs", call.durationMs.toULong().toString())
                                putText("status", call.status)
                            },
                        )
                    }
                }
            }
        }

    private fun outputs(
        completion: Completion,
        outputs: ArtefactOutputs,
    ): JsonObject =
        section("outputs", "outputs") {
            putIds("annotationIds", completion.annotationIds)
            putIds("childUnitIds", completion.childUnitIds)
            if (outputs.byType.isNotEmpty()) {
                putJsonObject("byType") { outputs.byType.forEach { (type, count) -> put(type, count) } }
            }
            putIds("pageIds", outputs.pageIds)
            if (outputs.vectors != 0) put("vectors", outputs.vectors)
            putTexts("concepts", outputs.concepts)
            if (outputs.pagesMerged != 0) put("pagesMerged", outputs.pagesMerged)
        }

    private fun errors(
        host: String,
        error: String,
    ): JsonObject =
        section("errors", "errors") {
            putJsonArray("items") {
                add(
                    buildJsonObject {
                        putText("source", host)
                        putText("code", error.substringBefore(':'))
                        putText("message", error)
                    },
                )
            }
        }

    private fun section(
        key: String,
        payload: String,
        fill: JsonObjectBuilder.() -> Unit,
    ): JsonObject =
        buildJsonObject {
            put("key", key)
            put("appliedVerbosity", "VERBOSITY_SUMMARY")
            putJsonObject(payload, fill)
        }

    private fun JsonObjectBuilder.putText(
        key: String,
        text: String,
    ) {
        if (text.isNotEmpty()) put(key, text)
    }

    private fun JsonObjectBuilder.putTexts(
        key: String,
        items: List<String>,
    ) {
        if (items.isNotEmpty()) putJsonArray(key) { items.forEach { add(it) } }
    }

    private fun JsonObjectBuilder.putIds(
        key: String,
        ids: List<Long>,
    ) {
        if (ids.isNotEmpty()) putJsonArray(key) { ids.forEach { add(it.toString()) } }
    }
}
