// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.pipeline.http

import org.slf4j.LoggerFactory
import org.tatrman.docwh.pipeline.clients.StoreClient
import org.tatrman.docwh.pipeline.clients.StoreNotebook
import org.tatrman.docwh.pipeline.operator.Caller
import org.tatrman.docwh.pipeline.auth.BearerAuthenticator
import java.security.MessageDigest
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

/**
 * Who calls the operator REST (a user-facing door, OBO). A bearer is required:
 * - the pipeline's service token (`docwh.pipeline.store.service-token`, the one vault key docwh-store, docwh-pipeline
 *   and docproc share) is [Caller.INTERNAL] — docproc's reads (`/v1/processors`, `/v1/registry`,
 *   `/v1/plans/{id}/graph`, `/v1/bundles`);
 * - anything else is a Keycloak access token ([BearerAuthenticator]: JWKS-verified when
 *   `docwh.pipeline.auth.verify-signature` is on — the production setting — decoded with `exp` enforced otherwise).
 *   Its `realm_access.roles` decide: [OPERATOR_ROLE] may write; job reads additionally require every affected document and subject member
 *   to be visible. [adminRole] (`docwh.pipeline.auth.admin-role`, default [ADMIN_ROLE]) sees every mart, but job reads
 *   still require [OPERATOR_ROLE];
 *   otherwise a mart is visible as docwh-mcp's RLS reads it — the caller owns it or holds one of its visibility roles
 *   (docwh-store's `GET /notebooks/{id}`, cached for [aclTtl]).
 * No bearer, or one that does not resolve, is null: a 401.
 */
class OperatorAuth(
    serviceToken: String,
    private val authenticator: BearerAuthenticator,
    private val store: StoreClient?,
    private val aclTtl: Duration = Duration.ofSeconds(60),
    private val clock: Clock = Clock.systemUTC(),
    private val adminRole: String = ADMIN_ROLE,
) {
    private val log = LoggerFactory.getLogger(OperatorAuth::class.java)
    private val service: ByteArray? = serviceToken.takeIf { it.isNotBlank() }?.toByteArray()
    private val acls = ConcurrentHashMap<String, Pair<Instant, StoreNotebook?>>()

    fun caller(authorization: String?): Caller? {
        val token =
            authorization
                ?.trim()
                ?.takeIf {
                    it.startsWith(
                        BEARER,
                        ignoreCase = true,
                    )
                }?.substring(BEARER.length)
                ?.trim()
        if (token.isNullOrEmpty()) return null
        if (service != null && MessageDigest.isEqual(service, token.toByteArray())) return Caller.INTERNAL
        val id = authenticator.authenticate(authorization) ?: return null
        val roles = id.roles.toSet()
        val operator = OPERATOR_ROLE in roles
        if (adminRole in roles) return Caller(id.userId, operator, mart = null)
        return Caller(id.userId, operator, mart = { m -> sees(m, id.userId, roles) })
    }

    private fun sees(
        mart: String,
        userId: String,
        roles: Set<String>,
    ): Boolean {
        val acl = acl(mart) ?: return false
        return (userId.isNotBlank() && acl.ownerUserId.isNotBlank() && acl.ownerUserId == userId) ||
            acl.visibilityRoles.any { it in roles }
    }

    private fun acl(mart: String): StoreNotebook? {
        val now = clock.instant()
        acls[mart]?.takeIf { it.first.isAfter(now) }?.let { return it.second }
        val fetched =
            try {
                store?.notebook(mart)
            } catch (e: Exception) {
                log.warn("the ACL of mart {} could not be read ({}): not visible", mart, e.message)
                return null // not cached: the next call asks again
            }
        acls[mart] = now.plus(aclTtl) to fetched
        return fetched
    }

    companion object {
        const val OPERATOR_ROLE = "docwh-operator"
        const val ADMIN_ROLE = "kantheon-admin"
        private const val BEARER = "Bearer "
    }
}
