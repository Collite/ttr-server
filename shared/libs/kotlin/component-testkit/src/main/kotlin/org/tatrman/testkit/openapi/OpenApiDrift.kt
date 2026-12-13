// SPDX-License-Identifier: Apache-2.0
package org.tatrman.testkit.openapi

import io.ktor.server.application.Application
import io.ktor.server.application.pluginOrNull
import io.ktor.server.routing.HttpMethodRouteSelector
import io.ktor.server.routing.OpenApiRoutePathFormat
import io.ktor.server.routing.RoutingNode
import io.ktor.server.routing.RoutingRoot
import io.ktor.server.routing.getAllRoutes
import io.ktor.server.routing.path
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File

/** One HTTP operation: an upper-case method and an OpenAPI path (`/admin/keys/{id}`). */
data class HttpRoute(
    val method: String,
    val path: String,
) {
    override fun toString() = "$method $path"
}

/**
 * The OpenAPI drift check for a Ktor service whose committed `openapi.json` is written by hand (the service declares
 * no spec in code). The routes come from the running [Application]'s routing tree, never from the sources:
 *
 * ```
 * testApplication {
 *     application {
 *         module(config)
 *         OpenApiDrift.check(this, File("docs/openapi/openapi.json")).shouldBeEmpty()
 *     }
 *     startApplication()
 * }
 * ```
 *
 * An operation the service mounts only under a condition (a database, an admin block) carries
 * `"x-requires": ["postgres", "admin"]` in the file; pass the conditions the test's boot satisfies as `present`.
 * The check reports a served route the file lacks, a file route the boot should serve and does not, and a marked
 * route that is served without its conditions.
 */
object OpenApiDrift {
    private val METHODS = setOf("get", "put", "post", "delete", "options", "head", "patch", "trace")

    /** Every operation the application's routing serves. Empty when routing is not installed. */
    fun served(application: Application): Set<HttpRoute> {
        val root: RoutingNode = application.pluginOrNull(RoutingRoot) ?: return emptySet()
        return root
            .getAllRoutes()
            .mapNotNull { node ->
                val method =
                    generateSequence(node) { it.parent }
                        .map { it.selector }
                        .filterIsInstance<HttpMethodRouteSelector>()
                        .firstOrNull()
                        ?.method
                        ?.value ?: return@mapNotNull null
                HttpRoute(method, node.path(OpenApiRoutePathFormat).ifEmpty { "/" })
            }.toSet()
    }

    /** Every operation the document names, with the conditions of its `x-requires` (empty: always mounted). */
    fun documented(openapi: File): Map<HttpRoute, Set<String>> {
        val doc = Json.parseToJsonElement(openapi.readText()).jsonObject
        val paths = doc["paths"]?.jsonObject ?: return emptyMap()
        return buildMap {
            for ((path, item) in paths) {
                for ((key, operation) in item.jsonObject) {
                    if (key !in METHODS) continue
                    val requires =
                        ((operation as? JsonObject)?.get("x-requires") as? JsonArray)
                            ?.map { it.jsonPrimitive.content }
                            ?.toSet()
                            .orEmpty()
                    put(HttpRoute(key.uppercase(), path), requires)
                }
            }
        }
    }

    /** The differences, one line each; empty when the file and the routes agree. */
    fun drift(
        served: Set<HttpRoute>,
        documented: Map<HttpRoute, Set<String>>,
        present: Set<String> = emptySet(),
        file: String = "openapi.json",
    ): List<String> {
        val problems = mutableListOf<String>()
        for (route in served.sortedBy { it.toString() }) {
            if (route !in documented) problems += "$route is served but missing from $file: add it"
        }
        for ((route, requires) in documented.entries.sortedBy { it.key.toString() }) {
            val mounted = present.containsAll(requires)
            when {
                mounted && route !in served && requires.isEmpty() ->
                    problems += "$route is in $file but the service does not serve it: remove it"
                mounted && route !in served ->
                    problems += "$route is in $file with x-requires $requires, and this boot has them, " +
                        "but the service does not serve it: remove it"
                !mounted && route in served ->
                    problems += "$route is marked x-requires $requires in $file but is served without " +
                        "${requires - present}: remove the mark"
            }
        }
        return problems
    }

    /** [drift] of the running [application] against the committed [openapi] file. */
    fun check(
        application: Application,
        openapi: File,
        present: Set<String> = emptySet(),
    ): List<String> = drift(served(application), documented(openapi), present, openapi.path)
}
