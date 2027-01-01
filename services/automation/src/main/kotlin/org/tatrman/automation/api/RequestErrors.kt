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
import kotlinx.serialization.json.JsonObject

/**
 * The refusals of the request API (`/automation/requests`). A catalogue of its own beside [ErrorCode]: these codes are
 * written with underscores, as the result's own words are. The envelope is the same.
 */
enum class RequestErrorCode(
    val code: String,
    val status: HttpStatusCode,
) {
    CLIENT_UNKNOWN("client_unknown", HttpStatusCode.Forbidden),
    IMPERSONATION_NOT_ALLOWED("impersonation_not_allowed", HttpStatusCode.Forbidden),
    USER_NOT_ALLOWED("user_not_allowed", HttpStatusCode.Forbidden),
    WORKFLOW_UNKNOWN("workflow_unknown", HttpStatusCode.NotFound),
    RULE_SET_UNKNOWN("rule_set_unknown", HttpStatusCode.NotFound),
    TABLE_NOT_AVAILABLE("table_not_available", HttpStatusCode.Conflict),
    BUNDLE_UNKNOWN("bundle_unknown", HttpStatusCode.NotFound),
    SLOT_UNKNOWN("slot_unknown", HttpStatusCode.NotFound),
    TRIAL_INVALID("trial_invalid", HttpStatusCode.UnprocessableEntity),
    PREVIEW_MOVED("preview_moved", HttpStatusCode.Conflict),
    WORKFLOW_NOT_SUPPORTED("workflow_not_supported", HttpStatusCode.NotImplemented),
    USER_REQUIRED("user_required", HttpStatusCode.UnprocessableEntity),
    USER_NOT_ACCEPTED("user_not_accepted", HttpStatusCode.UnprocessableEntity),
    NO_GRANT("no_grant", HttpStatusCode.Forbidden),
    NOT_APPROVED("not_approved", HttpStatusCode.Conflict),
    REQUEST_TOO_LARGE("request_too_large", HttpStatusCode.PayloadTooLarge),
    KEY_INVALID("key_invalid", HttpStatusCode.UnprocessableEntity),
    CALLBACK_ADDRESS_NOT_ALLOWED("callback_address_not_allowed", HttpStatusCode.UnprocessableEntity),
    REQUEST_UNKNOWN("request_unknown", HttpStatusCode.NotFound),
    CHECK_UNKNOWN("check_unknown", HttpStatusCode.NotFound),
    PIECE_UNKNOWN("piece_unknown", HttpStatusCode.NotFound),
    CHECK_RUNNING("check_running", HttpStatusCode.Conflict),
    GOLDEN_REQUIRED("golden_required", HttpStatusCode.Conflict),
    CHECK_MISSING("check_missing", HttpStatusCode.Conflict),
    CHECK_FAILED("check_failed", HttpStatusCode.Conflict),
    APPROVAL_UNKNOWN("approval_unknown", HttpStatusCode.NotFound),
    OPERATION_UNKNOWN("operation_unknown", HttpStatusCode.NotFound),
    ARGS_INVALID("args_invalid", HttpStatusCode.UnprocessableEntity),
    STEP_UNKNOWN("step_unknown", HttpStatusCode.NotFound),
    CANDIDATE_UNKNOWN("candidate_unknown", HttpStatusCode.NotFound),
    INPUTS_NOT_KEPT("inputs_not_kept", HttpStatusCode.Conflict),
    CASE_NOT_AVAILABLE("case_not_available", HttpStatusCode.Conflict),
    REQUEST_ID_CONFLICT("request_id_conflict", HttpStatusCode.Conflict),
    REVIEW_DONE("review_done", HttpStatusCode.Conflict),
    WHY_BUSY("why_busy", HttpStatusCode.ServiceUnavailable),
    BUNDLE_NOT_LOADED("bundle_not_loaded", HttpStatusCode.ServiceUnavailable),
    DRAINING("draining", HttpStatusCode.ServiceUnavailable),
}

class RequestRefused(
    val code: RequestErrorCode,
    message: String,
    val detail: JsonObject? = null,
) : RuntimeException(message) {
    fun envelope() = ErrorEnvelope(ErrorBody(code.code, message ?: code.code, detail))
}

fun StatusPagesConfig.installRequestErrors() {
    exception<RequestRefused> { call, e ->
        if (e.code.status == HttpStatusCode.ServiceUnavailable) call.response.header(HttpHeaders.RetryAfter, "1")
        call.respond(e.code.status, e.envelope())
    }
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
