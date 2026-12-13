// SPDX-License-Identifier: Apache-2.0
package org.tatrman.testkit.openapi

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.ktor.server.response.respondText
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import java.nio.file.Files

class OpenApiDriftSpec :
    StringSpec({
        fun file(json: String) = Files.createTempFile("openapi", ".json").toFile().apply { writeText(json) }

        "the routes come from the running application, nested routes and path parameters included" {
            var served = emptySet<HttpRoute>()
            testApplication {
                application {
                    routing {
                        get("/health") { call.respondText("UP") }
                        route("/admin") {
                            post("/keys") { call.respondText("") }
                            delete("/keys/{id}") { call.respondText("") }
                        }
                    }
                    served = OpenApiDrift.served(this)
                }
                startApplication()
            }
            served shouldBe
                setOf(
                    HttpRoute("GET", "/health"),
                    HttpRoute("POST", "/admin/keys"),
                    HttpRoute("DELETE", "/admin/keys/{id}"),
                )
        }

        "the document's operations, with their x-requires" {
            val doc =
                file(
                    """
                    {"paths": {
                      "/health": {"get": {}, "parameters": []},
                      "/admin/keys": {"post": {"x-requires": ["postgres", "admin"]}}
                    }}
                    """.trimIndent(),
                )
            OpenApiDrift.documented(doc) shouldBe
                mapOf(
                    HttpRoute("GET", "/health") to emptySet(),
                    HttpRoute("POST", "/admin/keys") to setOf("postgres", "admin"),
                )
        }

        "agreement is no drift, with and without the conditions" {
            val documented = mapOf(HttpRoute("GET", "/a") to emptySet(), HttpRoute("POST", "/b") to setOf("db"))
            OpenApiDrift.drift(setOf(HttpRoute("GET", "/a")), documented).shouldBeEmpty()
            OpenApiDrift
                .drift(setOf(HttpRoute("GET", "/a"), HttpRoute("POST", "/b")), documented, present = setOf("db"))
                .shouldBeEmpty()
        }

        "each disagreement is one line that says what to do" {
            val documented =
                mapOf(
                    HttpRoute("GET", "/gone") to emptySet(),
                    HttpRoute("POST", "/b") to setOf("db"),
                    HttpRoute("GET", "/c") to setOf("db"),
                )
            val served = setOf(HttpRoute("GET", "/new"), HttpRoute("GET", "/c"))
            OpenApiDrift.drift(served, documented, file = "openapi.json") shouldContainExactly
                listOf(
                    "GET /new is served but missing from openapi.json: add it",
                    "GET /c is marked x-requires [db] in openapi.json but is served without [db]: remove the mark",
                    "GET /gone is in openapi.json but the service does not serve it: remove it",
                )
            OpenApiDrift.drift(emptySet(), mapOf(HttpRoute("POST", "/b") to setOf("db")), setOf("db")) shouldBe
                listOf(
                    "POST /b is in openapi.json with x-requires [db], and this boot has them, " +
                        "but the service does not serve it: remove it",
                )
        }
    })
