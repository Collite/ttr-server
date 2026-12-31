// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.ints.shouldBeLessThan
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlin.time.Duration.Companion.seconds

/** What fits a workflow's declared request, and where a callback may go. */
class RequestKeySpec :
    StringSpec({
        fun problems(
            schema: String,
            key: String,
        ) = RequestKey.problems(Json.parseToJsonElement(schema).jsonObject, Json.parseToJsonElement(key).jsonObject)

        fun declared(type: String) =
            """{"type": "object", "additionalProperties": false, "required": ["v"], "properties": {"v": $type}}"""

        "the key of a recipe with a decimal column has up to 28 digits before the point and 10 after it" {
            val request = SingleRecipe.request(mapOf("v" to "decimal"))

            fun fits(value: String) =
                RequestKey.problems(request, Json.parseToJsonElement("""{"v": $value}""").jsonObject).isEmpty()
            val before = "9".repeat(28)
            for ((value, good) in listOf(
                "$before.0123456789" to true,
                "-$before.0123456789" to true,
                "0.01234567890" to true,
                "0.01234567891" to false,
                "9$before" to false,
                "\"1\"" to false,
            )) {
                withClue(value) { fits(value) shouldBe good }
            }
        }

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

        fun decimal(
            precision: Any,
            scale: Any,
            type: String = "\"number\"",
        ) = """{"type": $type, "precision": $precision, "scale": $scale}"""

        "a decimal fits by its value, not by how it is written" {
            val fits =
                mapOf(
                    decimal(4, 2) to
                        (
                            listOf("12.5", "12.50", "12.500", "0", "0.00", "0e5", "99.99", "-99.99", "1e1", "1.25e1") to
                                listOf("1.234", "100", "1e2", "-100", "1e-3", "123.456")
                        ),
                    // No digit before the point: zero has none either.
                    decimal(2, 2) to (listOf("0", "0.00", "0.05", "-0.99") to listOf("1", "0.001")),
                    decimal(1, 0) to (listOf("9", "9.0", "-9") to listOf("10", "0.5")),
                    decimal(19, 2) to
                        (listOf("12345678901234567.89") to listOf("123456789012345678", "1.005")),
                    decimal(38, 0) to (listOf("9".repeat(38)) to listOf("9".repeat(39), "1e38")),
                    decimal(38, 38) to (listOf("0." + "9".repeat(38)) to listOf("1", "1e-39")),
                )
            for ((type, values) in fits) {
                for (good in values.first) {
                    withClue("$type $good") { problems(declared(type), """{"v": $good}""").shouldBeEmpty() }
                }
                for (bad in values.second) {
                    withClue("$type $bad") { problems(declared(type), """{"v": $bad}""").shouldNotBeEmpty() }
                }
            }
        }

        "a decimal that does not fit is told which side is too long" {
            val v = declared(decimal(4, 2))
            problems(v, """{"v": 1.234}""") shouldBe listOf("v must have at most 2 digits after the point")
            problems(v, """{"v": 100}""") shouldBe listOf("v must have at most 2 digits before the point")
            problems(v, """{"v": 123.456}""") shouldBe
                listOf("v must have at most 2 digits before the point and at most 2 after it")
        }

        "a number with a huge exponent is refused, and never written out" {
            for (number in listOf("1e1000000000", "1E+2147483647", "100E+2147483647", "1e-1000000000")) {
                withClue(number) {
                    withTimeout(5.seconds) {
                        problems(declared(decimal(19, 2)), """{"v": $number}""").single().length shouldBeLessThan 200
                    }
                }
            }
        }

        "a decimal may be null only where the declaration says so, and is never a text" {
            val open = declared(decimal(4, 2, """["number", "null"]"""))
            problems(open, """{"v": null}""").shouldBeEmpty()
            problems(open, """{"v": 1.234}""").shouldNotBeEmpty()
            problems(declared(decimal(4, 2)), """{"v": null}""").shouldNotBeEmpty()
            problems(declared(decimal(4, 2)), """{"v": "1.5"}""").shouldNotBeEmpty()
        }

        "precision and scale that say no decimal make the declaration unreadable" {
            val unreadable =
                listOf(
                    """{"type": "number", "precision": 4}""",
                    """{"type": "number", "scale": 2}""",
                    decimal(2, 4),
                    decimal(39, 2),
                    decimal(0, 0),
                    decimal(4, -1),
                    decimal("2.5", 1),
                    decimal("\"4\"", 2),
                    decimal("null", "null"),
                    decimal(4, 2, "\"string\""),
                    decimal(4, 2, "\"integer\""),
                    decimal(4, 2, "\"boolean\""),
                )
            for (type in unreadable) {
                withClue(type) {
                    problems(declared(type), """{"v": 1}""") shouldBe
                        listOf("v is declared in a way that cannot be read here")
                }
            }
        }

        "a key that is not known here is passed over, and the value is judged by the rest" {
            val type = """{"type": "integer", "minimum": 5}"""
            problems(declared(type), """{"v": 1}""").shouldBeEmpty()
            problems(declared(type), """{"v": 1.5}""").shouldNotBeEmpty()
            val more = """{"type": "number", "precision": 4, "scale": 2, "unit": "kg"}"""
            problems(declared(more), """{"v": 1.234}""").shouldNotBeEmpty()
        }

        "a type or a format that is not known here stays unreadable" {
            for (type in listOf("""{"type": "decimal"}""", """{"type": "string", "format": "time"}""")) {
                withClue(type) {
                    problems(declared(type), """{"v": "1"}""") shouldBe
                        listOf("v is declared in a way that cannot be read here")
                }
            }
        }

        "a missing and an undeclared name are named" {
            problems(declared("""{"type": "integer"}"""), """{"w": 1}""") shouldBe
                listOf("v is missing", "w is not declared")
        }

        "a result is read as a request is, and how many digits it has is not judged" {
            val result = Json.parseToJsonElement(declared(decimal(4, 2))).jsonObject

            fun returned(value: String) =
                RequestKey.resultProblems(result, Json.parseToJsonElement("""{"v": $value}""").jsonObject)
            for (number in listOf("1.5", "1.234", "100")) withClue(number) { returned(number).shouldBeEmpty() }
            returned("\"1\"") shouldBe listOf("v must be number")
            RequestKey.resultProblems(result, JsonObject(emptyMap())) shouldBe listOf("v is missing")
        }

        "the keys that are passed over are named with their place, and those that are read are not" {
            fun unknown(schema: String) = RequestKey.unknownKeys(Json.parseToJsonElement(schema).jsonObject)
            unknown(declared("""{"type": "integer", "minimum": 5, "unit": "kg"}""")) shouldBe
                listOf("v" to "minimum", "v" to "unit")
            unknown("""{"type": "object", "properties": {"v": true}, "minProperties": 1}""") shouldBe
                listOf(null to "minProperties")
            unknown(declared("""{"type": "string", "format": "date"}""")).shouldBeEmpty()
            unknown(declared(decimal(4, 2))).shouldBeEmpty()
        }

        "a schema that cannot be read fits no key" {
            for (type in listOf(
                """{"type": "array"}""",
                "{}",
                """{"type": []}""",
                "true",
            )) {
                withClue(type) { problems(declared(type), """{"v": 1}""").shouldNotBeEmpty() }
            }
            problems("""{"type": "array", "properties": {}}""", "{}") shouldBe
                listOf("the declaration cannot be read here")
            val more = """{"type": "object", "properties": {"v": {"type": "integer"}}, "minProperties": 1}"""
            problems(more, "{}").shouldBeEmpty()
            problems(more, """{"v": "a"}""") shouldBe listOf("v must be integer")
        }

        "a callback goes to an allowed address or under it, and to nothing that only looks so" {
            val allowed = "https://a.example/engine-rest"
            for (good in listOf(
                allowed,
                "$allowed/",
                "$allowed/message",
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
                "https://a.example/engine-rest/message?x=1",
                "https://a.example/engine-rest?",
                "https://a.example:0/engine-rest",
                "//a.example/engine-rest",
                "/engine-rest",
                "file:///engine-rest",
                " ",
            )) {
                withClue(bad) { CallbackAddress.isUnder(bad, allowed) shouldBe false }
            }
            // Nor is a port that no call can go to, also where it is allowed.
            CallbackAddress.isUnder("https://a.example:65536/any", "https://a.example:65536") shouldBe false
            CallbackAddress.isUnder("https://a.example:65535/any", "https://a.example:65535") shouldBe true
            // One that is allowed with a query allows nothing.
            CallbackAddress.isUnder(allowed, "$allowed?x=1") shouldBe false
            CallbackAddress.isUnder("https://a.example/any", "https://a.example") shouldBe true
            CallbackAddress.isUnder("https://a.example/any", "https://a.example/") shouldBe true
        }
    })
