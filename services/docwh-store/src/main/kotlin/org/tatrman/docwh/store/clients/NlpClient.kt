// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.clients

import io.grpc.CallOptions
import io.grpc.ManagedChannel
import io.grpc.ManagedChannelBuilder
import io.grpc.Metadata
import io.grpc.kotlin.ClientCalls
import org.tatrman.docwh.store.corpus.WordLemmaAlignment
import org.tatrman.docwh.store.corpus.WordLemmaSlot
import org.tatrman.docwh.store.retrieval.QueryLemmaResult
import org.tatrman.docwh.store.retrieval.QueryLemmatizer
import org.tatrman.nlp.v1.BatchLemmatizeRequest
import org.tatrman.nlp.v1.NlpServiceGrpc
import java.util.concurrent.TimeUnit
import kotlin.time.Duration

/** Each input text's lemmas in token order, and who lemmatized them (`nlp:<engine>@<version>`). */
data class Lemmatized(
    val lemmas: List<List<String>>,
    val lemmatizer: String,
    val wordAlignments: List<WordLemmaAlignment> = emptyList(),
)

/**
 * nlp's lemmatizer (`docwh.store.nlp.grpc`; `org.tatrman.nlp.v1.NlpService.BatchLemmatize`, the gRPC
 * service contract — HTTP is only nlp's `/v1/analyze` and health). One call per batch, [deadline] each.
 */
interface NlpClient : AutoCloseable {
    suspend fun lemmatize(
        texts: List<String>,
        language: String,
        deadline: Duration,
        includeWordAlignment: Boolean = false,
    ): Lemmatized

    override fun close() {}
}

/**
 * The gRPC [NlpClient] over a plaintext in-cluster channel. `org.tatrman:server-proto` ships nlp's Java stubs only (no
 * grpc-kotlin `…GrpcKt`), so the call goes through grpc-kotlin's [ClientCalls] on the jar's own method descriptor —
 * no copy of nlp's proto here.
 */
class GrpcNlpClient(
    private val channel: ManagedChannel,
    private val ownsChannel: Boolean = false,
) : NlpClient {
    override suspend fun lemmatize(
        texts: List<String>,
        language: String,
        deadline: Duration,
        includeWordAlignment: Boolean,
    ): Lemmatized {
        val request =
            BatchLemmatizeRequest
                .newBuilder()
                .addAllTexts(texts)
                .setLanguage(language)
                .setIncludeWordAlignment(includeWordAlignment)
                .build()
        val response =
            ClientCalls.unaryRpc(
                channel,
                NlpServiceGrpc.getBatchLemmatizeMethod(),
                request,
                CallOptions.DEFAULT.withDeadlineAfter(deadline.inWholeMilliseconds, TimeUnit.MILLISECONDS),
                Metadata(),
            )
        check(response.resultsCount == texts.size) {
            "nlp returned ${response.resultsCount} lemma lists for ${texts.size} texts"
        }
        val engine =
            response.usedList.firstOrNull { it.op.equals("LEMMATIZE", ignoreCase = true) }
                ?: response.usedList.firstOrNull()
        val lemmatizer = engine?.let { "nlp:${it.engine}@${it.modelVersion.ifBlank { it.model }}" } ?: "nlp"
        val alignments =
            if (includeWordAlignment && response.wordAlignmentsCount == texts.size) {
                response.wordAlignmentsList.map { alignment ->
                    WordLemmaAlignment(
                        alignment.version,
                        alignment.contentHash,
                        alignment.slotsList.map { slot ->
                            WordLemmaSlot(slot.start, slot.end, slot.lemma.takeIf { slot.hasLemma() })
                        },
                    )
                }
            } else {
                emptyList()
            }
        return Lemmatized(response.resultsList.map { it.lemmasList.toList() }, lemmatizer, alignments)
    }

    override fun close() {
        if (ownsChannel) channel.shutdown().awaitTermination(5, TimeUnit.SECONDS)
    }

    companion object {
        /** A client on its own plaintext channel to `host:port`. */
        fun of(target: String): GrpcNlpClient =
            GrpcNlpClient(ManagedChannelBuilder.forTarget(target).usePlaintext().build(), ownsChannel = true)
    }
}

/** The question's Czech lemmas, for matching the lemmas of Czech units (keyword recall). */
class NlpQueryLemmatizer(
    private val nlp: NlpClient,
    private val deadline: Duration,
) : QueryLemmatizer {
    override suspend fun lemmas(text: String): String? = nlp.lemmatize(listOf(text), CZECH, deadline).rawQueryLemmas()

    override suspend fun forMatches(text: String): QueryLemmaResult {
        val result = nlp.lemmatize(listOf(text), CZECH, deadline, includeWordAlignment = true)
        return QueryLemmaResult(result.rawQueryLemmas(), result.wordAlignments.firstOrNull())
    }

    private fun Lemmatized.rawQueryLemmas(): String? =
        lemmas
            .firstOrNull()
            ?.joinToString(" ")
            ?.ifBlank { null }

    companion object {
        const val CZECH = "cs"
    }
}
