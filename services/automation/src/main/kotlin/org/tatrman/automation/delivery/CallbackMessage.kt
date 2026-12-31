// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.delivery

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.tatrman.automation.config.AutomationConfig
import org.tatrman.automation.workflow.CallbackAddress
import org.tatrman.ttr.metadata.model.WorldClient
import java.util.Base64

/** A callback that cannot be sent as things stand; [again] when that may change without a new model. */
internal class NotSendable(
    val why: String,
    val again: Boolean = false,
) : Exception(why)

/** Where and as whom a result is sent, and how it is written there. */
internal class CallbackMessage(
    val format: String,
    val url: String,
    /** The `Authorization`; it is a secret and in no message. */
    val authorization: String?,
    private val write: (String) -> String,
) {
    fun body(result: String): String = write(result)

    override fun toString(): String = "CallbackMessage($format)"

    companion object {
        private const val WEBHOOK = "webhook"
        const val CAMUNDA = "camunda7_message"

        /**
         * As the served model has the client now. The model was checked when it was compiled, but the load takes what stands
         * there, so what is missing is asked for here.
         */
        fun of(
            delivery: Delivery,
            client: WorldClient?,
            connections: Map<String, String>,
            /** The names of those that may be sent. */
            allowed: Set<String>,
        ): CallbackMessage {
            if (client == null) throw NotSendable("the model has no client ${delivery.client} any more")
            if (client.delivery != "callback") throw NotSendable("the client fetches its results now; it is sent none")
            // A run that an older version admitted.
            if (CallbackAddress.hasQuery(delivery.address)) throw NotSendable("the address has a query")
            if (client.callbackAddresses.none { CallbackAddress.isUnder(delivery.address, it) }) {
                throw NotSendable("the address is under none the client may use now")
            }
            // Not without it either: the receiver would refuse the result, or take it from anybody.
            client.callbackCredential?.takeIf { it !in allowed }?.let {
                throw NotSendable("the credential $it is not in callbacks.credentials")
            }
            val correlation = delivery.correlation
            val (url, write) =
                when (client.callbackFormat) {
                    WEBHOOK -> delivery.address to { result: String -> withCorrelation(result, correlation) }
                    CAMUNDA -> {
                        val message =
                            client.callbackMessage?.ifBlank { null }
                                ?: throw NotSendable("the client's callback_message is missing")
                        val field =
                            when (client.correlateBy) {
                                null, "process_instance" -> "processInstanceId"
                                "business_key" -> "businessKey"
                                else -> throw NotSendable("the client's correlate_by is not known here")
                            }
                        // Without it the message would go to whichever process waits for one of its name.
                        if (correlation.isNullOrBlank()) {
                            throw NotSendable("the request had no correlation, which $CAMUNDA needs")
                        }
                        "${delivery.address.trimEnd('/')}/message" to
                            { result: String -> message(delivery, message, field, correlation, result) }
                    }
                    else -> throw NotSendable("the client's callback_format is not known here")
                }
            return CallbackMessage(
                checkNotNull(client.callbackFormat),
                url,
                client.callbackCredential?.let { authorization(it, connections) },
                write,
            )
        }

        /** The stored text with one member more; a number or a word in it is not read and written again. */
        private fun withCorrelation(
            result: String,
            correlation: String?,
        ): String =
            if (correlation == null) {
                result
            } else {
                "{\"correlation\": ${JsonPrimitive(correlation)}, ${result.trimStart().removePrefix("{")}"
            }

        private fun message(
            delivery: Delivery,
            name: String,
            field: String,
            correlation: String,
            result: String,
        ): String =
            buildJsonObject {
                put("messageName", name)
                put(field, correlation)
                putJsonObject("processVariables") {
                    variable("ttr_run_id", "${delivery.run}")
                    variable("ttr_status", status(result))
                    variable("ttr_result", withCorrelation(result, correlation), "Json")
                }
            }.toString()

        private fun JsonObjectBuilder.variable(
            name: String,
            value: String,
            type: String = "String",
        ) = putJsonObject(name) {
            put("value", value)
            put("type", type)
        }

        private fun status(result: String): String =
            Json
                .parseToJsonElement(result)
                .jsonObject
                .getValue("status")
                .jsonPrimitive
                .content

        /** `<user>:<password>` is sent as basic, `Bearer …` as it stands, and any other value as a bearer. */
        private fun authorization(
            name: String,
            connections: Map<String, String>,
        ): String {
            val value =
                connections[name.removePrefix(AutomationConfig.CONNECTION_ENV_PREFIX)]?.ifBlank { null }
                    ?: throw NotSendable("the credential $name is not set here", again = true)
            val basic = ':' in value && !value.startsWith(BEARER)
            // The error of the HTTP client for a header it cannot send would have the value in it.
            if (value.any { it.isISOControl() } || !basic && !SENDABLE.matches(value)) {
                throw NotSendable("the credential $name has a character that cannot be sent", again = true)
            }
            return when {
                basic -> "Basic ${Base64.getEncoder().encodeToString(value.toByteArray())}"
                value.startsWith(BEARER) -> value
                else -> "$BEARER$value"
            }
        }

        private const val BEARER = "Bearer "
        private val SENDABLE = Regex("[ -~]+")
    }
}
