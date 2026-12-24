// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.api

import io.ktor.server.plugins.BadRequestException
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonUnquotedLiteral
import java.util.UUID

@OptIn(ExperimentalSerializationApi::class)
internal fun scalar(value: Any?): JsonElement =
    when (value) {
        null -> JsonNull
        is Boolean -> JsonPrimitive(value)
        is java.math.BigDecimal, is java.math.BigInteger -> JsonUnquotedLiteral(value.toString())
        is Number -> {
            require(value !is Double || value.isFinite()) { "non-finite output number" }
            require(value !is Float || value.isFinite()) { "non-finite output number" }
            JsonPrimitive(value)
        }
        else -> JsonPrimitive(value.toString())
    }

internal fun io.ktor.server.application.ApplicationCall.runId(): UUID =
    try {
        UUID.fromString(parameters["id"]).also {
            if (it.toString() != parameters["id"]?.lowercase()) throw IllegalArgumentException()
        }
    } catch (_: IllegalArgumentException) {
        throw BadRequestException("run id must be a UUID")
    }
