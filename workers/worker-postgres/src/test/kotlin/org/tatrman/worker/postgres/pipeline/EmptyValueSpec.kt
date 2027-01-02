// SPDX-License-Identifier: Apache-2.0
package org.tatrman.worker.postgres.pipeline

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.toList
import org.tatrman.plan.v1.ParameterBinding
import org.tatrman.plan.v1.PipelineContext
import org.tatrman.plan.v1.Value
import org.tatrman.translate.v1.UnparseRequest
import org.tatrman.translate.v1.UnparseResponse
import org.tatrman.translator.params.SurfaceTypeMapping
import org.tatrman.worker.postgres.client.TranslatorClient
import org.tatrman.worker.postgres.connection.ConnectionPoolManager
import org.tatrman.worker.postgres.connection.driverConnection
import org.tatrman.worker.v1.ExecuteRequest
import java.sql.PreparedStatement
import java.sql.SQLException
import java.sql.Types

/**
 * The type that an empty value is sent with. What PostgreSQL makes of it is `EmptyValueComponentSpec`.
 */
class EmptyValueSpec :
    StringSpec({

        val sent =
            mapOf(
                "text" to Types.VARCHAR,
                "string" to Types.VARCHAR,
                "varchar" to Types.VARCHAR,
                "char" to Types.VARCHAR,
                "int" to Types.BIGINT,
                "integer" to Types.BIGINT,
                "bigint" to Types.BIGINT,
                "long" to Types.BIGINT,
                "float" to Types.NUMERIC,
                "double" to Types.NUMERIC,
                "real" to Types.NUMERIC,
                "decimal" to Types.NUMERIC,
                "numeric" to Types.NUMERIC,
                "bool" to Types.BOOLEAN,
                "boolean" to Types.BOOLEAN,
                "date" to Types.TIMESTAMP,
                "timestamp" to Types.TIMESTAMP,
                "datetime" to Types.TIMESTAMP,
            )

        // A name that only the translator knows would go out as text here, and PostgreSQL compares text with nothing else.
        "the names are the translator's" {
            sent.keys shouldBe SurfaceTypeMapping.TABLE.keys
        }

        sent.forEach { (name, type) ->
            "an empty $name" {
                listOf(name, name.uppercase(), name.replaceFirstChar { it.uppercase() }).forEach { written ->
                    withClue(written) {
                        typeSentFor(ParameterBinding.newBuilder().setType(written)) shouldBe type
                        typeSentFor(
                            ParameterBinding
                                .newBuilder()
                                .setType(written)
                                .setValue(Value.newBuilder().setIsNull(true)),
                        ) shouldBe type
                        // A value with neither a kind nor the mark for an empty one.
                        typeSentFor(
                            ParameterBinding.newBuilder().setType(written).setValue(Value.getDefaultInstance()),
                        ) shouldBe type
                    }
                }
            }
        }

        "a name that nobody knows is text" {
            listOf("nvarchar", "uuid", "").forEach {
                withClue(it) { typeSentFor(ParameterBinding.newBuilder().setType(it)) shouldBe Types.VARCHAR }
            }
        }
    })

/** The type that the worker hands to the driver for one empty [binding]. */
private suspend fun typeSentFor(binding: ParameterBinding.Builder): Int {
    val types = mutableListOf<Int>()
    val statement = mockk<PreparedStatement>(relaxed = true)
    every { statement.setNull(1, capture(types)) } returns Unit
    every { statement.executeQuery() } throws SQLException("only the binding is looked at")
    val connection = driverConnection()
    every { connection.prepareStatement(any()) } returns statement
    val pool = mockk<ConnectionPoolManager>(relaxed = true)
    every { pool.supportedConnections } returns setOf("pg")
    every { pool.requiresTenantId("pg") } returns false
    every { pool.isReadOnly("pg") } returns true
    every { pool.acquire("pg") } returns connection
    val translator =
        object : TranslatorClient {
            override suspend fun probe() = Unit

            override suspend fun unparse(request: UnparseRequest): UnparseResponse =
                UnparseResponse
                    .newBuilder()
                    .setOutput("SELECT 1 WHERE 1 = ?")
                    .setContext(PipelineContext.newBuilder().addParameters(binding.setName("p")))
                    .build()
        }
    val limits = ExecutePipeline.ExecutionLimits(100, 1_000, 30, 60, 1_048_576)
    ExecutePipeline(pool, translator, limits)
        .execute(ExecuteRequest.newBuilder().setConnectionId("pg").build())
        .toList()
    verify(exactly = 1) { statement.executeQuery() }
    return types.single()
}
