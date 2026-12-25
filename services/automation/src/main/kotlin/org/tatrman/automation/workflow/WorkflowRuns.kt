// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import com.auth0.jwt.JWT
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.tatrman.automation.api.RequestErrorCode
import org.tatrman.automation.api.RequestRefused
import org.tatrman.automation.identity.Caller
import org.tatrman.automation.journal.exec
import org.tatrman.automation.journal.protocol
import org.tatrman.automation.journal.query
import org.tatrman.automation.journal.readCommitted
import java.sql.Connection
import java.time.Duration
import java.util.UUID
import javax.sql.DataSource

/** A run as its caller reads it: the envelope while it runs, `result/v1` once it is sealed. */
data class RunView(
    val id: UUID,
    val result: JsonObject?,
) {
    val sealed: Boolean get() = result != null
    val body: JsonObject
        get() =
            result ?: buildJsonObject {
                put("runId", id.toString())
                put("status", "running")
            }
}

/**
 * The client a verified token was issued to; null when the token names none. It is the scope of a request id: two
 * clients may use the same one.
 */
internal fun Caller.client(): String? =
    JWT.decode(token).let { it.getClaim("azp").asString() ?: it.getClaim("client_id").asString() }?.ifBlank { null }

/** Admission and reading of workflow runs. */
class WorkflowRuns(
    private val workflows: Workflows,
    private val engine: WorkflowEngine,
    private val db: DataSource,
    private val defaultDeadline: Duration,
) {
    /** Starts the run, or answers the one this client made with the same id. The id is never freed. */
    fun request(
        caller: Caller,
        request: RunRequest,
    ): RunView {
        val client = clientOf(caller)
        request.check()
        val workflow =
            request.workflow?.let(workflows::named)
                ?: throw RequestRefused(RequestErrorCode.WORKFLOW_UNKNOWN, "no such workflow is served")
        val hash = request.contentHash()
        val id = UUID.randomUUID()
        val deadline = workflow.deadline ?: defaultDeadline
        val started =
            engine.start(
                workflow,
                id,
                deadline,
            ) { c -> insert(c, id, client, caller, workflow, request, hash, deadline) }
        return if (started) RunView(id, null) else known(client, request.requestId, hash)
    }

    fun read(
        caller: Caller,
        runId: String,
    ): RunView {
        val client = clientOf(caller)
        // fromString also takes shortened forms; only the id as it was given out names a run.
        val id = runCatching { UUID.fromString(runId) }.getOrNull()?.takeIf { it.toString() == runId.lowercase() }
        return id?.let { run ->
            db.readCommitted { c ->
                c
                    .query(
                        "SELECT result::text FROM automation.runs WHERE id = ? AND client = ? AND kind = 'workflow'",
                        run,
                        client,
                    ) { view(run, it.getString(1)) }
                    .firstOrNull()
            }
        } ?: throw RequestRefused(RequestErrorCode.REQUEST_UNKNOWN, "no such request of this client")
    }

    private fun known(
        client: String,
        requestId: String,
        hash: String,
    ): RunView =
        db.readCommitted { c ->
            c
                .query(
                    "SELECT id, result::text, content_hash FROM automation.runs WHERE client = ? AND request_id = ?",
                    client,
                    requestId,
                ) {
                    if (it.getString(3) != hash) {
                        throw RequestRefused(
                            RequestErrorCode.REQUEST_ID_CONFLICT,
                            "this request id was used with another content",
                        )
                    }
                    view(it.getObject(1, UUID::class.java), it.getString(2))
                }.single()
        }

    private fun clientOf(caller: Caller): String =
        caller.client() ?: throw RequestRefused(RequestErrorCode.CLIENT_UNKNOWN, "the token names no client")

    private fun view(
        id: UUID,
        result: String?,
    ) = RunView(id, result?.let { Json.parseToJsonElement(it).jsonObject })

    /**
     * On the engine's connection. False when the client's id is taken; a claim racing this one waits here until the
     * first has committed. `caller_subject` stays empty: the recipe-run routes do not serve this kind.
     */
    private fun insert(
        c: Connection,
        id: UUID,
        client: String,
        caller: Caller,
        workflow: Workflow,
        request: RunRequest,
        hash: String,
        deadline: Duration,
    ): Boolean {
        val inserted =
            c.exec(
                "INSERT INTO automation.runs (id, kind, recipe, workflow, bundle_id, status, client, request_id, content_hash, " +
                    "key, deployment, origin, callback_address, callback_correlation, caller_principal, " +
                    "caller_roles, started_at, deadline) " +
                    "SELECT ?, 'workflow', ?, ?, ?, 'running', ?, ?, ?, ?::jsonb, ?, ?, ?, ?, ?, ?::jsonb, " +
                    "t.at, t.at + ? * interval '1 millisecond' FROM (SELECT clock_timestamp() AS at) t " +
                    "ON CONFLICT (client, request_id) DO NOTHING",
                id,
                workflow.name,
                workflow.name,
                workflow.bundle,
                client,
                request.requestId,
                hash,
                request.key.toString(),
                request.deployment,
                request.origin,
                request.callback?.address,
                request.callback?.correlation,
                caller.principal,
                JsonArray(caller.roles.sorted().map(::JsonPrimitive)).toString(),
                deadline.toMillis(),
            ) == 1
        if (inserted) protocol(c, id, "request", received(client, workflow, request))
        return inserted
    }

    /** The request as it was received; the caller's token is no part of it. */
    private fun received(
        client: String,
        workflow: Workflow,
        request: RunRequest,
    ): JsonObject =
        buildJsonObject {
            put("client", client)
            put("requestId", request.requestId)
            put("workflow", workflow.name)
            put("key", request.key)
            request.deployment?.let { put("deployment", it) }
            request.origin?.let { put("origin", it) }
            request.callback?.let { put("callback", Json.encodeToJsonElement(RunRequest.Callback.serializer(), it)) }
        }
}
