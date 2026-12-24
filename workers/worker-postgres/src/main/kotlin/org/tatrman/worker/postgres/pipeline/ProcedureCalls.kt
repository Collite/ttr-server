// SPDX-License-Identifier: Apache-2.0
package org.tatrman.worker.postgres.pipeline

import io.grpc.Status
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.apache.arrow.memory.RootAllocator
import org.apache.arrow.vector.BigIntVector
import org.apache.arrow.vector.BitVector
import org.apache.arrow.vector.FieldVector
import org.apache.arrow.vector.Float8Vector
import org.apache.arrow.vector.IntVector
import org.apache.arrow.vector.TimeStampNanoTZVector
import org.apache.arrow.vector.VarCharVector
import org.apache.arrow.vector.VectorSchemaRoot
import org.apache.arrow.vector.types.FloatingPointPrecision
import org.apache.arrow.vector.types.TimeUnit
import org.apache.arrow.vector.types.pojo.ArrowType
import org.apache.arrow.vector.types.pojo.Field
import org.apache.arrow.vector.types.pojo.FieldType
import org.apache.arrow.vector.types.pojo.Schema
import org.postgresql.util.PSQLException
import org.slf4j.LoggerFactory
import org.tatrman.plan.v1.Literal
import org.tatrman.plan.v1.ParameterBinding
import org.tatrman.plan.v1.ProcedureCall
import org.tatrman.worker.postgres.arrow.ArrowIpcSerializer
import org.tatrman.worker.postgres.connection.ConnectionPoolManager
import org.tatrman.worker.v1.ExecuteRequest
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.SQLException
import java.sql.Types
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Executes a stored procedure call: one `CALL`, sent once.
 *
 * **What the caller may conclude.** [Outcome.Refused] becomes a message in the answer and says that nothing of the call
 * stayed. When the worker does not know that, it throws a gRPC status instead. So a refusal is given only for a call that
 * was never sent, or that failed in a session that then confirmed the rollback, or whose commit the database refused.
 *
 * **The transaction is explicit, and not only for the rollback.** With autocommit on, the driver itself runs a statement
 * a second time when it fails with SQLSTATE `26000`. The price is that a procedure cannot commit inside: the database
 * answers `2D000`.
 */
internal class ProcedureCalls(
    private val pool: ConnectionPoolManager,
    private val allocator: RootAllocator,
) {
    sealed interface Outcome {
        /** The statement that was sent; null when none was. */
        val sql: String?

        class Row(
            override val sql: String,
            val schema: Schema,
            val arrowIpc: ByteArray,
        ) : Outcome

        class Refused(
            val code: String,
            val message: String,
            val targetCode: String = "",
            override val sql: String? = null,
        ) : Outcome
    }

    /** The node cannot be bound, or its row cannot be read as declared. */
    private class ShapeException(
        message: String,
    ) : RuntimeException(message)

    private enum class Phase { STARTING, CALLING, READING, COMMITTING, COMMITTED }

    suspend fun call(
        request: ExecuteRequest,
        timeoutSeconds: Int,
    ): Outcome {
        val call = request.plan.procedureCall
        val sql =
            try {
                statementOf(call, request.connectionId)
            } catch (e: ShapeException) {
                return Outcome.Refused(PROCEDURE_SHAPE, e.message.orEmpty())
            }
        if (request.connectionId !in pool.procedureConnections) {
            return Outcome.Refused(
                PROCEDURE_NOT_STARTED,
                "Connection '${request.connectionId}' does not execute procedures: it is read-only or bound to a " +
                    "tenant, or its JDBC URL sets autosave.",
            )
        }

        var phase = Phase.STARTING
        var connection: Connection? = null
        var statement: PreparedStatement? = null
        try {
            connection = pool.acquire(request.connectionId)
            connection.autoCommit = false
            val prepared = connection.prepareStatement(sql)
            statement = prepared
            call.argsList.forEachIndexed { i, arg -> bind(prepared, i + 1, arg.name, arg.value) }
            prepared.queryTimeout = timeoutSeconds
            currentCoroutineContext().ensureActive()

            phase = Phase.CALLING
            val (schema, bytes) =
                cancelledWithItsCaller(prepared) {
                    prepared.executeQuery().use { rows ->
                        phase = Phase.READING
                        readRow(rows, call)
                    }
                }
            // A procedure may catch the cancellation and return as if nothing had happened: nobody waits for its commit.
            // The scope above has thrown by now if the caller was seen gone; this says so where it matters.
            currentCoroutineContext().ensureActive()

            phase = Phase.COMMITTING
            connection.clearWarnings()
            connection.commit()
            // After a COMMIT refused with 26000 the driver sends it again by itself. That one finds no transaction, and
            // the database answers with a warning and success.
            if (generateSequence(connection.warnings) { it.nextWarning }.any { it.sqlState == NO_TRANSACTION }) {
                error("the commit found no transaction")
            }
            phase = Phase.COMMITTED
            return Outcome.Row(sql, schema, bytes)
        } catch (t: Throwable) {
            val undone = phase != Phase.COMMITTED && runCatching { connection?.rollback() }.isSuccess
            // The database's message can quote a value of the call, so the log gets the code only.
            log.warn(
                "Procedure {} on {} failed in {}: {} {}",
                call.procedure,
                request.connectionId,
                phase,
                t.javaClass.simpleName,
                (t as? SQLException)?.sqlState.orEmpty(),
            )
            if (t is CancellationException) throw t
            currentCoroutineContext().ensureActive()
            return refusal(t, phase, undone, sql)
                ?: throw Status.UNAVAILABLE
                    .withDescription("procedure_call: no answer from the database, the call may have been committed")
                    .withCause(t)
                    .asException()
        } finally {
            runCatching { statement?.close() }
            runCatching { connection?.close() }
        }
    }

    /** What [t] says about the call when it is certain that nothing of it stayed, else null. */
    private fun refusal(
        t: Throwable,
        phase: Phase,
        undone: Boolean,
        sql: String,
    ): Outcome.Refused? {
        val message = t.message ?: t.javaClass.simpleName
        if (phase == Phase.STARTING) {
            return if (t is ShapeException) {
                Outcome.Refused(PROCEDURE_SHAPE, message)
            } else {
                Outcome.Refused(PROCEDURE_NOT_STARTED, message)
            }
        }
        val state = (t as? SQLException)?.sqlState.orEmpty()
        val sessionLost = state.startsWith(CONNECTION_EXCEPTION) || state.startsWith(OPERATOR_INTERVENTION_SHUTDOWN)
        if (sessionLost) return null
        val raised = (t as? PSQLException)?.serverErrorMessage
        // An ERROR has undone the transaction by itself, also when the pool has dropped the connection since.
        if (!undone && raised?.severity != "ERROR") return null
        return when (phase) {
            Phase.CALLING ->
                raised?.let { Outcome.Refused(PROCEDURE_FAILED, it.message ?: message, state, sql) }
                    // The driver's own word, such as an answer without any row, and the call is rolled back.
                    ?: Outcome.Refused(PROCEDURE_SHAPE, message, sql = sql)
            // Only a plain ERROR refuses a commit. After anything graver the session is gone, and the commit unknown.
            Phase.COMMITTING ->
                raised
                    ?.takeIf { it.severity == "ERROR" }
                    ?.let { Outcome.Refused(PROCEDURE_FAILED, it.message ?: message, state, sql) }
            Phase.READING -> Outcome.Refused(PROCEDURE_SHAPE, message, sql = sql)
            Phase.STARTING, Phase.COMMITTED -> null
        }
    }

    /**
     * Runs the blocking [block] and cancels [statement] at the database as soon as the caller has gone: a blocked thread
     * does not notice a cancelled coroutine. It returns only when no cancellation is under way any more, so none can hit
     * the next statement of the connection.
     */
    private suspend fun <T> cancelledWithItsCaller(
        statement: PreparedStatement,
        block: () -> T,
    ): T =
        coroutineScope {
            val returned = AtomicBoolean(false)
            val watch =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    try {
                        awaitCancellation()
                    } finally {
                        withContext(NonCancellable) {
                            // Again and again: a cancellation before the statement has been sent does nothing.
                            while (!returned.get()) {
                                runCatching { statement.cancel() }
                                delay(CANCEL_EVERY_MILLIS)
                            }
                        }
                    }
                }
            try {
                block()
            } finally {
                returned.set(true)
                watch.cancel()
                withContext(NonCancellable) { watch.join() }
            }
        }

    /** Names only, every one quoted, parameters by name. A value is always a `?`. */
    private fun statementOf(
        call: ProcedureCall,
        connectionId: String,
    ): String {
        if (call.connection != connectionId) {
            throw ShapeException("The call names connection '${call.connection}', the request '$connectionId'.")
        }
        val name = call.procedure.split('.')
        if (name.size != 2) throw ShapeException("A procedure is named schema.name.")
        if (call.codeOut.isEmpty()) {
            throw ShapeException("A PostgreSQL procedure has no return value: code_out must name an output parameter.")
        }
        val inputs = call.argsList.map { it.name }
        val outputs = listOf(call.codeOut) + call.outsList.map { it.name }
        listOf(inputs, outputs).forEach { names ->
            names.groupBy { it }.values.firstOrNull { it.size > 1 }?.let {
                throw ShapeException("Parameter '${it.first()}' is named twice.")
            }
        }
        call.outsList.firstOrNull { it.type !in OUTPUTS }?.let {
            throw ShapeException("Output '${it.name}' has the unknown type '${it.type}'.")
        }
        // A parameter that is both an input and an output is sent with its value.
        val parameters =
            inputs.map { "${quoted(it)} => ?" } + (outputs - inputs.toSet()).map { "${quoted(it)} => NULL" }
        return "CALL ${quoted(name[0])}.${quoted(name[1])}(${parameters.joinToString(", ")})"
    }

    private fun quoted(identifier: String): String {
        if (identifier.isBlank() || identifier.any { it.code == 0 }) throw ShapeException("A name is empty or invalid.")
        return '"' + identifier.replace("\"", "\"\"") + '"'
    }

    /** Sent without a type: the database reads the value as the type its parameter is declared with. */
    private fun bind(
        statement: PreparedStatement,
        index: Int,
        name: String,
        value: Literal,
    ) {
        if (value.isNull) {
            statement.setNull(index, Types.OTHER)
            return
        }
        val text =
            when (value.valueCase) {
                Literal.ValueCase.STRING_VALUE -> value.stringValue
                Literal.ValueCase.INT_VALUE -> value.intValue.toString()
                Literal.ValueCase.FLOAT_VALUE -> value.floatValue.toString()
                Literal.ValueCase.BOOL_VALUE -> value.boolValue.toString()
                Literal.ValueCase.DATETIME_VALUE -> value.datetimeValue
                Literal.ValueCase.VALUE_NOT_SET, null ->
                    throw ShapeException("Argument '$name' has no value. A NULL is sent as is_null.")
            }
        statement.setObject(index, text, Types.OTHER)
    }

    /** The one row: the code first, then the declared outputs in their order. */
    private fun readRow(
        rows: ResultSet,
        call: ProcedureCall,
    ): Pair<Schema, ByteArray> {
        if (!rows.next()) throw ShapeException("The procedure answered no row.")
        // By the exact name: the driver's own lookup ignores the letter case.
        val columns = (1..rows.metaData.columnCount).associateBy { rows.metaData.getColumnLabel(it) }

        fun column(
            name: String,
            types: Set<String>?,
        ): Int {
            val index = columns[name] ?: throw ShapeException("The answer has no column '$name'.")
            val type = rows.metaData.getColumnTypeName(index)
            if (types != null && type !in types) {
                throw ShapeException("Output '$name' is a '$type' and cannot be read as declared.")
            }
            return index
        }

        val code =
            rows.getBigDecimal(column(call.codeOut, INTEGERS))?.intValueExact()
                ?: throw ShapeException("Output '${call.codeOut}' is NULL: the procedure gave no code.")
        val schema =
            Schema(
                listOf(Field(CODE_COLUMN, FieldType.notNullable(ArrowType.Int(32, true)), null)) +
                    call.outsList.map { Field(it.name, FieldType.nullable(OUTPUTS.getValue(it.type).arrow), null) },
            )
        val bytes =
            VectorSchemaRoot.create(schema, allocator).use { root ->
                root.allocateNew()
                (root.getVector(0) as IntVector).setSafe(0, code)
                call.outsList.forEachIndexed { i, out ->
                    write(root.getVector(i + 1), rows, column(out.name, OUTPUTS.getValue(out.type).columnTypes))
                }
                root.rowCount = 1
                ArrowIpcSerializer.serializeBatch(root)
            }
        if (rows.next()) throw ShapeException("The procedure answered more than one row.")
        return schema to bytes
    }

    private fun write(
        vector: FieldVector,
        rows: ResultSet,
        column: Int,
    ) {
        if (rows.getObject(column) == null) {
            vector.setNull(0)
            return
        }
        when (vector) {
            is BigIntVector -> vector.setSafe(0, rows.getBigDecimal(column).longValueExact())
            is Float8Vector -> vector.setSafe(0, rows.getDouble(column))
            is BitVector -> vector.setSafe(0, if (rows.getBoolean(column)) 1 else 0)
            is TimeStampNanoTZVector -> {
                // A timestamp without a zone is read as UTC, not in the zone of the worker's own machine.
                val at =
                    if (rows.metaData.getColumnTypeName(column) == "timestamp") {
                        rows.getObject(column, LocalDateTime::class.java).toInstant(ZoneOffset.UTC)
                    } else {
                        rows.getObject(column, OffsetDateTime::class.java).toInstant()
                    }
                vector.setSafe(0, Math.addExact(Math.multiplyExact(at.epochSecond, NANOS), at.nano.toLong()))
            }
            is VarCharVector -> vector.setSafe(0, rows.getString(column).toByteArray(Charsets.UTF_8))
            else -> throw ShapeException("No vector for column '${vector.name}'.")
        }
    }

    /** How an output with a surface type tag is answered, and from which column types (null: any, as its text). */
    private class Output(
        val arrow: ArrowType,
        val columnTypes: Set<String>?,
    )

    companion object {
        private val log = LoggerFactory.getLogger(ProcedureCalls::class.java)

        const val PROCEDURE_FAILED = "procedure_failed"
        const val PROCEDURE_NOT_STARTED = "procedure_not_started"
        const val PROCEDURE_SHAPE = "procedure_shape"

        private const val CODE_COLUMN = "code"
        private const val NANOS = 1_000_000_000L
        private const val CANCEL_EVERY_MILLIS = 100L

        /** SQLSTATE class 08, and of class 57 the codes of a session that the database ended. */
        private const val CONNECTION_EXCEPTION = "08"
        private const val OPERATOR_INTERVENTION_SHUTDOWN = "57P"
        private const val NO_TRANSACTION = "25P01"

        private val INTEGERS = setOf("int2", "int4", "int8", "numeric")
        private val OUTPUTS =
            mapOf(
                "int" to Output(ArrowType.Int(64, true), INTEGERS),
                "float" to
                    Output(
                        ArrowType.FloatingPoint(FloatingPointPrecision.DOUBLE),
                        INTEGERS + setOf("float4", "float8"),
                    ),
                "bool" to Output(ArrowType.Bool(), setOf("bool")),
                "datetime" to
                    Output(ArrowType.Timestamp(TimeUnit.NANOSECOND, "UTC"), setOf("timestamp", "timestamptz")),
                "text" to Output(ArrowType.Utf8(), null),
            )

        /** The arguments as a receipt lists them: names and types, never a value. */
        fun parametersOf(call: ProcedureCall): List<ParameterBinding> =
            call.argsList.map { arg ->
                ParameterBinding
                    .newBuilder()
                    .setName(arg.name)
                    .setType(
                        arg.value.type.ifEmpty {
                            when (arg.value.valueCase) {
                                Literal.ValueCase.INT_VALUE -> "int"
                                Literal.ValueCase.FLOAT_VALUE -> "float"
                                Literal.ValueCase.BOOL_VALUE -> "bool"
                                Literal.ValueCase.DATETIME_VALUE -> "datetime"
                                else -> "text"
                            }
                        },
                    ).build()
            }
    }
}
