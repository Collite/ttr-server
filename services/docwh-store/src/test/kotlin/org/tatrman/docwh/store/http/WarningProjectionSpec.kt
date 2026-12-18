// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.http

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.tatrman.common.v1.ResponseMessage
import org.tatrman.common.v1.Severity
import org.tatrman.docwh.store.v1.GetRunStatesResponse
import org.tatrman.docwh.store.v1.RunStateEntry

class WarningProjectionSpec :
    FunSpec({
        test("Store projects positioned warnings at the run-state JSON boundary and preserves the protobuf") {
            val state =
                RunStateEntry
                    .newBuilder()
                    .setRunId("fixture/1")
                    .setState("ACTIVE")
                    .build()
            val warning =
                ResponseMessage
                    .newBuilder()
                    .setCode("fixture/position")
                    .setSeverity(Severity.WARNING)
                    .setHumanMessage("synthetic warning")
                    .setSourceFile("fixture.yaml")
                    .setLine(5)
                    .setColumn(9)
                    .build()
            val defaultWarning = ResponseMessage.newBuilder().setColumn(2).build()
            val body =
                GetRunStatesResponse
                    .newBuilder()
                    .addRuns(state)
                    .addMessages(warning)
                    .addMessages(defaultWarning)
                    .addMessages(warning)
                    .build()
            val binary = body.toByteString()
            testApplication {
                application {
                    routing { get("/synthetic") { call.respondRunStates(body) } }
                }
                val result = client.get("/synthetic")
                result.status shouldBe HttpStatusCode.OK
                val json = Json.parseToJsonElement(result.bodyAsText()).jsonObject
                json
                    .getValue("runs")
                    .jsonArray
                    .single()
                    .jsonObject.keys shouldBe setOf("runId", "state")
                val messages = json.getValue("messages").jsonArray
                messages.size shouldBe 3
                messages.first().jsonObject.keys shouldBe setOf("code", "severity", "humanMessage", "sourceFile")
                messages[1].jsonObject.isEmpty() shouldBe true
                messages[2] shouldBe messages[0]
            }
            body.toByteString() shouldBe binary
        }
    })
