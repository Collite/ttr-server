// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.pipeline.http

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.tatrman.common.v1.ResponseMessage
import org.tatrman.common.v1.Severity
import org.tatrman.docwh.compat.LegacyWarningJson
import org.tatrman.docwh.pipeline.v1.Asset
import org.tatrman.docwh.pipeline.v1.ListAssetsResponse
import org.tatrman.docwh.pipeline.v1.Plan

class WarningProjectionSpec :
    StringSpec({
        "Pipeline projects positioned warnings in order and leaves defaults and binary bytes intact" {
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
            val defaultWarning = ResponseMessage.newBuilder().setLine(2).build()
            val plan =
                Plan
                    .newBuilder()
                    .addMessages(warning)
                    .addMessages(defaultWarning)
                    .addMessages(warning)
                    .build()
            val binary = plan.toByteString()
            val objectJson = Json.parseToJsonElement(ProtoJson.print(LegacyWarningJson.project(plan))).jsonObject
            val messages = objectJson.getValue("messages").jsonArray
            messages.size shouldBe 3
            messages.first().jsonObject.keys shouldBe setOf("code", "severity", "humanMessage", "sourceFile")
            messages[1].jsonObject.isEmpty() shouldBe true
            messages[2] shouldBe messages[0]
            Json
                .parseToJsonElement(ProtoJson.print(LegacyWarningJson.project(Plan.getDefaultInstance())))
                .jsonObject
                .containsKey("messages") shouldBe false
            val nested = ListAssetsResponse.newBuilder().addAssets(Asset.newBuilder().addMessages(warning)).build()
            val nestedJson = Json.parseToJsonElement(ProtoJson.print(LegacyWarningJson.project(nested))).jsonObject
            val nestedMessages =
                nestedJson
                    .getValue("assets")
                    .jsonArray
                    .single()
                    .jsonObject
                    .getValue("messages")
            nestedMessages.jsonArray.single() shouldBe messages.first()
            plan.toByteString() shouldBe binary
            plan.getMessages(0).line shouldBe 5
            plan.getMessages(0).column shouldBe 9
        }
    })
