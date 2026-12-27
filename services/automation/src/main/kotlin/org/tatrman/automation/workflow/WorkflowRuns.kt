// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.tatrman.automation.api.AutomationException
import org.tatrman.automation.api.ErrorCode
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

/** Admission and reading of workflow runs. */
class WorkflowRuns(
    private val admission: Admission,
    private val engine: WorkflowEngine,
    private val db: DataSource,
    private val defaultDeadline: Duration,
    /** The release of this service. */
    private val version: String = "dev",
) {
    private val refusals = AdmissionRefusals(db)

    /**
     * Starts the run, or answers the one this client made with the same id. The id is never freed. [body] is the request
     * as it was sent, [onBehalfOf] the user's own token. A refusal makes no run and is recorded.
     */
    fun request(
        caller: Caller,
        body: String,
        onBehalfOf: String? = null,
    ): RunView =
        try {
            requested(caller, body, onBehalfOf)
        } catch (e: RequestRefused) {
            refusals.record(caller, asked(body), e.code.code)
            throw e
        } catch (e: AutomationException) {
            if (e.code != ErrorCode.UNAUTHENTICATED) refusals.record(caller, asked(body), e.code.code)
            throw e
        }

    private fun requested(
        caller: Caller,
        body: String,
        onBehalfOf: String?,
    ): RunView {
        val client = admission.client(caller)
        val request = RunRequest.parse(body)
        val user = client.user(onBehalfOf)
        val hash = request.contentHash(user?.principal)
        // A repetition starts nothing, so nothing is checked again for it.
        known(client.client, request.requestId, hash)?.let { return it }
        val admitted = client.admit(request, user)
        val run = NewRun(UUID.randomUUID(), client.client, caller, request, hash, admitted)
        val started = engine.start(admitted.workflow, run.id, run.deadline) { c -> insert(c, run) }
        if (started) return RunView(run.id, null)
        return checkNotNull(known(client.client, request.requestId, hash)) { "the request id is taken by no run" }
    }

    private inner class NewRun(
        val id: UUID,
        val client: String,
        val caller: Caller,
        val request: RunRequest,
        val hash: String,
        val admitted: Admitted,
    ) {
        val deadline: Duration = admitted.workflow.deadline ?: defaultDeadline
    }

    /** For the record of a refusal: the body may be anything. */
    private fun asked(body: String): AdmissionRefusals.Asked {
        val json = runCatching { Json.parseToJsonElement(body) as? JsonObject }.getOrNull().orEmpty()

        fun text(name: String) = (json[name] as? JsonPrimitive)?.takeIf { it.isString }?.content
        return AdmissionRefusals.Asked(text("requestId"), text("workflow") ?: text("recipe"))
    }

    fun read(
        caller: Caller,
        runId: String,
    ): RunView {
        val client = caller.requireClient()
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

    /** The run this client made with this id; null when there is none. */
    private fun known(
        client: String,
        requestId: String,
        hash: String,
    ): RunView? =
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
                }.singleOrNull()
        }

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
        run: NewRun,
    ): Boolean {
        val admitted = run.admitted
        val workflow = admitted.workflow
        workflow.bundle?.let { holdFiles(c, it) }
        val inserted =
            c.exec(
                "INSERT INTO automation.runs (id, kind, recipe, workflow, workflow_fp, bundle_id, status, client, " +
                    "request_id, content_hash, key, deployment, mode, identity, dry_run, origin, callback_address, " +
                    "callback_correlation, caller_principal, caller_roles, user_principal, user_roles, " +
                    "service_version, started_at, deadline) " +
                    "SELECT ?, 'workflow', ?, ?, ?, ?, 'running', ?, " +
                    "?, ?, ?::jsonb, ?, ?, ?, ?, ?, ?, " +
                    "?, ?, ?::jsonb, ?, ?::jsonb, ?, " +
                    " t.at, t.at + ? * interval '1 millisecond' " +
                    "FROM (SELECT clock_timestamp() AS at) t ON CONFLICT (client, request_id) DO NOTHING",
                run.id,
                workflow.name,
                workflow.name,
                admitted.fingerprint,
                workflow.bundle,
                run.client,
                run.request.requestId,
                run.hash,
                run.request.key.toString(),
                admitted.deployment,
                admitted.mode,
                admitted.identity,
                admitted.dryRun,
                run.request.origin,
                run.request.callback?.address,
                run.request.callback?.correlation,
                run.caller.principal,
                roles(run.caller),
                admitted.user?.principal,
                admitted.user?.let(::roles),
                version,
                run.deadline.toMillis(),
            ) == 1
        if (inserted) {
            protocol(c, run.id, "request", received(run))
            protocol(c, run.id, "pins", pins(admitted))
        }
        return inserted
    }

    /**
     * The files the run will be performed from are there, and nobody deletes them before the run's row is: whoever does
     * takes the bundle's row for himself first.
     */
    private fun holdFiles(
        c: Connection,
        bundle: String,
    ) {
        c.query("SELECT id FROM automation.bundles WHERE id = ? FOR KEY SHARE", bundle) { it.getString(1) }
        val there =
            c
                .query("SELECT EXISTS (SELECT 1 FROM automation.bundle_files WHERE bundle_id = ?)", bundle) {
                    it.getBoolean(1)
                }.single()
        if (!there) {
            throw RequestRefused(
                RequestErrorCode.BUNDLE_NOT_LOADED,
                "the files of the bundle this replica serves are not there; send the request again",
            )
        }
    }

    private fun roles(person: Caller) = JsonArray(person.roles.sorted().map(::JsonPrimitive)).toString()

    /** What the run is performed from, so that it can be judged later by what was in force. */
    private fun pins(admitted: Admitted): JsonObject =
        buildJsonObject {
            admitted.workflow.bundle?.let { put("bundle", it) }
            put("service", version)
            put("pieces", admitted.pieces)
        }

    /** The request as it was received; no token is a part of it. */
    private fun received(run: NewRun): JsonObject =
        buildJsonObject {
            val request = run.request
            put("client", run.client)
            put("requestId", request.requestId)
            put("workflow", run.admitted.workflow.name)
            put("key", request.key)
            request.deployment?.let { put("deployment", it) }
            run.admitted.user?.let { put("user", it.principal) }
            request.origin?.let { put("origin", it) }
            request.callback?.let { put("callback", Json.encodeToJsonElement(RunRequest.Callback.serializer(), it)) }
        }
}
