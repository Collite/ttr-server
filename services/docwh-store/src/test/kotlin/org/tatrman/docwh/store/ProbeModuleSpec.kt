// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import io.micrometer.prometheusmetrics.PrometheusConfig
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject

/** The probe bodies name the service, its storage profile and its planes, and nothing else. */
class ProbeModuleSpec :
    FunSpec({
        fun body(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject

        test("GET /ready answers its status and storage profile") {
            testApplication {
                application { probeModule(PrometheusMeterRegistry(PrometheusConfig.DEFAULT), "memory") }
                val response = client.get("/ready")
                response.status shouldBe HttpStatusCode.OK
                body(response.bodyAsText()) shouldBe
                    JsonObject(mapOf("status" to JsonPrimitive("UP"), "profile" to JsonPrimitive("memory")))
            }
        }

        test("GET /status names the service, its storage profile and the four planes") {
            testApplication {
                application { probeModule(PrometheusMeterRegistry(PrometheusConfig.DEFAULT), "postgres") }
                val response = client.get("/status")
                response.status shouldBe HttpStatusCode.OK
                body(response.bodyAsText()) shouldBe
                    JsonObject(
                        mapOf(
                            "service" to JsonPrimitive("docwh-store"),
                            "profile" to JsonPrimitive("postgres"),
                            "planes" to JsonPrimitive("relational + fulltext + vector + graph"),
                        ),
                    )
            }
        }
    })
