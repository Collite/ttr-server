// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.api

import org.tatrman.automation.EndOfMemory
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.ContentType
import io.ktor.server.application.ApplicationCall
import io.ktor.server.plugins.BadRequestException
import io.ktor.server.plugins.ContentTransformationException
import io.ktor.server.plugins.statuspages.StatusPagesConfig
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.request.path
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.Json
import org.slf4j.LoggerFactory
import org.tatrman.automation.databaseError

/**
 * The error codes of the run API (AU contracts §1, plus the legacy A-AG-10 three, §6's `connector-face`, §7's
 * 401 and the envelope's own `internal`). [stage] is the plan stage that first raises the code:
 * `ErrorEnvelopeSpec` holds every code of a delivered stage to at least one raising site and every other code
 * to none, so the catalogue and the code cannot drift apart as the phases land.
 */
enum class ErrorCode(
    val code: String,
    val status: HttpStatusCode,
    val stage: String,
) {
    // §1.1 — descriptor · refresh
    BRANCH_NOT_ALLOWED("branch-not-allowed", HttpStatusCode.Forbidden, "S0.2"),
    REFRESH_IN_PROGRESS("refresh-in-progress", HttpStatusCode.Conflict, "S0.2"),
    PREVIEWS_FULL("previews-full", HttpStatusCode.TooManyRequests, "S4.2"),
    CHECKOUT_FAILED("checkout-failed", HttpStatusCode.BadGateway, "S0.2"),
    BUNDLE_INVALID("bundle-invalid", HttpStatusCode.UnprocessableEntity, "S0.2"),
    REFRESH_FORBIDDEN("refresh-forbidden", HttpStatusCode.Forbidden, "S0.2"),
    CHANGE_HEAD_CHANGED("change-head-changed", HttpStatusCode.Conflict, "S4.2"),
    CHANGE_AUTHORITY_UNAVAILABLE("change-authority-unavailable", HttpStatusCode.ServiceUnavailable, "S4.2"),

    // §1.1 — a program's manifest (S3.4, D-209): the program, the `?bundle=` id, a program with no manifest.
    PROGRAM_UNKNOWN("program-unknown", HttpStatusCode.NotFound, "S3.4"),
    BUNDLE_UNKNOWN("bundle-unknown", HttpStatusCode.NotFound, "S3.4"),
    MANIFEST_UNAVAILABLE("manifest-unavailable", HttpStatusCode.NotFound, "S3.4"),

    // §1.2 — runs
    PORT("port", HttpStatusCode.BadRequest, "S1.1"),
    AS_OF("as-of", HttpStatusCode.BadRequest, "S1.1"),
    BUNDLE("bundle", HttpStatusCode.BadRequest, "S4.2"),
    IDENTITY("identity", HttpStatusCode.Forbidden, "S0.3"),
    DISABLED("disabled", HttpStatusCode.Forbidden, "S1.1"),
    RECIPE("recipe", HttpStatusCode.NotFound, "S0.2"),
    DEPLOYMENT("deployment", HttpStatusCode.NotFound, "S0.2"),
    RECIPE_STALE("recipe-stale", HttpStatusCode.Conflict, "S1.1"),
    PROGRAM_STALE("program-stale", HttpStatusCode.Conflict, "S1.1"),
    DEPLOYMENT_STALE("deployment-stale", HttpStatusCode.Conflict, "S1.1"),
    PAUSED("paused", HttpStatusCode.ServiceUnavailable, "S3.3"),
    RUN_ABANDONED("run-abandoned", HttpStatusCode.ServiceUnavailable, "S1.3"),
    PROTOCOL_RENDERER_UNAVAILABLE("protocol-renderer-unavailable", HttpStatusCode.NotImplemented, "S1.3"),
    PROTOCOL_EXPIRED("protocol-expired", HttpStatusCode.Gone, "S4.3"),
    PREVIEW_UNSUPPORTED("preview-unsupported", HttpStatusCode.NotImplemented, "S1.3"),
    RUN_CLOSED("run-closed", HttpStatusCode.Conflict, "S1.3"),
    CLOSE_NOT_READY("close-not-ready", HttpStatusCode.Conflict, "S1.3"),
    STAGING_RELEASED("staging-released", HttpStatusCode.Gone, "S1.3"),
    BATCH_NOT_READY("batch-not-ready", HttpStatusCode.Conflict, "S1.3"),
    RESTRICTED_VIEW("restricted-view", HttpStatusCode.Conflict, "S1.2"),
    CANDIDATES_TRUNCATED("candidates-truncated", HttpStatusCode.Conflict, "S1.2"),
    OUT_OF_SCOPE_READ("out-of-scope-read", HttpStatusCode.UnprocessableEntity, "S1.2"),
    OUT_OF_SCOPE("out-of-scope", HttpStatusCode.UnprocessableEntity, "S1.2"),
    DUPLICATE_KEY("duplicate-key", HttpStatusCode.Conflict, "S1.2"),

    // A-AG-10 (the legacy automation API's codes, kept): the door refused a statement, a budget ran out, a
    // connector is down. `door-refused` keeps the legacy 502.
    DOOR_REFUSED("door-refused", HttpStatusCode.BadGateway, "S1.1"),
    BUDGET("budget", HttpStatusCode.GatewayTimeout, "S1.2"),

    // S2.2 (Amendment 2026-11-11, review-244 B2): a wet close past the run's original deadline; the batch stays
    // `preview` with every outcome already recorded.
    CLOSE_DEADLINE_EXCEEDED("close-deadline-exceeded", HttpStatusCode.GatewayTimeout, "S2.2"),

    // S2.3 (Amendment 2026-11-03): approvals (D-89; 409 per the Amendment 2026-11-12), the D-99 check and `-rev`.
    GOLDEN_REQUIRED("golden-required", HttpStatusCode.Conflict, "S2.3"),
    SUPERSEDED("superseded", HttpStatusCode.Conflict, "S2.3"),
    BATCH_NOT_COMMITTED("batch-not-committed", HttpStatusCode.Conflict, "S2.3"),
    BATCH_REVERTED("batch-reverted", HttpStatusCode.Conflict, "S2.3"),

    // D-186: a deferred apply (held commit, revert) of a run that ran as its caller has no credential to resume with.
    IDENTITY_NOT_RESUMABLE("identity-not-resumable", HttpStatusCode.Conflict, "S2.3"),
    CONNECTOR_UNAVAILABLE("connector-unavailable", HttpStatusCode.ServiceUnavailable, "S3.1"),

    // S3.2 — the engine seam: D-143's windows (count/gap-closed windows need an event stream, v2) and the engine-run
    // block of an open (D-150, D-159); the answer's verification refuses as `identity · unverified-answer`.
    WINDOW_KIND_GATED("window-kind-gated", HttpStatusCode.UnprocessableEntity, "S3.2"),

    // ✅R280-A: a wet watermark open while another of the program's wet watermark runs is unsealed (same range twice).
    WINDOW_OPEN("window-open", HttpStatusCode.Conflict, "S3.2"),
    ENGINE("engine", HttpStatusCode.BadRequest, "S3.2"),
    ENGINE_UNREACHABLE("engine-unreachable", HttpStatusCode.ServiceUnavailable, "S3.2"),
    EXPIRY_HOLD_PENDING("expiry-hold-pending", HttpStatusCode.ServiceUnavailable, "S3.6"),

    // S3.5 (D-230, ⚑AU-S35-1): an answer run whose engine instance has no waiting run, or whose run holds no such key.
    ANSWER_UNMATCHED("answer-unmatched", HttpStatusCode.Conflict, "S3.5"),

    // S3.1 — `POST /automation/query` (D-146): the request, its variables and the Golem lane.
    STATEMENT("statement", HttpStatusCode.BadRequest, "S3.1"),
    QUERY("query", HttpStatusCode.NotFound, "S3.1"),
    CONFIG_INVALID("config-invalid", HttpStatusCode.BadRequest, "S3.1"),
    VARIABLE_NAME("variable-name", HttpStatusCode.BadRequest, "S3.1"),
    ROW_NOT_SINGLE("row-not-single", HttpStatusCode.UnprocessableEntity, "S3.1"),
    VARIABLE_TOO_LARGE("variable-too-large", HttpStatusCode.UnprocessableEntity, "S3.1"),
    GOLEM_NO_TABLE("golem-no-table", HttpStatusCode.UnprocessableEntity, "S3.1"),
    GOLEM_UNAVAILABLE("golem-unavailable", HttpStatusCode.BadGateway, "S3.1"),

    // S3.1 — `GET /automation/templates/{target}` and the typed-action perform (D-168).
    TEMPLATES("templates", HttpStatusCode.NotFound, "S3.1"),
    ACTION("action", HttpStatusCode.NotFound, "S3.1"),
    APPROVAL_REQUIRED("approval-required", HttpStatusCode.Conflict, "S3.1"),

    // §7 — a missing, unsigned or tampered bearer, before any route.
    UNAUTHENTICATED("unauthenticated", HttpStatusCode.Unauthorized, "S0.3"),

    // The envelope's own: a request Ktor could not read (a malformed body, a content type no route takes), and
    // anything unexpected — each still answers in the envelope's shape.
    BAD_REQUEST("bad-request", HttpStatusCode.BadRequest, "S0.1"),
    UNSUPPORTED_MEDIA_TYPE("unsupported-media-type", HttpStatusCode.UnsupportedMediaType, "S0.1"),
    INTERNAL("internal", HttpStatusCode.InternalServerError, "S0.1"),
}

/** `{ error: { code, message, detail? } }` — every failure the API answers (AU contracts §1). */
@Serializable
data class ErrorEnvelope(
    val error: ErrorBody,
)

@Serializable
data class ErrorBody(
    val code: String,
    val message: String,
    val detail: JsonElement? = null,
)

/** A refusal the API answers as [ErrorCode.status] + [ErrorEnvelope]. */
open class AutomationException(
    val code: ErrorCode,
    message: String,
    val detail: JsonElement? = null,
) : RuntimeException(message) {
    fun envelope(): ErrorEnvelope = ErrorEnvelope(ErrorBody(code.code, message ?: code.code, detail))
}

private val log = LoggerFactory.getLogger("org.tatrman.automation.api.Errors")

private val RUN_PATH = Regex("^/automation/(?:dev/)?runs/([0-9A-Fa-f-]{36})(?:/|$)")

/**
 * One StatusPages handler, so every route renders a failure the same way. Ktor's own client errors stay client
 * errors in the envelope — a malformed body is 400, a content type no route reads 415 (Ktor's engine answers that
 * one itself, bare, before any handler sees the exception; the status handler dresses it) — never the catch-all's
 * 500, which a client would retry.
 */
fun StatusPagesConfig.installAutomationErrors() {
    exception<AutomationException> { call, e ->
        // Some are made of what a library threw.
        EndOfMemory.tell(e)
        call.respondAutomationError(e)
    }
    exception<BadRequestException> { call, e ->
        // Ktor makes one of whatever ends the reading of a body.
        EndOfMemory.tell(e)
        val refusal = AutomationException(ErrorCode.BAD_REQUEST, e.message ?: "the request could not be read")
        call.respond(refusal.code.status, refusal.envelope())
    }
    exception<ContentTransformationException> { call, _ -> call.unsupportedMediaType() }
    status(HttpStatusCode.UnsupportedMediaType) { call, _ -> call.unsupportedMediaType() }
    exception<Throwable> { call, e ->
        EndOfMemory.tell(e)
        log.error(
            "unhandled failure on {} {}{}",
            call.request.local.method.value,
            call.request.local.uri,
            e.databaseError(),
            e,
        )
        val internal = AutomationException(ErrorCode.INTERNAL, "the automation service failed; see its log")
        call.respond(internal.code.status, internal.envelope())
    }
}

internal suspend fun ApplicationCall.respondAutomationError(error: AutomationException) {
    if (error.code.status.value >= 500) {
        // A refusal the caller may retry (a spent budget, a paused service, an unreachable peer) leaves one line,
        // so a run's 504 shows in the service's log and not only in the caller's incident. Like the outcome logs,
        // it omits authored names, payloads and the refusal's text: the status, the code, the run and the method.
        // The status handler sees no route parameters: the run is the UUID after `/automation/(dev/)runs/`.
        val run =
            RUN_PATH
                .find(request.path())
                ?.groupValues
                ?.get(1)
                ?.takeIf { id -> runCatching { java.util.UUID.fromString(id) }.isSuccess } ?: "-"
        log.warn(
            "refused {} {} runId={} method={}",
            error.code.status.value,
            error.code.code,
            run,
            request.local.method.value,
        )
    }
    if (error.code == ErrorCode.CONNECTOR_UNAVAILABLE) response.header(HttpHeaders.RetryAfter, "1")
    if (request.path() == OPS_PACKAGE_PATH) {
        // Metadata requests an archive on success; refusals still use the Automation JSON envelope.
        respondText(Json.encodeToString(error.envelope()), ContentType.Application.Json, error.code.status)
    } else {
        respond(error.code.status, error.envelope())
    }
}

private suspend fun ApplicationCall.unsupportedMediaType() {
    val refusal =
        AutomationException(ErrorCode.UNSUPPORTED_MEDIA_TYPE, "the request's content type cannot be read here")
    respond(refusal.code.status, refusal.envelope())
}
