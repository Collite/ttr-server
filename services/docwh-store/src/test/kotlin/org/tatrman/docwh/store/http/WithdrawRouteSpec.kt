// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.http

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.install
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.tatrman.docwh.store.TestCorpus
import org.tatrman.docwh.store.bench.GraphArm
import org.tatrman.docwh.store.model.MetadataSingle

/** `POST /load/withdraw`: the service identity only, a blank document refused, the answer's counts. */
class WithdrawRouteSpec :
    FunSpec({
        val token = "svc-token-for-tests"

        fun withCorpus(block: suspend io.ktor.server.testing.ApplicationTestBuilder.(TestCorpus, Long) -> Unit) {
            val c = TestCorpus()
            val mart = c.notebook("mart")
            val source =
                c
                    .seedV1(
                        mart,
                        listOf("one", "two"),
                        metadata = mapOf("documentId" to MetadataSingle("doc-1")),
                    ).source
            testApplication {
                application {
                    install(ContentNegotiation) { json() }
                    routing {
                        dxLoadRoutes(c.annotationLoad, c.ingestion, CallerIdentity(token), c.withdraw, GraphArm.AGE)
                    }
                }
                block(c, source.id)
            }
        }

        suspend fun io.ktor.server.testing.ApplicationTestBuilder.withdraw(
            body: String,
            bearer: String?,
        ) = client.post("/load/withdraw") {
            contentType(ContentType.Application.Json)
            bearer?.let { header(HttpHeaders.Authorization, "Bearer $it") }
            setBody(body)
        }

        test("no bearer, or a bearer that is not the service token, is a 401 and removes nothing") {
            withCorpus { c, sourceId ->
                listOf(null, "an-obo-bearer").forEach { bearer ->
                    val r = withdraw("""{"documentId":"doc-1"}""", bearer)
                    r.status shouldBe HttpStatusCode.Unauthorized
                    r.bodyAsText() shouldContain "service_identity_required"
                }
                (c.relational.getSource(sourceId) != null) shouldBe true
            }
        }

        test("a blank documentId is a 400") {
            withCorpus { _, _ ->
                val r = withdraw("""{"documentId":"  "}""", token)
                r.status shouldBe HttpStatusCode.BadRequest
                r.bodyAsText() shouldContain "document_id_required"
            }
        }

        test("the service token withdraws, and the answer names the arm and the stale standby") {
            withCorpus { c, sourceId ->
                val r = withdraw("""{"documentId":"doc-1"}""", token)
                r.status shouldBe HttpStatusCode.OK
                val body = Json.parseToJsonElement(r.bodyAsText()).jsonObject
                body.getValue("sourceIds").jsonArray.map { it.jsonPrimitive.long } shouldBe listOf(sourceId)
                body.getValue("units").jsonPrimitive.long shouldBe 3 // the DOCUMENT root and two sections
                body.getValue("graphArm").jsonPrimitive.content shouldBe "age"
                body.getValue("standbyGraphStale").jsonPrimitive.content shouldBe "true"
                c.relational.getSource(sourceId) shouldBe null
            }
        }
    })
