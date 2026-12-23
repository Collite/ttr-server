// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.api

import io.ktor.http.HttpStatusCode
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
