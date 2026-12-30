// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

/** Which key a refusal's record keeps: one that the asked piece declares and that the ledger can store, or none. */
class RefusedKeySpec :
    StringSpec({
        fun json(text: String) = Json.parseToJsonElement(text) as JsonObject
        val declared =
            json(
                """{"type": "object", "properties": {"order": {"type": "string"}, "line": {"type": "integer"}},
                    "required": ["order"], "additionalProperties": false}""",
            )

        fun kept(
            body: String,
            schema: JsonObject? = declared,
        ) = RefusedKey.of(body, schema)?.toString()

        "a key as it is declared" {
            kept("""{"key": {"order": "SO-1", "line": 2}}""") shouldBe """{"order":"SO-1","line":2}"""
        }

        for ((why, body) in listOf(
            "a body that is no JSON" to """{"key": {"order": """,
            "a body that is no object" to """[{"key": {"order": "SO-1"}}]""",
            "a body without a key" to """{"workflow": "w"}""",
            "a key that is no object" to """{"key": "SO-1"}""",
            "a key with a field that is not declared" to """{"key": {"order": "SO-1", "note": "x"}}""",
            "a key with a field missing" to """{"key": {"line": 2}}""",
            "a value of another type" to """{"key": {"order": 7}}""",
            "a NUL in a value, which the ledger cannot store" to """{"key": {"order": "a\u0000b"}}""",
        )) {
            "none for $why" {
                kept(body) shouldBe null
            }
        }

        "none for a piece that is not known: there is nothing to compare the key with" {
            kept("""{"key": {"order": "SO-1"}}""", schema = null) shouldBe null
        }

        "none for a NUL in a name, where the piece takes any name" {
            kept("""{"key": {"a\u0000b": "x"}}""", schema = json("""{"type": "object"}""")) shouldBe null
        }

        "the bound counts bytes of the text that is stored: at it the key is kept, one byte over it none" {
            val around = """{"order":""}""".length
            val fits = "x".repeat(RefusedKey.MAX_BYTES - around)
            kept("""{"key": {"order": "$fits"}}""") shouldBe """{"order":"$fits"}"""
            kept("""{"key": {"order": "${fits}x"}}""") shouldBe null
            // Two bytes each.
            kept("""{"key": {"order": "${"ž".repeat(fits.length / 2 + 1)}"}}""") shouldBe null
        }
    })
