// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.pipeline.clients

import com.google.protobuf.util.JsonFormat
import io.ktor.client.HttpClient
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.http.encodeURLPathPart
import io.ktor.http.isSuccess
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.slf4j.LoggerFactory
import org.tatrman.docwh.pipeline.manifest.Mart
import org.tatrman.docwh.store.v1.Notebook

/**
 * Synchronizes the pack's marts into the warehouse at pack load. For each [Mart] of `marts.yaml`, `GET /notebooks/{id}`; a missing one is created (`POST /notebooks`, proto
 * [Notebook]: the id, the description as its display name, owner `pack:<pack>`, the mart's `visibility_roles`), and
 * every mart's profile is written (`PUT /notebooks/{id}/retrievalProfile`, proto `RetrievalProfile`): the pack is the
 * profile's source. An existing mart's ACL is left as it is (an operator may have changed it). Without this a fresh
 * warehouse refused every document's split: `POST /load/source → 404 notebook_not_found`. A create answered 409
 * `notebook/exists` is another pod's create that won the race (docwh-store never replaces a mart): the
 * mart is there, and its profile is written as for any existing one.
 *
 * The [RegistrySync] shape: [start] retries in the background (1 s doubling to 60 s), [State.PENDING], while
 * docwh-store is unreachable or answers a 5xx, 408, 429, 401 or 403; another 4xx (a profile the store refuses) is
 * final, [State.REFUSED]; no token is [State.DISABLED]. The dispatcher holds work until [State.SYNCED], and `/ready`
 * is 503 on REFUSED or DISABLED.
 */
class MartSync(
    private val http: HttpClient,
    private val storeBase: String,
    private val token: String,
    private val packName: String,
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

    /** One attempt over every mart; true when the outcome is final (synced or refused). */
    suspend fun syncOnce(marts: List<Mart>): Boolean {
        if (token.isBlank()) {
            state = State.DISABLED
            detail = "docwh.pipeline.store.service-token is not set"
            return true
        }
        val created = mutableListOf<String>()
        try {
            for (m in marts) {
                val path = "$storeBase/notebooks/${m.id.encodeURLPathPart()}"
                val got = http.get(path) { bearerAuth(token) }
                if (got.status == HttpStatusCode.NotFound) {
                    val notebook =
                        Notebook
                            .newBuilder()
                            .setId(m.id)
                            .setDisplayName(m.description.ifBlank { m.id })
                            .setOwnerUserId("pack:$packName")
                            .addAllVisibilityRoles(m.visibilityRoles)
                            .build()
                    val post =
                        http.post("$storeBase/notebooks") {
                            bearerAuth(token)
                            contentType(ContentType.Application.Json)
                            setBody(PRINTER.print(notebook))
                        }
                    when {
                        post.status.isSuccess() -> created += m.id
                        // Another pod's create won the race — the mart is there
                        post.status != HttpStatusCode.Conflict -> return failed("POST /notebooks (${m.id})", post)
                    }
                } else if (!got.status.isSuccess()) {
                    return failed("GET /notebooks/${m.id}", got)
                }
                val put =
                    http.put("$path/retrievalProfile") {
                        bearerAuth(token)
                        contentType(ContentType.Application.Json)
                        setBody(PRINTER.print(m.profile))
                    }
                if (!put.status.isSuccess()) return failed("PUT /notebooks/${m.id}/retrievalProfile", put)
            }
        } catch (e: Exception) {
            detail = "docwh-store unreachable: ${e.message?.lineSequence()?.first()}"
            answer = "unreachable"
            return false
        }
        state = State.SYNCED
        detail = "${marts.size} marts" + if (created.isEmpty()) "" else ", created ${created.joinToString()}"
        return true
    }

    /** A call the store answered with an error: PENDING (retried) or REFUSED by its status. */
    private suspend fun failed(
        call: String,
        response: HttpResponse,
    ): Boolean {
        answer = response.status.value.toString()
        detail = "$call → ${response.status.value}: ${response.bodyAsText().take(500)}"
        if (response.status.value >= 500 || response.status in RETRY) return false
        state = State.REFUSED
        return true
    }

    fun start(
        scope: CoroutineScope,
        marts: List<Mart>,
    ): Job =
        scope.launch {
            var wait = 1_000L
            var logged: String? = null
            while (!syncOnce(marts)) {
                if (answer != logged) {
                    log.warn(
                        "the pack's marts are not in the warehouse yet ({}); retrying, up to every {} ms",
                        detail,
                        retryCap,
                    )
                    logged = answer
                } else {
                    log.debug("the pack's marts are not in the warehouse yet ({}); retrying in {} ms", detail, wait)
                }
                delay(wait)
                wait = (wait * 2).coerceAtMost(retryCap)
            }
            when (state) {
                State.SYNCED -> log.info("warehouse marts synced: {}", detail)
                State.DISABLED -> log.warn("the pack's marts are not sent to the warehouse: {}", detail)
                else -> log.error("the warehouse refused the pack's marts: {}", detail)
            }
        }

    private companion object {
        val log = LoggerFactory.getLogger(MartSync::class.java)
        val PRINTER: JsonFormat.Printer = JsonFormat.printer().omittingInsignificantWhitespace()
        val RETRY =
            setOf(
                HttpStatusCode.Unauthorized,
                HttpStatusCode.Forbidden,
                HttpStatusCode.RequestTimeout,
                HttpStatusCode.TooManyRequests,
            )
    }
}
