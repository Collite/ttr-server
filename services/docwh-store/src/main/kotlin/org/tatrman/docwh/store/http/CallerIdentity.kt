// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.http

import com.auth0.jwt.JWT
import com.auth0.jwt.exceptions.JWTDecodeException
import com.typesafe.config.Config
import io.ktor.http.HttpHeaders
import io.ktor.server.application.ApplicationCall
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.tatrman.docwh.store.service.NotebookListScope
import org.tatrman.docwh.store.service.ReadScope
import org.tatrman.mcp.identity.BearerVerifier
import org.tatrman.mcp.identity.HttpJwksKeySource
import org.tatrman.mcp.identity.IdentityResolver
import org.tatrman.mcp.identity.JwksBearerVerifier
import org.tatrman.mcp.identity.RsaKeySource
import org.tatrman.mcp.identity.Verification
import java.security.MessageDigest

/**
 * Who a call comes from. The pipeline's service identity — docwh-pipeline, `docproc`,
 * `docproc-llm` — presents `Authorization: Bearer <docwh.store.service-token>`: it may read across marts, and only it
 * may call the DX writes (`/load/annotations`, `/load/supersede`, `/load/lemmas`, `/load/types`, the v2
 * `/load/source`). The service identity requires a match with the configured, nonblank service token.
 *
 * Notebook discovery verifies the OBO bearer here. Named reads still use the mart scope supplied by the RLS edge.
 */
class CallerIdentity(
    serviceToken: String?,
    private val notebookVerifier: BearerVerifier? = null,
) {
    private val token: ByteArray? = serviceToken?.takeIf { it.isNotBlank() }?.toByteArray()

    fun isService(call: ApplicationCall): Boolean {
        val expected = token ?: return false
        val header = call.request.headers[HttpHeaders.Authorization] ?: return false
        if (!header.startsWith(BEARER)) return false
        return MessageDigest.isEqual(header.removePrefix(BEARER).trim().toByteArray(), expected)
    }

    suspend fun notebookListScope(call: ApplicationCall): NotebookListScope? {
        val authorizationHeaders = call.request.headers.getAll(HttpHeaders.Authorization)
        val authorization = authorizationHeaders?.singleOrNull() ?: return null
        if (isService(call)) return NotebookListScope.Service
        val verifier = notebookVerifier ?: return null
        val bearer = IdentityResolver.bearerTokenOf(authorization) ?: return null
        // The verifier may fetch the realm's keys.
        if (withContext(Dispatchers.IO) { verifier.verify(bearer) } != Verification.Valid) return null
        return try {
            val jwt = JWT.decode(bearer)
            val subject = jwt.getClaim("sub").asString()?.takeIf { it.isNotBlank() } ?: return null
            val realmClaim = jwt.getClaim("realm_access")
            val realm = if (realmClaim.isMissing) emptyMap() else realmClaim.asMap() ?: return null
            val realmRoles = realm.getOrDefault("roles", emptyList<String>()) as? List<*> ?: return null
            val flatClaim = jwt.getClaim("roles")
            val flatRoles = if (flatClaim.isMissing) emptyList() else flatClaim.asList(Any::class.java) ?: return null
            val roles = (realmRoles + flatRoles).map { it as? String ?: return null }
            NotebookListScope.User(subject, roles.filter(String::isNotBlank).toSet())
        } catch (_: JWTDecodeException) {
            null
        }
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

    companion object {
        private const val BEARER = "Bearer "

        internal fun fromConfig(
            config: Config,
            keySource: (String) -> RsaKeySource = { HttpJwksKeySource.scoped(it) },
        ): CallerIdentity {
            fun value(path: String) = if (config.hasPath(path)) config.getString(path) else ""
            val serviceToken = value("docwh.store.service-token")
            val issuer = value("docwh.store.auth.keycloak-issuer").trim()
            val audience = value("docwh.store.auth.audience").trim()
            if (issuer.isEmpty() || audience.isEmpty()) return CallerIdentity(serviceToken)
            val defaultJwks = "${issuer.trimEnd('/')}/protocol/openid-connect/certs"
            val jwks = value("docwh.store.auth.jwks-uri").trim().ifEmpty { defaultJwks }
            return CallerIdentity(serviceToken, JwksBearerVerifier(keySource(jwks), issuer, audience))
        }
    }
}
