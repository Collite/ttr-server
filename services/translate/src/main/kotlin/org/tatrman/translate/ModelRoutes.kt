// SPDX-License-Identifier: Apache-2.0
package org.tatrman.translate

import io.ktor.http.HttpStatusCode
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import org.tatrman.translate.model.MetadataServiceModelHandleProvider
import org.tatrman.translate.model.ModelHandleProvider

/** The routes about the model translate serves: `/ready`, `/status` and `POST /refresh`. */
internal fun Route.modelRoutes(
    modelProvider: ModelHandleProvider,
    grpcPort: Int,
) {
    get("/ready") {
        // In fixture mode there is no metadata provider, so the fixture IS the intended model → ready.
        // With the metadata provider we are only ready once the first snapshot has loaded; until then
        // current() returns the boot fixture and real schema objects won't resolve, so report 503.
        val metadataProvider = modelProvider as? MetadataServiceModelHandleProvider
        val ready = metadataProvider == null || metadataProvider.lastSuccessfulRefreshTimestamp() != null
        call.respond(
            if (ready) HttpStatusCode.OK else HttpStatusCode.ServiceUnavailable,
            buildJsonObject {
                put("status", JsonPrimitive(if (ready) "UP" else "OUT_OF_SERVICE"))
                put("model_version", JsonPrimitive(modelProvider.current().currentVersion()))
                if (!ready) put("reason", JsonPrimitive(notReadyReason(metadataProvider)))
            },
        )
    }
    get("/status") {
        val handle = modelProvider.current()
        val erEntityCount = handle.entities(org.tatrman.plan.v1.SchemaCode.ER, "entity").size
        val erRelationCount = handle.relations().size
        val savedQueryCount = handle.savedQueries(org.tatrman.plan.v1.SchemaCode.OBJ, "query").size
        val metadataProvider = modelProvider as? MetadataServiceModelHandleProvider
        val lastRefreshTs = metadataProvider?.lastSuccessfulRefreshTimestamp()
        val unparsed = metadataProvider?.unparsedQueries().orEmpty()
        call.respond(
            buildJsonObject {
                put("service", JsonPrimitive("translate"))
                put("model_version", JsonPrimitive(handle.currentVersion()))
                put("grpc_port", JsonPrimitive(grpcPort))
                put("er_entity_count", JsonPrimitive(erEntityCount))
                put("er_relation_count", JsonPrimitive(erRelationCount))
                put("saved_query_count", JsonPrimitive(savedQueryCount))
                // The model was taken before Metadata had parsed every stored query (the limit ran out).
                put("model_taken_unparsed", JsonPrimitive(unparsed.isNotEmpty()))
                put("unparsed_query_count", JsonPrimitive(unparsed.size))
                // Metadata offers a newer model and is still parsing its stored queries.
                put("waiting_for_parse", JsonPrimitive(metadataProvider?.waitingForParse() ?: false))
                lastRefreshTs?.let { put("last_successful_refresh_timestamp", JsonPrimitive(it)) }
            },
        )
    }
    // Unauthenticated, cluster-internal (see DF decision: /refresh has no auth). Forces an
    // immediate metadata re-poll instead of waiting for the next ~60s tick, so a fresh model
    // version propagates into the plans the translator emits (which is how query-runner learns
    // to invalidate its compiled-plan cache). Golem's /v2/refresh calls this after refreshing
    // metadata and before clearing query-runner.
    post("/refresh") {
        val provider = modelProvider as? MetadataServiceModelHandleProvider
        if (provider == null) {
            call.respond(
                buildJsonObject {
                    put("status", JsonPrimitive("ok"))
                    put("model_version", JsonPrimitive(modelProvider.current().currentVersion()))
                    put("detail", JsonPrimitive("fixture mode; nothing to refresh"))
                },
            )
            return@post
        }
        runCatching { provider.refreshOnce() }.fold(
            onSuccess = { outcome ->
                val waiting = outcome == MetadataServiceModelHandleProvider.Outcome.WAITING
                call.respond(
                    if (waiting) HttpStatusCode.Accepted else HttpStatusCode.OK,
                    buildJsonObject {
                        // waiting: Metadata is still parsing the new model's stored queries; the model named
                        // here is the one served so far, and the new one follows without another call.
                        put("status", JsonPrimitive(if (waiting) "waiting" else "ok"))
                        put("model_version", JsonPrimitive(modelProvider.current().currentVersion()))
                        provider.lastSuccessfulRefreshTimestamp()?.let {
                            put("last_successful_refresh_timestamp", JsonPrimitive(it))
                        }
                    },
                )
            },
            onFailure = { ex ->
                call.respond(
                    HttpStatusCode.BadGateway,
                    buildJsonObject {
                        put("status", JsonPrimitive("failed"))
                        put("error", JsonPrimitive(ex.message ?: ex.toString()))
                    },
                )
            },
        )
    }
}

private fun notReadyReason(provider: MetadataServiceModelHandleProvider?): String =
    if (provider?.waitingForParse() == true) {
        "metadata has not parsed the model's stored queries yet; serving boot fixture"
    } else {
        "metadata not yet loaded; serving boot fixture"
    }
