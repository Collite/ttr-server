// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.api

import io.ktor.http.ContentType
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receiveText
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.tatrman.automation.bundle.previewPerson
import org.tatrman.automation.identity.Caller
import org.tatrman.automation.journal.NUL
import org.tatrman.automation.workflow.Reviews

private const val PATH = "/automation/reviews"
private const val MAX_NOTE = 500
private val PARAMETERS = setOf("state", "workflow", "route", "limit", "cursor")

/** A verdict is written once, so a body with a slip in a name is refused: its note would be lost. */
private val FIELDS = setOf("verdict", "note")

/** The decisions that were drawn for a person, and the verdict on one; for the [roles] only, as [gate] asks them. */
fun Route.reviewRoutes(
    reviews: Reviews,
    roles: Set<String>,
    gate: RoleGate,
) {
    get(PATH) {
        gate.requireReviewer(call, roles)
        call.knows(PARAMETERS)
        val state =
            call.one("state")?.let { given ->
                Reviews.State.of(given) ?: bad("state is one of ${Reviews.State.entries.joinToString { it.wire }}")
            } ?: Reviews.State.OPEN
        val filter = Reviews.Filter(state, workflow = call.one("workflow"), route = call.one("route"))
        val (after, size) = call.after() to call.pageSize()
        val page = withContext(Dispatchers.IO) { reviews.page(filter, after, size) }
        // As text: the JSON plugin would pass the numbers of a key through Double.
        call.respondText(page.toString(), ContentType.Application.Json)
    }
    post("$PATH/{itemId}") {
        val reviewer = gate.requireReviewer(call, roles).person()
        val item = idOf(call.parameters["itemId"].orEmpty(), "the item's id")
        val (verdict, note) = judged(call.receiveText())
        val judged = withContext(Dispatchers.IO) { reviews.judge(item, verdict, note, reviewer) }
        call.respondText(judged.toString(), ContentType.Application.Json)
    }
}

private suspend fun RoleGate.requireReviewer(
    call: ApplicationCall,
    roles: Set<String>,
): Caller =
    holder(call, roles)
        ?: throw AutomationException(ErrorCode.IDENTITY, "the reviews are not available to this caller")

/** The verdict says that a person has looked: a client gives none in its own name. */
private fun Caller.person(): Reviews.Reviewer =
    previewPerson()?.let { Reviews.Reviewer(principal, it.issuer, it.subject) }
        ?: throw AutomationException(ErrorCode.IDENTITY, "a verdict is given by a person")

private fun judged(text: String): Pair<Reviews.Verdict, String?> {
    val body =
        try {
            Json.parseToJsonElement(text) as? JsonObject
        } catch (e: SerializationException) {
            null
        } ?: bad("the body must be a JSON object")
    val unknown = body.keys - FIELDS
    if (unknown.isNotEmpty()) bad("the body has the unknown ${unknown.sorted().joinToString()}")
    val verdict =
        (body["verdict"] as? JsonPrimitive)?.takeIf { it.isString }?.let { Reviews.Verdict.of(it.content) }
            ?: bad("verdict is one of ${Reviews.Verdict.entries.joinToString { it.wire }}")
    val note =
        when (val given = body["note"] ?: JsonNull) {
            JsonNull -> null
            is JsonPrimitive -> given.takeIf { it.isString }?.content ?: bad("note must be a text")
            else -> bad("note must be a text")
        }
    if (note != null && (note.length > MAX_NOTE || NUL in note)) bad("note may have $MAX_NOTE characters")
    return verdict to note?.ifBlank { null }
}

private fun bad(message: String): Nothing = throw AutomationException(ErrorCode.BAD_REQUEST, message)
