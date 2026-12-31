// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.tatrman.automation.EndOfMemory
import org.tatrman.automation.api.AutomationException
import org.tatrman.automation.api.RequestErrorCode
import org.tatrman.automation.api.RequestRefused
import org.tatrman.automation.bundle.Bundle
import org.tatrman.automation.identity.Caller
import org.tatrman.automation.journal.exec
import org.tatrman.automation.journal.protocol
import org.tatrman.automation.journal.query
import org.tatrman.automation.journal.readCommitted
import org.tatrman.automation.ledger.RUN_KIND_CALL
import org.tatrman.automation.ledger.RUN_KIND_RAW
import org.tatrman.ttr.metadata.model.AutomationOperation
import java.sql.Connection
import java.time.Duration
import java.util.UUID
import javax.sql.DataSource

/** The calls that belong to no workflow, as the routes see them. */
interface DirectRuns {
    /** Performs one modeled operation. */
    fun call(
        caller: Caller,
        operation: String,
        body: String,
    ): RunView

    /** Calls a procedure that no model names. */
    fun raw(
        caller: Caller,
        body: String,
    ): RunView

    /** [run] once it has ended, or as it is when the time for waiting is over. */
    suspend fun ended(run: RunView): RunView

    /** Records that [caller] was refused with [code] at the route [path], before its body was read. */
    fun refused(
        caller: Caller,
        path: String,
        code: String,
    )
}

/** Admission of the direct calls: each is a run of one step, on a process that the service brings itself. */
class DirectCalls(
    private val served: () -> Bundle?,
    private val performers: Performers,
    private val engine: WorkflowEngine,
    private val db: DataSource,
    private val deadline: Duration,
    /** The release of this service. */
    private val version: String = "dev",
    /** How long a caller is kept waiting for the end of its call. */
    private val wait: Duration = Duration.ofSeconds(30),
) : DirectRuns {
    private val refusals = AdmissionRefusals(db)

    override fun call(
        caller: Caller,
        operation: String,
        body: String,
    ): RunView =
        recorded(caller, body, { operation }) {
            val client = caller.requireClient()
            val bundle =
                served() ?: throw RequestRefused(
                    RequestErrorCode.BUNDLE_NOT_LOADED,
                    "this replica serves no bundle yet",
                )
            if (bundle.worlds.values.none { w -> w.clients.any { it.keycloakClient == client } }) {
                throw RequestRefused(RequestErrorCode.CLIENT_UNKNOWN, "the client $client is not declared")
            }
            val request = OperationRequest.parse(operation, body)
            started(caller, client, request) {
                admit(bundle, request)
                NewCall(RUN_KIND_CALL, operation, request.args, bundle = bundle.id)
            }
        }

    override fun raw(
        caller: Caller,
        body: String,
    ): RunView =
        recorded(caller, body, { text(it, "procedure") }) {
            val client = caller.requireClient()
            val request = RawRequest.parse(body)
            started(caller, client, request) {
                val args = request.content.getValue("args") as JsonObject
                NewCall(RUN_KIND_RAW, request.procedure, args, raw = request.content)
            }
        }

    override fun refused(
        caller: Caller,
        path: String,
        code: String,
    ) = refusals.record(caller, AdmissionRefusals.Asked(workflow = path), code)

    /** Asks the ledger: another replica may be the one that performs the call. */
    override suspend fun ended(run: RunView): RunView {
        val end = System.nanoTime() + wait.toNanos()
        var seen = run
        while (!seen.sealed && System.nanoTime() < end) {
            delay(ASK_EVERY_MS)
            seen = withContext(Dispatchers.IO) { read(run.id) }
        }
        return seen
    }

    private fun read(run: UUID): RunView =
        db.readCommitted { c ->
            c
                .query("SELECT result::text FROM automation.runs WHERE id = ?", run) { row ->
                    RunView(run, row.getString(1)?.let { Json.parseToJsonElement(it) as JsonObject })
                }.single()
        }

    /** What a run of a direct call is started with. */
    private class NewCall(
        val kind: String,
        /** The operation or the procedure. */
        val name: String,
        val args: JsonObject,
        val bundle: String? = null,
        val raw: JsonObject? = null,
    )

    /** A repetition starts nothing, so nothing is checked again for it. */
    private fun started(
        caller: Caller,
        client: String,
        request: DirectRequest,
        admitted: () -> NewCall,
    ): RunView {
        val hash = request.contentHash(caller.principal)
        known(db, client, request.requestId, hash)?.let { return it }
        val call = admitted()
        val run = UUID.randomUUID()
        val started =
            engine.start(DirectProcess.workflow(call.bundle), run, deadline) { c ->
                insert(c, run, caller, client, request.requestId, hash, call)
            }
        if (started) return RunView(run, null)
        return checkNotNull(known(db, client, request.requestId, hash)) { "the request id is taken by no run" }
    }

    /** The operation is there, can be performed, and takes these arguments. */
    private fun admit(
        bundle: Bundle,
        request: OperationRequest,
    ) {
        val name = request.operation
        val operation =
            bundle.operation(name) ?: throw RequestRefused(
                RequestErrorCode.OPERATION_UNKNOWN,
                bundle.model.ambiguous(name) ?: "no operation $name is served",
            )
        val piece = DirectProcess.of(bundle, name, operation, request.args)
        val step = piece.steps.single()
        (notDirect(name, operation) ?: performers.within(bundle).lacks(piece, step))?.let {
            throw RequestRefused(RequestErrorCode.WORKFLOW_NOT_SUPPORTED, it)
        }
        operation.idempotency?.let { keyIsFree(it, request.args) }
        // A null is what an argument that is not given is.
        val given = JsonObject(request.args.filter { it.value != JsonNull && it.key != operation.idempotency })
        val problems = RequestKey.problems(checkNotNull(piece.manifest.workflow).request, given)
        if (problems.isEmpty()) return
        throw RequestRefused(
            RequestErrorCode.ARGS_INVALID,
            "the args do not fit the request the operation declares: ${problems.joinToString("; ")}",
            buildJsonObject { put("problems", JsonArray(problems.map(::JsonPrimitive))) },
        )
    }

    private fun notDirect(
        name: String,
        operation: AutomationOperation,
    ): String? =
        when {
            operation.operationKind == "query" -> "the operation $name reads, and only a write can be called so yet"
            operation.async != null -> "the operation $name answers later, and such a call cannot be made yet"
            else -> null
        }

    /** On the engine's connection. False when the client's id is taken. */
    private fun insert(
        c: Connection,
        run: UUID,
        caller: Caller,
        client: String,
        requestId: String,
        hash: String,
        call: NewCall,
    ): Boolean {
        call.bundle?.let { holdFiles(c, it) }
        val inserted =
            c.exec(
                "INSERT INTO automation.runs (id, kind, recipe, workflow, bundle_id, status, client, request_id, " +
                    "content_hash, key, raw_call, mode, dry_run, caller_principal, caller_roles, service_version, " +
                    "started_at, deadline) " +
                    "SELECT ?, ?, ?, ?, ?, 'running', ?, ?, ?, ?::jsonb, ?::jsonb, 'caller', false, ?, ?::jsonb, ?, " +
                    "t.at, t.at + ? * interval '1 millisecond' " +
                    "FROM (SELECT clock_timestamp() AS at) t ON CONFLICT (client, request_id) DO NOTHING",
                run,
                call.kind,
                call.name,
                DirectProcess.WORKFLOW,
                call.bundle,
                client,
                requestId,
                hash,
                call.args.toString(),
                call.raw?.toString(),
                caller.principal,
                roles(caller).toString(),
                version,
                deadline.toMillis(),
            ) == 1
        if (inserted) {
            protocol(c, run, "request", received(client, requestId, call))
            protocol(c, run, "admission", admission(caller, call))
        }
        return inserted
    }

    /** The request as it was received; no token is a part of it. */
    private fun received(
        client: String,
        requestId: String,
        call: NewCall,
    ): JsonObject =
        buildJsonObject {
            put("client", client)
            put("requestId", requestId)
            if (call.raw != null) {
                put("raw", call.raw)
            } else {
                put("call", call.name)
                put("args", call.args)
            }
        }

    private fun admission(
        caller: Caller,
        call: NewCall,
    ): JsonObject =
        buildJsonObject {
            putJsonObject("caller") {
                put("principal", caller.principal)
                put("roles", roles(caller))
            }
            put("mode", "caller")
            call.bundle?.let { put("bundle", it) }
            put("service", version)
            put("deadline", deadline.toString())
        }

    private fun roles(caller: Caller) = JsonArray(caller.roles.sorted().map(::JsonPrimitive))

    /** A refusal makes no run and is recorded, as one of a request is. */
    private fun recorded(
        caller: Caller,
        body: String,
        name: (Map<String, JsonElement>) -> String?,
        ask: () -> RunView,
    ): RunView {
        fun record(code: String) {
            val json =
                runCatching { Json.parseToJsonElement(body) as? JsonObject }.onFailure(EndOfMemory::tell).getOrNull()
                    ?: JsonObject(emptyMap())
            refusals.record(caller, AdmissionRefusals.Asked(text(json, "requestId"), name(json)), code)
        }
        return try {
            ask()
        } catch (e: RequestRefused) {
            record(e.code.code)
            throw e
        } catch (e: AutomationException) {
            record(e.code.code)
            throw e
        }
    }

    private fun text(
        json: Map<String, JsonElement>,
        name: String,
    ) = (json[name] as? JsonPrimitive)?.takeIf { it.isString }?.content

    private companion object {
        const val ASK_EVERY_MS = 100L
    }
}
