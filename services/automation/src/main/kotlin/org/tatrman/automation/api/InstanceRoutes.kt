// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.api

import io.ktor.http.ContentType
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.tatrman.automation.journal.NUL
import org.tatrman.automation.workflow.Instances
import org.tatrman.automation.workflow.PageCursor
import org.tatrman.automation.workflow.RunRequest
import org.tatrman.automation.workflow.requestUnknown
import java.time.DateTimeException
import java.time.Instant
import java.time.OffsetDateTime
import java.util.UUID

private const val PAGE = 50
private const val LARGEST_PAGE = 200

/** What the query of the list may have. Another name is refused: a filter with a slip in it would list every run. */
private val PARAMETERS =
    setOf("state", "workflow", "origin", "dryRun", "slot", "from", "to", "limit", "cursor")

/** The runs and the steps they are in, for the operators: who has one of [roles], as [gate] asks them. */
fun Route.instanceRoutes(
    instances: Instances,
    roles: Set<String>,
    gate: RoleGate,
) {
    get("/automation/instances") {
        gate.requireOperator(call, roles)
        val filter = call.filter()
        val (after, size) = call.after() to call.pageSize()
        val page = withContext(Dispatchers.IO) { instances.page(filter, after, size) }
        // As text: the JSON plugin would pass the numbers of a key through Double.
        call.respondText(page.toString(), ContentType.Application.Json)
    }
    get("/automation/instances/{runId}") {
        gate.requireOperator(call, roles)
        val run = runOf(call.parameters["runId"].orEmpty())
        val instance = withContext(Dispatchers.IO) { instances.of(run) } ?: requestUnknown()
        call.respondText(instance.toString(), ContentType.Application.Json)
    }
}

private suspend fun RoleGate.requireOperator(
    call: ApplicationCall,
    roles: Set<String>,
) {
    if (holder(call, roles) == null) {
        throw AutomationException(ErrorCode.IDENTITY, "the instances are not available to this caller")
    }
}

private fun ApplicationCall.filter(): Instances.Filter {
    knows(PARAMETERS)
    return Instances.Filter(
        state =
            one("state")?.let { given ->
                Instances.State.of(given)
                    ?: bad("state is one of ${Instances.State.entries.joinToString { it.wire }}")
            },
        workflow = one("workflow"),
        origin = one("origin"),
        dryRun = one("dryRun")?.let { it.toBooleanStrictOrNull() ?: bad("dryRun is true or false") },
        slot = one("slot")?.takeUnless { it == RunRequest.MAIN },
        from = moment("from"),
        to = moment("to"),
    )
}

/** Refuses a query with another name than [names]. */
internal fun ApplicationCall.knows(names: Set<String>) {
    val unknown = request.queryParameters.names() - names
    if (unknown.isNotEmpty()) bad("the query has the unknown ${unknown.sorted().joinToString()}")
}

/** The value of the query's [name], null when it has none. Two of them, and a text no database has, are refused. */
internal fun ApplicationCall.one(name: String): String? {
    val given = request.queryParameters.getAll(name) ?: return null
    return given.singleOrNull()?.takeUnless { it.isBlank() || NUL in it } ?: bad("$name must have one value")
}

/** The place in a list after which the page begins; null for its first page. */
internal fun ApplicationCall.after(): PageCursor? =
    one("cursor")?.let { PageCursor.of(it) ?: bad("cursor is not one that a page gave") }

internal fun ApplicationCall.pageSize(): Int =
    one("limit")?.let { text ->
        text.toIntOrNull()?.takeIf { it in 1..LARGEST_PAGE } ?: bad("limit is a number from 1 to $LARGEST_PAGE")
    } ?: PAGE

/** The id of a run as the service gave it out. */
internal fun runOf(text: String): UUID = idOf(text, "the run id")

internal fun idOf(
    text: String,
    what: String,
): UUID =
    runCatching { UUID.fromString(text) }.getOrNull()?.takeIf { it.toString() == text.lowercase() }
        ?: bad("$what must be a UUID")

private fun ApplicationCall.moment(name: String): Instant? {
    val text = one(name) ?: return null
    val at =
        try {
            OffsetDateTime.parse(text)
        } catch (_: DateTimeException) {
            null
        }
    // The database knows fewer years than the text can name.
    return at?.takeIf { it.year in 1..9999 }?.toInstant()
        ?: bad("$name is a time with its offset, as 2026-01-31T08:00:00Z")
}

private fun bad(message: String): Nothing = throw AutomationException(ErrorCode.BAD_REQUEST, message)
