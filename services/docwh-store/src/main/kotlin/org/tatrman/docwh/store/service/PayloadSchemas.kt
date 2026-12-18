// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.service

import com.fasterxml.jackson.core.JacksonException
import com.fasterxml.jackson.core.JsonFactory
import com.fasterxml.jackson.core.StreamReadConstraints
import com.fasterxml.jackson.databind.ObjectMapper
import com.networknt.schema.JsonSchema
import com.networknt.schema.JsonSchemaFactory
import com.networknt.schema.PathType
import com.networknt.schema.SchemaValidatorsConfig
import com.networknt.schema.SpecVersion
import kotlinx.serialization.SerializationException
import org.tatrman.docwh.store.corpus.AnnotationTypeRecord
import org.tatrman.docwh.store.model.JsonText
import java.util.concurrent.ConcurrentHashMap

/** One way a payload fails its type's schema: the JSON pointer into the payload and the validator's message. */
data class SchemaViolation(
    val pointer: String,
    val message: String,
)

/**
 * The JSON Schema 2020-12 check of annotation payloads against the registry copy. A compiled schema
 * is cached by its text, never by `(key, version)`: a pack re-loaded at the same version with a changed schema
 * validates against the new one in every replica, and the cache stays bounded by the distinct schemas. A schema that
 * does not compile is the registry's problem: [compile] throws and `POST /load/types` refuses it before it is stored.
 *
 * The payload is parsed as strictly as it is stored, so what passes here is what gets written, never a 500:
 * 1. Jackson parses it first, within its limits: nesting at most [MAX_DEPTH] deep (which keeps the recursive kotlinx
 *    parse below off the stack's edge), a number token of at most 1000 characters, a string of at most 20 M.
 * 2. [JsonText.compact] parses it again as the writers do. That refuses trailing tokens, which Jackson's first value
 *    ignores, and a number outside `jsonb`'s numeric range.
 * 3. A U+0000, which `jsonb` cannot hold, is refused on the compact text.
 * 4. The schema validates Jackson's tree from step 1, never a re-read of the compact text: F9's plain spelling of a
 *    number `jsonb` holds (`1e1000`, 1001 digits) can exceed Jackson's number limit. Both trees hold the same values;
 *    a duplicate key is last-wins in Jackson, kotlinx and `jsonb` alike.
 */
class PayloadSchemas {
    private val mapper = ObjectMapper()
    private val payloads =
        ObjectMapper(
            JsonFactory
                .builder()
                .streamReadConstraints(StreamReadConstraints.builder().maxNestingDepth(MAX_DEPTH).build())
                .build(),
        )
    private val factory = JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012)
    private val config = SchemaValidatorsConfig.builder().pathType(PathType.JSON_POINTER).build()
    private val cache = ConcurrentHashMap<String, JsonSchema>()

    /** The violations of [payloadJson] (empty = valid); a payload that is not JSON is one violation at the root. */
    fun violations(
        type: AnnotationTypeRecord,
        payloadJson: String,
    ): List<SchemaViolation> {
        val node =
            try {
                payloads.readTree(payloadJson)
            } catch (e: JacksonException) {
                return notJson(e)
            }
        if (node == null || node.isMissingNode) return listOf(SchemaViolation("", "payload is empty"))
        val compact =
            try {
                JsonText.compact(payloadJson)
            } catch (e: SerializationException) {
                return notJson(e)
            } catch (e: IllegalArgumentException) {
                return listOf(SchemaViolation("", "payload holds ${e.message}"))
            }
        if (JsonText.carriesNul(compact)) {
            return listOf(SchemaViolation("", "payload carries U+0000, which jsonb cannot store"))
        }
        return cache
            .getOrPut(type.schemaJson) { compile(type.schemaJson) }
            .validate(node)
            .map { SchemaViolation(it.instanceLocation.toString(), it.message) }
            .sortedBy { it.pointer }
    }

    private fun notJson(e: Exception) =
        listOf(SchemaViolation("", "payload is not JSON: ${e.message?.lineSequence()?.first()}"))

    /** Compile [schemaJson]; throws [IllegalArgumentException] when it is not a usable schema. */
    fun compile(schemaJson: String): JsonSchema =
        try {
            val node = mapper.readTree(schemaJson)
            require(node != null && (node.isObject || node.isBoolean)) { "a schema is a JSON object or a boolean" }
            factory.getSchema(node, config).also { it.initializeValidators() }
        } catch (e: Exception) {
            throw IllegalArgumentException(
                "not a JSON Schema 2020-12 document: ${e.message?.lineSequence()?.first()}",
                e,
            )
        }

    companion object {
        /** An annotation payload nests a few levels; [JsonText.compact] overflows a 1 MB stack between 600 and 700. */
        const val MAX_DEPTH = 100
    }
}
