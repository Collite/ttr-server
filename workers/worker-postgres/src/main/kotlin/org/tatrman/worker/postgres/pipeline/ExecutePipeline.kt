// SPDX-License-Identifier: Apache-2.0
package org.tatrman.worker.postgres.pipeline

import io.grpc.Status
import io.grpc.StatusException
import io.grpc.StatusRuntimeException
import com.google.protobuf.kotlin.toByteString
import org.tatrman.common.v1.ResponseMessage
import org.tatrman.common.v1.Severity
import org.tatrman.plan.v1.Warning as PlanWarning
import org.tatrman.plan.v1.PlanNode
import org.tatrman.plan.v1.RowWrites
import org.apache.arrow.vector.VectorSchemaRoot
import org.apache.arrow.vector.IntVector
import org.apache.arrow.vector.BigIntVector
import org.apache.arrow.vector.VarCharVector
import org.apache.arrow.vector.types.pojo.ArrowType
import org.apache.arrow.vector.types.pojo.Field
import org.apache.arrow.vector.types.pojo.FieldType
import org.apache.arrow.vector.types.pojo.Schema
import kotlinx.coroutines.ensureActive
import org.tatrman.plan.v1.ParameterBinding
import org.tatrman.plan.v1.Value
import org.tatrman.translate.v1.Language
import org.tatrman.translate.v1.SqlDialect
import org.tatrman.translate.v1.UnparseRequest
import org.tatrman.worker.receipt.ExecutionReceiptBuilder
import org.tatrman.worker.v1.ExecuteRequest
import org.tatrman.worker.v1.ExecutionReceipt
import org.tatrman.worker.v1.ResultBatch
import org.tatrman.worker.v1.RlsOutcome
import org.tatrman.worker.v1.StatementKind
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.isActive
import org.apache.arrow.memory.RootAllocator
import org.postgresql.PGStatement
import org.slf4j.LoggerFactory
import org.tatrman.worker.postgres.arrow.ArrowIpcSerializer
import org.tatrman.worker.postgres.arrow.PostgresArrowTypeMapper
import org.tatrman.worker.postgres.arrow.ResultSetToArrow
import org.tatrman.worker.postgres.client.TranslatorClient
import org.tatrman.worker.postgres.connection.ConnectionPoolManager
import org.tatrman.worker.postgres.connection.QuestionRefused
import org.tatrman.worker.postgres.connection.beginQuestion
import org.tatrman.worker.postgres.connection.commitSeen
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.SQLException
import java.sql.Timestamp
import java.sql.Types
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/**
 * A `datetime` parameter as the wire format actually carries it.
 *
 * ⛔ The plan wire format has **no `date_value`** — `datetime_value` is the only temporal carrier —
 * so a slot a model declares `date` arrives here as a date-ONLY ISO string. That is the producer
 * behaving to contract, not a caller mistake: query-mcp maps `date | datetime | timestamp` onto the
 * single `datetime` tag, and its own spec pins the date-only form in `datetime_value`.
 * `Instant.parse` demands a full instant and accepts none of it, so a correct date parameter was
 * refused at run time with *"Text '2026-09-18' could not be parsed at index 10"* — index 10 being
 * one past the end of the string. The Python worker takes the same value happily through
 * `fromisoformat`, so the two Kotlin workers were the outliers, not the sender.
 *
 * ⚑ A date-only value becomes **local** midnight, deliberately: it is compared against a `date`
 * column, and routing it through UTC would move the day for any negative offset.
 */
internal fun parseTimestampParam(iso: String): Timestamp {
    val text = iso.trim()
    // `Instant.parse` covers a trailing `Z` and — since JDK 12 — an explicit offset, so those two
    // forms were never the problem. The two below are what it refuses outright.
    runCatching { Instant.parse(text) }.getOrNull()?.let { return Timestamp.from(it) }
    runCatching { LocalDateTime.parse(text) }.getOrNull()?.let { return Timestamp.valueOf(it) }
    runCatching { LocalDate.parse(text) }.getOrNull()?.let { return Timestamp.valueOf(it.atStartOfDay()) }
    throw IllegalArgumentException(
        "cannot read '$iso' as a timestamp parameter — expected an ISO instant, " +
            "offset date-time, local date-time, or date",
    )
}

/**
 * The JDBC type that an empty value of a parameter declared [surface] is sent with. PostgreSQL decides by it whether the
 * value can be compared with the column beside it.
 *
 * The names are the translator's (`SurfaceTypeMapping.TABLE`), in small letters or in capitals. Any other name is text.
 *
 * Every number that is not whole goes as a `NUMERIC`. query-mcp says `float` for a decimal too, and an empty `float8`
 * beside a `numeric` column makes PostgreSQL answer with a `float8`, which cuts digits. An empty `numeric` beside a
 * `float8` column changes nothing.
 *
 * For `TIMESTAMP` the driver names no type, and PostgreSQL takes that of the column beside it. So a date goes with a
 * `date`, a `timestamp` and a `timestamptz`, and with a column that holds its dates as text.
 */
private fun typeOfEmpty(surface: String): Int =
    when (surface.lowercase()) {
        "int", "integer", "bigint", "long" -> Types.BIGINT
        "float", "double", "real", "decimal", "numeric" -> Types.NUMERIC
        "bool", "boolean" -> Types.BOOLEAN
        "date", "timestamp", "datetime" -> Types.TIMESTAMP
        else -> Types.VARCHAR
    }

/**
 * Orchestrates the seven-step Worker pipeline (the Mssql pipeline re-typed for
 * Postgres):
 *
 *   1. validate `connection_id` ∈ supported_connections
 *   2. clamp `options` against engine limits
 *   3. translator.UnparseFromRelNode(plan, SQL, POSTGRESQL) → SQL + parameter map
 *   4. acquire JDBC connection from pool, in a read-only transaction for this one statement ([beginQuestion])
 *   5. prepareStatement, bind parameters, set fetchSize + queryTimeout
 *   6. execute → ResultSet
 *   7. ResultSetToArrow batches → Arrow IPC bytes → ResultBatch flow
 *
 * RLS (contracts §2.1): for a connection marked `requires-tenant-id`, the transaction first binds
 * the tenant via `SET LOCAL app.tenant_id = '<uuid>'` so Postgres row-level-security policies scope
 * every row. Missing tenant → `tenant_id_required` (nothing runs); `SET LOCAL` failure →
 * `rls_set_failed` + rollback.
 *
 * Cancellation: the surrounding gRPC context cancels the coroutine; the pipeline
 * catches CancellationException, calls `Statement.cancel()`, and releases the
 * connection. Errors travel as a single-element error stream (`is_first =
 * is_last = true` + empty `arrow_ipc` + populated `messages`).
 */
class ExecutePipeline(
    private val pool: ConnectionPoolManager,
    private val translator: TranslatorClient,
    private val limits: ExecutionLimits,
    private val allocator: RootAllocator = RootAllocator(Long.MAX_VALUE),
) {
    private val active = AtomicInteger(0)
    private val procedures = ProcedureCalls(pool, allocator)

    val activeQueries: Int
        get() = active.get()

    fun execute(request: ExecuteRequest): Flow<ResultBatch> {
        val context = request.context

        // Step 1 — connection_id validation.
        if (!pool.supportedConnections.contains(request.connectionId)) {
            return flowOf(
                errorBatch(
                    code = "connection_not_supported",
                    message =
                        "Worker does not advertise connection_id='${request.connectionId}'. " +
                            "Known: ${pool.supportedConnections.joinToString()}.",
                    // ES — a receipt on the error stream too: "nothing ran, and here is the
                    // connection that was asked for" is exactly what the reader wants. The RLS
                    // outcome is UNSPECIFIED because an unknown connection has no known policy.
                    receipt =
                        receipt(
                            request = request,
                            sql = null,
                            rls = RlsOutcome.RLS_OUTCOME_UNSPECIFIED,
                        ),
                ),
            )
        }

        // A stored procedure asks for nothing below: no tenant, no translation, no read transaction.
        if (request.plan.hasProcedureCall()) return executeProcedure(request)

        // Step 1.5 — RLS tenant precondition (fail closed BEFORE any work runs). Connections
        // marked `requires-tenant-id` must carry a valid tenant UUID in PipelineContext; without
        // one, `app_current_tenant()` would raise anyway, so reject up front and run nothing.
        val requiresTenant = pool.requiresTenantId(request.connectionId)
        val tenantUuid: UUID? =
            if (requiresTenant) {
                parseTenant(context.tenantId)
                    ?: return flowOf(
                        errorBatch(
                            code = "tenant_id_required",
                            message =
                                "connection_id='${request.connectionId}' enforces row-level security and " +
                                    "requires a valid tenant_id (UUID) in PipelineContext; none was provided.",
                            context = context,
                            // ES — RLS was required and not applied. Nothing ran, so there is no
                            // statement; RLS_FAILED is the honest outcome, not RLS_NOT_REQUIRED.
                            receipt = receipt(request, sql = null, rls = RlsOutcome.RLS_FAILED),
                        ),
                    )
            } else {
                null
            }

        if (request.plan.nodeCase == PlanNode.NodeCase.ROW_WRITES) {
            return executeRowWrites(request, requiresTenant, tenantUuid)
        }

        // Step 2 — clamp options.
        val opt = clamp(request.options)
        // A read-only pool reads an answer whole: the driver's time limit then covers all of it, and PostgreSQL may use
        // parallel workers, which it does not for a statement that is fetched in parts.
        val inParts = requiresTenant || !pool.isReadOnly(request.connectionId)

        return flow {
            active.incrementAndGet()
            var connection: Connection? = null
            var statement: PreparedStatement? = null
            var resultSet: ResultSet? = null
            // Track SQL + bind count so error logging at the catch site can show what was
            // actually attempted. Stays null/0 when the failure is upstream of unparse.
            var sql: String? = null
            var bindCount = 0
            // ES — the receipt's statement half. `parameters` is the roster the receipt masks
            // (⚑ES-2: names + types only); `startedNanos` is set at prepare so `duration_ms` is
            // prepare→last row, the worker's own wall clock and no one else's.
            var parameters: List<ParameterBinding> = emptyList()
            var startedNanos: Long? = null
            var rowsStreamed = 0L
            var rls = if (requiresTenant) RlsOutcome.RLS_FAILED else RlsOutcome.RLS_NOT_REQUIRED
            try {
                // Step 3 — translator unparse.
                val unparse =
                    translator.unparse(
                        UnparseRequest
                            .newBuilder()
                            .setPlan(request.plan)
                            .setTargetLanguage(Language.SQL)
                            .setTargetDialect(SqlDialect.POSTGRESQL)
                            .setOptimize(true)
                            .setContext(context)
                            .setCheckedModel(request.checkedModel)
                            .build(),
                    )
                if (unparse.messagesList.any { it.severity == Severity.ERROR }) {
                    emit(
                        errorBatch(
                            "translator_failed",
                            unparse.messagesList.first().humanMessage,
                            context,
                            // Failed BEFORE unparse produced anything: statement_kind = NONE.
                            receipt(request, sql = null, rls = rls),
                        ),
                    )
                    return@flow
                }
                sql = unparse.output
                parameters = unparse.context.parametersList
                bindCount = parameters.size

                // Step 4 — acquire connection. Only a row write and a procedure call may write.
                connection = pool.acquire(request.connectionId)
                connection.beginQuestion(sql)

                // Step 4.5 — RLS envelope. `SET LOCAL` is only honoured inside an explicit
                // transaction, so bind the tenant transaction-scoped (no bleed across pooled
                // borrows). The UUID was validated above, so its literal form is strictly
                // `[0-9a-f-]` — no injection vector — matching Midas-core's TenantContext exactly.
                if (requiresTenant) {
                    try {
                        connection.createStatement().use { it.execute("SET LOCAL app.tenant_id = '$tenantUuid'") }
                    } catch (t: Throwable) {
                        logFailure("RLS bind (SET LOCAL app.tenant_id) failed", request, t)
                        emit(
                            errorBatch(
                                "rls_set_failed",
                                t.message ?: "SET LOCAL app.tenant_id failed.",
                                context,
                                // The statement EXISTS here (unparse succeeded) and is precisely
                                // what the reader of a failed run wants to see.
                                receipt(request, sql, parameters, rls = RlsOutcome.RLS_FAILED),
                            ),
                        )
                        return@flow
                    }
                    rls = RlsOutcome.RLS_APPLIED
                }

                // Step 5 — prepareStatement, bind, configure.
                startedNanos = System.nanoTime()
                statement = connection.prepareStatement(sql)
                bindParameters(statement, unparse.context.parametersList)
                // Not kept under a name for the next time: once a column has changed its type, PostgreSQL refuses a
                // kept statement, and in a transaction the driver cannot send it again by itself.
                runCatching { statement.unwrap(PGStatement::class.java).prepareThreshold = 0 }
                // Always set: a `defaultRowFetchSize` in the connection's own URL would else fetch in parts.
                runCatching { statement.fetchSize = if (inParts) opt.batchSizeRows else 0 }
                runCatching { statement.queryTimeout = opt.timeoutSeconds }
                // BI (C-10) — row_limit is exact: the driver asks the server for no more (pgjdbc sends it as the
                // portal's row count), and the batcher stops reading at it.
                if (opt.rowLimit > 0) {
                    runCatching { statement.maxRows = opt.rowLimit.coerceAtMost(Int.MAX_VALUE.toLong()).toInt() }
                }

                // Step 6 — execute.
                resultSet = statement.executeQuery()

                // Step 7 — stream batches.
                val converter = ResultSetToArrow(allocator, opt.batchSizeRows, opt.maxBlobBytesPerCell)
                val schema = converter.schemaOf(resultSet.metaData)
                // The metadata schema's fingerprint stands for an empty result. A data batch announces
                // the fingerprint of the schema it carries: an unconstrained numeric is sized from the
                // first batch's values (#155 / #83), so the two can differ.
                val fingerprint = ArrowIpcSerializer.fingerprintFor(schema)

                // Emit one `unsupported_type_as_binary` pipeline warning per column mapped to opaque
                // VARBINARY (ranges / inet / cidr / arrays / tsvector / unrecognised JDBC type).
                // Attached to the FIRST batch's context so it travels with the schema announcement
                // and isn't duplicated across batches.
                val unsupportedFallbacks = PostgresArrowTypeMapper.unsupportedBinaryFallbacks(schema)
                val firstBatchContext =
                    if (unsupportedFallbacks.isEmpty()) {
                        unparse.context
                    } else {
                        val cb = unparse.context.toBuilder()
                        unsupportedFallbacks.forEach { (col, origin) ->
                            cb.addWarnings(
                                PlanWarning
                                    .newBuilder()
                                    .setCode("unsupported_type_as_binary")
                                    .setMessage(
                                        "Column '$col' has unsupported type '$origin'; emitted as opaque binary.",
                                    ).setSourceStage("execute")
                                    .setSourceService("workers/postgres")
                                    .build(),
                            )
                        }
                        cb.build()
                    }

                var index = 0
                var rowsTotal = 0L
                var firstEmitted = false
                for (batch in converter.convert(resultSet, opt.rowLimit)) {
                    if (!currentCoroutineContext().isActive) break
                    val root = batch.root
                    val rowCount = batch.rowCount.toLong()
                    rowsTotal += rowCount
                    val ipcBytes = root?.let { ArrowIpcSerializer.serializeBatch(it) } ?: ByteArray(0)
                    val builder =
                        ResultBatch
                            .newBuilder()
                            .setArrowIpc(ipcBytes.toByteString())
                            .setBatchIndex(index)
                            .setBatchRowCount(rowCount)
                            .setIsFirst(!firstEmitted)
                            .setIsLast(false)
                            .setContext(if (!firstEmitted) firstBatchContext else unparse.context)
                    if (!firstEmitted) {
                        builder.setSchemaFingerprint(
                            root?.let { ArrowIpcSerializer.fingerprintFor(it.schema) } ?: fingerprint,
                        )
                        firstEmitted = true
                    }
                    batch.rounded.forEach { (column, scale) ->
                        builder.addMessages(
                            ResponseMessage
                                .newBuilder()
                                .setSeverity(Severity.WARNING)
                                .setCode("numeric_scale_rounded")
                                .setHumanMessage(
                                    "Column '$column' has no declared scale and was sized to $scale decimal " +
                                        "place(s) from the first batch; values in this batch with more were rounded.",
                                ),
                        )
                    }
                    batch.rejections.forEach { rej ->
                        builder.addMessages(
                            ResponseMessage
                                .newBuilder()
                                .setSeverity(Severity.WARNING)
                                .setCode("blob_too_large")
                                .setHumanMessage(
                                    "Row dropped: column type '${rej.typeName}' value of ${rej.sizeBytes}B " +
                                        "exceeds max-blob-bytes-per-cell ${opt.maxBlobBytesPerCell}.",
                                ),
                        )
                    }
                    if (opt.rowLimit in 1..rowsTotal) {
                        // ES — the row-cap exit is a tail marker like any other, and carries the
                        // receipt. (The tail marker below is emitted after the break as well, so
                        // both `is_last` batches on this path are complete on their own.)
                        builder.setIsLast(true)
                        rowsStreamed = rowsTotal
                        builder.setReceiptIfPresent(receipt(request, sql, parameters, rowsTotal, startedNanos, rls))
                    }
                    emit(builder.build())
                    root?.close()
                    index++
                    if (opt.rowLimit in 1..rowsTotal) break
                }

                // Always emit a tail marker so callers can rely on `is_last`. If no batch was
                // emitted yet (empty result set), the tail IS the first batch — attach the
                // unsupported-type warnings here so they still reach the caller, and a zero-row
                // batch of the statement's schema, so an answer with no rows still names its
                // columns (BI C-5). After data batches the tail stays empty.
                rowsStreamed = rowsTotal
                emit(
                    ResultBatch
                        .newBuilder()
                        .setBatchIndex(index)
                        .setIsFirst(!firstEmitted)
                        .setIsLast(true)
                        .setContext(if (!firstEmitted) firstBatchContext else unparse.context)
                        .let { b -> if (!firstEmitted) b.setSchemaFingerprint(fingerprint) else b }
                        .setArrowIpc(
                            (if (firstEmitted) ByteArray(0) else ArrowIpcSerializer.serializeEmpty(schema, allocator))
                                .toByteString(),
                        )
                        // ES — the statement half rides the tail marker (⚑ES-1): rows and time
                        // are only known here.
                        .setReceiptIfPresent(receipt(request, sql, parameters, rowsTotal, startedNanos, rls))
                        .build(),
                )
            } catch (t: Throwable) {
                if (t is kotlinx.coroutines.CancellationException) {
                    runCatching { statement?.cancel() }
                    throw t
                }
                if (t is ConnectionPoolManager.UnknownConnectionException) {
                    emit(
                        errorBatch(
                            "connection_not_supported",
                            t.message ?: "unknown connection_id",
                            context,
                            receipt(request, sql, parameters, rowsStreamed, startedNanos, rls),
                        ),
                    )
                    return@flow
                }
                if (t is QuestionRefused) {
                    logFailure("Question refused (${t.code})", request, t, sql, bindCount)
                    // Nothing ran, so the receipt names no statement.
                    emit(errorBatch(t.code, t.message, context, receipt(request, sql = null, rls = rls)))
                    return@flow
                }
                if (sql != null) {
                    logFailure("Worker pipeline failed", request, t, sql, bindCount)
                } else {
                    logFailure("Worker pipeline failed before SQL was produced", request, t)
                }
                emit(
                    errorBatch(
                        if (t.saysUnavailable()) "translator_unavailable" else "worker_execution_failed",
                        t.message ?: "Unhandled worker error.",
                        context,
                        // Failed AT execution: the statement exists, and it is precisely the one
                        // the reader wants (ES task list 1, the two error cases).
                        receipt(request, sql, parameters, rowsStreamed, startedNanos, rls),
                    ),
                )
            } finally {
                runCatching { resultSet?.close() }
                runCatching { statement?.close() }
                // Not a commit: that would keep what the statement has set for its session for the next question.
                runCatching { connection?.rollback() }
                runCatching { connection?.close() }
                active.decrementAndGet()
            }
        }.flowOn(Dispatchers.IO)
    }

    /** One batch with one row, or with one message; what is not known leaves as a gRPC status ([ProcedureCalls]). */
    private fun executeProcedure(request: ExecuteRequest): Flow<ResultBatch> =
        flow {
            active.incrementAndGet()
            val started = System.nanoTime()
            try {
                val outcome = procedures.call(request, clamp(request.options).timeoutSeconds)
                val receipt =
                    receipt(
                        request,
                        outcome.sql,
                        ProcedureCalls.parametersOf(request.plan.procedureCall),
                        rowsTotal = if (outcome is ProcedureCalls.Outcome.Row) 1L else 0L,
                        startedNanos = started,
                        rls = RlsOutcome.RLS_NOT_REQUIRED,
                    )
                emit(
                    when (outcome) {
                        is ProcedureCalls.Outcome.Row ->
                            ResultBatch
                                .newBuilder()
                                .setIsFirst(true)
                                .setIsLast(true)
                                .setArrowIpc(outcome.arrowIpc.toByteString())
                                .setBatchRowCount(1)
                                .setSchemaFingerprint(ArrowIpcSerializer.fingerprintFor(outcome.schema))
                                .setContext(request.context)
                                .setReceiptIfPresent(receipt)
                                .build()
                        is ProcedureCalls.Outcome.Refused ->
                            errorBatch(outcome.code, outcome.message, request.context, receipt, outcome.targetCode)
                    },
                )
            } finally {
                active.decrementAndGet()
            }
        }.flowOn(Dispatchers.IO)

    /** One ordered request, one transaction, and no success batch before commit. */
    private fun executeRowWrites(
        request: ExecuteRequest,
        requiresTenant: Boolean,
        tenantUuid: UUID?,
    ): Flow<ResultBatch> {
        if (pool.isReadOnly(request.connectionId)) {
            return flowOf(
                errorBatch(
                    "connection_read_only",
                    "Row writes require a read-write connection.",
                    request.context,
                    receipt(
                        request,
                        sql = null,
                        rls = if (requiresTenant) RlsOutcome.RLS_FAILED else RlsOutcome.RLS_NOT_REQUIRED,
                    ),
                ),
            )
        }
        return flow {
            active.incrementAndGet()
            var connection: Connection? = null
            var statement: PreparedStatement? = null
            var seq = 0
            var committing = false
            val statements = mutableListOf<String>()
            val bindings = mutableListOf<ParameterBinding>()
            val started = System.nanoTime()
            var rls = if (requiresTenant) RlsOutcome.RLS_FAILED else RlsOutcome.RLS_NOT_REQUIRED
            val batch =
                try {
                    require(request.plan.rowWrites.rowsCount > 0) { "row_writes must not be empty" }
                    val contexts = RowWriteContexts(request.context)
                    // The first row takes the model that the plan was checked with, and the others the same one.
                    var model = ""
                    val unparsed =
                        request.plan.rowWrites.rowsList.mapIndexed { index, row ->
                            seq = index
                            currentCoroutineContext().ensureActive()
                            val unparse =
                                translator.unparse(
                                    UnparseRequest
                                        .newBuilder()
                                        .setPlan(
                                            PlanNode.newBuilder().setRowWrites(RowWrites.newBuilder().addRows(row)),
                                        ).setTargetLanguage(Language.SQL)
                                        .setTargetDialect(SqlDialect.POSTGRESQL)
                                        .setOptimize(false)
                                        .setContext(contexts.of(row))
                                        .setModelName(model)
                                        // The first row settles the model, and each other one names that answer's.
                                        .setCheckedModel(if (index == 0) request.checkedModel else "")
                                        .build(),
                                )
                            if (index == 0) {
                                model = unparse.modelName
                            } else if (model.isEmpty() != unparse.modelName.isEmpty()) {
                                // Two versions of translate have answered, so perhaps from two models.
                                throw Status.UNAVAILABLE
                                    .withDescription("translate names the model of some rows and not of the others")
                                    .asRuntimeException()
                            }
                            unparse.messagesList.firstOrNull { it.severity == Severity.ERROR }?.let {
                                throw RowWriteFailure(it.code, it.humanMessage)
                            }
                            unparse
                        }
                    connection = pool.acquire(request.connectionId)
                    connection.autoCommit = false
                    if (requiresTenant) {
                        connection.createStatement().use { it.execute("SET LOCAL app.tenant_id = '$tenantUuid'") }
                        rls = RlsOutcome.RLS_APPLIED
                    }
                    val answers = mutableListOf<Pair<Long, String?>>()
                    for ((index, unparse) in unparsed.withIndex()) {
                        seq = index
                        currentCoroutineContext().ensureActive()
                        statements += unparse.output
                        bindings += unparse.context.parametersList
                        val prepared = connection.prepareStatement(unparse.output)
                        statement = prepared
                        prepared.use { ps ->
                            bindParameters(ps, unparse.context.parametersList)
                            ps.queryTimeout = clamp(request.options).timeoutSeconds
                            ps.executeQuery().use { rs ->
                                check(rs.next()) { "row write must answer exactly one row" }
                                val affected = rs.getLong("rows_affected")
                                check(!rs.wasNull()) { "rows_affected must not be null" }
                                val prior = rs.getString("prior")
                                check(!rs.next()) { "row write answered more than one row" }
                                answers += affected to prior
                            }
                        }
                        statement = null
                    }
                    val schema =
                        Schema(
                            listOf(
                                Field("seq", FieldType.notNullable(ArrowType.Int(32, true)), null),
                                Field("rows_affected", FieldType.notNullable(ArrowType.Int(64, true)), null),
                                Field("prior", FieldType.nullable(ArrowType.Utf8()), null),
                            ),
                        )
                    val bytes =
                        VectorSchemaRoot.create(schema, allocator).use { root ->
                            root.allocateNew()
                            answers.forEachIndexed { index, (affected, prior) ->
                                (root.getVector(0) as IntVector).setSafe(index, index)
                                (root.getVector(1) as BigIntVector).setSafe(index, affected)
                                val vector = root.getVector(2) as VarCharVector
                                if (prior ==
                                    null
                                ) {
                                    vector.setNull(index)
                                } else {
                                    vector.setSafe(index, prior.toByteArray(Charsets.UTF_8))
                                }
                            }
                            root.rowCount = answers.size
                            ArrowIpcSerializer.serializeBatch(root)
                        }
                    currentCoroutineContext().ensureActive()
                    committing = true
                    connection.commitSeen()
                    ResultBatch
                        .newBuilder()
                        .setIsFirst(true)
                        .setIsLast(true)
                        .setArrowIpc(bytes.toByteString())
                        .setBatchRowCount(answers.size.toLong())
                        .setSchemaFingerprint(ArrowIpcSerializer.fingerprintFor(schema))
                        .setContext(request.context)
                        .setReceiptIfPresent(
                            receipt(
                                request,
                                statements.joinToString(";\n"),
                                bindings,
                                answers.size.toLong(),
                                started,
                                rls,
                            ),
                        ).build()
                } catch (t: Throwable) {
                    runCatching { statement?.cancel() }
                    runCatching { connection?.rollback() }
                    if (t is kotlinx.coroutines.CancellationException) throw t
                    // A refusal answers the caller about its rows: the service has not failed.
                    if (t !is RowWriteFailure) {
                        logFailure(
                            "Row write failed",
                            request,
                            t,
                            statements.takeIf { it.isNotEmpty() }?.joinToString(";\n"),
                            bindings.size,
                        )
                    }
                    val why = t.message ?: t.javaClass.simpleName
                    val (code, message) =
                        when {
                            // It is about the whole write and about no row of it.
                            t.saysUnavailable() -> "translator_unavailable" to "No row was written: $why"
                            else ->
                                ((t as? RowWriteFailure)?.code ?: "worker_execution_failed") to
                                    "row_writes ${if (committing) "commit" else "seq $seq"}: $why"
                        }
                    errorBatch(
                        code,
                        message,
                        request.context,
                        receipt(
                            request,
                            statements.takeIf { it.isNotEmpty() }?.joinToString(";\n"),
                            bindings,
                            startedNanos = started,
                            rls = rls,
                        ),
                    )
                } finally {
                    runCatching { statement?.close() }
                    runCatching { connection?.close() }
                    active.decrementAndGet()
                }
            emit(batch)
        }.flowOn(Dispatchers.IO)
    }

    private class RowWriteFailure(
        val code: String,
        message: String,
    ) : RuntimeException(message)

    /**
     * Whether translate was not reached, or does not say which model is the current one. It is the only one asked over
     * gRPC here, and always before anything is sent to the database: the same request can come again.
     */
    private fun Throwable.saysUnavailable(): Boolean {
        val status =
            when (this) {
                is StatusException -> status
                is StatusRuntimeException -> status
                else -> return false
            }
        return status.code == Status.Code.UNAVAILABLE || status.code == Status.Code.DEADLINE_EXCEEDED
    }

    private fun clamp(options: org.tatrman.worker.v1.ExecutionOptions): ClampedOptions {
        val batch = options.batchSizeRows.takeIf { it > 0 } ?: limits.defaultBatchSizeRows
        val cappedBatch = minOf(batch, limits.maxBatchSizeRows)
        val timeout = options.timeoutSeconds.takeIf { it > 0L } ?: limits.defaultTimeoutSeconds
        val cappedTimeout = minOf(timeout, limits.maxTimeoutSeconds).toInt()
        return ClampedOptions(
            batchSizeRows = cappedBatch,
            timeoutSeconds = cappedTimeout,
            rowLimit = options.rowLimit,
            maxBlobBytesPerCell = limits.maxBlobBytesPerCell,
        )
    }

    private fun bindParameters(
        stmt: PreparedStatement,
        bindings: List<ParameterBinding>,
    ) {
        bindings.forEachIndexed { idx, binding ->
            val pos = idx + 1
            val v = binding.value
            if (!binding.hasValue() || v.isNull) {
                stmt.setNull(pos, typeOfEmpty(binding.type))
                return@forEachIndexed
            }
            when (v.vCase) {
                Value.VCase.STRING_VALUE -> stmt.setString(pos, v.stringValue)
                Value.VCase.INT_VALUE -> stmt.setLong(pos, v.intValue)
                Value.VCase.FLOAT_VALUE -> stmt.setDouble(pos, v.floatValue)
                Value.VCase.BOOL_VALUE -> stmt.setBoolean(pos, v.boolValue)
                Value.VCase.DATETIME_VALUE -> stmt.setTimestamp(pos, parseTimestampParam(v.datetimeValue))
                Value.VCase.V_NOT_SET -> stmt.setNull(pos, typeOfEmpty(binding.type))
            }
        }
    }

    /**
     * Parse the PipelineContext tenant to a canonical UUID, or null when absent/blank/invalid.
     * Validating to a UUID first guarantees the `SET LOCAL` literal is injection-safe (matches
     * Midas-core's TenantContext discipline).
     */
    private fun parseTenant(tenantId: String?): UUID? =
        if (tenantId.isNullOrBlank()) {
            null
        } else {
            runCatching { UUID.fromString(tenantId.trim()) }.getOrNull()
        }

    /**
     * ES — the worker's half of the execution receipt, for whichever batch is about to carry it.
     *
     * `statement_kind` is derived, not passed: a [sql] the worker holds means `SQL_EXECUTED` (even
     * on the error stream — a run that failed AT execution has a statement, and that is exactly
     * the one the reader wants), and no statement means `NONE` (it failed before unparse).
     * Returns null when building it threw; the caller emits its batch regardless.
     */
    private fun receipt(
        request: ExecuteRequest,
        sql: String?,
        parameters: List<ParameterBinding> = emptyList(),
        rowsTotal: Long = 0L,
        startedNanos: Long? = null,
        rls: RlsOutcome,
    ): ExecutionReceipt? =
        ExecutionReceiptBuilder.statementHalf(
            kind = if (sql != null) StatementKind.SQL_EXECUTED else StatementKind.NONE,
            dialect = SqlDialect.POSTGRESQL.name,
            sql = sql,
            parameters = parameters,
            connectionId = request.connectionId,
            engineLabel = "$ENGINE_ID@${request.connectionId}",
            rowsTotal = rowsTotal,
            durationMs = startedNanos?.let { (System.nanoTime() - it) / 1_000_000 } ?: 0L,
            rls = rls,
            correlationId = request.context.correlationId,
        )

    /**
     * The log of a run that failed. The warning names the run and the error, by its class and its SQLSTATE. The driver's
     * exception carries that code, also when another exception wraps it. The statement and the error's message can hold
     * values, so they and the exception, whose trace repeats the message, are at DEBUG.
     */
    private fun logFailure(
        what: String,
        request: ExecuteRequest,
        failure: Throwable,
        sql: String? = null,
        bindings: Int = 0,
    ) {
        val correlationId = request.context.correlationId.ifEmpty { "(empty)" }
        // Causes can go round in a circle.
        val causes = generateSequence(failure) { it.cause }.take(MAX_CAUSES)
        val state = causes.filterIsInstance<SQLException>().firstNotNullOfOrNull { it.sqlState?.ifEmpty { null } }
        log.warn(
            "{} for connection_id={}{} correlation_id={} : {} sqlstate={}",
            what,
            request.connectionId,
            sql?.let { " (bindings=$bindings, sql of ${it.length} chars)" }.orEmpty(),
            correlationId,
            failure.javaClass.name,
            state ?: "(none)",
        )
        if (log.isDebugEnabled) {
            log.debug(
                "{} for connection_id={} correlation_id={}{} : {}",
                what,
                request.connectionId,
                correlationId,
                sql?.let { " sql=[$it]" }.orEmpty(),
                failure.message,
                failure,
            )
        }
    }

    private fun errorBatch(
        code: String,
        message: String,
        context: org.tatrman.plan.v1.PipelineContext =
            org.tatrman.plan.v1.PipelineContext
                .getDefaultInstance(),
        receipt: ExecutionReceipt? = null,
        targetCode: String = "",
    ): ResultBatch =
        ResultBatch
            .newBuilder()
            .setIsFirst(true)
            .setIsLast(true)
            .setArrowIpc(ByteArray(0).toByteString())
            .setContext(context)
            .setReceiptIfPresent(receipt)
            .addMessages(
                ResponseMessage
                    .newBuilder()
                    .setSeverity(Severity.ERROR)
                    .setCode(code)
                    .setHumanMessage(message)
                    .setTargetCode(targetCode),
            ).build()

    data class ExecutionLimits(
        val defaultBatchSizeRows: Int,
        val maxBatchSizeRows: Int,
        val defaultTimeoutSeconds: Long,
        val maxTimeoutSeconds: Long,
        val maxBlobBytesPerCell: Long,
    )

    private data class ClampedOptions(
        val batchSizeRows: Int,
        val timeoutSeconds: Int,
        val rowLimit: Long,
        val maxBlobBytesPerCell: Long,
    )

    companion object {
        private val log = LoggerFactory.getLogger(ExecutePipeline::class.java)

        /** How far the log searches an error's causes for the database's code. */
        private const val MAX_CAUSES = 20

        /** How this worker names itself in `ExecutionReceipt.engine_label` (`<id>@<connection>`). */
        const val ENGINE_ID = "worker-postgres"
    }
}

/**
 * Attach a receipt when there is one. A null receipt is the best-effort path (ES architecture §7):
 * the batch goes out unchanged, because a run must never fail over its own bookkeeping.
 */
private fun ResultBatch.Builder.setReceiptIfPresent(receipt: ExecutionReceipt?): ResultBatch.Builder =
    also { if (receipt != null) it.setReceipt(receipt) }
