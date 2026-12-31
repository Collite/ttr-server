// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.api

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.install
import io.ktor.server.auth.Authentication
import io.ktor.server.auth.authenticate
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.request.ApplicationReceivePipeline
import io.ktor.server.request.receive
import io.ktor.server.request.receiveText
import io.ktor.server.response.respondText
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import io.ktor.utils.io.ByteChannel
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.writeFully
import kotlinx.serialization.json.JsonObject
import org.tatrman.automation.endsTheProcess
import org.tatrman.automation.identity.AUTOMATION_AUTH
import org.tatrman.automation.identity.AutomationBearerProvider
import org.tatrman.automation.identity.CallerVerifier
import org.tatrman.automation.identity.TestRealm
import org.tatrman.mcp.identity.HttpJwksKeySource
import org.tatrman.mcp.identity.JwksBearerVerifier
import java.io.IOException

private const val MOST = 100

/** How large a body may be, when it is looked at, and what a refusal leaves behind. */
class BodyLimitSpec :
    StringSpec({
        val realm = TestRealm()
        afterSpec { realm.close() }
        val token = realm.service()
        val handled = mutableListOf<Int>()
        val recorded = mutableListOf<Pair<String, String>>()
        beforeEach {
            handled.clear()
            recorded.clear()
        }

        fun api(
            paused: Boolean = false,
            draining: Boolean = false,
            cutBy: Throwable? = null,
            block: suspend ApplicationTestBuilder.() -> Unit,
        ) = testApplication {
            application {
                if (cutBy != null) {
                    // In the place of the body that was sent: the first bytes of one, and then the error.
                    receivePipeline.intercept(ApplicationReceivePipeline.Before) {
                        val body = ByteChannel()
                        body.writeFully("""{"a": """.encodeToByteArray())
                        body.flush()
                        body.cancel(cutBy)
                        proceedWith(body)
                    }
                }
                install(ContentNegotiation) { json() }
                install(Authentication) {
                    AutomationBearerProvider.register(
                        this,
                        CallerVerifier(JwksBearerVerifier(HttpJwksKeySource(realm.jwksUrl), issuer = TestRealm.ISSUER)),
                    )
                }
                install(StatusPages) {
                    installAutomationErrors()
                    installRequestErrors()
                }
                refusingWhile { draining }
                routing {
                    authenticate(AUTOMATION_AUTH) {
                        bodiesUpTo(MOST) { _, path, code -> recorded += path to code }
                        post("/automation/text") {
                            handled += call.receiveText().length
                            call.respondText("taken")
                        }.refusedWhilePaused { paused }
                        post("/automation/object") {
                            handled += call.receive<JsonObject>().size
                            call.respondText("taken")
                        }
                        post("/automation/own") {
                            handled += call.receiveText().length
                            call.respondText("taken")
                        }.countsItsBody()
                    }
                }
            }
            block()
        }

        /** A JSON object of [bytes] bytes, or nothing. It says that it has [named], or, with null, nothing of its length. */
        class Body(
            private val bytes: Int,
            named: Int?,
        ) : OutgoingContent.WriteChannelContent() {
            override val contentLength = named?.toLong()
            override val contentType = ContentType.Application.Json

            override suspend fun writeTo(channel: ByteWriteChannel) {
                if (bytes > 0) channel.writeFully("""{"a": "${"x".repeat(bytes - 9)}"}""".encodeToByteArray())
            }
        }

        suspend fun ApplicationTestBuilder.send(
            path: String,
            body: Body,
            bearer: String? = token,
        ): HttpResponse =
            client.post(path) {
                bearer?.let { bearerAuth(it) }
                setBody(body)
            }

        suspend fun HttpResponse.isRefused() {
            status shouldBe HttpStatusCode.PayloadTooLarge
            bodyAsText() shouldBe
                """{"error":{"code":"request_too_large","message":"the body of the request is larger than 100 bytes",""" +
                """"detail":{"maxRequestBytes":100}}}"""
        }

        "a body of exactly the limit is taken whole, with its length named and without" {
            api {
                for (named in listOf(MOST, null)) {
                    send("/automation/text", Body(MOST, named)).bodyAsText() shouldBe "taken"
                    send("/automation/object", Body(MOST, named)).bodyAsText() shouldBe "taken"
                }
            }
            handled shouldContainExactly listOf(MOST, 1, MOST, 1)
            recorded.shouldBeEmpty()
        }

        "one byte more is refused and recorded, with its length named and without" {
            api {
                for (named in listOf(MOST + 1, null)) {
                    for (path in listOf("/automation/text", "/automation/object")) {
                        withClue("$path, length $named") { send(path, Body(MOST + 1, named)).isRefused() }
                    }
                }
                // By its name alone: there is nothing to count.
                withClue("named and not sent") { send("/automation/text", Body(0, MOST + 1)).isRefused() }
            }
            handled.shouldBeEmpty()
            val each = listOf("/automation/text", "/automation/object").map { it to "request_too_large" }
            recorded shouldContainExactly each + each + each.first()
        }

        "a body whose reading ends with an error is not taken for a whole one, and one of the memory ends the process" {
            for ((error, ends) in listOf(OutOfMemoryError("Java heap space") to true, IOException("away") to false)) {
                val answers = mutableListOf<HttpStatusCode>()
                withClue("$error") {
                    endsTheProcess {
                        api(cutBy = error) {
                            answers += send("/automation/text", Body(MOST, null)).status
                            answers += send("/automation/object", Body(MOST, null)).status
                        }
                    } shouldBe ends
                    answers shouldContainExactly List(2) { HttpStatusCode.InternalServerError }
                }
            }
            handled.shouldBeEmpty()
            recorded.shouldBeEmpty()
        }

        "without a valid token it is 401, and nothing is recorded" {
            api {
                for (named in listOf(MOST + 1, null)) {
                    for (bearer in listOf(null, "not a token")) {
                        send("/automation/text", Body(MOST + 1, named), bearer).status shouldBe
                            HttpStatusCode.Unauthorized
                    }
                }
            }
            recorded.shouldBeEmpty()
        }

        "a paused service and a stopping replica say so, and not how large the body is" {
            api(paused = true) {
                send("/automation/text", Body(MOST + 1, MOST + 1)).bodyAsText() shouldContain "\"paused\""
            }
            api(draining = true) {
                send("/automation/text", Body(MOST + 1, MOST + 1)).bodyAsText() shouldContain "\"draining\""
            }
            recorded.shouldBeEmpty()
        }

        "a route that counts its body itself gets the whole one" {
            api {
                for (named in listOf(MOST + 1, null)) {
                    send("/automation/own", Body(MOST + 1, named)).bodyAsText() shouldBe "taken"
                }
            }
            handled shouldContainExactly listOf(MOST + 1, MOST + 1)
        }
    })
