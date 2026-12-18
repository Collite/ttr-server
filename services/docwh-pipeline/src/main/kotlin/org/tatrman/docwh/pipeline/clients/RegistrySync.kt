// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.pipeline.clients

import io.ktor.client.HttpClient
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.slf4j.LoggerFactory
import org.tatrman.docwh.pipeline.manifest.TypeRegistry

/** proto `org.tatrman.docwh.store.v1.AnnotationType` as docwh-store's REST surface reads it (`tier` by enum name). */
@Serializable
internal data class AnnotationTypeBody(
    val key: String,
    val tier: String,
    val schemaJson: String,
    val unitLevel: String,
    val feedsRecords: Boolean = false,
    val version: String,
)

/** proto `LoadTypesRequest` (`POST /load/types`). */
@Serializable
internal data class LoadTypesBody(
    val version: String,
    val types: List<AnnotationTypeBody>,
)

/**
 * The pack's types into the warehouse at pack load: `POST /load/types {version, types}` with the
 * pipeline's service identity (`Authorization: Bearer <docwh.pipeline.store.service-token>`). Only the
 * pack's entries go: docwh-store holds the engine set itself (it upserts `EngineTypes` at boot) and refuses an engine
 * key on this route. docwh-store validates every annotation payload against its copy, so until this lands a load of
 * a pack type is refused there — the dispatcher must not send work before [state] is [State.SYNCED].
 *
 * [start] retries in the background (1 s doubling to 60 s), state [State.PENDING], while docwh-store is unreachable or
 * answers a 5xx, 408, 429, or a 401/403 — a token rotation where this pod booted before docwh-store reloaded the
 * token recovers (docproc count a store 401 as transient) — with one WARN per change of the
 * answer, not per attempt. Any other 4xx (400/409/422: a registry the warehouse refuses) is final: [State.REFUSED],
 * an ERROR, and `/ready` is 503 while the pack has pack types. No token configured = [State.DISABLED], with a WARN:
 * nothing is sent (and `/ready` is 503 the same way).
 */
class RegistrySync(
    private val http: HttpClient,
    private val storeBase: String,
    private val token: String,
    private val retryCap: Long = 60_000,
) {
    enum class State { PENDING, SYNCED, REFUSED, DISABLED }

    @Volatile
    var state: State = State.PENDING
        private set

    @Volatile
    var detail: String = ""
        private set

    /** The last attempt's answer, for the log's dedup: `unreachable` or the HTTP status. */
    private var answer: String = ""

    /** One attempt; true when the outcome is final (synced or refused). */
    suspend fun syncOnce(registry: TypeRegistry): Boolean {
        if (token.isBlank()) {
            state = State.DISABLED
            detail = "docwh.pipeline.store.service-token is not set"
            return true
        }
        val body =
            LoadTypesBody(
                registry.version,
                registry.packTypes.sortedBy { it.key }.map {
                    AnnotationTypeBody(
                        it.key,
                        it.tier.name,
                        it.schemaJson,
                        it.unitLevel,
                        it.feedsRecords,
                        registry.version,
                    )
                },
            )
        val response =
            try {
                http.post("$storeBase/load/types") {
                    bearerAuth(token)
                    contentType(ContentType.Application.Json)
                    setBody(JSON.encodeToString(LoadTypesBody.serializer(), body))
                }
            } catch (e: Exception) {
                detail = "docwh-store unreachable: ${e.message?.lineSequence()?.first()}"
                answer = "unreachable"
                return false
            }
        answer = response.status.value.toString()
        if (response.status.isSuccess()) {
            state = State.SYNCED
            detail = "${body.types.size} pack types as registry ${registry.version}"
            return true
        }
        detail = "POST /load/types → ${response.status.value}: ${response.bodyAsText().take(500)}"
        if (response.status.value >= 500 || response.status in RETRY) return false // still PENDING
        state = State.REFUSED
        return true
    }

    fun start(
        scope: CoroutineScope,
        registry: TypeRegistry,
    ): Job =
        scope.launch {
            var wait = 1_000L
            var logged: String? = null
            while (!syncOnce(registry)) {
                if (answer != logged) {
                    log.warn(
                        "the pack's types are not in the warehouse yet ({}); retrying, up to every {} ms",
                        detail,
                        retryCap,
                    )
                    logged = answer
                } else {
                    log.debug("the pack's types are not in the warehouse yet ({}); retrying in {} ms", detail, wait)
                }
                delay(wait)
                wait = (wait * 2).coerceAtMost(retryCap)
            }
            when (state) {
                State.SYNCED -> log.info("warehouse registry synced: {}", detail)
                State.DISABLED -> log.warn("the pack's types are not sent to the warehouse: {}", detail)
                else -> log.error("the warehouse refused the pack's types: {}", detail)
            }
        }

    private companion object {
        val log = LoggerFactory.getLogger(RegistrySync::class.java)
        val JSON = Json // a field at its default is absent
        val RETRY =
            setOf(
                HttpStatusCode.Unauthorized,
                HttpStatusCode.Forbidden,
                HttpStatusCode.RequestTimeout,
                HttpStatusCode.TooManyRequests,
            )
    }
}
