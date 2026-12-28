// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.tatrman.automation.bundle.RecipePiece
import org.tatrman.automation.bundle.WorkflowBundles

/** Whether a decision is the one of a candidate: by the value of its key, not by how somebody wrote it. */
class RecordedDecisionSpec :
    StringSpec({
        val dir = WorkflowBundles.compiledNow()
        val recipe =
            WorkflowBundles
                .load(dir)
                .also { dir.toFile().deleteRecursively() }
                .pieces
                .getValue("still_blocked")
                .recipe!!

        /** The recipe with a key column of another type. */
        fun keyed(type: String): RecipePiece {
            val islands =
                recipe.body.islands.map { island ->
                    island.copy(
                        outputs =
                            island.outputs.map { output ->
                                output.copy(
                                    columns =
                                        output.columns.map {
                                            if (it.name == "block_id") it.copy(type = type) else it
                                        },
                                )
                            },
                    )
                }
            return RecipePiece(
                recipe.body.copy(islands = islands),
                RecipePiece.files(recipe.body).associate { (file, _) -> file to recipe.statement(file) },
            )
        }

        fun json(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject

        fun same(
            type: String,
            kept: String,
            asked: String,
        ) = RecordedDecision("r", keyed(type), json("""{"key": {"block_id": $kept}}"""))
            .isOf(json("""{"block_id": $asked}"""))

        val at = "\"2026-02-28T22:30:00Z\""

        for (type in listOf("timestamp", "timestamptz")) {
            "the key of a $type is the instant, however it is written" {
                for (asked in listOf(
                    "2026-02-28T22:30:00Z",
                    "2026-02-28T22:30Z",
                    "2026-02-28T22:30:00.000Z",
                    "2026-02-28T22:30:00+00:00",
                    "2026-03-01T00:30:00+02:00",
                    "2026-03-01T00:30+02:00",
                    "2026-02-28T17:30:00-05:00",
                )) {
                    withClue(asked) { same(type, at, "\"$asked\"") shouldBe true }
                }
                same(type, "\"2026-02-28T22:30:00.120Z\"", "\"2026-03-01T00:30:00.12+02:00\"") shouldBe true
            }

            "another instant is another $type, and so is a time without its zone" {
                for (asked in listOf(
                    "2026-02-28T22:30:00+02:00",
                    "2026-02-28T22:30:00.001Z",
                    "2026-02-28T22:31Z",
                    "2026-02-28T22:30:00",
                    "2026-02-28",
                    "",
                )) {
                    withClue(asked) { same(type, at, "\"$asked\"") shouldBe false }
                }
            }
        }

        "a key of any other type is the same by its value too, and never as another type" {
            for ((type, kept, asked) in listOf(
                Triple("int", "1", "1.0"),
                Triple("decimal", "1.50", "1.5"),
                Triple("decimal", "0.123456789012", "0.1234567890120"),
                Triple("float", "0.1", "1e-1"),
                Triple("bool", "true", "true"),
                Triple("date", "\"2026-02-28\"", "\"2026-02-28\""),
                Triple("varchar", "\"a\"", "\"a\""),
                // Of a type that is not known, as it is written.
                Triple("interval", "\"a\"", "\"a\""),
            )) {
                withClue("$type $asked") { same(type, kept, asked) shouldBe true }
            }
            for ((type, kept, asked) in listOf(
                Triple("int", "1", "2"),
                Triple("int", "1", "\"1\""),
                Triple("int", "1", "null"),
                Triple("int", "1", "[1]"),
                Triple("decimal", "1.50", "1.51"),
                Triple("bool", "true", "\"true\""),
                Triple("date", "\"2026-02-28\"", "\"2026-03-01\""),
                Triple("varchar", "\"a\"", "\"A\""),
                Triple("varchar", "\"1\"", "1"),
                Triple("varchar", "\"2026-02-28T22:30:00Z\"", "\"2026-02-28T22:30Z\""),
            )) {
                withClue("$type $asked") { same(type, kept, asked) shouldBe false }
            }
        }

        "a key with a part missing, or with another name, is another key" {
            val kept = RecordedDecision("r", keyed("int"), json("""{"key": {"block_id": 1}}"""))
            for (asked in listOf("{}", """{"block": 1}""", """{"block_id": 1, "order_number": 2}""")) {
                withClue(asked) { kept.isOf(json(asked)) shouldBe false }
            }
        }
    })
