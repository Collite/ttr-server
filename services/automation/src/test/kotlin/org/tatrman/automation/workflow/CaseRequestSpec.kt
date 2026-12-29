// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject

class CaseRequestSpec :
    StringSpec({
        fun json(text: String) = Json.parseToJsonElement(text).jsonObject

        "the request of a case is what was asked: not by whom, and not where the answer goes" {
            RunCases.asked(
                json(
                    """{"client": "chat", "requestId": "one", "workflow": "try_block", "key": {"block": 7.10},
                        "deployment": "try_block", "user": "maya", "origin": "a spec",
                        "callback": {"address": "https://shop.example/done?token=s3cret", "correlation": "c-1"}}""",
                ),
            ) shouldBe
                json(
                    """{"requestId": "one", "workflow": "try_block", "key": {"block": 7.10}, "deployment": "try_block",
                        "origin": "a spec", "dryRun": true}""",
                )
        }
    })
