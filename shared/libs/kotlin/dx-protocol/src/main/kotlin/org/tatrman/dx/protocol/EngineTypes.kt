// SPDX-License-Identifier: Apache-2.0
package org.tatrman.dx.protocol

import com.charleskorn.kaml.Yaml
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * One annotation type in a registry. Each entry has a key, tier (`structural` or `model`),
 * unit level and JSON Schema 2020-12 text. Only model types may feed records.
 * [version] is the registry version of the entry, such as `engine-1`.
 */
data class AnnotationTypeDef(
    val key: String,
    val tier: String,
    val unitLevel: String,
    val feedsRecords: Boolean,
    val schemaJson: String,
    val version: String,
)

/**
 * The structural registry comes from `shared/proto/fixtures/dx/types/engine.yaml` and the
 * accompanying `schemas/` directory, packaged under `dx/types/`. Store and Pipeline read
 * these resources. The Python worker carries a mirror under `src/docproc/_data/types`.
 */
object EngineTypes {
    private const val ROOT = "dx/types"

    /** `Import.<name>` resolves to the generic `Import` type unless a pack declares that exact key. */
    private val IMPORT_KEY = Regex("^Import\\.[a-z_][a-z0-9_]*$")

    fun load(): List<AnnotationTypeDef> {
        val file = Yaml.default.decodeFromString(RegistryFile.serializer(), resource("engine.yaml"))
        return file.types.map { t ->
            AnnotationTypeDef(
                key = t.key,
                tier = t.tier,
                unitLevel = t.unitLevel,
                feedsRecords = t.feedsRecords,
                schemaJson = resource(requireNotNull(t.schema) { "engine type ${t.key} names no schema" }),
                version = "engine-${file.version}",
            )
        }
    }

    /**
     * The registry key a payload of [type] validates against, given the keys [declared]: the key itself when declared,
     * else `Import` for an `Import.<name>`, else null (unknown).
     */
    fun resolve(
        type: String,
        declared: Set<String>,
    ): String? =
        when {
            type in declared -> type
            IMPORT_KEY.matches(type) && "Import" in declared -> "Import"
            else -> null
        }

    private fun resource(name: String): String =
        requireNotNull(EngineTypes::class.java.classLoader.getResource("$ROOT/$name")) {
            "$ROOT/$name is not on the classpath (dx-protocol packages shared/proto/fixtures/dx/types)"
        }.readText()

    @Serializable
    private data class RegistryFile(
        val version: Int,
        val description: String? = null,
        val types: List<RegistryEntry>,
    )

    @Serializable
    private data class RegistryEntry(
        val key: String,
        val tier: String,
        @SerialName("unit_level") val unitLevel: String,
        @SerialName("feeds_records") val feedsRecords: Boolean = false,
        val schema: String? = null,
        val description: String? = null,
    )
}
