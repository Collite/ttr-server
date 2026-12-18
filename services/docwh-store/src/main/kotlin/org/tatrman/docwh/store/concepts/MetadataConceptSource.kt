// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.concepts

import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.parameter
import io.ktor.client.statement.bodyAsText
import io.ktor.http.isSuccess
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.tatrman.docwh.store.corpus.ConceptStatus

/**
 * The metadata concept source: metadata's `GET {baseUrl}/v1/cn/concepts?snapshot=&page=`, paged by `next_page`.
 * The first page names the snapshot when none is asked for, and every later page asks for that one, so a model
 * promoted mid-read cannot mix two snapshots. Behind `docwh.store.concepts.source = metadata`; the endpoint does not
 * exist yet (checked on ttr-server master 2026-10-30), so only a WireMock spec runs it.
 */
class MetadataConceptSource(
    private val http: HttpClient,
    private val baseUrl: String,
) : ConceptSource {
    override suspend fun snapshot(snapshotId: String?): ConceptSnapshot {
        var snapshot = snapshotId
        var page: String? = null
        val concepts = mutableListOf<SourcedConcept>()
        do {
            val res =
                try {
                    http.get("${baseUrl.trimEnd('/')}/v1/cn/concepts") {
                        snapshot?.let { parameter("snapshot", it) }
                        page?.let { parameter("page", it) }
                    }
                } catch (e: Exception) {
                    throw ConceptSourceException("metadata at $baseUrl is unreachable: ${e.message}", e)
                }
            if (!res.status.isSuccess()) {
                throw ConceptSourceException("metadata GET /v1/cn/concepts answered ${res.status}")
            }
            val body =
                try {
                    JSON.decodeFromString(PageDto.serializer(), res.bodyAsText())
                } catch (e: Exception) {
                    throw ConceptSourceException("metadata's /v1/cn/concepts page does not decode: ${e.message}", e)
                }
            if (snapshot != null && body.snapshotId != snapshot) {
                throw ConceptSourceException("metadata served snapshot ${body.snapshotId}, not $snapshot")
            }
            snapshot = body.snapshotId
            concepts +=
                body.concepts.map {
                    SourcedConcept(
                        qname = it.qname,
                        kind = it.kind,
                        labels = it.labels,
                        status = if (it.status == "candidate") ConceptStatus.CANDIDATE else ConceptStatus.PROMOTED,
                        isA = it.isA,
                        involves = it.involves,
                    )
                }
            page = body.nextPage?.takeIf { it.isNotBlank() }
        } while (page != null)
        return ConceptSnapshot(requireNotNull(snapshot), concepts)
    }

    @Serializable
    private data class PageDto(
        @SerialName("snapshot_id") val snapshotId: String,
        val concepts: List<ConceptDto> = emptyList(),
        @SerialName("next_page") val nextPage: String? = null,
    )

    @Serializable
    private data class ConceptDto(
        val qname: String,
        val kind: String = "",
        val labels: Map<String, String> = emptyMap(),
        val status: String = "promoted",
        @SerialName("is_a") val isA: List<String> = emptyList(),
        val involves: List<String> = emptyList(),
    )

    private companion object {
        val JSON = Json { ignoreUnknownKeys = true }
    }
}
