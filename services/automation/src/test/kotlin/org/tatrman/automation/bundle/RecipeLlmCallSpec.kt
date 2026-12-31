// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.bundle

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import kotlinx.serialization.json.Json
import org.tatrman.automation.llm.withUnknownAndNull
import org.tatrman.automation.llm.withoutUnknownAndNull
import java.nio.file.Path
import java.time.Duration
import kotlin.io.path.readText
import kotlin.io.path.writeText

/** The LLM calls of a recipe, as a commit is loaded: what the manifest says of them, and what the model's text does. */
class RecipeLlmCallSpec :
    StringSpec({
        val recipe = "release_comment_block"

        fun load(change: (Path) -> Unit = {}): Bundle = WorkflowBundles.load(WorkflowBundles.compiledNow().also(change))

        fun Path.change(
            file: String,
            from: String,
            to: String,
        ) = resolve(file).let {
            val text = it.readText()
            withClue("$file has $from") { text.contains(from) shouldBe true }
            it.writeText(text.replace(from, to))
        }

        fun problems(change: (Path) -> Unit): String =
            shouldThrow<BundleInvalidException> { load(change) }.diagnostics.joinToString("\n")

        "what is asked comes from the model's text, and how the answer is read from the manifest" {
            val piece = load().pieces.getValue(recipe).recipe!!
            val typing = piece.decision!!.typings.single()
            typing.call.island shouldBe "typing"
            typing.call.out.rows shouldBe false
            typing.call.items("remark_type") shouldBe setOf("release_now", "hold", "change_order", "no_request")
            // The rows that are asked about are no part of the decision: they are read for the call alone.
            val rows = (typing.rows as TypingRows.Read).part
            rows.storage shouldBe "erp_db"
            rows.keyed shouldBe true
            piece.statement(rows.file) shouldContain "remark"
            piece.decision!!.beside shouldBe listOf(rows)
            val asked = piece.llmTexts.getValue("typing")
            asked.model shouldBe "typing-small"
            asked.prompt shouldContain "{remark}"
            asked.sends shouldBe 2
            asked.timeout shouldBe Duration.ofSeconds(20)
            load()
                .pieces
                .getValue("release_payment_block")
                .recipe!!
                .decision!!
                .typings
                .shouldBeEmpty()
        }

        "a manifest without unknown and null for a template, of an older compiler, is taken as one with them" {
            val file = WorkflowBundles.manifest("wish_block")

            fun wishes(change: (Path) -> Unit = {}) =
                load(change)
                    .pieces
                    .getValue("wish_block")
                    .recipe!!
                    .decision!!
                    .typings
                    .single()
                    .call
            val older =
                wishes { dir ->
                    dir.resolve(file).let {
                        val now = Json.parseToJsonElement(it.readText())
                        val before = now.withoutUnknownAndNull()
                        withClue("what the specs add is what the compiler writes") {
                            before.withUnknownAndNull() shouldBe now
                        }
                        it.writeText("$before")
                    }
                }
            "${wishes().schema}" shouldContain """{"const":"unknown"}"""
            "${older.schema}" shouldNotContain """{"const":"unknown"}"""
            older.readable shouldBe true
            val wish = older.fields.single { it.name == "wish" }
            older.field(wish)!!.sent shouldBe wishes().field(wish)!!.sent
        }

        "a call whose text is not the one the recipe was compiled with refuses the commit" {
            val file = "automation/operations.ttrm"
            for ((from, to) in listOf(
                "typing-small" to "typing-large",
                "{remark}" to "{remark}!",
                // An item of the list that it answers from.
                "change_order" to "change_orders",
            )) {
                withClue(from) {
                    problems { it.change(file, from, to) } shouldContain
                        "bundle $recipe: its LLM call order_remark_type is not the one it was compiled with"
                }
            }
        }

        "a call that the model does not have refuses the commit" {
            val dir = WorkflowBundles.manifest(recipe)
            problems { it.change(dir, "\"order_remark_type\"", "\"another\"") } shouldContain
                "bundle $recipe: its LLM call another is not in the model"
        }

        "a call about a set that is given to the recipe refuses no commit, and is no call that can be made" {
            val given = """"given": [{"name": "handed", "schema": "remarks", "columns": []}], "llmCalls": ["""
            val dir = WorkflowBundles.compiledNow()
            dir.resolve(WorkflowBundles.manifest(recipe)).let {
                it.writeText(
                    it.readText().replace("\"island\": \"remarks\"", "\"island\": \"handed\"").replace(
                        "\"llmCalls\": [",
                        given,
                    ),
                )
            }
            val piece =
                WorkflowBundles
                    .load(dir)
                    .pieces
                    .getValue(recipe)
                    .recipe!!
            piece.recipe.asksOfGiven.map { it.llmCall.name } shouldBe listOf("order_remark_type")
            piece.decision!!.typings.shouldBeEmpty()
        }

        "a recipe with a set that is given still reads no relation that nobody fills" {
            val dir = WorkflowBundles.manifest("missing_given")
            problems { it.change(dir, "\"name\": \"missing\"", "\"name\": \"other\"") } shouldContain
                "bundle missing_given: its decision reads missing, which is the answer of no LLM call"
        }

        "a decision that reads answers nobody asks for, or a call without its rows, refuses the commit" {
            val dir = WorkflowBundles.manifest(recipe)
            problems { it.change(dir, "\"island\": \"typing\"", "\"island\": \"other\"") } shouldContain
                "bundle $recipe: its decision reads typing, which is the answer of no LLM call"
            problems { it.change(dir, "\"island\": \"remarks\"", "\"island\": \"gone\"") } shouldContain
                "bundle $recipe: the rows that its LLM call order_remark_type asks about cannot be found"
            problems { it.change(dir, "\"column\": \"remark\"", "\"column\": \"gone\"") } shouldContain
                "bundle $recipe: the rows that its LLM call order_remark_type asks about have no gone"
        }
    })
