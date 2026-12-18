// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.pipeline.auth

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.time.Instant

/** A resolved bearer identity. [toString] never prints [bearer], so logging an identity does not leak the token. */
data class CallerIdentity(
    val userId: String,
    val tenantId: String,
    val bearer: String,
    val roles: List<String> = emptyList(),
) {
    override fun toString(): String =
        "CallerIdentity(userId=$userId, tenantId=$tenantId, bearer=<redacted>, roles=$roles)"
}

/**
 * Resolve only the bearer identity. The Pipeline operator routes enforce roles and mart visibility.
 *
 * Signed mode is the default: a token is accepted only when [signatureVerifier] verifies it, and without a verifier
 * every bearer is refused. Fixture mode (`verifySignature = false`) decodes bearers without verifying them. It must be
 * chosen explicitly and is meant for local tests only.
 */
class BearerAuthenticator(
    private val tenantClaim: String = "tenant",
    private val defaultTenant: String = "default",
    private val verifySignature: Boolean = true,
    private val signatureVerifier: JwtSignatureVerifier? = null,
    private val now: () -> Instant = Instant::now,
) {
    fun authenticate(authorizationHeader: String?): CallerIdentity? {
        val fields = authorizationHeader?.trim()?.split(' ')?.filter(String::isNotEmpty) ?: return null
        if (fields.size != 2 || !fields.first().equals("Bearer", ignoreCase = true)) return null

        val token = fields[1]
        val segments = token.split('.')
        if (segments.size < 2) return null
        val time = now().epochSecond
        val claims =
            if (verifySignature) {
                signatureVerifier?.verify(token, time)
            } else {
                fixtureClaims(segments[1], time)
            } ?: return null
        val subject = runCatching { claims.claim("sub") }.getOrNull() ?: return null
        val tenant = runCatching { claims.claim(tenantClaim) ?: defaultTenant }.getOrNull() ?: return null
        val roles =
            runCatching {
                claims["realm_access"]
                    ?.jsonObject
                    ?.get(
                        "roles",
                    )?.jsonArray
                    ?.mapNotNull { it.jsonPrimitive.contentOrNull }
            }.getOrNull().orEmpty()
        return CallerIdentity(subject, tenant, token, roles)
    }

    private fun fixtureClaims(
        payload: String,
        now: Long,
    ): JsonObject? =
        runCatching {
            val claims = decodeJwtObject(payload)
            val expiration = claims["exp"]?.jsonPrimitive?.longOrNull
            claims.takeIf { expiration == null || expiration > now }
        }.getOrNull()
}
