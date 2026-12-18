// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.pipeline.manifest

import com.fasterxml.jackson.databind.ObjectMapper
import com.networknt.schema.JsonSchema
import com.networknt.schema.JsonSchemaFactory
import com.networknt.schema.PathType
import com.networknt.schema.SchemaValidatorsConfig
import com.networknt.schema.SpecVersion
import kotlinx.serialization.json.JsonElement

/** One way a document fails its schema: the JSON pointer into the document and the validator's message. */
data class SchemaViolation(
    val pointer: String,
    val message: String,
)

/**
 * The shared JSON Schemas a pack is held to: `processor-manifest`, `type-registry` and
 * `rules`, from `shared/proto/fixtures/dx/schemas/` — packaged on the classpath under `dx/schemas/` by dx-protocol,
 * so docwh-pipeline validates against the file docproc's mirror is held to, never a copy of it. A schema says what
 * one file is; the cross-file rules (types exist, one primary producer, no cycles) are [PackLoader]'s.
 */
object PackSchemas {
    private val mapper = ObjectMapper()
    private val factory = JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012)
    private val config = SchemaValidatorsConfig.builder().pathType(PathType.JSON_POINTER).build()

    val manifest: JsonSchema by lazy { compile("processor-manifest") }
    val typeRegistry: JsonSchema by lazy { compile("type-registry") }

    /** The schema text as packaged (`dx/schemas/<name>.schema.json`). */
    fun text(name: String): String =
        requireNotNull(PackSchemas::class.java.classLoader.getResource("dx/schemas/$name.schema.json")) {
            "dx/schemas/$name.schema.json is not on the classpath (dx-protocol packages shared/proto/fixtures/dx/schemas)"
        }.readText()

    /** The violations of [document] against [schema], ordered by pointer (empty = valid). */
    fun violations(
        schema: JsonSchema,
        document: JsonElement,
    ): List<SchemaViolation> =
        schema
            .validate(mapper.readTree(document.toString()))
            .map { SchemaViolation(it.instanceLocation.toString(), it.message) }
            .sortedWith(compareBy({ it.pointer }, { it.message }))

    /** Compile a JSON Schema 2020-12 [text]; throws [IllegalArgumentException] when it is not one. */
    fun compileText(text: String): JsonSchema =
        try {
            val node = mapper.readTree(text)
            require(node != null && (node.isObject || node.isBoolean)) { "a schema is a JSON object or a boolean" }
            factory.getSchema(node, config).also { it.initializeValidators() }
        } catch (e: Exception) {
            throw IllegalArgumentException(
                "not a JSON Schema 2020-12 document: ${e.message?.lineSequence()?.first()}",
                e,
            )
        }

    private fun compile(name: String): JsonSchema = compileText(text(name))
}
