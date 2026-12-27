// SPDX-License-Identifier: Apache-2.0
package org.tatrman.resolver.health

import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.tatrman.lexicon.transport.LexiconStatus
import org.tatrman.resolver.registry.LexiconArchiveRegistrySource

/**
 * `/health`, `/ready` and `/status`.
 *
 * With a lexicon archive configured, `/ready` answers 503 until the first archive has loaded once: before that the
 * vocabulary is empty and the answers are wrong. A later failed read does not take it back, and a further archive that
 * is missing costs its own words only; `/status` names both. With no archive configured the vocabulary is empty by
 * choice, and the service is ready. Both read memory only.
 */
fun Route.healthRoutes(
    grpcPort: Int,
    lexicon: LexiconArchiveRegistrySource?,
) {
    get("/health") { call.respondJson(buildJsonObject { put("status", "UP") }) }
    get("/ready") {
        val status = lexicon?.status()
        if (status == null || status.loaded) {
            call.respondJson(buildJsonObject { put("status", "UP") })
        } else {
            val why = status.failing.joinToString("; ") { "${it.archive}: ${it.reason}" }.ifEmpty { "not read yet" }
            call.respondJson(
                buildJsonObject {
                    put("status", "NOT_READY")
                    put("reason", "the lexicon archive has not loaded: $why")
                },
                HttpStatusCode.ServiceUnavailable,
            )
        }
    }
    get("/status") {
        call.respondJson(
            buildJsonObject {
                put("service", "resolver")
                put("grpc_port", grpcPort)
                put("llm", false) // RS-23: ZERO LLM — the door line is the determinism line
                val status = lexicon?.status() ?: LexiconStatus()
                put("lexicon", status.toJson { put("entity_types", lexicon?.entityTypes() ?: 0) })
            },
        )
    }
}

private suspend fun ApplicationCall.respondJson(
    body: JsonObject,
    status: HttpStatusCode = HttpStatusCode.OK,
) = respondText(body.toString(), ContentType.Application.Json, status)
