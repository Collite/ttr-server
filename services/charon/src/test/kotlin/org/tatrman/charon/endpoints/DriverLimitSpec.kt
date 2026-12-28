// SPDX-License-Identifier: Apache-2.0
package org.tatrman.charon.endpoints

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.mockk
import org.tatrman.charon.core.CharonError
import org.tatrman.charon.core.CharonMoveExecutor
import org.tatrman.charon.core.ConnectionHandle
import org.tatrman.charon.core.ConnectionRegistry
import org.tatrman.charon.core.DbConnectionProvider
import org.tatrman.charon.core.Either
import org.tatrman.charon.core.HikariConnectionProvider
import org.tatrman.charon.core.MoveRpc
import org.tatrman.charon.core.Plan
import org.tatrman.charon.core.poolConfig
import org.tatrman.transfer.v1.DbTable
import org.tatrman.transfer.v1.Location
import org.tatrman.transfer.v1.MoveOptions
import org.tatrman.transfer.v1.RedisEntry
import software.amazon.awssdk.services.s3.S3Client
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.sql.Connection
import java.sql.ResultSet
import java.sql.SQLException
import java.sql.Statement

/** As the PostgreSQL driver words it, with the state that it gives. */
private const val TOO_WIDE = "Result set exceeded maxResultBuffer limit. Received:  67108900; Current limit: 67108864"

/** The JDBC object [real], and all that it hands out, with [failing] thrown at a call of [method]. */
private fun <T : Any> failing(
    type: Class<T>,
    real: T,
    method: String,
    failing: SQLException,
): T =
    type.cast(
        Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { _, called, args ->
            if (called.name == method) throw failing
            val answer =
                try {
                    called.invoke(real, *(args ?: emptyArray()))
                } catch (e: InvocationTargetException) {
                    throw e.targetException
                }
            when (answer) {
                is ResultSet -> failing(ResultSet::class.java, answer, method, failing)
                is Connection -> answer
                is Statement -> failing(Statement::class.java, answer, method, failing)
                else -> answer
            }
        },
    )

class DriverLimitSpec :
    StringSpec({
        val provider = HikariConnectionProvider()
        afterSpec { provider.close() }

        fun move(
            method: String,
            error: SQLException,
        ): CharonError {
            val id = "limit-$method-${error.sqlState}"
            val h = H2TestSupport.handle(id)
            H2TestSupport.exec(
                provider,
                h,
                "CREATE TABLE public.wide (id BIGINT)",
                "INSERT INTO public.wide VALUES (1)",
            )
            val broken =
                object : DbConnectionProvider by provider {
                    override fun open(handle: ConnectionHandle): Connection =
                        failing(Connection::class.java, provider.open(handle), method, error)
                }
            val executor =
                CharonMoveExecutor(
                    mockk<S3Client>(),
                    mockk<RedisOps>(relaxed = true),
                    connectionRegistry = ConnectionRegistry.of(listOf(h)),
                    dbProvider = broken,
                )
            val table =
                DbTable
                    .newBuilder()
                    .setConnectionId(id)
                    .setSchema("public")
                    .setTable("wide")
            val answer =
                executor.copy(
                    Plan(
                        MoveRpc.COPY,
                        Location.newBuilder().setDbTable(table).build(),
                        Location.newBuilder().setRedis(RedisEntry.newBuilder().setKey("k")).build(),
                        MoveOptions.getDefaultInstance(),
                    ),
                )
            return answer.shouldBeInstanceOf<Either.Left<CharonError>>().value
        }

        for (method in listOf("executeQuery", "next")) {
            "a fetch over the driver's limit in $method is a matter of memory, not of a lost connection" {
                val error = move(method, SQLException(TOO_WIDE, "08S01"))
                error.shouldBeInstanceOf<CharonError.MemoryExhausted>()
                // The same rows are as wide the next time.
                error.othersHoldIt shouldBe false
                error.detail shouldContain "too wide"
            }

            "a connection that is really lost in $method stays that" {
                move(method, SQLException("An I/O error occurred", "08006"))
                    .shouldBeInstanceOf<CharonError.EndpointUnavailable>()
            }
        }

        "the PostgreSQL driver gets the limit, other drivers get no setting that they do not know" {
            val h = H2TestSupport.handle("settings")
            poolConfig(h).dataSourceProperties.keys shouldNotContain "maxResultBuffer"
            val postgres = poolConfig(h.copy(jdbcUrl = "jdbc:postgresql://db/some"))
            postgres.dataSourceProperties["maxResultBuffer"] shouldBe "67108864"
        }
    })
