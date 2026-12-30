// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.runner

import org.tatrman.automation.EndOfMemory
import org.tatrman.automation.toldAsLackOfMemory
import com.auth0.jwt.JWT
import com.google.protobuf.ByteString
import io.grpc.ConnectivityState
import io.grpc.ManagedChannelBuilder
import io.grpc.Status
import io.grpc.StatusException
import io.grpc.StatusRuntimeException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.tatrman.automation.api.AutomationException
import org.tatrman.automation.api.ErrorCode
import org.tatrman.automation.bundle.ManifestColumn
import org.tatrman.automation.identity.RunIdentity
import org.tatrman.automation.identity.ServiceTokens
import org.tatrman.common.v1.Severity
import org.tatrman.plan.v1.ParameterBinding
import org.tatrman.plan.v1.PipelineContext
import org.tatrman.plan.v1.PlanNode
import org.tatrman.plan.v1.RowWrites
import org.tatrman.plan.v1.SchemaCode
import org.tatrman.plan.v1.Value
import org.tatrman.query.v1.CompileResponse
import org.tatrman.query.v1.ErReadScope
import org.tatrman.query.v1.QueryServiceGrpcKt
import org.tatrman.query.v1.RowWindow
import org.tatrman.query.v1.RunRequest
import org.tatrman.translate.v1.Language
import org.tatrman.worker.v1.ResultBatch
import org.tatrman.keycloak.auth.KeycloakTokenProvider
import java.io.IOException
import java.time.Duration
import java.util.UUID
import kotlin.coroutines.resume

/** Storage is a logical name, never a connection URL or a secret. */
data class DoorRead(
    val run: UUID,
    val island: String,
    val world: String,
    val storage: String,
    val sql: String,
    val bindings: Map<String, BoundValue>,
    val identity: RunIdentity,
    val modelFp: String,
    val readCeiling: Int,
    val columns: List<ManifestColumn>,
    val timeout: Duration,
    val objectsRead: Set<String> = emptySet(),
    /** Counts the rows as they come, and stops the read that brings too many. */
    val held: HeldRows? = null,
)

data class ReadResult(
    val table: Table,
    val warnings: Set<String> = emptySet(),
)

/**
 * One `row_writes` request (D-163): the rows of one (storage, entity group), sent in one transaction. [rows]
 * targets ER entities; Query lowers them. [parameters] bind every value (never interpolated).
 */
data class DoorWrite(
    val run: UUID,
    val label: String,
    val world: String,
    val storage: String,
    val rows: RowWrites,
    val parameters: List<ParameterBinding>,
    val identity: RunIdentity,
    val modelFp: String,
    val timeout: Duration,
)

/** One answer per `RowWrite`, in order: `rows_affected` and `prior` (the `read_before` values; null = none read). */
data class WriteResult(
    val rowsAffected: List<Long>,
    val prior: List<JsonObject?>,
)

/**
 * Why a write request did not answer. [Refused]: nothing ran (identity, policy, route, a read-only connection).
 * [RowFailed]: a statement failed and the worker rolled the whole request back. [Unknown]: the request may have
 * committed (the commit or the connection was lost) — the writer must never resend it as if it had failed.
 */
sealed class DoorWriteFailure(
    val code: String,
    message: String,
) : Exception(message) {
    class Refused(
        code: String,
        message: String,
    ) : DoorWriteFailure(code, message)

    class RowFailed(
        val seq: Int,
        code: String,
        message: String,
    ) : DoorWriteFailure(code, message)

    class Unknown(
        code: String,
        message: String,
    ) : DoorWriteFailure(code, message)

    /**
     * A message of the request is over the limit, and another send meets it again. [sent]: it may have been committed. The text is this service's own.
     */
    class TooLarge(
        val sent: Boolean,
        message: String,
    ) : DoorWriteFailure(MESSAGE_TOO_LARGE, message)
}

/** Of one message, and of the largest one that is taken. */
data class MessageSize(
    val bytes: Int,
    val limit: Int,
)

/**
 * S3.1 (D-146): one governed ad-hoc read for `POST /automation/query` — a named `def query`'s body or an inline
 * statement, SQL over ER entities with `{name}` parameters. Bounded by the caller's RLS and [limit] only: no
 * declared read scope (n8n-nodes contracts §2.4 — "ad-hoc reads are bounded by RLS only").
 */
data class DoorQuery(
    val run: UUID,
    val label: String,
    val world: String,
    val storage: String,
    val sql: String,
    val bindings: Map<String, BoundValue>,
    val identity: RunIdentity,
    val modelFp: String,
    val limit: Int,
    val timeout: Duration,
)

/** [truncated]: the answer had more than the requested limit, or the validator capped it (`top_n_applied`). */
data class QueryAnswer(
    val table: Table,
    val truncated: Boolean,
    val warnings: Set<String>,
    val world: String,
)

/** An argument of a [DoorCall]; [type] is the tag its value travels under. */
data class NamedValue(
    val name: String,
    val type: String,
    val value: Any?,
)

data class NamedType(
    val name: String,
    val type: String,
)

/** One call of a procedure. The arguments are bound, never spliced into a statement. */
data class DoorCall(
    val identity: RunIdentity,
    /** With [connection] it finds the route of the call. */
    val world: String,
    /** The database, by the model's own name for it. */
    val connection: String,
    val procedure: String,
    val args: List<NamedValue>,
    val outs: List<NamedType>,
    /** The policy decides, and nothing is executed. */
    val checkOnly: Boolean,
    /** `<run id>/<step path>`. */
    val correlationId: String,
    val timeout: Duration,
    /** The output parameter that holds the code; null = the procedure's return value. */
    val codeOut: String? = null,
)

/** Where a [DoorCall] goes: a world of `query`, and the id that the database has there. */
data class ProcedureRoute(
    val world: String,
    val connection: String,
)

/** Everything that is not provably one of the others is a [NoAnswer]. */
sealed interface CallOutcome {
    data class Returned(
        val code: Int?,
        val outs: Map<String, Any?>,
    ) : CallOutcome

    /** Nothing ran: [by] said no. */
    data class Refused(
        val by: String,
        val reason: String,
        val code: String? = null,
    ) : CallOutcome

    /** Nothing of the call stayed, and no policy said no. [again]: a later try may pass. */
    data class NotSent(
        val reason: String,
        val again: Boolean,
        val code: String? = null,
    ) : CallOutcome

    /** It may have run. Only a call with a key may be sent again. */
    data class NoAnswer(
        val reason: String,
    ) : CallOutcome

    /** The database raised an error while it executed the call; [code] is its own. */
    data class TargetError(
        val code: String?,
        val message: String,
    ) : CallOutcome
}

fun interface Door {
    suspend fun read(read: DoorRead): ReadResult

    suspend fun query(query: DoorQuery): QueryAnswer =
        throw AutomationException(
            ErrorCode.DOOR_REFUSED,
            "this door has no query path",
            buildJsonObject {
                put("code", "storage-unmapped")
            },
        )

    suspend fun write(write: DoorWrite): WriteResult =
        throw DoorWriteFailure.Refused("storage-unmapped", "this door has no write path")

    /**
     * The message that [write] would be, without the roles of its identity: nobody is asked for a token here. Null = this door
     * sends no messages.
     */
    fun size(write: DoorWrite): MessageSize? = null

    suspend fun call(call: DoorCall): CallOutcome = CallOutcome.Refused("door", "this door has no procedure path")
}

/** Test seam at the gRPC stub boundary, not a second SQL execution road. */
fun interface QueryRun {
    fun run(request: RunRequest): Flow<ResultBatch>

    suspend fun compile(request: RunRequest): CompileResponse =
        error("Query Compile is required for ER scope preflight")

    /** Whether a request can leave now, or can [within] this time. */
    suspend fun ready(within: Duration): Boolean = true

    /** The largest answer taken. Query takes no larger request, so none is sent. */
    val maxMessageBytes: Int get() = Int.MAX_VALUE
}

/** The code of a call that was not made because the named identity's token could not be fetched. */
internal const val IDENTITY_UNAVAILABLE = "identity-unavailable"

/** The code of a call whose connection the installation maps to no database. */
internal const val CONNECTION_UNMAPPED = "connection-unmapped"

/** The code of a call with a message over the limit. The text beside it is this service's own, and names the size. */
internal const val MESSAGE_TOO_LARGE = "message-too-large"

/**
 * What a refusal for a message's size says, or null when this is none. A service that is short of something else answers with
 * the same status, so the gRPC library's own words have to be there too.
 */
internal fun tooLarge(status: Status): String? {
    if (status.code != Status.Code.RESOURCE_EXHAUSTED) return null
    val said = OVER_LIMIT.find(status.description.orEmpty()) ?: return null
    val (limit, size) = said.destructured
    return overLimit(size.ifEmpty { null }, limit)
}

/**
 * The same of a refusal further along: between `query` and what it asks before anything runs, between `query` and
 * `dispatch`, or `dispatch` and the worker. These codes carry the text of the exception that ended the call there, which
 * begins with its status.
 */
private fun tooLarge(message: org.tatrman.common.v1.ResponseMessage): String? {
    if (message.code !in LOST_ANSWER && message.code !in NOTHING_RAN) return null
    val status = Status.RESOURCE_EXHAUSTED
    val begin = "${status.code}: "
    if (!message.humanMessage.startsWith(begin)) return null
    return tooLarge(status.withDescription(message.humanMessage.removePrefix(begin)))
}

private fun overLimit(
    size: String?,
    limit: String,
): String {
    val message = if (size == null) "a message" else "a message of $size bytes"
    return "$message is over the limit of $limit bytes (grpc.max-message-size-bytes)"
}

private val OVER_LIMIT = Regex("gRPC message exceeds maximum size (\\d+)(?:: (\\d+))?")

/**
 * The governed door. Each `world/storage` must map to an explicit Query world alias (QUERY_WORLDS).
 * Never fall back to Query's default connection: that could read ERP instead of the ledger.
 */
class QueryDoor(
    /** For what changes something: writes of rows and calls of procedures. */
    private val query: QueryRun,
    private val routes: Map<String, String>,
    private val tokens: ServiceTokens,
    /** AUTOMATION_DOOR_WRITE_ROUTES: never [routes], never a default (amendment 2026-11-03). */
    private val writeRoutes: Map<String, String> = emptyMap(),
    /** By `<world>/<connection>`. A call without its entry is not made: it takes no other route. */
    private val procedureRoutes: Map<String, ProcedureRoute> = emptyMap(),
    /**
     * For what only reads: a large answer that finds no memory breaks its connection, and with it everything under way
     * there. A write or a call whose answer is lost so may have been done, and nobody can say it.
     */
    private val reads: QueryRun = query,
) : Door {
    /** Claims of a token obtained from the configured IdP, never the initiating caller's roles. */
    private suspend fun roles(identity: RunIdentity): List<String> {
        if (identity.credential == null) return identity.caller.roles.toList()
        val decoded = JWT.decode(tokens.token(identity.credential))
        val principal =
            org.tatrman.automation.identity.Caller
                .of(decoded.token, decoded)
                ?: refuse("identity-unmapped", "the run identity's token names nobody")
        if (principal.principal !=
            identity.principal
        ) {
            refuse("identity-mismatch", "the IdP returned another run identity")
        }
        return principal.roles.toList()
    }

    /** An identity provider that does not answer has its own code: nothing was asked of `query` yet. */
    private suspend fun <T> reached(ask: suspend () -> T): T =
        try {
            ask()
        } catch (e: IOException) {
            EndOfMemory.tell(e)
            refuse(IDENTITY_UNAVAILABLE, "the identity provider could not be reached")
        } catch (e: KeycloakTokenProvider.TokenEndpointStatusException) {
            // Only a 4xx is its answer to us, and 429 says that it has no time. A redirect is not followed.
            if (e.status == 429 || e.status !in 400..499) {
                refuse(IDENTITY_UNAVAILABLE, "the identity provider could not be reached: HTTP ${e.status}")
            }
            refuse("identity-refused", "the identity provider gave no token: HTTP ${e.status}")
        }

    override suspend fun read(read: DoorRead): ReadResult {
        try {
            val world =
                routes["${read.world}/${read.storage}"]
                    ?: refuse("storage-unmapped", "no door route for ${read.world}/${read.storage}")
            val sql =
                SqlParameters.rewrite(read.sql) { name ->
                    if (name !in read.bindings) refuse("parameter-unbound", "unbound recipe parameter $name")
                    "{$name}"
                }
            val messages = ArrayDeque<ByteString>()
            val warnings = linkedSetOf<String>()
            var rows = 0L
            var bytes = 0L
            // The identity provider is asked within the time too.
            kotlinx.coroutines.withTimeout(read.timeout.toMillis()) {
                val context =
                    PipelineContext
                        .newBuilder()
                        .setCorrelationId("${read.run}/${read.island}")
                        .setUserId(read.identity.principal)
                        .addAllAuthRoles(reached { roles(read.identity) })
                        .setModelVersion(read.modelFp)
                        .addAllParameters(read.bindings.map { (name, binding) -> parameter(name, binding) })
                        .build()
                val request =
                    RunRequest
                        .newBuilder()
                        .setSource(sql)
                        .setSourceLanguage(Language.SQL)
                        .setSourceSchema(SchemaCode.ER)
                        .setContext(context)
                        .setWorld(world)
                        .setRowWindow(RowWindow.newBuilder().setLimit(read.readCeiling.toLong()))
                        .setAllowedErReads(ErReadScope.newBuilder().addAllObjects(read.objectsRead.sorted()))
                        .build()
                val compiled = reads.compile(request)
                compiled.messagesList.firstOrNull { it.severity == Severity.ERROR }?.let {
                    if (it.code == "out-of-scope-read") scopeRefusal(read.island)
                    refuse(it)
                }
                if (!compiled.hasPlan() || !compiled.hasErReads()) {
                    refuse("er-read-scope-unavailable", "Query did not provide validated ER read evidence")
                }
                if (!read.objectsRead.containsAll(compiled.erReads.objectsList)) scopeRefusal(read.island)
                reads.run(request).collect { batch ->
                    batch.messagesList.firstOrNull { it.severity == Severity.ERROR }?.let {
                        if (it.code == "out-of-scope-read") scopeRefusal(read.island)
                        refuse(it)
                    }
                    warnings += batch.context.warningsList.map { it.code }
                    warnings += batch.messagesList.filter { it.severity == Severity.WARNING }.map { it.code }
                    warnings += batch.noticesList.map { it.code }
                    rows += batch.batchRowCount
                    if (rows > read.readCeiling) refuse("read-ceiling", "door exceeded the requested read ceiling")
                    if (!batch.arrowIpc.isEmpty) messages += batch.arrowIpc
                }
            }
            // Each message goes when it has become rows: both together are more than the heap is sure to hold.
            val streams = generateSequence { messages.removeFirstOrNull()?.newInput() }

            suspend fun decoded() = withContext(Dispatchers.IO) { ArrowTables.decode(streams, read.columns, read.held) }
            val table = if (read.held == null) decoded() else read.held.oneAtATime { decoded() }
            if (table.rows.size > read.readCeiling) refuse("read-ceiling", "door exceeded the requested read ceiling")
            return ReadResult(table, warnings)
        } catch (e: AutomationException) {
            throw e
        } catch (e: TooMuchHeld) {
            throw e
        } catch (
            e: kotlinx.coroutines.TimeoutCancellationException,
        ) {
            refuse("deadline-exceeded", "door read exceeded the run budget")
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: StatusException) {
            refuse(e, e.status)
        } catch (e: StatusRuntimeException) {
            refuse(e, e.status)
        } catch (e: Exception) {
            if (e.toldAsLackOfMemory()) refuse(OUT_OF_MEMORY, NO_MEMORY_FOR_ANSWER)
            refuse("invalid-result", "door result or identity could not be read")
        }
    }

    override suspend fun query(query: DoorQuery): QueryAnswer {
        try {
            val world =
                routes["${query.world}/${query.storage}"]
                    ?: refuse("storage-unmapped", "no door route for ${query.world}/${query.storage}")
            val streams = mutableListOf<ByteArray>()
            val warnings = linkedSetOf<String>()
            // The identity provider is asked within the time too.
            kotlinx.coroutines.withTimeout(query.timeout.toMillis()) {
                val context =
                    PipelineContext
                        .newBuilder()
                        .setCorrelationId("${query.run}/${query.label}")
                        .setUserId(query.identity.principal)
                        .addAllAuthRoles(reached { roles(query.identity) })
                        .setModelVersion(query.modelFp)
                        .addAllParameters(query.bindings.map { (name, binding) -> parameter(name, binding) })
                        .build()
                val request =
                    RunRequest
                        .newBuilder()
                        .setSource(query.sql)
                        .setSourceLanguage(Language.SQL)
                        .setSourceSchema(SchemaCode.ER)
                        .setContext(context)
                        .setWorld(world)
                        // One row past the limit tells a complete answer from a cut one.
                        .setRowWindow(RowWindow.newBuilder().setLimit(query.limit.toLong() + 1))
                        .build()
                // The validator's verdict on the statement (translate → validate [RLS]) is the caller's to read.
                reads
                    .compile(request)
                    .messagesList
                    .firstOrNull { it.severity == Severity.ERROR }
                    ?.let { statement(it) }
                reads.run(request).collect { batch ->
                    batch.messagesList.firstOrNull { it.severity == Severity.ERROR }?.let {
                        refuse(it)
                    }
                    warnings += batch.context.warningsList.map { it.code }
                    warnings += batch.messagesList.filter { it.severity == Severity.WARNING }.map { it.code }
                    warnings += batch.noticesList.map { it.code }
                    if (!batch.arrowIpc.isEmpty) streams += batch.arrowIpc.toByteArray()
                }
            }
            val table = withContext(Dispatchers.IO) { ArrowTables.decode(streams) }
            val cut = table.rows.size > query.limit
            return QueryAnswer(
                if (cut) table.copy(rows = table.rows.take(query.limit)) else table,
                cut || "top_n_applied" in warnings,
                warnings,
                world,
            )
        } catch (e: AutomationException) {
            throw e
        } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
            refuse("deadline-exceeded", "the query exceeded its budget")
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: StatusException) {
            refuse(e, e.status)
        } catch (e: StatusRuntimeException) {
            refuse(e, e.status)
        } catch (e: Exception) {
            if (e.toldAsLackOfMemory()) refuse(OUT_OF_MEMORY, NO_MEMORY_FOR_ANSWER)
            refuse("invalid-result", "door result or identity could not be read")
        }
    }

    /** With the line in the statement, 0 when the refusal says none; a line in a file is none. */
    private fun statement(refusal: org.tatrman.common.v1.ResponseMessage): Nothing {
        // This is no verdict on the statement.
        tooLarge(refusal)?.let { refuse(MESSAGE_TOO_LARGE, it) }
        throw AutomationException(
            ErrorCode.STATEMENT,
            refusal.humanMessage,
            buildJsonObject {
                put("code", refusal.code)
                if (refusal.sourceFile.isEmpty()) put("line", refusal.line)
            },
        )
    }

    /**
     * D-163: `RunRequest { REL_NODE, PlanNode{row_writes} }` under `run_as`'s context, no read scope (a read
     * scope never grants a write, D-172). Refusals before the worker ran are [DoorWriteFailure.Refused]; the
     * worker's `row_writes seq N` is [DoorWriteFailure.RowFailed]; a lost commit, a broken stream, here or behind
     * `query`, or a timeout after the request left is [DoorWriteFailure.Unknown].
     */
    override suspend fun write(write: DoorWrite): WriteResult {
        val world =
            writeRoutes["${write.world}/${write.storage}"]
                ?: throw DoorWriteFailure.Refused(
                    "storage-unmapped",
                    "no door write route for ${write.world}/${write.storage}",
                )
        val count = write.rows.rowsCount
        require(count > 0) { "an empty row_writes request" }
        val streams = mutableListOf<ByteArray>()
        var sent = false
        try {
            // The identity provider is asked within the time too.
            kotlinx.coroutines.withTimeout(write.timeout.toMillis()) {
                val request = request(write, world, writerRoles(write.identity))
                val bytes = request.serializedSize
                if (bytes > query.maxMessageBytes) {
                    throw DoorWriteFailure.TooLarge(
                        sent = false,
                        overLimit("$bytes", "${query.maxMessageBytes}"),
                    )
                }
                sent = true
                query.run(request).collect { batch ->
                    batch.messagesList.firstOrNull { it.severity == Severity.ERROR }?.let { throw failure(it) }
                    if (!batch.arrowIpc.isEmpty) streams += batch.arrowIpc.toByteArray()
                }
            }
        } catch (e: DoorWriteFailure) {
            throw e
        } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
            if (!sent) {
                throw DoorWriteFailure.Refused(
                    IDENTITY_UNAVAILABLE,
                    "the identity provider did not answer in time",
                )
            }
            throw DoorWriteFailure.Unknown("deadline-exceeded", "the door write exceeded the run budget")
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: StatusException) {
            throw lost(e, e.status)
        } catch (e: StatusRuntimeException) {
            throw lost(e, e.status)
        } catch (e: Exception) {
            if (e.toldAsLackOfMemory()) throw DoorWriteFailure.Unknown(OUT_OF_MEMORY, NO_MEMORY_FOR_ANSWER)
            throw DoorWriteFailure.Unknown("door-transport", "the door call failed after the request was sent")
        }
        val answers =
            try {
                ArrowTables.decode(streams, WRITE_ANSWER).rows
            } catch (e: Exception) {
                EndOfMemory.tell(e)
                throw DoorWriteFailure.Unknown("invalid-result", "the door answer could not be read")
            }
        if (answers.size != count || answers.withIndex().any { (i, row) -> (row[0] as? Number)?.toInt() != i }) {
            throw DoorWriteFailure.Unknown("invalid-result", "the door answered ${answers.size} rows for $count")
        }
        return WriteResult(
            answers.map { requireNotNull(it[1] as? Number).toLong() },
            answers.map { row ->
                (row[2] as? String)?.let {
                    runCatching { Json.parseToJsonElement(it).jsonObject }.getOrElse { e ->
                        EndOfMemory.tell(e)
                        throw DoorWriteFailure.Unknown("invalid-result", "the door answered a prior that is not JSON")
                    }
                }
            },
        )
    }

    override fun size(write: DoorWrite) =
        MessageSize(
            request(write, writeRoutes["${write.world}/${write.storage}"].orEmpty(), emptyList()).serializedSize,
            query.maxMessageBytes,
        )

    private fun request(
        write: DoorWrite,
        world: String,
        roles: List<String>,
    ): RunRequest =
        RunRequest
            .newBuilder()
            .setSource(
                PlanNode
                    .newBuilder()
                    .setRowWrites(write.rows)
                    .build()
                    .toByteArray()
                    .toString(Charsets.ISO_8859_1),
            ).setSourceLanguage(Language.REL_NODE)
            .setSourceSchema(SchemaCode.ER)
            .setContext(
                PipelineContext
                    .newBuilder()
                    .setCorrelationId("${write.run}/${write.label}")
                    .setUserId(write.identity.principal)
                    .addAllAuthRoles(roles)
                    .setModelVersion(write.modelFp)
                    .addAllParameters(write.parameters),
            ).setWorld(world)
            .build()

    /** Without them nothing is sent. */
    private suspend fun writerRoles(identity: RunIdentity): List<String> =
        try {
            reached { roles(identity) }
        } catch (e: AutomationException) {
            val code = ((e.detail as? JsonObject)?.get("code") as? JsonPrimitive)?.contentOrNull
            throw DoorWriteFailure.Refused(code ?: "identity", e.message ?: "the run identity has no token")
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            EndOfMemory.tell(e)
            throw DoorWriteFailure.Refused("identity", "the run identity's token could not be read")
        }

    override suspend fun call(call: DoorCall): CallOutcome {
        val route =
            procedureRoutes["${call.world}/${call.connection}"]
                ?: return CallOutcome.NotSent(
                    "no procedure route for ${call.world}/${call.connection}",
                    again = false,
                    CONNECTION_UNMAPPED,
                )
        val end = System.nanoTime() + call.timeout.toNanos()

        fun rest() = Duration.ofNanos(end - System.nanoTime())
        val roles =
            try {
                kotlinx.coroutines.withTimeoutOrNull(call.timeout.toMillis()) { reached { roles(call.identity) } }
                    ?: return CallOutcome.NotSent(
                        "the identity provider did not answer in time",
                        again = true,
                        IDENTITY_UNAVAILABLE,
                    )
            } catch (e: AutomationException) {
                val code = ((e.detail as? JsonObject)?.get("code") as? JsonPrimitive)?.contentOrNull
                return CallOutcome.NotSent(checkNotNull(e.message), code == IDENTITY_UNAVAILABLE, code)
            } catch (e: Exception) {
                EndOfMemory.tell(e)
                currentCoroutineContext().ensureActive()
                return CallOutcome.NotSent("the run identity has no token", again = false, "identity-refused")
            }
        if (!query.ready(rest())) {
            return CallOutcome.NotSent("the query service could not be reached", again = true, "UNAVAILABLE")
        }
        val left = rest()
        if (left.toMillis() < 1) return ProcedureCalls.late()
        val request = ProcedureCalls.request(call, route, roles, left)
        val calls = ProcedureCalls(query)
        return if (call.checkOnly) calls.check(request, left) else calls.run(request, call.outs, left)
    }

    /** The call broke off with a status, after the request was sent. */
    private fun lost(
        error: Exception,
        status: Status,
    ): DoorWriteFailure =
        tooLarge(status)?.let { DoorWriteFailure.TooLarge(sent = true, it) }
            ?: OUT_OF_MEMORY.takeIf { error.toldAsLackOfMemory() }?.let {
                DoorWriteFailure.Unknown(
                    it,
                    NO_MEMORY_FOR_ANSWER,
                )
            }
            ?: DoorWriteFailure.Unknown(status.code.name, status.description ?: "the door call failed")

    private fun failure(message: org.tatrman.common.v1.ResponseMessage): DoorWriteFailure {
        val text = message.humanMessage
        tooLarge(message)?.let { return DoorWriteFailure.TooLarge(sent = message.code !in NOTHING_RAN, it) }
        // None of these says how far the request came.
        if (message.code in LOST_ANSWER) return DoorWriteFailure.Unknown(message.code, text)
        ROW_FAILURE.find(text)?.let {
            return DoorWriteFailure.RowFailed(it.groupValues[1].toInt(), message.code, text)
        }
        if (text.startsWith("row_writes commit")) return DoorWriteFailure.Unknown(message.code, text)
        return DoorWriteFailure.Refused(message.code, text)
    }

    private fun scopeRefusal(island: String): Nothing =
        throw AutomationException(
            ErrorCode.OUT_OF_SCOPE_READ,
            "a governed read exceeds the recipe's declared objects",
            buildJsonObject { put("island", island) },
        )

    private fun parameter(
        name: String,
        binding: BoundValue,
    ): ParameterBinding {
        val tag =
            when (binding.type.lowercase()) {
                "int", "integer", "bigint", "days", "working_days" -> "int"
                "float", "decimal", "numeric", "double" -> "float"
                "bool", "boolean" -> "bool"
                "date", "datetime", "timestamp", "timestamptz" -> "datetime"
                else -> "text"
            }
        val value =
            Value
                .newBuilder()
                .also { v ->
                    val raw = binding.value
                    when {
                        raw == null -> v.isNull = true
                        tag == "int" -> v.intValue = (raw as Number).toLong()
                        tag == "float" -> v.floatValue = (raw as Number).toDouble()
                        tag == "bool" -> v.boolValue = raw as Boolean
                        tag == "datetime" -> v.datetimeValue = raw.toString()
                        else -> v.stringValue = raw.toString()
                    }
                }.build()
        return ParameterBinding
            .newBuilder()
            .setName(name)
            .setType(tag)
            .setValue(value)
            .build()
    }

    private fun refuse(message: org.tatrman.common.v1.ResponseMessage): Nothing {
        tooLarge(message)?.let { refuse(MESSAGE_TOO_LARGE, it) }
        refuse(message.code, message.humanMessage)
    }

    private fun refuse(
        error: Exception,
        status: Status,
    ): Nothing {
        tooLarge(status)?.let { refuse(MESSAGE_TOO_LARGE, it) }
        // Its status would read as if `query` had failed.
        if (error.toldAsLackOfMemory()) refuse(OUT_OF_MEMORY, NO_MEMORY_FOR_ANSWER)
        refuse(status.code.name, status.description ?: "door refused")
    }

    private fun refuse(
        code: String,
        message: String,
    ): Nothing =
        throw AutomationException(
            ErrorCode.DOOR_REFUSED,
            message,
            buildJsonObject { put("code", code) },
        )
}

private val LOST_ANSWER = setOf("query_failed", "worker_stream_failed")

/** `query` had no answer from `translate` or `validate`, which it asks before it sends anything on. */
private val NOTHING_RAN = setOf("detector_unavailable", "translator_unavailable", "validator_unavailable")
private val ROW_FAILURE = Regex("^row_writes seq (\\d+): ")
private val WRITE_ANSWER =
    listOf(ManifestColumn("seq", "int"), ManifestColumn("rows_affected", "bigint"), ManifestColumn("prior", "text"))

class GrpcQueryRun(
    target: String,
    override val maxMessageBytes: Int,
) : QueryRun,
    AutoCloseable {
    private val channel =
        ManagedChannelBuilder
            .forTarget(target.removePrefix("http://").removePrefix("https://"))
            .apply { if (target.startsWith("https://")) useTransportSecurity() else usePlaintext() }
            .maxInboundMessageSize(maxMessageBytes)
            .build()
    private val stub = QueryServiceGrpcKt.QueryServiceCoroutineStub(channel)

    override fun run(request: RunRequest): Flow<ResultBatch> = stub.run(request)

    override suspend fun compile(request: RunRequest): CompileResponse = stub.compile(request)

    override suspend fun ready(within: Duration): Boolean =
        withTimeoutOrNull(within.toMillis()) {
            while (true) {
                val state = channel.getState(true)
                if (state == ConnectivityState.READY) return@withTimeoutOrNull true
                if (state == ConnectivityState.SHUTDOWN) return@withTimeoutOrNull false
                suspendCancellableCoroutine { next -> channel.notifyWhenStateChanged(state) { next.resume(Unit) } }
            }
            @Suppress("UNREACHABLE_CODE")
            false
        } ?: false

    override fun close() {
        channel.shutdownNow()
    }
}
