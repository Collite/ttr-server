// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import com.google.protobuf.ByteString
import com.google.protobuf.Descriptors.FieldDescriptor.JavaType
import com.google.protobuf.Message
import io.grpc.Status
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import org.tatrman.automation.LedgerTestDb
import org.tatrman.automation.bundle.Bundle
import org.tatrman.automation.bundle.ManifestColumn
import org.tatrman.automation.identity.ServiceTokens
import org.tatrman.automation.runner.ArrowTables
import org.tatrman.automation.runner.Door
import org.tatrman.automation.runner.DoorRead
import org.tatrman.automation.runner.DoorWrite
import org.tatrman.automation.runner.PartsDoor
import org.tatrman.automation.runner.QueryDoor
import org.tatrman.automation.runner.QueryRun
import org.tatrman.automation.runner.Table
import org.tatrman.automation.runner.WriteResult
import org.tatrman.automation.writer.RowWritesQueryFake
import org.tatrman.automation.writer.writerModelHandle
import org.tatrman.common.v1.ResponseMessage
import org.tatrman.common.v1.Severity
import org.tatrman.plan.v1.PlanNode
import org.tatrman.plan.v1.QualifiedName
import org.tatrman.plan.v1.SchemaCode
import org.tatrman.query.v1.CompileResponse
import org.tatrman.query.v1.ErReadScope
import org.tatrman.query.v1.RunRequest
import org.tatrman.translate.snapshot.withPlanNamespaces
import org.tatrman.translate.v1.Language
import org.tatrman.translate.v1.SqlDialect
import org.tatrman.translator.orchestrator.ParseResult
import org.tatrman.translator.orchestrator.Translator
import org.tatrman.translator.orchestrator.UnparseResult
import org.tatrman.translator.params.SqlParam
import org.tatrman.worker.v1.ResultBatch
import java.time.ZoneOffset
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The verdict tables in a schema of the component database, behind the product's own door: the pinned translator lowers
 * the reads and the writes, and the database carries them out. The recipes' own parts are read from [parts].
 */
class VerdictRuns(
    @Volatile var parts: PartsDoor,
    bundle: () -> Bundle,
) : Door {
    private val tables = VerdictReads(bundle)
    private val writer =
        RowWritesQueryFake(LedgerTestDb.ready().getDataSource(), mapOf("auto-write" to SCHEMA), bundle, tables)

    /** The answers to the write requests, one each; without one the request is carried out and answered. */
    val answers = CopyOnWriteArrayList<Answer>()
    val requests: List<RunRequest> get() = writer.writes.toList()

    /** Runs before each request, when the writer has made it. */
    @Volatile
    var onWrite: (DoorWrite) -> Unit = {}

    /** Runs after each request that was answered. */
    @Volatile
    var onWritten: (DoorWrite) -> Unit = {}

    enum class Answer {
        DONE,
        LOST_AFTER_COMMIT,
        QUERY_LOST_AFTER_COMMIT,
        LOST_BEFORE,
        UNAVAILABLE,
        REFUSED,
        NO_ROOM,
        ROW_FAILED,
    }

    private val query =
        object : QueryRun {
            override suspend fun compile(request: RunRequest): CompileResponse = tables.compile(request)

            override fun run(request: RunRequest): Flow<ResultBatch> =
                if (request.sourceLanguage != Language.REL_NODE) {
                    tables.run(request)
                } else {
                    flow {
                        when (answers.removeFirstOrNull() ?: Answer.DONE) {
                            Answer.DONE -> writer.run(request).collect { emit(it) }
                            Answer.LOST_AFTER_COMMIT -> {
                                check(writer.run(request).toList().all { it.messagesCount == 0 }) { "not carried out" }
                                emit(message("worker_stream_failed", "UNAVAILABLE: gone from db1"))
                            }
                            Answer.QUERY_LOST_AFTER_COMMIT -> {
                                check(writer.run(request).toList().all { it.messagesCount == 0 }) { "not carried out" }
                                emit(message("query_failed", "gone from db1"))
                            }
                            Answer.LOST_BEFORE -> emit(message("worker_stream_failed", "UNAVAILABLE: gone from db1"))
                            Answer.UNAVAILABLE -> throw Status.UNAVAILABLE.asRuntimeException()
                            Answer.REFUSED -> emit(message("access_denied", "no"))
                            Answer.NO_ROOM -> emit(message("query_unavailable", "no room for it; nothing has run"))
                            Answer.ROW_FAILED -> emit(message("worker_execution_failed", "row_writes seq 0: refused"))
                        }
                    }
                }
        }

    private val door =
        QueryDoor(
            query,
            mapOf("hero/automation_db" to "auto-read"),
            ServiceTokens(emptyMap(), { error("the caller has its token") }),
            mapOf("hero/automation_db" to "auto-write"),
        )

    override suspend fun read(read: DoorRead) =
        if (read.island.endsWith("/verdicts")) door.read(read) else parts.read(read)

    override suspend fun write(write: DoorWrite): WriteResult {
        onWrite(write)
        return door.write(write).also { onWritten(write) }
    }

    companion object {
        const val SCHEMA = "verdicts"
        val ROUTES = setOf("hero/automation_db")

        private fun message(
            code: String,
            text: String,
        ): ResultBatch =
            ResultBatch
                .newBuilder()
                .setIsFirst(true)
                .setIsLast(true)
                .addMessages(
                    ResponseMessage
                        .newBuilder()
                        .setSeverity(Severity.ERROR)
                        .setCode(code)
                        .setHumanMessage(text),
                ).build()
    }
}

/** A read over the model's entities, lowered as the translate service does it and run on the component database. */
private class VerdictReads(
    bundle: () -> Bundle,
) : QueryRun {
    private val model by lazy { writerModelHandle(bundle()) }

    override suspend fun compile(request: RunRequest): CompileResponse =
        CompileResponse
            .newBuilder()
            .setPlan(plan(request))
            .setErReads(
                ErReadScope.newBuilder().addObjects("er.entity.${ENTITY.find(request.source)!!.groupValues[1]}"),
            ).build()

    override fun run(request: RunRequest): Flow<ResultBatch> =
        flow {
            val plan = placed(plan(request))
            val physical =
                Translator(withPlanNamespaces(model, plan))
                    .unparseFromRelNode(
                        plan,
                        Language.SQL,
                        SqlDialect.POSTGRESQL,
                        parameters = request.context.parametersList,
                    ).let { it as? UnparseResult.Success ?: error("$it") }
            val table =
                LedgerTestDb.ready().getDataSource().connection.use { c ->
                    // The search path of the connection, as worker-postgres sets it.
                    c.autoCommit = false
                    c.createStatement().use {
                        it.execute(
                            "SET LOCAL search_path = \"${VerdictRuns.SCHEMA}\", pg_catalog",
                        )
                    }
                    c.prepareStatement(physical.output).use { statement ->
                        physical.parameters.forEachIndexed { i, p -> statement.setString(i + 1, p.value.stringValue) }
                        statement.executeQuery().use { rs ->
                            val columns =
                                (1..rs.metaData.columnCount).map {
                                    val type =
                                        when (rs.metaData.getColumnTypeName(it)) {
                                            "text", "varchar" -> "text"
                                            "timestamp" -> "timestamp"
                                            else -> "bigint"
                                        }
                                    ManifestColumn(rs.metaData.getColumnLabel(it), type)
                                }
                            Table(
                                columns,
                                buildList {
                                    while (rs.next()) {
                                        add(
                                            columns.mapIndexed { i, column ->
                                                when (column.type) {
                                                    "text" -> rs.getString(i + 1)
                                                    // As the worker reads it: in the zone of its own machine.
                                                    "timestamp" ->
                                                        rs
                                                            .getTimestamp(i + 1)
                                                            .toInstant()
                                                            .atOffset(ZoneOffset.UTC)
                                                            .toLocalDateTime()
                                                    else -> rs.getLong(i + 1)
                                                }
                                            },
                                        )
                                    }
                                },
                            )
                        }
                    }
                }
            emit(
                ResultBatch
                    .newBuilder()
                    .setIsFirst(true)
                    .setIsLast(true)
                    .setBatchRowCount(table.rows.size.toLong())
                    .setArrowIpc(ByteString.copyFrom(ArrowTables.encode(table)))
                    .build(),
            )
        }

    private fun plan(request: RunRequest): PlanNode =
        Translator(model)
            .parseToRelNode(
                source = request.source,
                sourceLanguage = Language.SQL,
                targetSchema = SchemaCode.DB,
                sourceSchema = request.sourceSchema,
                parameters = request.context.parametersList.map { SqlParam(it.name, it.type, it.value.stringValue) },
            ).let { it as? ParseResult.Success ?: error("$it") }
            .plan

    /** Dispatch gives a table without a namespace the schema of its connection. */
    private fun placed(plan: PlanNode): PlanNode = plan.toBuilder().also(::place).build()

    private fun place(at: Message.Builder) {
        if (at is QualifiedName.Builder) {
            if (at.schemaCode == SchemaCode.DB && at.namespace.isEmpty()) at.namespace = VerdictRuns.SCHEMA
            return
        }
        for (field in at.allFields.keys.filter { it.javaType == JavaType.MESSAGE && !it.isMapField }) {
            if (field.isRepeated) {
                repeat(at.getRepeatedFieldCount(field)) { place(at.getRepeatedFieldBuilder(field, it)) }
            } else {
                place(at.getFieldBuilder(field))
            }
        }
    }

    private companion object {
        val ENTITY = Regex("FROM \"(\\w+)\"")
    }
}
