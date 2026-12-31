// SPDX-License-Identifier: Apache-2.0
package org.tatrman.worker.postgres.pipeline

import io.grpc.Status
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.ints.shouldBeLessThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldNotContain
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.withTimeoutOrNull
import org.apache.arrow.memory.RootAllocator
import org.tatrman.common.v1.ResponseMessage
import org.tatrman.common.v1.Severity
import org.tatrman.plan.v1.ColumnRef
import org.tatrman.plan.v1.ColumnValue
import org.tatrman.plan.v1.Expression
import org.tatrman.plan.v1.FunctionCall
import org.tatrman.plan.v1.Literal
import org.tatrman.plan.v1.ParameterBinding
import org.tatrman.plan.v1.ParameterRef
import org.tatrman.plan.v1.PipelineContext
import org.tatrman.plan.v1.PlanNode
import org.tatrman.plan.v1.QualifiedName
import org.tatrman.plan.v1.RowWrite
import org.tatrman.plan.v1.RowWriteOp
import org.tatrman.plan.v1.RowWrites
import org.tatrman.plan.v1.Value
import org.tatrman.translate.v1.UnparseRequest
import org.tatrman.translate.v1.UnparseResponse
import org.tatrman.worker.postgres.client.TranslatorClient
import org.tatrman.worker.postgres.connection.ConnectionPoolManager
import org.tatrman.worker.v1.ExecuteRequest
import org.tatrman.worker.v1.ResultBatch
import java.lang.reflect.Proxy
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import kotlin.time.Duration.Companion.seconds

private fun parameter(name: String): Expression =
    Expression.newBuilder().setParameter(ParameterRef.newBuilder().setName(name)).build()

private fun literal(text: String): Expression =
    Expression.newBuilder().setLiteral(Literal.newBuilder().setType("text").setStringValue(text)).build()

private fun column(name: String): Expression =
    Expression.newBuilder().setColumnRef(ColumnRef.newBuilder().setName(name)).build()

private fun call(
    operation: String,
    vararg operands: Expression,
): Expression =
    Expression
        .newBuilder()
        .setFunction(FunctionCall.newBuilder().setOperation(operation).addAllOperands(operands.toList()))
        .build()

private fun binding(
    name: String,
    value: String,
): ParameterBinding =
    ParameterBinding
        .newBuilder()
        .setName(name)
        .setType("text")
        .setValue(Value.newBuilder().setStringValue(value))
        .build()

private fun insert(vararg values: Pair<String, Expression>): RowWrite =
    RowWrite
        .newBuilder()
        .setTarget(QualifiedName.newBuilder().setName("orders"))
        .setOp(RowWriteOp.INSERT)
        .addAllValues(
            values.map { (name, value) ->
                ColumnValue
                    .newBuilder()
                    .setName(name)
                    .setValue(value)
                    .build()
            },
        ).build()

/** [rows] new rows of three parameters each, named as a writer names them: one sequence for the whole request. */
private fun inserts(rows: Int): Pair<List<RowWrite>, List<ParameterBinding>> {
    val parameters = List(rows * 3) { binding("v$it", "value $it") }
    return List(rows) { r ->
        insert(*Array(3) { c -> "c$c" to parameter("v${r * 3 + c}") })
    } to parameters
}

/** The names a row's own expressions hold, in the order the lowering binds them. */
private fun names(expression: Expression): List<Expression> =
    when {
        expression.hasFunction() -> expression.function.operandsList.flatMap(::names)
        expression.hasParameter() || expression.hasLiteral() -> listOf(expression)
        else -> emptyList()
    }

/** Lowers a row as the translate service does: a parameter by its exact name, the last binding of a name counting. */
private class Lowering(
    /** The name of the model that the answer to the row of this number gives; a failure is thrown from here. */
    private val model: (Int) -> String = { "" },
) : TranslatorClient {
    val requests = mutableListOf<UnparseRequest>()

    override suspend fun probe() = Unit

    override suspend fun unparse(request: UnparseRequest): UnparseResponse {
        requests += request
        val row =
            request.plan.rowWrites.rowsList
                .single()
        val bindings = request.context.parametersList.associateBy { it.name }
        val values = row.valuesList.flatMap { names(it.value) } + names(row.where)
        val bound =
            values.map { value ->
                if (value.hasLiteral()) {
                    ParameterBinding
                        .newBuilder()
                        .setType(value.literal.type)
                        .setValue(Value.newBuilder().setStringValue(value.literal.stringValue))
                        .build()
                } else {
                    bindings[value.parameter.name]
                        ?: return UnparseResponse
                            .newBuilder()
                            .setContext(request.context)
                            .addMessages(
                                ResponseMessage
                                    .newBuilder()
                                    .setSeverity(Severity.ERROR)
                                    .setCode("row_writes_parameter")
                                    .setHumanMessage("Missing parameter ${value.parameter.name}"),
                            ).build()
                }
            }
        return UnparseResponse
            .newBuilder()
            .setModelName(model(requests.lastIndex))
            .setOutput("${row.op} ${row.target.name} ${row.valuesList.joinToString { it.name }} (${bound.size} values)")
            .setContext(
                request.context
                    .toBuilder()
                    .clearParameters()
                    .addAllParameters(bound),
            ).build()
    }
}

/** A database that answers one row to every statement and keeps what it was given. */
private class Database {
    val executed = mutableListOf<Pair<String, List<Any?>>>()
    var commits = 0
    var connections = 0

    fun connection(): Connection =
        fake<Connection> { method, args ->
            when (method) {
                "prepareStatement" -> statement(args[0] as String)
                "commit" -> commits++.let { null }
                "getAutoCommit", "isClosed" -> false
                else -> null
            }
        }.also { connections++ }

    private fun statement(sql: String): PreparedStatement {
        val bound = mutableListOf<Any?>()
        return fake { method, args ->
            when (method) {
                "setString" -> bound.add(args[1]).let { null }
                "executeQuery" -> {
                    executed += sql to bound.toList()
                    var rows = 1
                    fake<ResultSet> { read, _ ->
                        when (read) {
                            "next" -> rows-- > 0
                            "getLong" -> 1L
                            "wasNull" -> false
                            else -> null
                        }
                    }
                }
                else -> null
            }
        }
    }

    private inline fun <reified T> fake(crossinline answer: (String, Array<Any?>) -> Any?): T =
        Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, args ->
            answer(method.name, args ?: emptyArray())
        } as T
}

private fun fails(status: Status): Nothing = throw status.withDescription("no model, come again").asException()

class RowWriteParametersSpec :
    StringSpec({
        val context =
            PipelineContext
                .newBuilder()
                .setUserId("writer")
                .setCorrelationId("run/step")
                .setModelVersion("model-1")
                .addAuthRoles("role-a")
                .build()

        suspend fun execute(
            rows: List<RowWrite>,
            parameters: List<ParameterBinding>,
            lowering: TranslatorClient,
            database: Database = Database(),
        ): ResultBatch {
            val pool = mockk<ConnectionPoolManager>()
            every { pool.supportedConnections } returns setOf("writer")
            every { pool.requiresTenantId("writer") } returns false
            every { pool.isReadOnly("writer") } returns false
            every { pool.acquire("writer") } answers { database.connection() }
            return RootAllocator().use { allocator ->
                ExecutePipeline(pool, lowering, ExecutePipeline.ExecutionLimits(100, 1000, 30, 60, 1048576), allocator)
                    .execute(
                        ExecuteRequest
                            .newBuilder()
                            .setPlan(PlanNode.newBuilder().setRowWrites(RowWrites.newBuilder().addAllRows(rows)))
                            .setConnectionId("writer")
                            .setContext(context.toBuilder().addAllParameters(parameters))
                            .build(),
                    ).toList()
                    .single()
            }
        }

        fun Lowering.sentNames() = requests.map { request -> request.context.parametersList.map { it.name } }

        for (rows in listOf(1, 10, 1_000)) {
            "each of $rows rows is sent with its own parameters only" {
                val (writes, parameters) = inserts(rows)
                val lowering = Lowering()
                execute(writes, parameters, lowering).messagesList.shouldBeEmpty()
                lowering.requests.size shouldBe rows
                lowering.requests.forEachIndexed { index, request ->
                    withClue("row $index") {
                        request.context.parametersList shouldContainExactly parameters.subList(index * 3, index * 3 + 3)
                    }
                }
            }
        }

        "what is sent for a row does not grow with the number of rows" {
            suspend fun largest(rows: Int): Int {
                val (writes, parameters) = inserts(rows)
                return Lowering()
                    .also { execute(writes, parameters, it) }
                    .requests
                    .maxOf { it.serializedSize }
            }
            // Longer numbers in the names and values are all that may differ.
            largest(1_000) shouldBeLessThan largest(10) + 50
        }

        "ten thousand rows are lowered in time" {
            val (writes, parameters) = inserts(10_000)
            // What a channel does to a message, without the channel: it is written out and read again.
            val wire =
                object : TranslatorClient {
                    val lowering = Lowering()

                    override suspend fun probe() = Unit

                    override suspend fun unparse(request: UnparseRequest) =
                        lowering
                            .unparse(
                                UnparseRequest.parseFrom(request.toByteArray()),
                            ).also { lowering.requests.clear() }
                }
            val batch = withTimeoutOrNull(20.seconds) { execute(writes, parameters, wire) }
            withClue("not finished after 20 s") { batch shouldNotBe null }
            batch?.batchRowCount shouldBe 10_000L
        }

        "the rest of the context travels with every row as it was sent" {
            val (writes, parameters) = inserts(3)
            val lowering = Lowering()
            execute(writes, parameters, lowering)
            lowering.requests.map {
                it.context
                    .toBuilder()
                    .clearParameters()
                    .build()
            } shouldBe List(3) { context }
        }

        "a row of literals only travels with the rest of the context, and with no parameter" {
            val rows = listOf(insert("id" to literal("1")), insert("id" to parameter("id")))
            val lowering = Lowering()
            execute(rows, listOf(binding("id", "2")), lowering).messagesList.shouldBeEmpty()
            lowering.requests.first().context shouldBe context
        }

        "a parameter is found wherever the row holds it" {
            val row =
                RowWrite
                    .newBuilder()
                    .setTarget(QualifiedName.newBuilder().setName("orders"))
                    .setOp(RowWriteOp.UPDATE)
                    .addValues(ColumnValue.newBuilder().setName("state").setValue(parameter("next")))
                    .setWhere(
                        call(
                            "and",
                            call("eq", column("id"), parameter("key")),
                            call(
                                "or",
                                call("in", column("state"), parameter("a"), parameter("b")),
                                call("is_null", column("state")),
                            ),
                        ),
                    ).build()
            val parameters = listOf("other", "key", "b", "next", "a").map { binding(it, "value of $it") }
            val lowering = Lowering()
            val database = Database()
            execute(listOf(row), parameters, lowering, database).messagesList.shouldBeEmpty()
            // In the request's order, not in the row's.
            lowering.sentNames().single() shouldBe listOf("key", "b", "next", "a")
            database.executed.single().second shouldBe
                listOf("value of next", "value of key", "value of a", "value of b")
        }

        "a write of many rows asks for the current model once, and for that same one with every other row" {
            val (writes, parameters) = inserts(1_000)
            val lowering = Lowering(model = { "m1" })
            execute(writes, parameters, lowering).messagesList.shouldBeEmpty()
            lowering.requests.map { it.modelName } shouldBe listOf("") + List(999) { "m1" }
        }

        "a translate that does not name its model is asked as before" {
            val (writes, parameters) = inserts(3)
            val lowering = Lowering()
            val database = Database()
            execute(writes, parameters, lowering, database).messagesList.shouldBeEmpty()
            lowering.requests.map { it.modelName } shouldBe listOf("", "", "")
            database.commits shouldBe 1
        }

        /** The write is refused as a whole: no statement, no commit, and no row is blamed. */
        suspend fun refusedWhole(model: (Int) -> String) {
            val (writes, parameters) = inserts(3)
            val database = Database()
            val refusal = execute(writes, parameters, Lowering(model), database).messagesList.single()
            refusal.code shouldBe "translator_unavailable"
            // The caller reads this beginning as the failure of one row.
            refusal.humanMessage shouldNotContain "row_writes"
            database.executed.shouldBeEmpty()
            database.connections shouldBe 0
            database.commits shouldBe 0
        }

        "the model changes between two rows: nothing is written" {
            refusedWhole { row -> if (row == 0) "m1" else fails(Status.UNAVAILABLE) }
        }

        "translate has no model for the first row, or takes too long: nothing is written" {
            refusedWhole { fails(Status.UNAVAILABLE) }
            refusedWhole { fails(Status.DEADLINE_EXCEEDED) }
        }

        "one row's answer names no model after another one did: nothing is written" {
            refusedWhole { row -> if (row < 2) "m1" else "" }
        }

        "one row's answer names a model after the first one named none: nothing is written" {
            refusedWhole { row -> if (row < 1) "" else "m1" }
        }

        "a parameter that several rows name is sent with each of them" {
            val rows = List(3) { insert("id" to parameter("id$it"), "run" to parameter("run")) }
            val lowering = Lowering()
            execute(rows, listOf(binding("run", "r")) + List(3) { binding("id$it", "$it") }, lowering)
            lowering.sentNames() shouldBe List(3) { listOf("run", "id$it") }
        }

        "of two bindings of one name the last one still counts" {
            val lowering = Lowering()
            val database = Database()
            execute(
                listOf(insert("id" to parameter("id"))),
                listOf(binding("id", "first"), binding("other", "x"), binding("id", "last")),
                lowering,
                database,
            )
            lowering.requests
                .single()
                .context.parametersList
                .map { it.value.stringValue } shouldBe listOf("first", "last")
            database.executed.single().second shouldBe listOf("last")
        }

        "a missing parameter is refused by the lowering, with its own words" {
            val lowering = Lowering()
            val batch =
                execute(
                    listOf(insert("id" to parameter("id")), insert("id" to parameter("gone"))),
                    listOf(binding("id", "1"), binding("unused", "2")),
                    lowering,
                )
            lowering.sentNames() shouldBe listOf(listOf("id"), emptyList())
            batch.messagesList.single().code shouldBe "row_writes_parameter"
            batch.messagesList.single().humanMessage shouldBe "row_writes seq 1: Missing parameter gone"
        }

        "rows of parameters and literals run, answer and are receipted as before" {
            val rows =
                listOf(
                    insert("id" to parameter("id"), "state" to literal("open")),
                    insert("id" to literal("2"), "state" to literal("held")),
                    insert("id" to parameter("id"), "state" to parameter("state")),
                )
            val lowering = Lowering()
            val database = Database()
            val batch = execute(rows, listOf(binding("id", "1"), binding("state", "closed")), lowering, database)
            lowering.sentNames() shouldBe listOf(listOf("id"), emptyList(), listOf("id", "state"))
            val statement = "INSERT orders id, state (2 values)"
            database.executed shouldBe
                listOf(
                    statement to listOf("1", "open"),
                    statement to listOf("2", "held"),
                    statement to listOf("1", "closed"),
                )
            database.commits shouldBe 1
            batch.messagesList.shouldBeEmpty()
            batch.batchRowCount shouldBe 3L
            batch.receipt.statement shouldBe List(3) { statement }.joinToString(";\n")
            batch.receipt.parametersList.map { it.name } shouldBe listOf("id", "", "", "", "id", "state")
            // The answer carries the caller's context whole.
            batch.context.parametersList.map { it.name } shouldBe listOf("id", "state")
        }
    })
