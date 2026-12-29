// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.tatrman.automation.journal.NUL

/** The count against the text itself. */
class JsonSizeSpec :
    StringSpec({
        fun written(element: JsonElement) =
            element
                .toString()
                .toByteArray()
                .size
                .toLong()

        "every character has the bytes it is written with, by itself and beside half of a pair" {
            val wrong =
                (Char.MIN_VALUE..Char.MAX_VALUE).filter { char ->
                    listOf("$char", "\uD83D$char", "$char\uDE00", "\uD83D$char\uDE00").any {
                        JsonSize.of(JsonPrimitive(it)) != written(JsonPrimitive(it))
                    }
                }
            wrong.shouldBeEmpty()
        }

        "a character that is left out counts as if it had not been there" {
            for (text in listOf("", "\u0000", "a\u0000b", "\uD83D\u0000\uDE00", "\uD83D\u0000", "\u0000\uDE00")) {
                withClue(JsonPrimitive(text)) {
                    JsonSize.quoted(text, NUL) shouldBe written(JsonPrimitive(text.filter { it != NUL }))
                }
            }
        }

        "lists, objects, numbers and words are counted with everything between them" {
            for (text in listOf(
                "[]",
                "{}",
                "[[]]",
                "[null]",
                "[1,-2.50,1e300,true,false,null]",
                """{"":{"ž\"\n":[{},[],"x"]},"b":"1","c":12345678901234567890.10}""",
            )) {
                val element = Json.parseToJsonElement(text)
                withClue(text) { JsonSize.of(element) shouldBe written(element) }
            }
            JsonSize.of(JsonObject(emptyMap())) shouldBe 2
        }
    })
