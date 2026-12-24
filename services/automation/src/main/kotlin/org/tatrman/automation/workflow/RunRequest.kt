// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import org.tatrman.automation.api.AutomationException
import org.tatrman.automation.api.ErrorCode
import org.tatrman.automation.journal.NUL
import java.security.MessageDigest

/** The body of `POST /automation/requests`. */
@Serializable
data class RunRequest(
    val workflow: String? = null,
    val recipe: String? = null,
    val key: JsonObject,
    val requestId: String,
    val callback: Callback? = null,
    val origin: String? = null,
    val deployment: String? = null,
) {
    @Serializable
    data class Callback(
        val address: String,
        val correlation: String? = null,
    )

    /** Refuses with 400 what no workflow could take, and what the ledger could not store. */
    fun check() {
        if ((workflow == null) == (recipe == null)) refuse("exactly one of workflow and recipe is required")
        if (requestId.isBlank() || requestId.length > MAX_REQUEST_ID) {
            refuse("requestId must have 1 to $MAX_REQUEST_ID characters")
        }
        if ((origin?.length ?: 0) > MAX_ORIGIN) refuse("origin may have at most $MAX_ORIGIN characters")
        val texts = sequenceOf(requestId, origin, deployment, callback?.address, callback?.correlation).filterNotNull()
        if ((texts + texts(key)).any { NUL in it }) refuse("a NUL character cannot be stored")
        canonical(key)
    }

    /**
     * What the request id stands for: the same id with another content is a conflict. The callback and the origin are not
     * part of it. [user] is the user the request is made for, if any.
     */
    fun contentHash(user: String? = null): String {
        val content =
            JsonObject(
                mapOf(
                    "workflow" to JsonPrimitive(workflow),
                    "recipe" to JsonPrimitive(recipe),
                    "key" to key,
                    "deployment" to JsonPrimitive(deployment),
                    "user" to JsonPrimitive(user),
                ),
            )
        return MessageDigest
            .getInstance("SHA-256")
            .digest(canonical(content).toByteArray())
            .joinToString("") { "%02x".format(it) }
    }

    companion object {
        private const val MAX_REQUEST_ID = 200
        private const val MAX_ORIGIN = 500

        /** The length a number may have, and the size of its exponent: far inside what the ledger's jsonb holds. */
        private const val MAX_DIGITS = 1000

        private fun refuse(message: String): Nothing = throw AutomationException(ErrorCode.BAD_REQUEST, message)

        private fun texts(value: JsonElement): Sequence<String> =
            when (value) {
                is JsonObject -> value.asSequence().flatMap { (name, item) -> sequenceOf(name) + texts(item) }
                is JsonArray -> value.asSequence().flatMap(::texts)
                is JsonPrimitive -> sequenceOf(value.content)
            }

        /** One text per value: names sorted, numbers by value (`1`, `1.0` and `1e0` are one number). */
        internal fun canonical(value: JsonElement): String =
            when (value) {
                is JsonObject ->
                    value.entries
                        .sortedBy { it.key }
                        .joinToString(",", "{", "}") { (name, item) -> "${JsonPrimitive(name)}:${canonical(item)}" }
                is JsonArray -> value.joinToString(",", "[", "]") { canonical(it) }
                is JsonPrimitive ->
                    if (value == JsonNull || value.isString || value.booleanOrNull != null) {
                        value.toString()
                    } else {
                        number(value.content)
                    }
            }

        private fun number(text: String): String =
            text
                .takeIf { it.length <= MAX_DIGITS }
                ?.toBigDecimalOrNull()
                ?.takeIf { it.scale() in -MAX_DIGITS..MAX_DIGITS }
                ?.stripTrailingZeros()
                ?.toString()
                ?: refuse("key holds a number that cannot be stored")
    }
}
