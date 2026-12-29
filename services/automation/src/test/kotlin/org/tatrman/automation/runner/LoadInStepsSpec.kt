// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.runner

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.comparables.shouldBeLessThanOrEqualTo
import io.kotest.matchers.shouldBe
import org.tatrman.automation.bundle.ManifestColumn
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.sql.Connection
import java.sql.DriverManager
import java.sql.PreparedStatement

class LoadInStepsSpec :
    StringSpec({
        "the driver never holds more than one step of a table's rows, and every row is loaded" {
            for (unpadded in listOf(false, true)) {
                for (rows in listOf(1, 999, 1000, 1001, 2000, 2500)) {
                    withClue("$rows rows, unpadded $unpadded") {
                        val steps = Steps()
                        DuckDbCombiner(DuckDb.CLOSED, unpadded, steps::open).use { db ->
                            db.load("p", Table(listOf(ManifestColumn("t", "text")), List(rows) { listOf("$it ") }))
                            db
                                .query(
                                    "SELECT count(DISTINCT t), count(*) FILTER (WHERE t LIKE '% ') FROM p",
                                    emptyMap(),
                                ).rows shouldBe listOf(listOf(rows.toLong(), if (unpadded) 0L else rows.toLong()))
                        }
                        steps.most shouldBeLessThanOrEqualTo DuckDbCombiner.ROWS_AT_ONCE
                        steps.open shouldBe 0
                    }
                }
            }
        }
    })

/** A database whose statements are told apart by how many rows they were given and have not sent. */
private class Steps {
    var open = 0
    var most = 0

    fun open(): Connection {
        val real = DriverManager.getConnection("jdbc:duckdb:")
        return watched(Connection::class.java, real) { method, answer ->
            if (method.name == "prepareStatement") {
                watched(PreparedStatement::class.java, answer as PreparedStatement, ::count)
            } else {
                answer
            }
        }
    }

    private fun count(
        method: Method,
        answer: Any?,
    ): Any? {
        if (method.name == "addBatch") most = maxOf(most, ++open)
        if (method.name == "executeBatch") open = 0
        return answer
    }

    private fun <T : Any> watched(
        type: Class<T>,
        real: T,
        after: (Method, Any?) -> Any?,
    ): T =
        type.cast(
            Proxy.newProxyInstance(type.classLoader ?: javaClass.classLoader, arrayOf(type)) { _, method, given ->
                try {
                    after(method, method.invoke(real, *given.orEmpty()))
                } catch (e: InvocationTargetException) {
                    throw e.targetException
                }
            },
        )
}
