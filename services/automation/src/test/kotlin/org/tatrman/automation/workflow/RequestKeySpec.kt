// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.shouldBe
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject

/** What fits a workflow's declared request, and where a callback may go. */
class RequestKeySpec :
    StringSpec({
        fun problems(
            schema: String,
            key: String,
        ) = RequestKey.problems(Json.parseToJsonElement(schema).jsonObject, Json.parseToJsonElement(key).jsonObject)

        fun declared(type: String) =
            """{"type": "object", "additionalProperties": false, "required": ["v"], "properties": {"v": $type}}"""

        "a value fits its declared type and no other" {
            val fits =
                mapOf(
                    """{"type": "integer"}""" to
                        (
                            listOf("1", "-1", "0", "1.0", "1e3", "9223372036854775807") to
                                listOf("1.5", "9223372036854775808", "\"1\"", "true", "null", "{}", "[1]")
                        ),
                    """{"type": "number"}""" to (listOf("1", "1.5", "1e-3") to listOf("\"1.5\"", "false", "null")),
                    """{"type": "boolean"}""" to (listOf("true", "false") to listOf("\"true\"", "0", "null")),
                    """{"type": "string"}""" to (listOf("\"\"", "\"null\"") to listOf("1", "true", "null", "[]")),
                    """{"type": ["string", "null"]}""" to (listOf("\"a\"", "null") to listOf("1")),
                    """{"type": "string", "format": "date"}""" to
                        (
                            listOf("\"2026-02-28\"") to
                                listOf("\"2026-02-30\"", "\"28.2.2026\"", "\"2026-02-28T00:00:00Z\"")
                        ),
                    """{"type": "string", "format": "date-time"}""" to
                        (
                            listOf("\"2026-02-28T10:00:00Z\"", "\"2026-02-28T10:00:00.5+01:00\"") to
                                listOf("\"2026-02-28\"", "\"2026-02-28T10:00:00\"")
                        ),
                )
            for ((type, values) in fits) {
                for (good in values.first) {
                    withClue(
                        "$type $good",
                    ) { problems(declared(type), """{"v": $good}""").shouldBeEmpty() }
                }
                for (bad in values.second) {
                    withClue(
                        "$type $bad",
                    ) { problems(declared(type), """{"v": $bad}""").shouldNotBeEmpty() }
                }
            }
        }

        "a missing and an undeclared name are named" {
            problems(declared("""{"type": "integer"}"""), """{"w": 1}""") shouldBe
                listOf("v is missing", "w is not declared")
        }

        "a schema that says more than is understood fits no key" {
            for (type in listOf(
                """{"type": "integer", "minimum": 1}""",
                """{"type": "array"}""",
                "{}",
                """{"type": []}""",
                "true",
            )) {
                withClue(type) { problems(declared(type), """{"v": 1}""").shouldNotBeEmpty() }
            }
            val more = """{"type": "object", "properties": {}, "minProperties": 1}"""
            problems(more, "{}") shouldBe listOf("the declared request cannot be read here")
        }

        "a callback goes to an allowed address or under it, and to nothing that only looks so" {
            val allowed = "https://a.example/engine-rest"
            for (good in listOf(
                allowed,
                "$allowed/",
                "$allowed/message?x=1",
                "HTTPS://A.example:443/engine-rest/message",
            )) {
                withClue(good) { CallbackAddress.isUnder(good, allowed) shouldBe true }
            }
            for (bad in listOf(
                "http://a.example/engine-rest",
                "https://a.example:444/engine-rest",
                "https://b.example/engine-rest",
                "https://a.example.evil.example/engine-rest",
                "https://a.example/engine-restore",
                "https://a.example/",
                "https://a.example/engine-rest/../admin",
                "https://a.example/engine-rest/%2e%2E/admin",
                "https://a.example/engine-rest/..%2fadmin",
                "https://a.example/engine-rest/%252e%252e/admin",
                "https://a.example/engine-rest/..;/admin",
                "https://a.example/engine-rest\\..\\admin",
                "https://a.example/engine-rest//b.example",
                "https://a.example@b.example/engine-rest",
                "https://user@a.example/engine-rest",
                "https://a.example/engine-rest#x",
                "//a.example/engine-rest",
                "/engine-rest",
                "file:///engine-rest",
                " ",
            )) {
                withClue(bad) { CallbackAddress.isUnder(bad, allowed) shouldBe false }
            }
            CallbackAddress.isUnder("https://a.example/any", "https://a.example") shouldBe true
            CallbackAddress.isUnder("https://a.example/any", "https://a.example/") shouldBe true
        }
    })
