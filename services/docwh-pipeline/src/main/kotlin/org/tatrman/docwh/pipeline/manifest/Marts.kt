// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.pipeline.manifest

import com.google.protobuf.InvalidProtocolBufferException
import com.google.protobuf.util.JsonFormat
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import org.tatrman.docwh.pipeline.kinds.EmbedEngine
import org.tatrman.docwh.pipeline.plan.Planner
import org.tatrman.docwh.store.v1.RetrievalProfile

/**
 * A mart of the pack's `marts.yaml`: a docwh-store notebook its documents load into (`context.marts`), who
 * sees it, and how the Library retrieves from it. [MartSync] creates a missing one and writes its profile.
 */
data class Mart(
    val id: String,
    val description: String,
    /** The realm roles that see the mart (`Notebook.visibility_roles`); empty = its owner only. */
    val visibilityRoles: List<String>,
    val profile: RetrievalProfile,
)

/**
 * `marts.yaml` (optional; absent = no marts): `version: 1`, `marts: {<id>: {description, documents, visibility_roles,
 * retrieval_profile}}`. `documents` is informational (a document's marts are its registration's `context.marts`).
 * `retrieval_profile` is proto `RetrievalProfile`, its snake_case names as the YAML writes them. Anything else is
 * `marts/invalid`: an unknown key, a profile the proto refuses, a profile docwh-store's PUT would refuse (its string fields quoted, a null as absent, its ranges), and a `chunking` (absent = the store's
 * [DEFAULT_CHUNKING]) that is not a `chunk` family of the pack, or that no embed family writing live vectors reads:
 * retrieval would ask the vector plane for chunks nothing embeds, and the mart's vector weight would be lost for good
 *. Such an embed family is planned live (not `retired`, not a SHADOW role: a mentor's vectors are
 * never read), named by a feed, and reads chunks ([EmbedEngine]: `chunks` in `what`, its `producer` the mart's
 * chunking or absent — every chunk family).
 */
object Marts {
    private val ID = Regex("^[a-z][a-z0-9]*(-[a-z0-9]+)*$")
    private val KEYS = setOf("description", "documents", "visibility_roles", "retrieval_profile")
    private const val FILE = "marts.yaml"

    /** docwh-store's `chunking` where a profile names none (its `docwh.store.retrieval.chunking`). */
    const val DEFAULT_CHUNKING = "chunk-recursive"

    // docwh-store's profile checks, mirrored (retrieval/RetrievalProfile.kt: ProfileOverrides.validated, lambdaOf)
    private const val MAX_K = 50
    private const val MAX_HOPS = 3
    private const val OFF = "off"

    /** The proto's string fields: YAML 1.1 reads an unquoted `off` as `false`, which JsonFormat would take as "false". */
    private val STRINGS = listOf("chunking", "mmr", "rerank")

    /**
     * The marts of [doc], each `chunking` checked against the pack's [families] (`ProcessorDef` by family) and the
     * families its feeds name ([fed]).
     */
    fun of(
        doc: JsonObject,
        families: Map<String, ProcessorDef>,
        fed: Set<String>,
    ): List<Mart> {
        (doc.keys - setOf("version", "marts")).firstOrNull()?.let { refuse("unknown key '$it'") }
        doc["version"]?.let { if ((it as? JsonPrimitive)?.content != "1") refuse("version must be 1") }
        val marts = doc["marts"] as? JsonObject ?: refuse("marts must be a mapping of mart ids")
        return marts.map { (id, body) ->
            if (!ID.matches(id)) refuse("mart id '$id' must be lowercase words joined by '-'")
            val m = body as? JsonObject ?: refuse("$id must be a mapping")
            (m.keys - KEYS).firstOrNull()?.let { refuse("$id: unknown key '$it'") }
            Mart(
                id = id,
                description = m["description"]?.let { string(it, "$id: description") }.orEmpty(),
                visibilityRoles = strings(m["visibility_roles"], "$id: visibility_roles"),
                profile = profile(m["retrieval_profile"], id).also { chunking(id, it, families, fed) },
            ).also { strings(m["documents"], "$id: documents") }
        }
    }

    private fun profile(
        e: JsonElement?,
        id: String,
    ): RetrievalProfile {
        val b = RetrievalProfile.newBuilder()
        if (e == null) return b.build()
        if (e !is JsonObject) refuse("$id: retrieval_profile must be a mapping")
        for (key in STRINGS) {
            val v = e[key]?.takeIf { it !is JsonNull } ?: continue // a YAML null is absent, as JsonFormat reads it
            if (v is JsonPrimitive && v.isString) continue
            val hint =
                when {
                    v is JsonPrimitive && v.booleanOrNull != null ->
                        "YAML reads an unquoted off, on, yes or no as a boolean: quote it (\"off\")"
                    v is JsonPrimitive -> "quote it: \"${v.content}\""
                    else -> "a string"
                }
            refuse("$id: retrieval_profile.$key must be a string, was $v: $hint")
        }
        try {
            JsonFormat.parser().merge(e.toString(), b)
        } catch (x: InvalidProtocolBufferException) {
            refuse("$id: retrieval_profile: ${x.message}")
        }
        return b.build().also { storeChecks(id, it) }
    }

    /** What docwh-store's `PUT /notebooks/{id}/retrievalProfile` answers 400 to, refused here first. */
    private fun storeChecks(
        id: String,
        p: RetrievalProfile,
    ) {
        val at = "$id: retrieval_profile"
        if (p.hasK() && p.k !in 1..MAX_K) refuse("$at.k must be in 1..$MAX_K, was ${p.k}")
        val hops = p.graphHops
        if (p.hasGraphHops() && hops !in 0..MAX_HOPS) refuse("$at.graph_hops must be in 0..$MAX_HOPS, was $hops")
        val w = p.weights
        listOfNotNull(
            w.graph.takeIf { w.hasGraph() },
            w.vector.takeIf { w.hasVector() },
            w.keyword.takeIf { w.hasKeyword() },
        ).firstOrNull { it < 0.0 }?.let { refuse("$at.weights must be ≥ 0, was $it") }
        if (p.mmr.isNotEmpty() && p.mmr != OFF) {
            val lambda = p.mmr.toDoubleOrNull() ?: refuse("$at.mmr must be \"off\" or a number in [0, 1], was ${p.mmr}")
            if (lambda !in 0.0..1.0) refuse("$at.mmr λ must be in [0, 1], was $lambda")
        }
    }

    /**
     * The profile's chunking is a chunk family of the pack, and an embed family that
     * writes live vectors reads it.
     */
    private fun chunking(
        id: String,
        p: RetrievalProfile,
        families: Map<String, ProcessorDef>,
        fed: Set<String>,
    ) {
        val chunking = p.chunking.ifEmpty { DEFAULT_CHUNKING }
        val chunkFamilies =
            families.values
                .filter { it.manifest.kind == Planner.CHUNK_KIND }
                .map { it.family }
                .sorted()
        if (chunking !in chunkFamilies) {
            refuse(
                "$id: chunking $chunking is not a chunk family of the pack (chunk families: ${chunkFamilies.list()})",
            )
        }
        val readers =
            families.values
                .filter {
                    it.manifest.kind == Planner.EMBED_KIND &&
                        it.role != Planner.RETIRED &&
                        it.role !in Planner.SHADOW_ROLES &&
                        it.family in fed
                }.map { EmbedEngine.of(it.manifest.engine) }
                .filter { EmbedEngine.CHUNKS in it.what }
        if (readers.none { it.producer == null || it.producer == chunking }) {
            val embedded = readers.map { it.producer ?: "every chunk family" }.distinct().sorted()
            refuse(
                "$id: chunking $chunking has no embed step (embed families embed: ${embedded.list()}; a retired, " +
                    "mentor or auditor family, or one no feed names, writes no live vectors)",
            )
        }
    }

    private fun List<String>.list() = joinToString().ifEmpty { "none" }

    private fun string(
        e: JsonElement,
        at: String,
    ): String = (e as? JsonPrimitive)?.takeIf { it.isString }?.content ?: refuse("$at must be a string")

    private fun strings(
        e: JsonElement?,
        at: String,
    ): List<String> {
        if (e == null) return emptyList()
        val list = e as? JsonArray ?: refuse("$at must be a list")
        return list.map { item -> string(item, at).also { if (it.isBlank()) refuse("$at has a blank entry") } }
    }

    private fun refuse(detail: String): Nothing = throw PackRefusedException("marts/invalid", FILE, detail)
}
