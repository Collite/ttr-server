// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.pipeline.grpc

import io.grpc.Context
import io.grpc.Contexts
import io.grpc.Metadata
import io.grpc.ServerCall
import io.grpc.ServerCallHandler
import io.grpc.ServerInterceptor
import java.security.MessageDigest

/**
 * Who may call the gRPC door's lifecycle writes. A call whose `authorization: Bearer <token>`
 * metadata is the pipeline's service token (`docwh.pipeline.store.service-token`; compared in constant time, as
 * [org.tatrman.docwh.pipeline.http.OperatorAuth]) runs with [SERVICE] true in its [Context]; every other call — no
 * metadata, another token, or no token configured (fail closed) — false. [PipelineServiceImpl] refuses `Reprocess`,
 * `ApproveJob`, `EvaluateJob`, `PromoteJob`, `AbortJob`, `PromoteRun`, `RetryStep` and `RetryPlan` without it; the
 * reads and `RegisterAsset` stay open, so connectors are unchanged.
 */
class ServiceTokenInterceptor(
    token: String,
) : ServerInterceptor {
    private val expected = token.takeIf { it.isNotBlank() }?.toByteArray()

    override fun <ReqT, RespT> interceptCall(
        call: ServerCall<ReqT, RespT>,
        headers: Metadata,
        next: ServerCallHandler<ReqT, RespT>,
    ): ServerCall.Listener<ReqT> {
        val bearer =
            headers
                .get(AUTHORIZATION)
                ?.trim()
                ?.takeIf { it.startsWith(BEARER, ignoreCase = true) }
                ?.substring(BEARER.length)
                ?.trim()
        val service = expected != null && bearer != null && MessageDigest.isEqual(expected, bearer.toByteArray())
        return Contexts.interceptCall(Context.current().withValue(SERVICE, service), call, headers, next)
    }

    companion object {
        /** Whether the current call carries the service token (false outside an intercepted call). */
        val SERVICE: Context.Key<Boolean> = Context.keyWithDefault("docwh.pipeline.service-token", false)
        private val AUTHORIZATION: Metadata.Key<String> =
            Metadata.Key.of(
                "authorization",
                Metadata.ASCII_STRING_MARSHALLER,
            )
        private const val BEARER = "Bearer "
    }
}
