// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.pipeline.manifest

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** `graph:` of a manifest: what the processor runs on, when, what it reads and writes. */
data class GraphSpec(
    val unit: String,
    val whenExpr: String,
    val consumes: List<String>,
    val produces: List<String>,
)

/** `budget:`. docproc requires `timeout_s` + `retries` on a hosted manifest. */
data class Budget(
    val timeoutS: Int,
    val retries: Int,
    val maxCostPerRunUsd: Double?,
    val dailyCapUsd: Double?,
)

/**
 * One processor family's manifest, `<pack>/processors/<family>.yaml`, as parsed and
 * schema-checked by [ManifestLoader]. [document] is the parsed manifest (the version hash reads it, never the YAML
 * text, so a reformat is not a version); [yaml] is the file's text as the pack holds it — what
 * `Processor.manifest_yaml` serves docproc, which parses it with PyYAML. [engine] is kind-specific and kept open.
 * [version] is the manifest version's decimal text (docproc compares `str(manifest["version"])` with it). An absent
 * `role` is `primary`.
 */
data class ProcessorManifest(
    val file: String,
    val family: String,
    val version: String,
    val kind: String,
    val host: String,
    val role: String,
    val mirrorOf: String?,
    val graph: GraphSpec,
    val engine: JsonObject,
    val postConditions: List<String>,
    val budget: Budget?,
    val document: JsonObject,
    val yaml: String,
) {
    companion object {
        /** Build from a [document] the manifest schema already accepted. */
        fun of(
            file: String,
            document: JsonObject,
            yaml: String,
        ): ProcessorManifest {
            val graph = document.getValue("graph").jsonObject
            val budget =
                (document["budget"] as? JsonObject)?.takeIf { "timeout_s" in it && "retries" in it }?.let {
                    Budget(
                        timeoutS = int(file, "/budget/timeout_s", it.getValue("timeout_s").jsonPrimitive.content),
                        retries = int(file, "/budget/retries", it.getValue("retries").jsonPrimitive.content),
                        maxCostPerRunUsd = it["max_cost_per_run_usd"]?.jsonPrimitive?.content?.toDouble(),
                        dailyCapUsd = it["daily_cap_usd"]?.jsonPrimitive?.content?.toDouble(),
                    )
                }
            return ProcessorManifest(
                file = file,
                family = document.string("family")!!,
                version = document.getValue("version").jsonPrimitive.content,
                kind = document.string("kind")!!,
                host = document.string("host").orEmpty(), // a rerank (retrieval-time) runs on no host
                role = document.string("role") ?: "primary",
                mirrorOf = document.string("mirror_of"),
                graph =
                    GraphSpec(
                        unit = graph.string("unit")!!,
                        whenExpr = graph.string("when")!!,
                        consumes = graph.getValue("consumes").jsonArray.map { it.jsonPrimitive.content },
                        produces = graph.getValue("produces").jsonArray.map { it.jsonPrimitive.content },
                    ),
                engine = document["engine"] as? JsonObject ?: JsonObject(emptyMap()),
                postConditions =
                    (document["post_conditions"] as? JsonArray)
                        ?.map {
                            it.jsonPrimitive.content
                        }.orEmpty(),
                budget = budget,
                document = document,
                yaml = yaml,
            )
        }

        /** A schema `integer` (unbounded, `200.0` included) as an Int, or the refusal. */
        private fun int(
            file: String,
            pointer: String,
            text: String,
        ): Int =
            try {
                java.math.BigDecimal(text).intValueExact()
            } catch (e: ArithmeticException) {
                throw PackRefusedException("manifest/schema", file, "$pointer: $text is out of range")
            }

        private fun JsonObject.string(key: String): String? =
            (this[key] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content
    }
}
