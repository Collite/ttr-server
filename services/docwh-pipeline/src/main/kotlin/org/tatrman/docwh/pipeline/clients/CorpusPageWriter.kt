// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.pipeline.clients

import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import kotlinx.serialization.Serializable
import org.tatrman.docwh.pipeline.compile.EdgeDraft
import org.tatrman.docwh.pipeline.http.ProtoJson
import org.tatrman.docwh.pipeline.resolve.ResolvedPage
import org.tatrman.docwh.store.v1.ConceptRef
import org.tatrman.docwh.store.v1.LoadPage
import org.tatrman.docwh.store.v1.LoadPageLink
import org.tatrman.docwh.store.v1.LoadPagesRequest

/**
 * The docwh-pipeline → docwh-store page write path (store.proto's `LoadPagesRequest`; the
 * LoadApi is the only corpus writer). Sends compiled pages +
 * page↔page edges; docwh-store mints page ids, writes the pages, the
 * `DERIVED_FROM` provenance (page → source parts), the content edges, and the
 * mart membership, returning the page ids in draft order. With [loadKey] the write is idempotent by the key alone.
 * A repeat of the key writes nothing and is answered its first load's pages, whatever it drafts now — the
 * answer can differ in length from [resolved] (an empty [resolved] included), and is the key's pages. The compile keys
 * by its step, so a step writes its pages once, whatever its attempt.
 */
interface CorpusPageWriter {
    suspend fun writePages(
        notebookId: String,
        sourceId: Long,
        resolved: List<ResolvedPage>,
        edges: List<EdgeDraft>,
        loadKey: String = "",
    ): List<Long>
}

@Serializable
private data class LoadPagesResult(
    val pageIds: List<Long> = emptyList(),
)

class HttpCorpusPageWriter(
    private val http: HttpClient,
    private val baseUrl: String,
    private val token: String = "",
) : CorpusPageWriter {
    override suspend fun writePages(
        notebookId: String,
        sourceId: Long,
        resolved: List<ResolvedPage>,
        edges: List<EdgeDraft>,
        loadKey: String,
    ): List<Long> {
        if (resolved.isEmpty() && loadKey.isEmpty()) return emptyList()
        val body =
            LoadPagesRequest
                .newBuilder()
                .setNotebookId(notebookId)
                .setSourceId(sourceId)
                .setLoadKey(loadKey)
                .addAllPages(
                    resolved.map { rp ->
                        val d = rp.draft
                        LoadPage
                            .newBuilder()
                            .setLocalId(d.localId)
                            .setKind(d.kind.name)
                            .setTitle(d.title)
                            .setContentMd(d.contentMd)
                            .addAllDerivedFromParts(d.derivedFromParts)
                            .apply {
                                d.conceptRef?.let {
                                    setConceptRef(
                                        ConceptRef
                                            .newBuilder()
                                            .setEntityType(it.entityType)
                                            .setEntityId(it.entityId)
                                            .setDisplayLabel(it.displayLabel)
                                            .setMetadataQname(it.metadataQname),
                                    )
                                }
                            }.build()
                    },
                ).addAllLinks(
                    edges.map {
                        LoadPageLink
                            .newBuilder()
                            .setFromLocalId(it.fromLocalId)
                            .setToLocalId(it.toLocalId)
                            .setEdgeKind(it.kind.name)
                            .apply { it.toPageId?.let(::setToPageId) }
                            .build()
                    },
                ).build()
        val resp: HttpResponse =
            http.post("$baseUrl/load/pages") {
                if (token.isNotBlank()) bearerAuth(token)
                contentType(ContentType.Application.Json)
                setBody(ProtoJson.print(body))
            }
        require(resp.status.isSuccess()) { "LoadApi /load/pages failed: ${resp.status}" }
        return resp.body<LoadPagesResult>().pageIds
    }
}
