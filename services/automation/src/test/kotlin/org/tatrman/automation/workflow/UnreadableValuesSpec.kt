// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.tatrman.automation.api.RequestErrorCode
import org.tatrman.automation.api.RequestRefused
import org.tatrman.automation.bundle.Bundle
import org.tatrman.automation.bundle.LoadedPiece
import org.tatrman.automation.bundle.WorkflowBundles
import org.tatrman.automation.bundle.WorkflowBundles.declare
import org.tatrman.automation.bundle.WorkflowStep

/** A workflow whose manifest types a value in a way that cannot be read is loaded, named, and not admitted. */
class UnreadableValuesSpec :
    StringSpec({
        /** Whatever a step is, it can be performed: what refuses is the declaration. */
        val everything =
            object : Performers {
                override fun of(kind: String) = NotBuilt.of(kind)

                override fun lacks(
                    piece: LoadedPiece,
                    step: WorkflowStep,
                ): String? = null
            }

        fun Bundle.refusal(name: String): RequestRefused? =
            WorkflowPieces.unsupported(this, pieces.getValue(name), everything)

        fun with(
            name: String,
            at: String,
            keys: String,
        ): Bundle = WorkflowBundles.load(WorkflowBundles.compiled().apply { declare(name, at, keys) })

        fun warning(
            name: String,
            value: String,
        ) = "workflow $name: $value is declared in a way that cannot be read here; the workflow cannot be asked for"

        "digits that no decimal can have are not read, wherever they stand" {
            for (keys in listOf(
                """{"type": "number", "precision": 38, "scale": 40}""",
                """{"type": "number", "precision": 39, "scale": 2}""",
                """{"type": "number", "precision": 0, "scale": 0}""",
                """{"type": "number", "precision": 5, "scale": -1}""",
                """{"type": "number", "precision": 5}""",
                """{"type": "number", "scale": 2}""",
                """{"type": "number", "precision": "5", "scale": 2}""",
                """{"type": "string", "precision": 5, "scale": 2}""",
                """{"type": "money"}""",
                """{"type": "string", "format": "week"}""",
            )) {
                for ((at, value) in listOf(
                    "request.properties.weight" to "request.weight",
                    "result.properties.price" to "result.price",
                    "steps.6.out" to "price",
                )) {
                    withClue("$at $keys") {
                        val b = with("quote_parcel", at, keys)
                        b.warnings shouldContainExactly listOf(warning("quote_parcel", value))
                        val refused = b.refusal("quote_parcel").shouldNotBeNull()
                        refused.code shouldBe RequestErrorCode.WORKFLOW_NOT_SUPPORTED
                        refused.detail shouldBe
                            buildJsonObject {
                                put("workflow", "quote_parcel")
                                put("field", value)
                            }
                    }
                }
            }
        }

        "the digits at the bounds are read" {
            for ((precision, scale) in listOf(38 to 38, 38 to 0, 1 to 0, 1 to 1, 14 to 5)) {
                withClue("$precision, $scale") {
                    val b =
                        with(
                            "quote_parcel",
                            "steps.6.out",
                            """{"type": "number", "precision": $precision, "scale": $scale}""",
                        )
                    b.warnings.shouldBeEmpty()
                    b.refusal("quote_parcel").shouldBeNull()
                }
            }
        }

        "a value that no step reads counts too: a column of an answer" {
            val b =
                with(
                    "release_blocked_order",
                    "steps.1.branches.1.steps.0.out.schema.properties.amount_owed",
                    """{"precision": 38, "scale": 40}""",
                )
            b.warnings.size shouldBe 1
            b.refusal("release_blocked_order")?.detail shouldBe
                buildJsonObject {
                    put("workflow", "release_blocked_order")
                    put("field", "payment.amount_owed")
                }
        }

        "a declaration that is no object of values is not read" {
            for (part in listOf("request", "result")) {
                val b = with("quote_parcel", part, """{"type": "array"}""")
                b.warnings shouldContainExactly listOf(warning("quote_parcel", part))
                b.refusal("quote_parcel")?.detail?.get("field") shouldBe JsonPrimitive(part)
            }
        }

        "a workflow that runs such a one is not admitted either, and only the other is named at load" {
            val b = with("answer_only", "result.properties.message", """{"type": "money"}""")
            b.warnings shouldContainExactly listOf(warning("answer_only", "result.message"))
            b.refusal("ask_first")?.detail shouldBe
                buildJsonObject {
                    put("workflow", "answer_only")
                    put("field", "result.message")
                }
            b.refusal("pass_values").shouldBeNull()
        }
    })
