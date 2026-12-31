// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.api

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.tatrman.automation.bundle.Bundle
import org.tatrman.automation.bundle.WorkflowBundles
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.name
import kotlin.io.path.readText
import kotlin.io.path.writeText

/** The table of a rule set, taken from the recipes of a bundle that use it. */
class RuleTableSpec :
    StringSpec({
        /** The sample bundles, with [change] made to what the manifest of each recipe says of its rule sets. */
        fun loaded(change: (recipe: String, set: JsonObject) -> JsonObject = { _, set -> set }): Bundle {
            val dir = WorkflowBundles.compiledNow()
            try {
                for (file in dir.recipes()) {
                    val manifest = Json.parseToJsonElement(file.readText()).jsonObject
                    val recipe = manifest.getValue("name").jsonPrimitive.content
                    val sets = manifest.ruleSets()
                    val changed = sets.map { change(recipe, it) }
                    if (changed != sets) file.writeText("${manifest.withRuleSets(changed)}")
                }
                return WorkflowBundles.load(dir, compared = false)
            } finally {
                dir.toFile().deleteRecursively()
            }
        }

        fun Bundle.refusal(name: String) = shouldThrow<RequestRefused> { ruleTable(this, name) }

        val now = loaded()

        "each rule set that a recipe uses is answered as the compiler wrote it, with the bundle and the fingerprint" {
            val dir = WorkflowBundles.compiledNow()
            val written =
                dir
                    .recipes()
                    .flatMap { Json.parseToJsonElement(it.readText()).jsonObject.ruleSets() }
                    .distinctBy { it.getValue("name") }
                    .also { dir.toFile().deleteRecursively() }
            written.map { it.getValue("name").jsonPrimitive.content } shouldContainExactlyInAnyOrder
                listOf(
                    "block_state",
                    "clerk_state",
                    "line_band",
                    "goods_not_in_stock",
                    "block_notices",
                    "order_before",
                    "comment_block",
                    "overdue_invoice",
                    "wished",
                )
            for (set in written) {
                val name = set.getValue("name").jsonPrimitive.content
                withClue(name) {
                    // As text, so that the order counts too.
                    "${ruleTable(now, name)}" shouldBe
                        """{"bundleId":"${now.id}","ruleSet":"$name","fingerprint":${set["fingerprint"]},""" +
                        """"table":${set["table"]}}"""
                }
            }
            written.map { it.getValue("table").jsonObject["mode"] }.toSet() shouldBe
                setOf("exclusive", "first", "all").map(::JsonPrimitive).toSet()
        }

        "a table with everything that one can have is handed on as it is" {
            val written = Json.parseToJsonElement(IF)
            val bundle = loaded { _, set -> if (set.isOf("line_band")) JsonObject(set + ("table" to written)) else set }
            ruleTable(bundle, "line_band")["table"] shouldBe written
        }

        "a rule set that no recipe of the bundle uses is not there, whatever else has its name" {
            for (name in listOf("nothing_of_the_kind", "still_blocked", "release_order", "")) {
                withClue(name) { now.refusal(name).code shouldBe RequestErrorCode.RULE_SET_UNKNOWN }
            }
        }

        "without a table in any of its recipes the refusal names them all" {
            val bundle = loaded { _, set -> if (set.isOf("block_state")) JsonObject(set - "table") else set }
            val refused = bundle.refusal("block_state")
            refused.code shouldBe RequestErrorCode.TABLE_NOT_AVAILABLE
            "${refused.detail}" shouldBe """{"recipes":["block_before","release_comment_block","still_blocked"]}"""
            // The others of the same bundle have theirs.
            ruleTable(bundle, "comment_block")["ruleSet"] shouldBe JsonPrimitive("comment_block")
        }

        "one recipe with the table is enough when all have the same rule set" {
            for (one in listOf("block_before", "still_blocked")) {
                val bundle =
                    loaded { recipe, set ->
                        if (set.isOf("block_state") && recipe != one) JsonObject(set - "table") else set
                    }
                withClue(one) {
                    ruleTable(bundle, "block_state")["table"] shouldBe ruleTable(now, "block_state")["table"]
                }
            }
        }

        "two rule sets of one name have no table for the bundle, and the refusal says which recipe has which" {
            val other = JsonPrimitive("sha256:${"0".repeat(64)}")
            val bundle =
                loaded { recipe, set ->
                    val changed = set.isOf("block_state") && recipe == "still_blocked"
                    if (changed) JsonObject(set + ("fingerprint" to other)) else set
                }
            val refused = bundle.refusal("block_state")
            refused.code shouldBe RequestErrorCode.TABLE_NOT_AVAILABLE
            val first = ruleTable(now, "block_state").getValue("fingerprint")
            refused.detail shouldBe
                Json.parseToJsonElement(
                    """{"recipes": ["block_before", "release_comment_block", "still_blocked"], "fingerprints":
                        {$first: ["block_before", "release_comment_block"], $other: ["still_blocked"]}}""",
                )
        }
    })

private fun Path.recipes(): List<Path> =
    Files.walk(resolve("automation")).use { all -> all.filter { it.name == "manifest.json" }.sorted().toList() }

private fun JsonObject.decision(): JsonObject? = (this["recipe"] as? JsonObject)?.get("decision") as? JsonObject

private fun JsonObject.ruleSets(): List<JsonObject> =
    (decision()?.get("ruleSets") as? JsonArray)?.map { it.jsonObject }.orEmpty()

private fun JsonObject.withRuleSets(sets: List<JsonElement>): JsonObject {
    val decision = JsonObject(checkNotNull(decision()) + ("ruleSets" to JsonArray(sets)))
    return JsonObject(this + ("recipe" to JsonObject(getValue("recipe").jsonObject + ("decision" to decision))))
}

private fun JsonObject.isOf(name: String) = getValue("name").jsonPrimitive.content == name

/** By the compiler's schema of a manifest: the branches of an `if`, with a set, a binding, values and an `else`. */
private const val IF =
    """{"inputs": [{"name": "quantity", "type": "int", "set": false},
                   {"name": "limits", "type": "line_limits", "set": true}],
        "bindings": [{"name": "low", "value": "10"}, {"name": "most", "value": "max(limits.quantity)"}],
        "form": "if", "columns": [], "mode": "first",
        "rows": [{"row": 1, "cells": ["quantity < low"], "route": "short", "because": "{quantity} is under {low}"},
                 {"row": 2, "cells": ["quantity > most"], "route": "long",
                  "values": [{"name": "over", "value": "quantity - most"}]}],
        "otherwise": {"route": "fits", "because": "it fits", "values": [{"name": "over", "value": "0"}]}}"""
