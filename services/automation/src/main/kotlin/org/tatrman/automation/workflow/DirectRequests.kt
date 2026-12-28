// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.tatrman.automation.api.AutomationException
import org.tatrman.automation.api.ErrorCode
import org.tatrman.automation.api.RequestErrorCode
import org.tatrman.automation.api.RequestRefused
import org.tatrman.automation.journal.NUL
import org.tatrman.automation.runner.NamedType
import org.tatrman.automation.runner.NamedValue
import org.tatrman.ttr.metadata.model.OperationReturn
import java.math.BigDecimal

/** What one of the two direct routes is asked for: one call, outside any workflow. */
internal sealed interface DirectRequest {
    val requestId: String

    /**
     * What the request id stands for, over every route of the service that takes one. [principal] is who asks: the call
     * goes as they, so another person's is another call.
     */
    fun contentHash(principal: String): String
}

/** The body of `POST /automation/operations/{operation}/call`. */
internal class OperationRequest private constructor(
    val operation: String,
    val args: JsonObject,
    override val requestId: String,
) : DirectRequest {
    override fun contentHash(principal: String) =
        RunRequest.hash(
            JsonObject(
                mapOf(
                    "call" to JsonPrimitive(operation),
                    "args" to args,
                    "principal" to JsonPrimitive(principal),
                ),
            ),
        )

    companion object {
        fun parse(
            operation: String,
            body: String,
        ): OperationRequest = DirectBody.of(body, setOf("args")).run { OperationRequest(operation, args(), requestId) }
    }
}

/** The body of `POST /automation/raw/procedure`: a procedure that no model names. */
internal class RawRequest private constructor(
    val world: String,
    val connection: String,
    val procedure: String,
    val args: List<NamedValue>,
    val outs: List<NamedType>,
    /** The output parameter that holds the code; null = the procedure's return value. */
    val code: String?,
    val returns: Map<String, OperationReturn>,
    val onError: String?,
    /** The argument that takes the key; without one the call is sent once. */
    val idempotency: String?,
    override val requestId: String,
    /** The body as it was sent, without the request id. */
    val content: JsonObject,
) : DirectRequest {
    override fun contentHash(principal: String) =
        RunRequest.hash(JsonObject(mapOf("raw" to content, "principal" to JsonPrimitive(principal))))

    companion object {
        private val FIELDS =
            setOf("world", "connection", "procedure", "args", "outs", "code", "returns", "onError", "idempotency")
        private val ON_ERROR = setOf("not_confirmed", "refused")
        private val CODE = Regex("0|-?[1-9][0-9]{0,9}")

        fun parse(body: String): RawRequest = of(DirectBody.of(body, FIELDS))

        /** From the [content] that was kept of one that was admitted. */
        fun stored(content: JsonObject): RawRequest = of(DirectBody(content, requestId = ""))

        private fun of(body: DirectBody): RawRequest =
            body.run {
                val args = args()
                args.keys.groupBy { it.lowercase() }.values.firstOrNull { it.size > 1 }?.let {
                    invalid("args has ${it.joinToString(" and ")}, which differ only in their letters' case")
                }
                RawRequest(
                    world = name("world") ?: invalid("world is missing"),
                    connection = name("connection") ?: invalid("connection is missing"),
                    procedure = name("procedure") ?: invalid("procedure is missing"),
                    args = args.map { (name, value) -> DirectValues.read(name, value) },
                    outs = part("outs").map { (name, type) -> NamedType(name, DirectValues.tag("outs.$name", type)) },
                    code = name("code"),
                    returns = part("returns").entries.associate { (code, meaning) -> code to returned(code, meaning) },
                    onError =
                        name("onError")?.also {
                            if (it !in ON_ERROR) invalid("onError must be one of ${ON_ERROR.joinToString()}")
                        },
                    idempotency =
                        name("idempotency")?.also {
                            if (it !in args) invalid("idempotency names $it, which is not among the args")
                            keyIsFree(it, args)
                        },
                    requestId = requestId,
                    content = JsonObject(json - DirectBody.REQUEST_ID),
                )
            }

        private fun returned(
            code: String,
            meaning: JsonElement,
        ): OperationReturn {
            // It is compared as it is written, with a whole number of 32 bits.
            if (!CODE.matches(code) || code.toIntOrNull() == null) {
                invalid("returns has $code, which is no code of a procedure")
            }
            if (meaning is JsonPrimitive && meaning.isString && meaning.content == "done") return OperationReturn.Done
            val reason = (meaning as? JsonObject)?.takeIf { it.keys == setOf("refused") }?.get("refused")
            if (reason !is JsonPrimitive || !reason.isString) {
                invalid("returns.$code must be \"done\" or {\"refused\": \"<reason>\"}")
            }
            return OperationReturn.Refused(reason.content)
        }
    }
}

/** A body of which every field is known: one that is passed over could be the one that makes the write safe. */
private class DirectBody(
    val json: JsonObject,
    val requestId: String,
) {
    fun args(): JsonObject = part("args", required = true)

    /** An object; empty when it is not there. */
    fun part(
        name: String,
        required: Boolean = false,
    ): JsonObject =
        when (val value = json[name]) {
            is JsonObject -> value
            null -> if (required) invalid("$name is missing") else JsonObject(emptyMap())
            else -> invalid("$name must be an object")
        }

    /** A text that names something; null when it is not there. */
    fun name(name: String): String? {
        val value = json[name] ?: return null
        if (value !is JsonPrimitive || !value.isString || value.content.isBlank()) invalid("$name must be a name")
        return value.content
    }

    companion object {
        const val REQUEST_ID = "requestId"

        fun of(
            body: String,
            fields: Set<String>,
        ): DirectBody {
            val json =
                try {
                    Json.parseToJsonElement(body) as? JsonObject
                } catch (_: IllegalArgumentException) {
                    null
                } ?: bad("the body must be a JSON object")
            val id = (json[REQUEST_ID] as? JsonPrimitive)?.takeIf { it.isString }?.content
            if (id.isNullOrBlank() || id.length > RunRequest.MAX_REQUEST_ID) {
                bad("requestId must have 1 to ${RunRequest.MAX_REQUEST_ID} characters")
            }
            if (RunRequest.texts(json).any { NUL in it }) bad("a NUL character cannot be stored")
            // Refuses a word or a number that JSON does not have.
            RunRequest.canonical(json)
            (json.keys - fields - REQUEST_ID).firstOrNull()?.let { invalid("$it is not taken by a direct call") }
            return DirectBody(json, id)
        }

        private fun bad(message: String): Nothing =
            throw AutomationException(
                ErrorCode.BAD_REQUEST,
                message,
                JsonObject(mapOf("problem" to JsonPrimitive(message))),
            )
    }
}

/** The values of a raw call. No model says their types, so the body does. */
internal object DirectValues {
    /** What a value can be, by the tag it travels under. */
    private val TYPES =
        mapOf(
            "int" to ValueType.INTEGER,
            "decimal" to ValueType.NUMBER,
            "float" to ValueType.FLOAT,
            "bool" to ValueType.BOOLEAN,
            "text" to ValueType.TEXT,
            "date" to ValueType.DATE,
            "timestamp" to ValueType.TIME,
        )

    fun tag(
        name: String,
        type: JsonElement,
    ): String =
        (type as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it in TYPES }
            ?: invalid("$name must have one of the types ${TYPES.keys.joinToString()}")

    fun type(tag: String): ValueType = TYPES.getValue(tag)

    fun read(
        name: String,
        value: JsonElement,
    ): NamedValue =
        when (value) {
            JsonNull -> NamedValue(name, "text", null)
            is JsonPrimitive -> bound(name, kind(value), value)
            is JsonObject -> {
                if (value.keys != setOf("type", "value")) {
                    invalid("$name must be a single value, or an object of its type and its value")
                }
                bound(name, tag(name, value.getValue("type")), value.getValue("value"))
            }
            is JsonArray -> invalid("$name must be a single value, not an array")
        }

    /** By its kind and its written digits: a number is never taken for a float, which would change it. */
    private fun kind(value: JsonPrimitive): String =
        when {
            value.isString -> "text"
            value.content == "true" || value.content == "false" -> "bool"
            else -> {
                // `1e2` is a whole number too; the ledger gives it back as `100`.
                val number = BigDecimal(value.content)
                if (number.scale() <= 0 && runCatching { number.longValueExact() }.isSuccess) "int" else "decimal"
            }
        }

    private fun bound(
        name: String,
        tag: String,
        value: JsonElement,
    ): NamedValue =
        try {
            NamedValue(name, tag, TYPES.getValue(tag).bound(value))
        } catch (e: ValueException) {
            invalid("$name cannot be read: ${e.message}")
        }
}

/** The service gives the key itself: a value of the caller's is not replaced without a word. */
internal fun keyIsFree(
    name: String,
    args: JsonObject,
) {
    if ((args[name] ?: JsonNull) != JsonNull) invalid("$name takes the key, which the service gives; leave it null")
}

/** The body can be read, and does not say one call that could be made. */
internal fun invalid(message: String): Nothing =
    throw RequestRefused(RequestErrorCode.ARGS_INVALID, message, buildJsonObject { put("problem", message) })
