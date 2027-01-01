// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.api

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.request.receiveText
import io.ktor.server.response.header
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.tatrman.automation.bundle.previewPerson
import org.tatrman.automation.checks.Checks
import org.tatrman.automation.checks.MeasuredCall
import org.tatrman.automation.journal.NUL
import java.util.UUID

private const val CHECKS_PATH = "/automation/checks"

/**
 * The checks of golden cases. One of [roles], as [gate] asks them, starts a check, and one of [readers] reads every one: who
 * approves has to see what by. The person of a preview reads the checks of that preview, and starts none.
 */
fun Route.checkRoutes(
    checks: Checks,
    roles: Set<String>,
    readers: Set<String>,
    gate: RoleGate,
) {
    post(CHECKS_PATH) {
        val asker =
            gate.holder(call, roles)
                ?: throw AutomationException(ErrorCode.IDENTITY, "a check is not available to this caller")
        val asked = asked(call.receiveText())
        val id = withContext(Dispatchers.IO) { checks.ask(asker, asked.slot, asked.pieces, asked.measure) }
        call.response.header(HttpHeaders.Location, "$CHECKS_PATH/$id")
        call.respondText(
            buildJsonObject { put("checkId", "$id") }.toString(),
            ContentType.Application.Json,
            HttpStatusCode.Accepted,
        )
    }
    get("$CHECKS_PATH/{checkId}") {
        val asker = gate.asker(call)
        val id = checkOf(call.parameters["checkId"].orEmpty())
        val answer =
            withContext(Dispatchers.IO) {
                if (asker.roles.any(readers::contains)) {
                    checks.read(id)
                } else {
                    asker.previewPerson()?.let { checks.readOwn(id, it) }
                }
            } ?: throw RequestRefused(RequestErrorCode.CHECK_UNKNOWN, "there is no such check")
        // As text: the JSON plugin would pass the numbers of a difference through Double.
        call.respondText(answer.toString(), ContentType.Application.Json)
    }
}

private fun checkOf(text: String): UUID =
    try {
        // Java takes shorter forms too, and two texts would then name one check.
        UUID.fromString(text).takeIf { "$it" == text.lowercase() }
    } catch (_: IllegalArgumentException) {
        null
    } ?: bad("checkId must be the id that the service gave")

private class Asked(
    val slot: String,
    /** Null when the check is to find them itself. */
    val pieces: List<String>?,
    /** The LLM calls that it is to measure beside those that it finds. */
    val measure: List<MeasuredCall>,
)

/** A name that is not known is refused: with a slip in `pieces` a check would be of other pieces than was meant. */
private fun asked(text: String): Asked {
    val body =
        try {
            Json.parseToJsonElement(text) as? JsonObject
        } catch (_: SerializationException) {
            null
        } ?: bad("the body must be a JSON object")
    if (body.keys.any { it !in setOf("slot", "pieces", "measure") }) {
        bad("the body has slot, and pieces or measure, and nothing else")
    }
    val slot = body["slot"].text()?.takeIf { it.isNotBlank() && NUL !in it } ?: bad("slot must be main or a branch")
    val pieces =
        when (val given = body["pieces"] ?: JsonNull) {
            JsonNull -> null
            is JsonArray -> given.map { it.text() ?: bad("pieces must be a list of names") }
            else -> bad("pieces must be a list of names")
        }
    if (pieces?.isEmpty() == true) bad("pieces names at least one piece, or is left out")
    val measure =
        when (val given = body["measure"] ?: JsonNull) {
            JsonNull -> null
            is JsonArray -> given.map(::measured)
            else -> bad(MEASURE)
        }
    if (measure?.isEmpty() == true) bad("measure names at least one LLM call, or is left out")
    if (pieces != null && measure != null) bad("a check has pieces or measure: name the LLM call in pieces")
    return Asked(slot, pieces, measure.orEmpty())
}

private const val MEASURE = "measure must be a list of LLM calls, each with llmCall and model"

private fun measured(entry: JsonElement): MeasuredCall {
    val fields = (entry as? JsonObject)?.takeIf { it.keys == setOf("llmCall", "model") } ?: bad(MEASURE)

    fun text(name: String) = fields[name].text()?.takeIf { it.isNotBlank() && NUL !in it } ?: bad(MEASURE)
    return MeasuredCall(text("llmCall"), text("model"))
}

private fun JsonElement?.text(): String? = (this as? JsonPrimitive)?.takeIf { it.isString }?.content

private fun bad(message: String): Nothing = throw AutomationException(ErrorCode.BAD_REQUEST, message)
