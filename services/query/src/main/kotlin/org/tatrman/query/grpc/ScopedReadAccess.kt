// SPDX-License-Identifier: Apache-2.0
package org.tatrman.query.grpc

import com.auth0.jwt.JWT
import com.google.protobuf.Message
import com.typesafe.config.Config
import io.grpc.Context
import io.grpc.Contexts
import io.grpc.Metadata
import io.grpc.ServerCall
import io.grpc.ServerCallHandler
import io.grpc.ServerInterceptor
import org.tatrman.mcp.identity.BearerVerifier
import org.tatrman.mcp.identity.HttpJwksKeySource
import org.tatrman.mcp.identity.IdentityResolver
import org.tatrman.mcp.identity.JwksBearerVerifier
import org.tatrman.mcp.identity.Verification
import org.tatrman.plan.v1.PipelineContext
import org.tatrman.plan.v1.PlanNode
import org.tatrman.plan.v1.QualifiedName
import org.tatrman.plan.v1.SchemaCode

/** An opt-in grant for reading one physical relation on one configured connection. */
class ScopedReadAccess(
    internal val world: String,
    internal val connection: String,
    private val relation: String,
    private val forbiddenRelation: String,
    private val readerSubject: String,
    private val readerRole: String,
    private val verifier: BearerVerifier,
) {
    internal fun identity(
        authorization: String?,
        context: PipelineContext,
    ): PipelineContext? {
        val token = IdentityResolver.bearerTokenOf(authorization) ?: return null
        if (verifier.verify(token) != Verification.Valid) return null
        val jwt = JWT.decode(token)
        if (jwt.subject != readerSubject) return null
        val roles =
            (
                jwt
                    .getClaim(
                        "realm_access",
                    ).asMap()
                    ?.get("roles") as? List<*>
            ).orEmpty().filterIsInstance<String>()
        if (readerRole !in roles) return null
        // The trusted OBO caller forwards the opaque subject, not a mutable display username.
        if (context.userId.isNotBlank() && context.userId != jwt.subject) return null
        return context
            .toBuilder()
            .setUserId(jwt.subject)
            .clearAuthRoles()
            .addAllAuthRoles(roles)
            .build()
    }

    internal fun classify(
        plan: PlanNode,
        selectedConnection: String,
    ): ScopedAccess {
        // Includes scans inside expression subqueries and nested writes. Compare structured physical names.
        val nodes = plan.nestedMessages().filterIsInstance<PlanNode>().toList()
        val targets =
            nodes.flatMap {
                when {
                    it.hasStore() -> listOf(it.store.target)
                    it.hasRowWrites() -> it.rowWrites.rowsList.map { row -> row.target }
                    else -> emptyList()
                }
            }
        val scans =
            nodes.mapNotNull {
                when {
                    it.hasTableScan() -> it.tableScan.table
                    it.hasScan() -> it.scan.getObject()
                    else -> null
                }
            }
        val relations = targets + scans
        if (targets.any { it.isRelation(relation) } || relations.any { it.isRelation(forbiddenRelation) }) {
            return ScopedAccess.DENIED
        }
        // A bare namesake lacks a resolved physical namespace. Qualified namesakes can also
        // alias the protected table if SQL emission drops the namespace on its search path.
        if (relations.any {
                it.mayAlias(relation) &&
                    (it.namespace.isBlank() || selectedConnection.isEmpty() || selectedConnection == connection)
            }
        ) {
            return ScopedAccess.DENIED
        }
        if (scans.none { it.isRelation(relation) }) return ScopedAccess.UNRELATED
        return if (targets.isEmpty() &&
            scans.all { it.isRelation(relation) }
        ) {
            ScopedAccess.READ
        } else {
            ScopedAccess.DENIED
        }
    }

    companion object {
        internal fun fromConfig(
            config: Config,
            nowNanos: () -> Long = System::nanoTime,
        ): ScopedReadAccess? {
            if (!config.hasPath("query.scoped-read")) return null
            val settings = config.getConfig("query.scoped-read")
            val relation = settings.getString("relation")
            if (relation.isBlank()) return null
            val forbidden = settings.getString("forbidden-relation")
            val world = settings.getString("world")
            val connection = settings.getString("connection")
            val subject = settings.getString("reader-subject")
            val role = settings.getString("reader-role")
            val issuer = settings.getString("issuer")
            val audience = settings.getString("audience")
            val jwksUri = settings.getString("jwks-uri")
            require(
                listOf(forbidden, world, connection, subject, role, issuer, audience, jwksUri).none(String::isBlank),
            ) {
                "query.scoped-read requires all bindings when a protected relation is configured"
            }
            require(
                sequenceOf(
                    relation,
                    forbidden,
                ).all { it.matches(Regex("[A-Za-z_][A-Za-z_0-9]*\\.[A-Za-z_][A-Za-z_0-9]*")) },
            ) {
                "query.scoped-read relations must be schema.table"
            }
            return ScopedReadAccess(
                world,
                connection,
                relation,
                forbidden,
                subject,
                role,
                JwksBearerVerifier(HttpJwksKeySource.scoped(jwksUri, nowNanos), issuer, audience),
            )
        }
    }
}

/** Capture the OBO proof for policy use. Ordinary queries retain their existing auth path. */
internal object QueryBearer : ServerInterceptor {
    private val header = Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER)
    private val authorization = Context.key<String>("query-obo-bearer")

    fun current(): String? = authorization.get()

    override fun <ReqT, RespT> interceptCall(
        call: ServerCall<ReqT, RespT>,
        headers: Metadata,
        next: ServerCallHandler<ReqT, RespT>,
    ): ServerCall.Listener<ReqT> {
        val bearer = headers.getAll(header)?.singleOrNull() ?: return next.startCall(call, headers)
        return Contexts.interceptCall(Context.current().withValue(authorization, bearer), call, headers, next)
    }
}

internal enum class ScopedAccess { UNRELATED, READ, DENIED }

private fun QualifiedName.isRelation(relation: String): Boolean = "$namespace.$name".equals(relation, ignoreCase = true)

private fun QualifiedName.mayAlias(relation: String): Boolean =
    schemaCode != SchemaCode.ER && name.equals(relation.substringAfter('.'), ignoreCase = true) && !isRelation(relation)

private fun Message.nestedMessages(): Sequence<Message> =
    sequence {
        yield(this@nestedMessages)
        for (value in allFields.values) {
            when (value) {
                is Message -> yieldAll(value.nestedMessages())
                is List<*> -> value.filterIsInstance<Message>().forEach { yieldAll(it.nestedMessages()) }
            }
        }
    }
