// SPDX-License-Identifier: Apache-2.0
package org.tatrman.worker.mssql.pipeline

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.toList
import org.tatrman.plan.v1.ParameterBinding
import org.tatrman.plan.v1.PipelineContext
import org.tatrman.plan.v1.Value
import org.tatrman.translate.v1.UnparseRequest
import org.tatrman.translate.v1.UnparseResponse
import org.tatrman.worker.mssql.client.TranslatorClient
import org.tatrman.worker.mssql.connection.ConnectionPoolManager
import org.tatrman.worker.v1.ExecuteRequest
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.SQLException
import java.sql.Types

/**
 * The type that an empty value is sent with. For a value without a type, `query` names one (`ParameterCheck`):
 * `decimal` for any number that is not whole, and `timestamp` for any date or time. SQL Server gets both as text, as it
 * gets one without a type, and gives the value the type of the column beside it. An empty double beside a `decimal`
 * would make the answer a `float`, and an empty `datetime2` beside a `date` would make it a `datetime2`.
 */
class EmptyValueSpec :
    StringSpec({
        mapOf(
            "" to Types.NVARCHAR,
            "text" to Types.NVARCHAR,
            "decimal" to Types.NVARCHAR,
            "timestamp" to Types.NVARCHAR,
            "int" to Types.BIGINT,
            "bool" to Types.BOOLEAN,
            "float" to Types.DOUBLE,
            "datetime" to Types.TIMESTAMP,
        ).forEach { (name, type) ->
            "an empty value of the type '$name'" {
                typeSentFor(name) shouldBe type
            }
        }
    })

private suspend fun typeSentFor(name: String): Int {
    val types = mutableListOf<Int>()
    val statement = mockk<PreparedStatement>(relaxed = true)
    every { statement.setNull(1, capture(types)) } returns Unit
    every { statement.executeQuery() } throws SQLException("only the binding is looked at")
    val connection = mockk<Connection>(relaxed = true)
    every { connection.prepareStatement(any()) } returns statement
    val pool = mockk<ConnectionPoolManager>(relaxed = true)
    every { pool.supportedConnections } returns setOf("shop")
    every { pool.acquire("shop") } returns connection
    val binding =
        ParameterBinding
            .newBuilder()
            .setName("p")
            .setType(name)
            .setValue(Value.newBuilder().setIsNull(true))
    val translator =
        object : TranslatorClient {
            override suspend fun probe() = Unit

            override suspend fun unparse(request: UnparseRequest): UnparseResponse =
                UnparseResponse
                    .newBuilder()
                    .setOutput("SELECT 1 WHERE 1 = ?")
                    .setContext(PipelineContext.newBuilder().addParameters(binding))
                    .build()
        }
    ExecutePipeline(pool, translator, ExecutePipeline.ExecutionLimits(100, 1_000, 30, 60, 1_048_576))
        .execute(ExecuteRequest.newBuilder().setConnectionId("shop").build())
        .toList()
    return types.single()
}
