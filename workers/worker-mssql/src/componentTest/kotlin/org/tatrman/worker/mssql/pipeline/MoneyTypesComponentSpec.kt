// SPDX-License-Identifier: Apache-2.0
package org.tatrman.worker.mssql.pipeline

import io.kotest.core.annotation.EnabledIf
import io.kotest.core.annotation.Tags
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import org.tatrman.testkit.CiOnly
import org.tatrman.testkit.containers.Containers
import java.sql.Connection
import java.sql.DriverManager

/**
 * What a real SQL Server itself says of calculations with `money` and `smallmoney`: the type of the result, as the server
 * describes it, and the value. The worker and the translator take no part. `money` has four decimals and keeps them in a
 * calculation with another `money`, so a quotient loses what comes after them; beside a `decimal` it does not.
 */
@Tags("component")
@EnabledIf(CiOnly::class)
class MoneyTypesComponentSpec :
    StringSpec({
        val server = Containers.mssql()
        lateinit var db: Connection

        beforeSpec {
            server.start()
            val url =
                "jdbc:sqlserver://${server.host}:${server.firstMappedPort};databaseName=master;" +
                    "encrypt=false;trustServerCertificate=true"
            db = DriverManager.getConnection(url, server.username, server.password)
            db.createStatement().use {
                it.execute(
                    "CREATE TABLE dbo.sale (paid money, due money, tip smallmoney, fee smallmoney, " +
                        "rate decimal(12, 2), qty int)",
                )
                it.execute("INSERT INTO dbo.sale VALUES (10, 3, 10, 3, 3, 3)")
            }
        }
        afterSpec {
            db.close()
            server.stop()
        }

        /** The type that the server names for the one column of [sql], and its value or values. */
        fun told(sql: String): String {
            val type =
                db
                    .prepareStatement(
                        "SELECT system_type_name, error_message FROM sys.dm_exec_describe_first_result_set(?, NULL, 0)",
                    ).use { st ->
                        st.setNString(1, sql)
                        st.executeQuery().use { rs ->
                            rs.next()
                            rs.getString(1) ?: "no type: ${rs.getString(2)}"
                        }
                    }
            val values =
                db.createStatement().use { st ->
                    st.executeQuery(sql).use { rs ->
                        generateSequence { if (rs.next()) rs.getBigDecimal(1)?.toPlainString() ?: "null" else null }
                            .toList()
                    }
                }
            return "$type ${values.joinToString()}"
        }

        listOf(
            "a column of money" to ("paid" to "money 10.0000"),
            "a column of smallmoney" to ("tip" to "smallmoney 10.0000"),
            "the sum of money" to ("SUM(paid)" to "money 10.0000"),
            "the sum of smallmoney" to ("SUM(tip)" to "money 10.0000"),
            "the average of money" to ("AVG(paid)" to "money 10.0000"),
            "the average of smallmoney" to ("AVG(tip)" to "money 10.0000"),
            "money times a decimal" to ("paid * rate" to "decimal(32,6) 30.000000"),
            "money divided by a decimal" to ("paid / rate" to "decimal(34,17) 3.33333333333333333"),
            "smallmoney times a decimal" to ("tip * rate" to "decimal(23,6) 30.000000"),
            "money times a whole number" to ("paid * qty" to "money 30.0000"),
            "money divided by a whole number" to ("paid / qty" to "money 3.3333"),
            "money divided by money ends after four decimals" to ("paid / due" to "money 3.3333"),
            "a quotient of two sums of money does too" to ("SUM(paid) / SUM(due)" to "money 3.3333"),
            "a product of money and money does too" to ("(paid / 1000) * (due / 1000)" to "money 0.0000"),
            "the same quotient of two decimals keeps its digits" to
                (
                    "CAST(paid AS decimal(19, 4)) / CAST(due AS decimal(19, 4))" to
                        "decimal(38,19) 3.3333333333333333333"
                ),
            "one decimal is enough for that" to
                ("CAST(paid AS decimal(19, 4)) / due" to "decimal(38,19) 3.3333333333333333333"),
            "a negative quotient of money is cut after four decimals, not rounded" to
                ("CAST(-10.0001 AS money) / due" to "money -3.3333"),
            "a negative quotient of two decimals keeps them" to
                (
                    "CAST(-10.0001 AS decimal(19, 4)) / CAST(due AS decimal(19, 4))" to
                        "decimal(38,19) -3.3333666666666666666"
                ),
            "money that is rounded stays money" to ("ROUND(CAST(12.3456 AS money), 2)" to "money 12.3500"),
            "the half of a negative amount is rounded away from zero" to
                ("ROUND(CAST(-0.125 AS money), 2)" to "money -0.1300"),
            "a quotient of money, rounded" to ("ROUND(paid / due, 2)" to "money 3.3300"),
            "money times a decimal, rounded" to ("ROUND(paid * rate, 2)" to "decimal(38,6) 30.000000"),
            "money or an empty value in a CASE" to ("CASE WHEN qty = 0 THEN paid ELSE NULL END" to "money null"),
            "an empty value before money in a COALESCE" to ("COALESCE(NULL, paid)" to "money 10.0000"),
        ).forEach { (name, case) ->
            val (expression, expected) = case
            name { told("SELECT $expression AS x FROM dbo.sale") shouldBe expected }
        }

        "a sum of smallmoney may be larger than smallmoney can be" {
            val two = "(VALUES (CAST(200000.0001 AS smallmoney)), (CAST(200000.0001 AS smallmoney))) AS v(tip)"
            told("SELECT SUM(tip) AS x FROM $two") shouldBe "money 400000.0002"
            told("SELECT AVG(tip) AS x FROM $two") shouldBe "money 200000.0001"
        }

        "money above an empty value in a UNION ALL" {
            told("SELECT x FROM (SELECT paid AS x FROM dbo.sale UNION ALL SELECT NULL) AS u") shouldBe
                "money 10.0000, null"
        }
    })
