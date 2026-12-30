// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.bundle

import org.tatrman.automation.EndOfMemory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.tatrman.automation.api.AutomationException
import org.tatrman.automation.api.ErrorCode
import org.tatrman.automation.identity.Caller
import org.tatrman.automation.identity.TokenKind
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.UUID
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext

@Serializable
data class PreviewPerson(
    val issuer: String,
    val subject: String,
)

@Serializable
data class ChangePreviewProof(
    val changeId: String,
    val repositoryId: String,
    val fullRef: String,
    val head: String,
    val entitlementRevision: Long,
)

@Serializable
private data class ChangePreviewRequest(
    val repositoryId: String,
    val fullRef: String,
    val person: PreviewPerson? = null,
    val expectedHead: String? = null,
    val expectedChangeId: String? = null,
    val expectedRevision: Long? = null,
)

/** Only the answer to a question without a person has it. */
@Serializable
private data class ChangePreviewCreator(
    val creator: PreviewPerson? = null,
)

fun interface ChangePreviewAuthority {
    fun authorize(
        person: PreviewPerson,
        fullRef: String,
        expected: ChangePreviewProof?,
    ): ChangePreviewProof

    /** The person who made the Change of [fullRef] and may preview it, and the proof: for a service that asks for them. */
    fun creatorOf(fullRef: String): SharedPreview = previewUnavailable()
}

internal val changeBranch = Regex("model/[a-z0-9]+(?:-[a-z0-9]+)*/[1-9][0-9]*")
internal val fullCommit = Regex("[a-f0-9]{40}")

internal fun Caller.previewPerson(): PreviewPerson? =
    issuer?.takeIf { it.isNotBlank() && kind == TokenKind.PERSON }?.let { PreviewPerson(it, sub) }

internal fun previewForbidden(): Nothing =
    throw AutomationException(ErrorCode.REFRESH_FORBIDDEN, "change preview is not available to this caller")

internal fun previewChanged(): Nothing =
    throw AutomationException(ErrorCode.CHANGE_HEAD_CHANGED, "the authorized Change binding changed")

internal fun previewUnavailable(): Nothing =
    throw AutomationException(ErrorCode.CHANGE_AUTHORITY_UNAVAILABLE, "change preview authority is unavailable")

/** D-301. The service token identifies Automation. Only the verified person's issuer and subject cross this seam. */
class StudioChangePreviewAuthority(
    private val endpoint: URI,
    private val repositoryId: String,
    private val serviceToken: suspend () -> String,
    private val timeout: Duration = Duration.ofSeconds(7),
    tlsContext: SSLContext? = null,
    private val http: HttpClient =
        HttpClient
            .newBuilder()
            .connectTimeout(timeout)
            .apply { tlsContext?.let { sslContext(it) } }
            .build(),
) : ChangePreviewAuthority {
    override fun authorize(
        person: PreviewPerson,
        fullRef: String,
        expected: ChangePreviewProof?,
    ): ChangePreviewProof {
        val proof =
            proofOf(
                ask(
                    ChangePreviewRequest(
                        repositoryId,
                        fullRef,
                        person,
                        expected?.head,
                        expected?.changeId,
                        expected?.entitlementRevision,
                    ),
                ),
                fullRef,
            )
        if (expected != null && proof != expected) previewChanged()
        return proof
    }

    override fun creatorOf(fullRef: String): SharedPreview {
        val answer = ask(ChangePreviewRequest(repositoryId, fullRef))
        val proof = proofOf(answer, fullRef)
        val creator =
            read<ChangePreviewCreator>(answer).creator?.takeIf { it.issuer.isNotBlank() && it.subject.isNotBlank() }
        return SharedPreview(creator ?: previewForbidden(), proof)
    }

    private fun ask(question: ChangePreviewRequest): String {
        val start = System.nanoTime()
        val response =
            try {
                val token =
                    runBlocking { withTimeoutOrNull(timeout.toMillis()) { serviceToken() } } ?: previewUnavailable()
                val remaining = timeout.minusNanos(System.nanoTime() - start)
                if (remaining.isZero || remaining.isNegative) previewUnavailable()
                val request =
                    HttpRequest
                        .newBuilder(endpoint)
                        .timeout(remaining)
                        .header("Authorization", "Bearer $token")
                        .header("Content-Type", "application/json")
                        .POST(
                            HttpRequest.BodyPublishers.ofString(Json.encodeToString(question)),
                        ).build()
                val pending = http.sendAsync(request, HttpResponse.BodyHandlers.ofString())
                try {
                    pending.get(remaining.toNanos(), TimeUnit.NANOSECONDS)
                } finally {
                    if (!pending.isDone) pending.cancel(true)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                previewUnavailable()
            } catch (e: Exception) {
                EndOfMemory.tell(e)
                previewUnavailable()
            }
        when (response.statusCode()) {
            200 -> Unit
            403 -> previewForbidden()
            409 -> previewChanged()
            else -> previewUnavailable()
        }
        return response.body()
    }

    private inline fun <reified T> read(answer: String): T =
        try {
            answers.decodeFromString<T>(answer)
        } catch (_: IllegalArgumentException) {
            previewUnavailable()
        }

    private fun proofOf(
        answer: String,
        fullRef: String,
    ): ChangePreviewProof {
        val proof = read<ChangePreviewProof>(answer)
        val id = runCatching { UUID.fromString(proof.changeId).toString() }.getOrNull()
        if (proof.repositoryId != repositoryId ||
            proof.fullRef != fullRef ||
            proof.changeId != id ||
            !fullCommit.matches(proof.head) ||
            proof.entitlementRevision <= 0
        ) {
            previewUnavailable()
        }
        return proof
    }

    private companion object {
        /** A field of the answer that is not known here is passed over. */
        val answers = Json { ignoreUnknownKeys = true }
    }
}
