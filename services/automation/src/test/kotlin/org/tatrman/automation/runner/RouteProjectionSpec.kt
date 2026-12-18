// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.runner

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainAll
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import org.tatrman.automation.bundle.BundleFixture
import org.tatrman.automation.bundle.LoadedRecipe

/**
 * A route row is the route output's projected columns, in the compiled route's order: every column its SELECT
 * names, so an action's wiring (`notify_customer`'s `to = customer_email`) finds its value in the row. The live
 * route read and the captured route history both build their rows here.
 */
class RouteProjectionSpec :
    StringSpec({
        val served = BundleFixture.load().recipes
        val recipes: Map<String, LoadedRecipe> =
            listOf("decide_return", "monitor_inbound", "release_order", "settle").associateWith {
                served.getValue(it)
            } + listOf("reorder_proposals", "winback").associateWith { realRecipe(it) }

        fun row(
            recipe: LoadedRecipe,
            route: String,
        ): Pair<Map<String, kotlinx.serialization.json.JsonElement>, List<String>> {
            val roles = requireNotNull(recipe.recipe.roles)
            val output =
                recipe.manifest.islands
                    .single { it.name == roles.decision }
                    .outputs
                    .single { it.port == route }
            val values = output.columns.mapIndexed { index, column -> "${column.name}#$index" }
            val keys = recipe.recipe.key.map { it.substringAfterLast('.') }
            return RouteProjection(keys, Table(output.columns, listOf(values))).row(values) to
                output.columns.map { it.name }
        }

        "every route of the real recipes carries every projected column, in order, wired columns included" {
            var routes = 0
            for ((name, recipe) in recipes) {
                val roles = requireNotNull(recipe.recipe.roles)
                for (route in roles.routes) {
                    val (projected, columns) = row(recipe, route.name)
                    withClue("$name.${route.name}") {
                        projected.keys.toList() shouldBe columns
                        projected.values.toList() shouldBe columns.mapIndexed { i, c -> JsonPrimitive("$c#$i") }
                        val wired =
                            recipe.recipe.wiring
                                .filter { "${roles.decision}.${route.name}" in it.routes }
                                .flatMap { it.columns.values }
                                .filter { it in columns }
                        projected.keys shouldContainAll wired
                    }
                    routes++
                }
            }
            routes shouldBeGreaterThan 20
        }

        "decide_return's reject_late row carries customer_email and notify_customer's wired non-key customer" {
            val recipe = recipes.getValue("decide_return")
            val (projected, _) = row(recipe, "reject_late")
            projected.keys shouldContain "customer_email"
            projected["customer_email"] shouldBe JsonPrimitive("customer_email#10")
            val notify =
                recipe.recipe.wiring.single {
                    it.action == "notify_customer" && "${recipe.recipe.roles!!.decision}.reject_late" in it.routes
                }
            notify.columns["customer"] shouldBe "customer"
            recipe.recipe.key.map { it.substringAfterLast('.') } shouldNotContain "customer"
            projected.keys shouldContain "customer"
            projected.keys shouldContainAll listOf("line_id", "verdict_reason")
        }

        "a null value stays null and a key-only route output still projects its key and reason" {
            val columns =
                listOf(
                    org.tatrman.automation.bundle
                        .ManifestColumn("order_number", "text"),
                    org.tatrman.automation.bundle
                        .ManifestColumn("customer_email", "text"),
                    org.tatrman.automation.bundle
                        .ManifestColumn("verdict_reason", "text"),
                )
            RouteProjection(listOf("order_number"), Table(columns, emptyList()))
                .row(listOf("4711", null, "reason")) shouldBe
                kotlinx.serialization.json.JsonObject(
                    mapOf(
                        "order_number" to JsonPrimitive("4711"),
                        "customer_email" to JsonNull,
                        "verdict_reason" to JsonPrimitive("reason"),
                    ),
                )
            val narrow = columns.filter { it.name != "customer_email" }
            RouteProjection(listOf("order_number"), Table(narrow, emptyList())).row(listOf("4711", null)) shouldBe
                kotlinx.serialization.json.JsonObject(
                    mapOf("order_number" to JsonPrimitive("4711"), "verdict_reason" to JsonNull),
                )
            val noReason = columns.filter { it.name != "verdict_reason" }
            io.kotest.assertions.throwables
                .shouldThrow<IllegalArgumentException> {
                    RouteProjection(listOf("order_number"), Table(noReason, emptyList()))
                }.message shouldBe "route output lacks verdict_reason"
        }
    })
