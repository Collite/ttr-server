// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.api

import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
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
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.tatrman.automation.approvals.ApprovalRows
import org.tatrman.automation.approvals.PieceApprovals
import org.tatrman.automation.bundle.Approver
import org.tatrman.automation.bundle.previewPerson
import org.tatrman.automation.identity.Caller
import org.tatrman.automation.journal.NUL
import org.tatrman.automation.workflow.RunRequest

private const val APPROVALS_PATH = "/automation/approvals"
private const val MAX_NOTE = 2000

/** What the query of the list may have. A filter with a slip in its name would list everything. */
private val FILTERS = setOf("slot", "object", "kind", "fingerprint", "limit", "cursor")

/**
 * The approvals. One of [approveRoles], as [gate] asks them, approves and withdraws, and without any nobody does. They are
 * read by whoever [readers] lets see every slot; the person of a preview reads those of that preview.
 */
fun Route.approvalRoutes(
    approvals: PieceApprovals,
    rows: ApprovalRows,
    readers: PieceReaders,
    approveRoles: Set<String>,
    gate: RoleGate,
) {
    post(APPROVALS_PATH) {
        val approver = gate.requireApprover(call, approveRoles)
        val asked = asked(call.receiveText())
        val given = withContext(Dispatchers.IO) { approvals.approve(asked, approver.principal) }
        call.respondJson(given.record, if (given.created) HttpStatusCode.Created else HttpStatusCode.OK)
    }
    post("$APPROVALS_PATH/{id}/withdraw") {
        val approver = gate.requireApprover(call, approveRoles)
        val id = idOf(call.parameters["id"].orEmpty(), "the id of an approval")
        val note = body(call.receiveText(), setOf("note")).note() ?: bad("note says why the approval is withdrawn")
        val record =
            withContext(Dispatchers.IO) { rows.withdraw(id, approver.principal, note) }
                ?: throw RequestRefused(RequestErrorCode.APPROVAL_UNKNOWN, "there is no such approval")
        call.respondJson(record)
    }
    get(APPROVALS_PATH) {
        val asker = gate.asker(call)
        call.knows(FILTERS)
        val slot = call.one("slot")
        // Whoever sees every slot may ask for one that is gone; its approvals are still there.
        val all = readers.seesAll(asker)
        if (!all) readers.at(asker, slot ?: RunRequest.MAIN)
        val filter =
            ApprovalRows.Filter(
                slot,
                // The branch can have been somebody else's before.
                asker.takeUnless { all }?.previewPerson(),
                call.one("object"),
                call.one("kind"),
                call.one("fingerprint"),
            )
        val (after, size) = call.after() to call.pageSize()
        call.respondJson(withContext(Dispatchers.IO) { rows.page(filter, after, size) })
    }
    get("$APPROVALS_PATH/needed") {
        val asker = gate.asker(call)
        call.knows(setOf("slot"))
        val slot = call.one("slot") ?: RunRequest.MAIN
        val bundle = readers.at(asker, slot)
        call.respondJson(withContext(Dispatchers.IO) { approvals.needed(bundle, slot) })
    }
}

private suspend fun RoleGate.requireApprover(
    call: ApplicationCall,
    roles: Set<String>,
): Caller =
    holder(call, roles)
        ?: throw AutomationException(ErrorCode.IDENTITY, "an approval is not available to this caller")

/** As text: the JSON plugin would pass the scores of an LLM call through Double. */
private suspend fun ApplicationCall.respondJson(
    answer: JsonObject,
    status: HttpStatusCode = HttpStatusCode.OK,
) = respondText(answer.toString(), ContentType.Application.Json, status)

private fun asked(text: String): PieceApprovals.Asked {
    val body = body(text, setOf("slot", "objectKind", "object", "kind", "fingerprint", "note"))

    fun named(name: String): String =
        body[name].text()?.takeIf { it.isNotBlank() && NUL !in it } ?: bad("$name must be a text")
    val (objectKind, kind) = named("objectKind") to named("kind")
    val kinds = Approver.KINDS[objectKind] ?: bad("objectKind is one of ${Approver.KINDS.keys.sorted().joinToString()}")
    if (kind !in kinds) bad("kind is ${kinds.sorted().joinToString(" or ")} for the objectKind $objectKind")
    return PieceApprovals.Asked(named("slot"), objectKind, named("object"), kind, named("fingerprint"), body.note())
}

/** A name that is not known is refused: the caller believes that it says something. */
private fun body(
    text: String,
    names: Set<String>,
): JsonObject {
    val body =
        try {
            Json.parseToJsonElement(text) as? JsonObject
        } catch (_: SerializationException) {
            null
        } ?: bad("the body must be a JSON object")
    val unknown = body.keys - names
    if (unknown.isNotEmpty()) bad("the body has the unknown ${unknown.sorted().joinToString()}")
    return body
}

private fun JsonObject.note(): String? {
    val given = get("note")?.takeUnless { it is JsonNull } ?: return null
    val note = given.text() ?: bad("note must be a text")
    if (note.length > MAX_NOTE || NUL in note) bad("note may have $MAX_NOTE characters")
    return note.trim().ifEmpty { null }
}

private fun JsonElement?.text(): String? = (this as? JsonPrimitive)?.takeIf { it.isString }?.content

private fun bad(message: String): Nothing = throw AutomationException(ErrorCode.BAD_REQUEST, message)
