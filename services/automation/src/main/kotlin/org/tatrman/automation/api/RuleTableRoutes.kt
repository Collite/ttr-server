// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.api

import io.ktor.http.ContentType
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.tatrman.automation.bundle.Bundle

/** What a rule set decides by, for [readers] of the bundle whose recipes use it. */
fun Route.ruleTableRoutes(readers: PieceReaders) {
    get("/automation/rule-sets/{name}/table") {
        // Who may not see the bundle is not told whether the rule set is in it.
        val bundle = readers.bundle(call)
        val table = ruleTable(bundle, call.parameters["name"].orEmpty())
        call.respondText("$table", ContentType.Application.Json)
    }
}

/**
 * The table of the rule set [name], as the compiler wrote it into a recipe of [bundle] that uses it. A rule set has no
 * manifest of its own. The fingerprint is of all that the table shows, so recipes with the same one have the same table.
 */
internal fun ruleTable(
    bundle: Bundle,
    name: String,
): JsonObject {
    val used =
        bundle.pieces.values.flatMap { piece ->
            val decision = piece.recipe?.recipe?.decision
            val sets = decision?.ruleSets.orEmpty()
            sets.filter { it.name == name }.map { piece.name to it }
        }
    if (used.isEmpty()) {
        throw RequestRefused(RequestErrorCode.RULE_SET_UNKNOWN, "no recipe of the bundle uses a rule set $name")
    }
    val recipes = "recipes" to names(used.map { it.first })
    val byText = used.groupBy({ it.second.fingerprint }, { it.first })
    if (byText.size > 1) {
        // The bundle was served all the same: only the compiler can tell which of them is the model's.
        throw RequestRefused(
            RequestErrorCode.TABLE_NOT_AVAILABLE,
            "the recipes that use the rule set $name were compiled with different texts of it; " +
                "only a bundle in which all of them are compiled again has one table",
            JsonObject(mapOf(recipes, "fingerprints" to JsonObject(byText.mapValues { names(it.value) }))),
        )
    }
    val table =
        used.firstNotNullOfOrNull { it.second.table }
            ?: throw RequestRefused(
                RequestErrorCode.TABLE_NOT_AVAILABLE,
                "the recipes that use the rule set $name were compiled by a version that does not write its table; " +
                    "only a bundle with one of them compiled again has it",
                JsonObject(mapOf(recipes)),
            )
    return JsonObject(
        mapOf(
            "bundleId" to JsonPrimitive(bundle.id),
            "ruleSet" to JsonPrimitive(name),
            "fingerprint" to JsonPrimitive(byText.keys.single()),
            "table" to table,
        ),
    )
}

private fun names(recipes: List<String>) = JsonArray(recipes.distinct().sorted().map(::JsonPrimitive))
