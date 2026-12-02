// SPDX-License-Identifier: Apache-2.0
package org.tatrman.metadata.refresh

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.withCharset
import io.ktor.server.application.createRouteScopedPlugin
import io.ktor.server.application.hooks.ResponseBodyReadyForSend
import io.ktor.server.application.install
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.post
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

// Ktor omits the charset for negotiated JSON. Keep the refresh endpoint's
// existing header while leaving serialization to the application's converter.
private val RefreshJsonCharset =
    createRouteScopedPlugin("RefreshJsonCharset") {
        on(ResponseBodyReadyForSend) { call, body ->
            val hasContentType = call.response.headers.contains(HttpHeaders.ContentType)
            if (body.contentType == ContentType.Application.Json && !hasContentType) {
                val jsonUtf8 = ContentType.Application.Json.withCharset(Charsets.UTF_8)
                call.response.header(HttpHeaders.ContentType, jsonUtf8.toString())
            }
        }
    }

/** Unauthenticated synchronous refresh (DF decision); HTTP and RPC share captured outcomes. */
internal fun Route.metadataRefreshRoutes(refresher: GuardedRefresher) {
    post("/refresh") {
        val outcome =
            refresher.refreshOutcome(
                call.request.queryParameters["source_id"].orEmpty(),
                true,
                call.request.queryParameters["branch"].orEmpty(),
            )
        val results = outcome.results
        val snap = outcome.snapshot
        val body =
            buildJsonObject {
                putOps(outcome)
                put("status", outcome.status)
                putJsonArray("errors") {
                    outcome.lastAttempt
                        ?.errors
                        .orEmpty()
                        .forEach { add(it) }
                }
                putJsonArray("warnings") {
                    outcome.lastAttempt
                        ?.warnings
                        .orEmpty()
                        .forEach { add(it) }
                }
                put("model_files", outcome.lastAttempt?.modelFiles ?: 0)
                putJsonArray("ignored_files") {
                    outcome.lastAttempt
                        ?.ignoredFiles
                        .orEmpty()
                        .forEach { add(it) }
                }
                put("model_version", JsonPrimitive(snap?.model?.version?.value ?: ""))
                put("swapped", JsonPrimitive(results.any { it.snapshotSwapped }))
                putJsonArray("sources") {
                    results.forEach { r ->
                        add(
                            buildJsonObject {
                                put("source_id", JsonPrimitive(r.sourceId))
                                put("success", JsonPrimitive(r.success))
                                if (r.errorMessage.isNotEmpty()) {
                                    put("error", JsonPrimitive(r.errorMessage))
                                }
                            },
                        )
                    }
                }
            }
        call.respond(HttpStatusCode.fromValue(outcome.httpStatus), body)
    }.install(RefreshJsonCharset)
}
