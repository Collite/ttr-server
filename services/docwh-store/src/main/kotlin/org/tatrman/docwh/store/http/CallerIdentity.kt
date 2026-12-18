// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.http

import io.ktor.http.HttpHeaders
import io.ktor.server.application.ApplicationCall
import org.tatrman.docwh.store.service.ReadScope
import java.security.MessageDigest

/**
 * Who a call comes from. The pipeline's service identity — docwh-pipeline, `docproc`,
 * `docproc-llm` — presents `Authorization: Bearer <docwh.store.service-token>`: it may read across marts, and only it
 * may call the DX writes (`/load/annotations`, `/load/supersede`, `/load/lemmas`, `/load/types`, the v2
 * `/load/source`). Every other caller is OBO (the bearer `docwh-mcp` forwards) and must name its mart. The identity is
 * POSITIVE: a missing or different bearer is never the service (an absence must not become a
 * service identity), and with no token configured there is no service identity at all, so every read names a mart
 * and the DX writes are closed.
 *
 * The store validates no OBO token itself yet (the RLS edge is `docwh-mcp`'s; the store does not enforce it yet).
 */
class CallerIdentity(
    serviceToken: String?,
) {
    private val token: ByteArray? = serviceToken?.takeIf { it.isNotBlank() }?.toByteArray()

    fun isService(call: ApplicationCall): Boolean {
        val expected = token ?: return false
        val header = call.request.headers[HttpHeaders.Authorization] ?: return false
        if (!header.startsWith(BEARER)) return false
        return MessageDigest.isEqual(header.removePrefix(BEARER).trim().toByteArray(), expected)
    }

    /** The read's scope: the named mart; no mart for the service identity; null (a 400) for an OBO caller naming none. */
    fun scope(
        call: ApplicationCall,
        notebookId: String?,
    ): ReadScope? =
        when {
            !notebookId.isNullOrBlank() -> ReadScope.Mart(notebookId)
            isService(call) -> ReadScope.Service
            else -> null
        }

    private companion object {
        const val BEARER = "Bearer "
    }
}
