// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.api

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldMatch
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.install
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.File

/**
 * The error envelope (AU contracts §1) and the code catalogue's sweep: a code of a delivered stage is raised
 * (an `AutomationException(ErrorCode.X, …)` is built) in at least one place of the main sources; a code of a
 * stage still to come is raised nowhere. Add a stage to [DELIVERED] as it lands.
 */
class ErrorEnvelopeSpec :
    StringSpec({
        "every code is kebab-case, unique, and names a plan stage" {
            ErrorCode.entries.forEach {
                it.code shouldMatch Regex("[a-z]+(-[a-z]+)*")
                it.stage shouldMatch Regex("S[0-4]\\.[1-9]")
            }
            ErrorCode.entries
                .map { it.code }
                .toSet()
                .size shouldBe ErrorCode.entries.size
        }

        "a delivered code has a raising site; a later stage's has none" {
            val raised =
                File("src/main/kotlin")
                    .walkTopDown()
                    .filter { it.isFile && it.extension == "kt" }
                    .flatMap { file ->
                        listOf(RAISE, CHOSEN).flatMap { it.findAll(file.readText()) }.flatMap { found ->
                            found.groupValues.drop(1).map { it to file.name }
                        }
                    }.groupBy({ it.first }, { it.second })
            val wrong =
                ErrorCode.entries.mapNotNull { code ->
                    val sites = raised[code.name].orEmpty()
                    val expected = if (code !in RETIRED && (code.stage in DELIVERED || code in LANDED_CODES)) 1 else 0
                    if (if (expected == 1) sites.isNotEmpty() else sites.isEmpty()) {
                        null
                    } else {
                        "${code.name} (${code.stage}): raised at $sites, expected $expected"
                    }
                }
            wrong.shouldBeEmpty()
            (raised.keys - ErrorCode.entries.map { it.name }.toSet()).shouldBeEmpty()
        }

        "an AutomationException answers its status and the envelope, detail included" {
            testApplication {
                application {
                    install(ContentNegotiation) { json() }
                    install(StatusPages) { installAutomationErrors() }
                    routing {
                        get("/stale") {
                            throw AutomationException(
                                ErrorCode.RECIPE_STALE,
                                "the recipe changed since it was approved",
                                buildJsonObject { put("approved", "fp-a") },
                            )
                        }
                    }
                }
                val response = client.get("/stale")
                response.status shouldBe HttpStatusCode.Conflict
                val error = Json.parseToJsonElement(response.bodyAsText()).jsonObject["error"]!!.jsonObject
                error.keys shouldContainExactly setOf("code", "message", "detail")
                error["code"] shouldBe JsonPrimitive("recipe-stale")
                error["message"] shouldBe JsonPrimitive("the recipe changed since it was approved")
                error["detail"]!!.jsonObject["approved"]!!.jsonPrimitive.content shouldBe "fp-a"
            }
        }

        "a body Ktor cannot read is 400 bad-request; a content type it cannot read is 415 — never 500" {
            testApplication {
                application {
                    install(ContentNegotiation) { json() }
                    install(StatusPages) { installAutomationErrors() }
                    routing { post("/runs") { call.respond(call.receive<Port>()) } }
                }
                val malformed =
                    client.post("/runs") {
                        contentType(ContentType.Application.Json)
                        setBody("""{"key": """)
                    }
                malformed.status shouldBe HttpStatusCode.BadRequest
                Json.parseToJsonElement(malformed.bodyAsText()).jsonObject["error"]!!.jsonObject["code"] shouldBe
                    JsonPrimitive("bad-request")
                val text =
                    client.post("/runs") {
                        contentType(ContentType.Text.Plain)
                        setBody("key=1")
                    }
                text.status shouldBe HttpStatusCode.UnsupportedMediaType
                Json.parseToJsonElement(text.bodyAsText()).jsonObject["error"]!!.jsonObject["code"] shouldBe
                    JsonPrimitive("unsupported-media-type")
            }
        }

        "a 5xx refusal is logged once at WARN with its run id and code; a 4xx refusal is not" {
            val logger =
                org.slf4j.LoggerFactory.getLogger(
                    "org.tatrman.automation.api.Errors",
                ) as ch.qos.logback.classic.Logger
            val captured =
                ch.qos.logback.core.read
                    .ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>()
                    .apply { start() }
            logger.addAppender(captured)
            val run = "0f4f7c8e-3b1a-4c55-9d2e-6a7b8c9d0e1f"
            try {
                testApplication {
                    application {
                        install(ContentNegotiation) { json() }
                        install(StatusPages) { installAutomationErrors() }
                        routing {
                            post("/automation/runs/{id}/perform") {
                                throw AutomationException(ErrorCode.BUDGET, "the run's sync budget is spent")
                            }
                            get("/automation/runs/{id}") {
                                throw AutomationException(ErrorCode.RUN_CLOSED, "the run is closed")
                            }
                            get("/automation/other") {
                                throw AutomationException(ErrorCode.PAUSED, "the service is paused")
                            }
                        }
                    }
                    client.post("/automation/runs/$run/perform").status shouldBe HttpStatusCode.GatewayTimeout
                    client.get("/automation/runs/$run").status shouldBe HttpStatusCode.Conflict
                    client.get("/automation/other").status shouldBe HttpStatusCode.ServiceUnavailable
                }
                val warnings = captured.list.filter { it.level == ch.qos.logback.classic.Level.WARN }
                warnings.map { it.formattedMessage } shouldContainExactly
                    listOf(
                        "refused 504 budget runId=$run method=POST",
                        "refused 503 paused runId=- method=GET",
                    )
            } finally {
                logger.detachAppender(captured)
            }
        }

        "anything unexpected answers 500 `internal` in the same envelope, without the exception's text" {
            testApplication {
                application {
                    install(ContentNegotiation) { json() }
                    install(StatusPages) { installAutomationErrors() }
                    routing { get("/crash") { error("password=hunter2 leaked into a message") } }
                }
                val response = client.get("/crash")
                response.status shouldBe HttpStatusCode.InternalServerError
                val body = response.bodyAsText()
                val error = Json.parseToJsonElement(body).jsonObject["error"]!!.jsonObject
                error["code"] shouldBe JsonPrimitive("internal")
                (body.contains("hunter2")) shouldBe false
            }
        }
    }) {
    @Serializable
    data class Port(
        val key: String,
    )

    companion object {
        val LANDED_CODES =
            setOf(
                ErrorCode.CLOSE_DEADLINE_EXCEEDED,
                ErrorCode.DOOR_REFUSED,
                ErrorCode.PORT,
                ErrorCode.AS_OF,
                ErrorCode.BUNDLE,
                ErrorCode.PREVIEWS_FULL,
                ErrorCode.CHANGE_HEAD_CHANGED,
                ErrorCode.CHANGE_AUTHORITY_UNAVAILABLE,
                ErrorCode.CONNECTOR_UNAVAILABLE,
                ErrorCode.DISABLED,
                ErrorCode.RECIPE_STALE,
                ErrorCode.PROGRAM_STALE,
                ErrorCode.DEPLOYMENT_STALE,
                ErrorCode.PAUSED,
                ErrorCode.RUN_ABANDONED,
                ErrorCode.PROTOCOL_RENDERER_UNAVAILABLE,
                ErrorCode.PROTOCOL_EXPIRED,
                ErrorCode.PREVIEW_UNSUPPORTED,
                ErrorCode.BATCH_NOT_READY,
                ErrorCode.RUN_CLOSED,
                ErrorCode.CLOSE_NOT_READY,
                ErrorCode.STAGING_RELEASED,
                ErrorCode.RESTRICTED_VIEW,
                ErrorCode.CANDIDATES_TRUNCATED,
                ErrorCode.OUT_OF_SCOPE,
                ErrorCode.OUT_OF_SCOPE_READ,
                ErrorCode.DUPLICATE_KEY,
                ErrorCode.BUDGET,
                // CONNECTOR_UNAVAILABLE (the legacy A-AG-10 set) stays unraised; D-142 removed CONNECTOR_FACE (S3.2).
                ErrorCode.CONFIG_INVALID,
                ErrorCode.VARIABLE_NAME,
                ErrorCode.ROW_NOT_SINGLE,
                ErrorCode.VARIABLE_TOO_LARGE,
                ErrorCode.STATEMENT,
                ErrorCode.QUERY,
                ErrorCode.GOLEM_NO_TABLE,
                ErrorCode.GOLEM_UNAVAILABLE,
                ErrorCode.TEMPLATES,
                ErrorCode.ACTION,
                ErrorCode.APPROVAL_REQUIRED,
                ErrorCode.WINDOW_KIND_GATED,
                ErrorCode.WINDOW_OPEN,
                ErrorCode.ENGINE,
                ErrorCode.ENGINE_UNREACHABLE,
            )

        /** Codes that only stored runs still name; the calls that raised them are gone. */
        val RETIRED =
            setOf(
                ErrorCode.SUPERSEDED,
                ErrorCode.IDENTITY_NOT_RESUMABLE,
                ErrorCode.ENGINE,
                ErrorCode.ENGINE_UNREACHABLE,
                ErrorCode.ANSWER_UNMATCHED,
                ErrorCode.ACTION,
                ErrorCode.APPROVAL_REQUIRED,
                ErrorCode.EXPIRY_HOLD_PENDING,
                ErrorCode.BATCH_NOT_COMMITTED,
                ErrorCode.BATCH_REVERTED,
                ErrorCode.BUNDLE,
                ErrorCode.CANDIDATES_TRUNCATED,
                ErrorCode.CLOSE_DEADLINE_EXCEEDED,
                ErrorCode.DUPLICATE_KEY,
                ErrorCode.OUT_OF_SCOPE,
                ErrorCode.PORT,
                ErrorCode.PREVIEW_UNSUPPORTED,
                ErrorCode.PROGRAM_STALE,
                ErrorCode.RESTRICTED_VIEW,
                ErrorCode.RUN_ABANDONED,
                ErrorCode.WINDOW_KIND_GATED,
                ErrorCode.WINDOW_OPEN,
            )
        val DELIVERED = setOf("S0.1", "S0.2", "S0.3", "S2.3", "S3.4", "S3.5", "S3.6")
        private val RAISE = Regex("""AutomationException\(\s*ErrorCode\.([A-Z_]+)""")

        /** The two codes a raising site chooses between. */
        private val CHOSEN = Regex("""if \([^\n]+\) ErrorCode\.([A-Z_]+) else ErrorCode\.([A-Z_]+)""")
    }
}
