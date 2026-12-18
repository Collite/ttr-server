// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.http

import io.ktor.http.HttpStatusCode
import io.ktor.server.application.call
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.post
import org.tatrman.docwh.store.service.LemmaService
import org.tatrman.docwh.store.service.PageEmbeddingService

/**
 * Ops/admin surface. `/admin/backfillEmbeddings` embeds the legacy compiled pages without a vector
 * ([PageEmbeddingService]), proto `BackfillEmbeddingsResponse` with the WARNING [CHUNKS_NOT_EMBEDDED_CODE] in its
 * `messages` on every answer: the store embeds no chunks, so the pre-M3
 * recipe (sources flipped to PENDING, then a backfill) re-embeds nothing. It costs gateway calls, so like the other
 * admin writes it takes the service identity, a 401 otherwise. `/admin/embedSource/{id}` is 410
 * `embed/retired` — docwh-pipeline's `embed-chunks` family writes chunk vectors through `POST /load/vectors`, and a
 * re-embed is that family reprocessed.
 */
fun Route.adminRoutes(
    pages: PageEmbeddingService,
    identity: CallerIdentity,
) {
    post("/admin/backfillEmbeddings") {
        if (!call.serviceOrRefuse(identity, "/admin/backfillEmbeddings")) return@post
        val done = pages.backfillPages()
        call.respondDx(
            HttpStatusCode.OK,
            BackfillEmbeddingsResponseDto.serializer(),
            BackfillEmbeddingsResponseDto(
                done.embedded,
                done.skipped,
                listOf(
                    ResponseMessageDto(
                        severity = "WARNING",
                        code = CHUNKS_NOT_EMBEDDED_CODE,
                        humanMessage = CHUNKS_NOT_EMBEDDED,
                    ),
                ),
            ),
        )
    }
    post("/admin/embedSource/{id}") {
        call.respond(
            HttpStatusCode.Gone,
            ErrorDto(
                "embed/retired",
                "docwh-store embeds no chunks: docwh-pipeline's embed-chunks family writes their vectors " +
                    "(POST /load/vectors); reprocess it to re-embed",
            ),
        )
    }
}

/**
 * `POST /admin/backfillLemmas {notebookId?, limit, unlabeledAs?, relemmatize?, runId?}`: Czech lemmas for the units
 * that have none (with `relemmatize`, for those that have some too), through nlp ([LemmaService]).
 * It takes the service identity (a 401 otherwise); 409 `lemmas/nlp-unavailable` where
 * `docwh.store.nlp.grpc` is empty.
 */
fun Route.lemmaAdminRoutes(
    lemmas: LemmaService,
    identity: CallerIdentity,
) {
    post("/admin/backfillLemmas") {
        if (!call.serviceOrRefuse(identity, "POST /admin/backfillLemmas")) return@post
        val req = call.dxBody(BackfillLemmasRequestDto.serializer()) ?: return@post
        call.refusing {
            val r =
                lemmas.backfillLemmas(
                    req.notebookId.ifBlank { null },
                    req.limit.takeIf { it > 0 } ?: DEFAULT_LEMMA_LIMIT,
                    req.unlabeledAs.ifBlank { null },
                    req.relemmatize,
                    req.runId.ifBlank { null },
                )
            call.respondDx(
                HttpStatusCode.OK,
                BackfillLemmasResponseDto.serializer(),
                BackfillLemmasResponseDto(r.runId, r.lemmatized, r.failed, r.skipped),
            )
        }
    }
}

private const val DEFAULT_LEMMA_LIMIT = 500

const val CHUNKS_NOT_EMBEDDED_CODE = "embed/chunks-not-embedded"

const val CHUNKS_NOT_EMBEDDED =
    "chunks are not embedded here since docwh-store 0.11.11: reprocess docwh-pipeline's embed-chunks family"
