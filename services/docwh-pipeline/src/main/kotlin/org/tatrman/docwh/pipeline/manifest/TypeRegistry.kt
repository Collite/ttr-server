// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.pipeline.manifest

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.tatrman.dx.protocol.CanonicalJson
import org.tatrman.dx.protocol.EngineTypes

enum class TypeTier { STRUCTURAL, MODEL }

/**
 * One registry entry. [engine] marks the engine's structural set (`EngineTypes`), which docwh-store upserts itself at boot; the rest is the pack's, which docwh-pipeline sends it at pack load.
 */
data class RegistryType(
    val key: String,
    val tier: TypeTier,
    val unitLevel: String,
    val feedsRecords: Boolean,
    val schemaJson: String,
    val engine: Boolean,
)

/**
 * A type name as a manifest writes it in `consumes`/`produces`/`unit`/`when`, resolved:
 * - [name] is the type without a selector — `Mention`, `Import.review`, `Statement[review]` (a model key, not a selector);
 * - [key] is the registry key its payload validates against — an undeclared `Import.<name>` is `Import`;
 * - [selector] is the `[…]` of a selector, which is never a registry key;
 * - [byProducer] — the type is parametrised by its producer, not by a kind ("Chunk is parametrised by producer
 *   like `Mention[kind]`"): a structural type whose payload has no `kind` (`Chunk`, `Decision`, `Verdict`, `Import`, …).
 *   Its selector names the producing family (`Chunk[chunk-recursive]`), several families may produce it, and a
 *   consumer names one when several do. A kind-typed structural type (`Mention`, `Section`, `SectionKind`) and every
 *   model type have one primary producer per type (per kind), and a selector names the kind (`Mention[item]`).
 */
data class TypeRef(
    val written: String,
    val name: String,
    val key: String,
    val selector: String?,
    val byProducer: Boolean,
) {
    /** Whether a producer's [produced] type can be what this reference reads (`Mention` ⊇ `Mention[item]`). */
    fun overlaps(produced: TypeRef): Boolean {
        if (!sameName(produced)) return false
        if (byProducer || produced.byProducer) return true
        return selector == null || produced.selector == null || selector == produced.selector
    }

    private fun sameName(other: TypeRef): Boolean =
        name == other.name ||
            (name == IMPORT && other.name.startsWith("$IMPORT.")) ||
            (other.name == IMPORT && name.startsWith("$IMPORT."))

    private companion object {
        const val IMPORT = "Import"
    }
}

/**
 * The merged type registry of a loaded pack: the engine's structural set ∪ the pack's `types/registry.yaml` (model
 * types from `types/generated/`, checked by [PackLoader]). [version] names this exact content — the pack's name and
 * version plus a hash of every entry — so a plan can pin it (`Graph.registry_version`) and docproc fetch it.
 */
class TypeRegistry(
    val version: String,
    entries: List<RegistryType>,
) {
    val types: Map<String, RegistryType> = entries.associateBy { it.key }

    /** What `POST /load/types` gets: the pack's entries (docwh-store refuses engine keys there; it holds the engine set). */
    val packTypes: List<RegistryType> get() = types.values.filter { !it.engine }

    /**
     * Whether each key is producer-bound — computed here, once: [resolve] runs on request threads. A
     * schema that is not an object (a boolean schema, `true`, which the schema compiler accepts) has no `kind`
     * property: it must not refuse the pack.
     */
    private val producerBound: Map<String, Boolean> =
        types.mapValues { (_, type) ->
            val schema = Json.parseToJsonElement(type.schemaJson) as? JsonObject
            type.tier == TypeTier.STRUCTURAL && (schema?.get("properties") as? JsonObject)?.containsKey("kind") != true
        }

    fun type(key: String): RegistryType? = types[key]

    /** The registry key [written] validates against, or null when the registry does not know it. */
    fun resolve(written: String): TypeRef? {
        if (written in types) return TypeRef(written, written, written, null, byProducer(written))
        EngineTypes.resolve(written, types.keys)?.let { return TypeRef(written, written, it, null, byProducer(it)) }
        val m = SELECTOR.matchEntire(written) ?: return null
        val base = m.groupValues[1]
        val key = (if (base in types) base else EngineTypes.resolve(base, types.keys)) ?: return null
        return TypeRef(written, base, key, m.groupValues[2], byProducer(key))
    }

    /**
     * The type a predicate name reads — the longest prefix of [name] that is a type: `Import.review.rating` →
     * `Import.review`, `Mention[item].surface` → `Mention[item]`, `SectionKind` → `SectionKind` (its `kind`).
     */
    fun resolveField(name: String): TypeRef? {
        var n = name
        while (true) {
            resolve(n)?.let { return it }
            val dot = n.lastIndexOf('.')
            if (dot <= n.lastIndexOf(']')) return null
            n = n.substring(0, dot)
        }
    }

    private fun byProducer(key: String): Boolean = producerBound.getValue(key)

    companion object {
        private val SELECTOR = Regex("(.+)\\[([^\\]]+)\\]")

        /** `<pack>.v<version>.<12 hex>` over the canonical JSON of every entry (URL-safe; docproc quotes it anyway). */
        fun versionOf(
            packName: String,
            packVersion: String,
            entries: List<RegistryType>,
        ): String {
            val body =
                JsonArray(
                    entries.sortedBy { it.key }.map {
                        JsonObject(
                            mapOf(
                                "key" to JsonPrimitive(it.key),
                                "tier" to JsonPrimitive(it.tier.name),
                                "unitLevel" to JsonPrimitive(it.unitLevel),
                                "feedsRecords" to JsonPrimitive(it.feedsRecords),
                                "schemaJson" to JsonPrimitive(it.schemaJson),
                            ),
                        )
                    },
                )
            val hash = ModelContentHash.sha256(CanonicalJson.print(body).toByteArray(Charsets.UTF_8))
            return "$packName.v$packVersion.${hash.take(12)}"
        }
    }
}
