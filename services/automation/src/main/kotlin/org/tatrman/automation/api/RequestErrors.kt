// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.api

import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.call
import io.ktor.server.request.httpMethod
import io.ktor.server.request.path
import io.ktor.server.response.header
import io.ktor.server.plugins.statuspages.StatusPagesConfig
import io.ktor.server.response.respond

/**
 * The refusals of the request API (`/automation/requests`). A catalogue of its own beside [ErrorCode]: these codes are
 * written with underscores, as the result's own words are. The envelope is the same.
 */
enum class RequestErrorCode(
    val code: String,
    val status: HttpStatusCode,
) {
    CLIENT_UNKNOWN("client_unknown", HttpStatusCode.Forbidden),
    WORKFLOW_UNKNOWN("workflow_unknown", HttpStatusCode.NotFound),
    REQUEST_UNKNOWN("request_unknown", HttpStatusCode.NotFound),
    REQUEST_ID_CONFLICT("request_id_conflict", HttpStatusCode.Conflict),
    DRAINING("draining", HttpStatusCode.ServiceUnavailable),
}

class RequestRefused(
    val code: RequestErrorCode,
    message: String,
) : RuntimeException(message) {
    fun envelope() = ErrorEnvelope(ErrorBody(code.code, message ?: code.code))
}

fun StatusPagesConfig.installRequestErrors() {
    exception<RequestRefused> { call, e -> call.respond(e.code.status, e.envelope()) }
}

/**
 * While this replica is stopping it takes nothing new: every call that is not a read is answered `503 draining`, before its
 * token is looked at. Another replica takes it.
 */
fun Application.refusingWhile(draining: () -> Boolean) =
    intercept(ApplicationCallPipeline.Plugins) {
        if (!draining() || call.request.httpMethod in READS || !call.request.path().startsWith("/automation/")) {
            return@intercept
        }
        val refused = RequestRefused(RequestErrorCode.DRAINING, "this replica is stopping; send the request again")
        call.response.header(HttpHeaders.RetryAfter, "1")
        call.respond(refused.code.status, refused.envelope())
        finish()
    }

private val READS = setOf(HttpMethod.Get, HttpMethod.Head, HttpMethod.Options)
