// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.tatrman.automation.api.AutomationException
import org.tatrman.automation.api.ErrorCode
import org.tatrman.automation.bundle.PreviewPerson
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
    val dryRun: Boolean = false,
    /** `main`, which is what is served, or the branch of a preview. */
    val slot: String? = null,
    /** The bundle the caller expects a preview's slot to serve. */
    val bundleId: String? = null,
) {
    /** A request on a preview. */
    val trial: Boolean get() = slot != null && slot != MAIN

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
        if (bundleId != null && !trial) refuse("bundleId is only taken with the slot of a preview")
        val texts =
            sequenceOf(requestId, origin, deployment, callback?.address, callback?.correlation, slot, bundleId)
                .filterNotNull()
        if ((texts + texts(key)).any { NUL in it }) refuse("a NUL character cannot be stored")
        canonical(key)
    }

    /**
     * What the request id stands for: the same id with another content is a conflict. The callback and the origin are not
     * part of it. [user] is the user the request is made for, if any; a trial has a [person] too, for a
     * user's name may be given to another person later.
     */
    fun contentHash(
        user: String? = null,
        person: PreviewPerson? = null,
    ): String {
        val content =
            JsonObject(
                listOfNotNull(
                    "workflow" to JsonPrimitive(workflow),
                    "recipe" to JsonPrimitive(recipe),
                    "key" to key,
                    "deployment" to JsonPrimitive(deployment),
                    "user" to JsonPrimitive(user),
                    // Left out when they are not asked for: the ids that were used before them keep their content.
                    ("dryRun" to JsonPrimitive(true)).takeIf { dryRun },
                    ("slot" to JsonPrimitive(slot)).takeIf { trial },
                    bundleId?.let { "bundleId" to JsonPrimitive(it) },
                    person?.let {
                        "person" to
                            JsonObject(
                                mapOf("issuer" to JsonPrimitive(it.issuer), "subject" to JsonPrimitive(it.subject)),
                            )
                    },
                ).toMap(),
            )
        return hash(content)
    }

    companion object {
        private val JSON = Json { ignoreUnknownKeys = true }

        /** The slot of what is served. */
        const val MAIN = "main"

        /** A body as it was sent; refused with 400 unless it is a request. */
        fun parse(body: String): RunRequest {
            val request =
                try {
                    val json = JSON.parseToJsonElement(body) as? JsonObject ?: refuse("the body must be a JSON object")
                    JSON.decodeFromJsonElement(serializer(), json)
                } catch (e: IllegalArgumentException) {
                    refuse("the body is not a request: ${e.message?.lineSequence()?.first()}")
                }
            request.check()
            return request
        }

        internal const val MAX_REQUEST_ID = 200
        private const val MAX_ORIGIN = 500

        /** The length a number may have, and the size of its exponent: far inside what the ledger's jsonb holds. */
        private const val MAX_DIGITS = 1000

        internal fun refuse(message: String): Nothing =
            throw AutomationException(
                ErrorCode.BAD_REQUEST,
                message,
                JsonObject(mapOf("problem" to JsonPrimitive(message))),
            )

        /** Of every body that comes with a request id: equal contents have one hash, and different ones never. */
        internal fun hash(content: JsonObject): String =
            MessageDigest
                .getInstance("SHA-256")
                .digest(canonical(content).toByteArray())
                .joinToString("") { "%02x".format(it) }

        internal fun texts(value: JsonElement): Sequence<String> =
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
                    if (value == JsonNull || value.isString || value.content in BOOLEANS) {
                        value.toString()
                    } else {
                        number(value.content)
                    }
            }

        /**
         * The parser hands on every word without quotes, and takes `TRUE` for a truth value and `01` for a number. JSON has
         * neither, and the ledger's jsonb refuses them.
         */
        private val BOOLEANS = setOf("true", "false")
        private val NUMBER = Regex("-?(0|[1-9][0-9]*)([.][0-9]+)?([eE][-+]?[0-9]+)?")

        private fun number(text: String): String =
            text
                .takeIf { it.length <= MAX_DIGITS }
                ?.also { if (!NUMBER.matches(it)) refuse("the body holds a word or a number that JSON does not have") }
                ?.toBigDecimalOrNull()
                ?.takeIf { it.scale() in -MAX_DIGITS..MAX_DIGITS }
                ?.stripTrailingZeros()
                ?.toString()
                ?: refuse("the body holds a number that cannot be stored")
    }
}
