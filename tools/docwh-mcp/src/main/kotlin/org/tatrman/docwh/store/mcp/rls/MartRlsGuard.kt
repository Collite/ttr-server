// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.mcp.rls

import io.micrometer.core.instrument.MeterRegistry
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.tatrman.docwh.store.mcp.ForwardSpec
import org.tatrman.docwh.store.mcp.storePath
import org.tatrman.docwh.store.mcp.LibraryForwarder

sealed interface RlsDecision {
    data object Allow : RlsDecision

    data class Deny(
        val reason: String,
    ) : RlsDecision
}

/**
 * Enforces the mart RLS predicate at the MCP edge BEFORE the store is touched.
 * For a mart-read tool it resolves the caller identity from
 * the OBO bearer, fetches the notebook ACL, and evaluates [MartRls]. Write ops
 * (`createNotebook`/`addToNotebook`) are ops-gated ([adminRole], `docwh.mcp.auth.admin-role`). A denial
 * increments `docwh_mcp_mart_rls_denied_total`. The store filters by the
 * scoped mart as defence-in-depth.
 */
class MartRlsGuard(
    private val forwarder: LibraryForwarder,
    private val meters: MeterRegistry? = null,
    private val adminRole: String = MartRls.ADMIN_ROLE,
) {
    private val json = Json { ignoreUnknownKeys = true }

    suspend fun check(
        toolName: String,
        args: JsonObject,
        bearer: String?,
    ): RlsDecision {
        val identity by lazy { IdentityResolver.fromBearer(bearer) }
        return when (MartRls.scopeOf(toolName)) {
            MartScope.MART_READ -> checkMartRead(args, identity)
            MartScope.ADMIN_WRITE ->
                if (adminRole in identity.roles) RlsDecision.Allow else deny("write ops are ops/admin-gated")
            // Store authenticates the forwarded bearer and filters the list.
            MartScope.CALLER_SCOPED ->
                if (bearer.isNullOrBlank()) deny("an authenticated caller is required") else RlsDecision.Allow
            MartScope.AUTHENTICATED ->
                if (identity.userId.isNotBlank()) RlsDecision.Allow else deny("an authenticated caller is required")
            // Fail closed: an unmapped tool is never silently forwarded unscoped.
            null -> deny("tool '$toolName' is not permitted at the RLS edge")
        }
    }

    private suspend fun checkMartRead(
        args: JsonObject,
        identity: Identity,
    ): RlsDecision {
        val notebookId = args["notebookId"]?.jsonPrimitive?.content ?: return deny("notebook_id required")
        if (notebookId == MartRls.ADMIN_SCOPE) {
            return if (MartRls.canReadAdminScope(
                    identity,
                    adminRole,
                )
            ) {
                RlsDecision.Allow
            } else {
                deny("admin scope requires $adminRole")
            }
        }
        val acl = fetchAcl(notebookId) ?: return deny("notebook '$notebookId' not visible")
        return if (MartRls.canRead(identity, acl)) RlsDecision.Allow else deny("no access to mart '$notebookId'")
    }

    private suspend fun fetchAcl(notebookId: String): NotebookAcl? {
        val result =
            forwarder.forward(
                ForwardSpec(io.ktor.http.HttpMethod.Get, storePath("notebooks", notebookId)),
                bearer = null,
            )
        if (result.status >= 400) return null
        return try {
            val o = json.parseToJsonElement(result.body).jsonObject
            NotebookAcl(
                id = o["id"]?.jsonPrimitive?.content ?: notebookId,
                ownerUserId = o["ownerUserId"]?.jsonPrimitive?.content ?: "",
                visibilityRoles = (o["visibilityRoles"] as? JsonArray)?.map { it.jsonPrimitive.content }.orEmpty(),
            )
        } catch (e: Exception) {
            null
        }
    }

    private fun deny(reason: String): RlsDecision.Deny {
        meters?.counter("docwh_mcp_mart_rls_denied_total")?.increment()
        return RlsDecision.Deny(reason)
    }
}
