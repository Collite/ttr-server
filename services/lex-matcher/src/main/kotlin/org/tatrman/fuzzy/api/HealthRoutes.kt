// SPDX-License-Identifier: Apache-2.0
package org.tatrman.fuzzy.api

import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import org.tatrman.fuzzy.core.StringRepository
import org.tatrman.lexicon.transport.LexiconStatus

/**
 * `/health`, `/ready` and `/status`.
 *
 * `/ready` opens with the first catalog that a refresh publishes, also when the member vocabularies or the lexicon
 * archives are missing from it: each layer is served without the other. With an archive configured and neither layer ever
 * loaded there is nothing to serve, so it stays closed while the refresh loop tries again ([nothingToServe]). A later
 * failure keeps what was loaded and never closes it. `/status` says what is missing, since when and why. All three read memory only. [lexicon] is null when no archive is configured.
 */
fun Route.healthRoutes(
    repository: StringRepository,
    memberSource: String,
    refreshIntervalSeconds: Long,
    lexicon: (() -> LexiconStatus)?,
) {
    /** Not with an interval of 0: nothing would try again after the one refresh somebody asked for. */
    fun nothingToServe(): Boolean =
        refreshIntervalSeconds > 0 &&
            lexicon != null &&
            !lexicon().loaded &&
            repository.memberLayerStatus().loadedAt == null

    fun notReadyReason(): String? =
        when {
            !repository.isCatalogReady() -> "no catalog is loaded yet"
            nothingToServe() -> "neither the member vocabularies nor the lexicon archive have loaded; /status says why"
            else -> null
        }

    get("/health") {
        call.respondText("""{"status":"UP"}""", ContentType.Application.Json)
    }
    get("/ready") {
        val reason = notReadyReason()
        call.respondText(
            if (reason == null) """{"status":"UP"}""" else """{"status":"NOT_READY","reason":"$reason"}""",
            ContentType.Application.Json,
            if (reason == null) HttpStatusCode.OK else HttpStatusCode.ServiceUnavailable,
        )
    }
    get("/status") {
        val members = repository.memberLayerStatus()
        val body =
            buildJsonObject {
                put("service", "lex-matcher")
                put("ready", notReadyReason() == null)
                put("refresh_interval_seconds", refreshIntervalSeconds)
                put("last_refresh_at", members.refreshedAt?.toString() ?: "")
                put("last_refresh_error", members.refreshError)
                putJsonObject("members") {
                    put("source", memberSource)
                    put("state", if (members.loadedAt == null) "not_loaded" else "loaded")
                    put("loaded_at", members.loadedAt?.toString() ?: "")
                    put("failing_since", members.failingSince?.toString() ?: "")
                    put("vocabularies", members.vocabularies)
                    put("values", members.values)
                    putJsonArray("warnings") {
                        members.warnings.forEach {
                            addJsonObject {
                                put("code", it.code)
                                put("vocabulary", it.category)
                                put("message", it.message)
                            }
                        }
                    }
                }
                val archives = lexicon?.invoke() ?: LexiconStatus()
                put("lexicon", archives.toJson { put("targets", repository.declaredTargets()) })
                put("overlay_version", repository.layerVersions().overlayVersion ?: "")
            }
        call.respondText(body.toString(), ContentType.Application.Json)
    }
}
