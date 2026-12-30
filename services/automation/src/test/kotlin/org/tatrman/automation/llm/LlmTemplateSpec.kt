// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.llm

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

/** An answer that is one of several templates with its parameters: how it is asked for, and what is read of it. */
class LlmTemplateSpec :
    StringSpec({
        fun read(change: String) = SHAPE.read("""{"change": $change}""").single().getValue("change")

        fun refused(change: String) = shouldThrow<NoFit> { read(change) }.message.orEmpty()

        "it is asked for in the form that a provider holds an answer to, with unknown and with null" {
            fun params(
                names: String,
                properties: String,
            ) =
                """{"type": "object", "additionalProperties": false, "required": [$names], "properties": {$properties}}"""

            fun branch(
                name: String,
                params: String,
            ) = params(
                """"template", "params"""",
                """"template": {"type": "string", "enum": ["$name"]}, "params": $params""",
            )
            val day = """"day": {"type": ["string", "null"]}, "before_noon": {"type": ["boolean", "null"]}"""
            val price =
                """"price": {"type": ["number", "null"]},
                   "wish": {"type": ["string", "null"], "enum": ["hold", "unknown", null]}"""
            val branches =
                listOf(
                    branch(
                        "change_quantity",
                        params(""""quantity"""", """"quantity": {"type": ["integer", "null"]}"""),
                    ),
                    branch("change_day", params(""""day", "before_noon"""", day)),
                    branch("change_price", params(""""price", "wish"""", price)),
                    branch("cancel", params("", "")),
                    branch("unknown", params("", "")),
                )
            SHAPE.sent shouldBe
                json(params(""""change"""", """"change": {"anyOf": [${branches.joinToString()}]}"""))
            for (word in listOf("oneOf", "const", "format")) "${SHAPE.sent}" shouldNotContain "\"$word\""
        }

        "a schema that has unknown and null already is taken the same way, and nothing is added twice" {
            val schema = SCHEMA.withUnknownAndNull().jsonObject
            for (said in listOf(
                """{"const":"unknown"}""",
                """"day":{"type":["string","null"],"format":"date"}""",
                """"quantity":{"type":["integer","null"]}""",
            )) {
                "$schema" shouldContain said
            }
            val shape = shape(schema)
            shape.sent shouldBe SHAPE.sent
            for (given in listOf(
                """{"template": "change_quantity", "params": {"quantity": 5}}""",
                """{"template": "change_quantity", "params": {"quantity": null}}""",
                """{"template": "change_day", "params": {"day": "2026-12-30", "before_noon": null}}""",
                """{"template": "change_price", "params": {"price": 12.50, "wish": "something else"}}""",
                """{"template": "cancel", "params": {}}""",
                """{"template": "unknown", "params": {}}""",
                """{"template": "send_money", "params": {}}""",
                "null",
            )) {
                withClue(given) { shape.read("""{"change": $given}""").single()["change"] shouldBe read(given) }
            }
            for (given in listOf(
                """{"template": "cancel", "params": {"why": "late"}}""",
                """{"template": "change_quantity", "params": {}}""",
                """{"template": "change_quantity", "params": {"quantity": "5"}}""",
                """{"template": "change_day", "params": {"day": "tomorrow", "before_noon": null}}""",
                """{"template": "change_price", "params": {"price": true, "wish": null}}""",
            )) {
                withClue(given) {
                    shouldThrow<NoFit> { shape.read("""{"change": $given}""") }.message shouldBe refused(given)
                }
            }
        }

        "it is read as one text: the template, then its parameters in the order of the model" {
            for ((given, text) in listOf(
                """{"params": {"quantity": 5}, "template": "change_quantity"}""" to
                    """{"template":"change_quantity","params":{"quantity":5}}""",
                """{"template": "change_quantity", "params": {"quantity": 5.0}}""" to
                    """{"template":"change_quantity","params":{"quantity":5}}""",
                """{"template": "change_day", "params": {"before_noon": true, "day": "2026-12-30"}}""" to
                    """{"template":"change_day","params":{"day":"2026-12-30","before_noon":true}}""",
                """{"template": "change_day", "params": {"day": null, "before_noon": null}}""" to
                    """{"template":"change_day","params":{"day":null,"before_noon":null}}""",
                """{"template": "change_price", "params": {"price": 12.50, "wish": "hold"}}""" to
                    """{"template":"change_price","params":{"price":12.50,"wish":"hold"}}""",
                """{"template": "change_price", "params": {"price": 1e3, "wish": "something else"}}""" to
                    """{"template":"change_price","params":{"price":1000,"wish":"unknown"}}""",
                """{"template": "cancel", "params": {}}""" to """{"template":"cancel","params":{}}""",
            )) {
                withClue(given) {
                    read(given) shouldBe text
                    LlmField.Template.nameOf(text) shouldBe json(given).getValue("template").toString().trim('"')
                }
            }
            val at =
                LlmField.Template(
                    mapOf("at" to mapOf("time" to json("""{"type":"string","format":"date-time"}"""))),
                )
            at.read("change", json("""{"template": "at", "params": {"time": "2026-12-30T09:00:00+01:00"}}""")) shouldBe
                """{"template":"at","params":{"time":"2026-12-30T08:00:00Z"}}"""
        }

        "a template that is not in the list, and none, are unknown" {
            for (given in listOf(
                "null",
                """{"template": "unknown", "params": {}}""",
                """{"template": "Cancel", "params": {}}""",
                """{"template": "send_money", "params": {"to": {"whom": "me"}}}""",
            )) {
                withClue(given) { read(given) shouldBe "unknown" }
            }
            LlmField.Template.nameOf("unknown") shouldBe "unknown"
        }

        "one that has not the form of its template does not fit, and the reason has no word of the answer" {
            val price = "its field change has a parameter price of the template change_price that is no number"
            val day = "its field change has a parameter day of the template change_day that is no date"
            for ((given, why) in listOf(
                "\"$MARKED\"" to "its field change is no template with its parameters",
                """{"template": "cancel"}""" to "its field change is no template with its parameters",
                """{"template": "cancel", "params": null}""" to "its field change is no template with its parameters",
                """{"template": null, "params": {}}""" to "its field change is no template with its parameters",
                """{"template": "cancel", "params": {}, "$MARKED": 1}""" to
                    "its field change is no template with its parameters",
                """{"template": "cancel", "params": {"$MARKED": 1}}""" to
                    "its field change has not just the parameters of the template cancel",
                """{"template": "change_quantity", "params": {}}""" to
                    "its field change has not just the parameters of the template change_quantity",
                """{"template": "change_quantity", "params": {"quantity": "$MARKED"}}""" to
                    "its field change has a parameter quantity of the template change_quantity that is no integer",
                """{"template": "change_quantity", "params": {"quantity": "5"}}""" to
                    "its field change has a parameter quantity of the template change_quantity that is no integer",
                """{"template": "change_quantity", "params": {"quantity": 5.5}}""" to
                    "its field change has a parameter quantity of the template change_quantity that is no integer",
                """{"template": "change_quantity", "params": {"quantity": 1e999999999}}""" to
                    "its field change has a parameter quantity of the template change_quantity that is no integer",
                """{"template": "change_price", "params": {"price": 1e999999999, "wish": null}}""" to price,
                """{"template": "change_price", "params": {"price": $MARKED, "wish": null}}""" to price,
                """{"template": "change_day", "params": {"day": "tomorrow", "before_noon": null}}""" to day,
                """{"template": "change_day", "params": {"day": 20261230, "before_noon": null}}""" to day,
            )) {
                withClue(given) { refused(given) shouldBe why }
            }
        }

        "a name that stands twice anywhere in it does not fit" {
            for (given in listOf(
                """{"template": "cancel", "template": "cancel", "params": {}}""",
                """{"template": "change_quantity", "params": {"quantity": 5, "quantity": 50}}""",
                """{"template": "change_quantity", "params": {"quantity": 5, "quantit\u0079": 50}}""",
            )) {
                withClue(given) { refused(given) shouldBe "a field stands twice in it" }
            }
        }

        "an answer of several records has a template in each, and is sent inside an object" {
            val item = SCHEMA.toString()
            val rows =
                LlmShape(
                    mapOf("change" to TEMPLATE),
                    true,
                    json("""{"type": "array", "items": $item}"""),
                )
            val change = """{"template": "cancel", "params": {}}"""
            rows.read("""{"rows": [{"change": $change}, {"change": null}]}""") shouldBe
                listOf(mapOf("change" to """{"template":"cancel","params":{}}"""), mapOf("change" to "unknown"))
            rows.sent
                .getValue("properties")
                .jsonObject
                .getValue("rows")
                .jsonObject
                .getValue("items") shouldBe SHAPE.sent
        }

        "a schema of another form is not taken for one of templates" {
            for (schema in listOf(
                "{}",
                """{"oneOf": [{"type": "string"}]}""",
                SCHEMA.toString().replace("oneOf", "allOf"),
                """{"oneOf": [{"properties": {"template": {"const": "a"}, "params": {"properties": {"x": {"type": "array"}}}}}]}""",
            )) {
                withClue(schema) { LlmField.Template.of(json(schema)) shouldBe null }
            }
        }
    })

private const val MARKED = "PLEASE-WAIT-4711"

private fun json(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject

/** As the compiler writes one. */
private val SCHEMA =
    json(
        """{"type": "object", "additionalProperties": false, "required": ["change"], "properties": {"change": {"oneOf": [
            {"type": "object", "additionalProperties": false, "required": ["template", "params"], "properties": {
              "template": {"const": "change_quantity"}, "params": {"type": "object", "additionalProperties": false,
              "required": ["quantity"], "properties": {"quantity": {"type": "integer"}}}}},
            {"type": "object", "additionalProperties": false, "required": ["template", "params"], "properties": {
              "template": {"const": "change_day"}, "params": {"type": "object", "additionalProperties": false,
              "required": ["day", "before_noon"], "properties": {"day": {"type": "string", "format": "date"},
              "before_noon": {"type": "boolean"}}}}},
            {"type": "object", "additionalProperties": false, "required": ["template", "params"], "properties": {
              "template": {"const": "change_price"}, "params": {"type": "object", "additionalProperties": false,
              "required": ["price", "wish"], "properties": {"price": {"type": "number"},
              "wish": {"type": "string", "enum": ["hold", "unknown"]}}}}},
            {"type": "object", "additionalProperties": false, "required": ["template", "params"], "properties": {
              "template": {"const": "cancel"}, "params": {"type": "object", "additionalProperties": false,
              "required": [], "properties": {}}}}]}}}""",
    )

private fun template(of: JsonObject) =
    checkNotNull(
        LlmField.Template.of(
            of
                .getValue("properties")
                .jsonObject
                .getValue("change")
                .jsonObject,
        ),
    )

private fun shape(schema: JsonObject) = LlmShape(mapOf("change" to template(schema)), false, schema)

private val TEMPLATE = template(SCHEMA)
private val SHAPE = shape(SCHEMA)
