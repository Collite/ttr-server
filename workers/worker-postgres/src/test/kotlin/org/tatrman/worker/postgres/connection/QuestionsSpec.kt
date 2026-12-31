// SPDX-License-Identifier: Apache-2.0
package org.tatrman.worker.postgres.connection

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.mockk.verify
import org.postgresql.jdbc.PreferQueryMode

class QuestionsSpec :
    StringSpec({
        "one statement is one, whatever its literals, names and comments hold" {
            listOf(
                "SELECT 1",
                "SELECT 1;",
                "SELECT 1 ; ;\n",
                "SELECT ';'",
                "SELECT 'a''; b'",
                "SELECT E'\\'; x'",
                "SELECT 1 AS \"a;b\"",
                "SELECT 1 /* a;b /* c;d */ */",
                "SELECT 1 -- a;b\n",
                "SELECT \$\$;\$\$",
                "SELECT \$x\$;\$\$;\$x\$",
                "SELECT n FROM t WHERE n = ? AND s = ';'",
            ).forEach { withClue(it) { statementsIn(it, standardConformingStrings = true) shouldBe 1 } }
        }

        "each further statement counts" {
            statementsIn("SELECT 1; SELECT 2", true) shouldBe 2
            statementsIn("SELECT 1; COMMIT; INSERT INTO t VALUES (1)", true) shouldBe 3
            statementsIn("SELECT 'a;b'; DELETE FROM t", true) shouldBe 2
            statementsIn("SELECT 1 /* ' */; DELETE FROM t /* ' */", true) shouldBe 2
        }

        "where a literal ends follows the connection's setting" {
            val text = "SELECT 'a\\'; DELETE FROM t; --'"
            statementsIn(text, standardConformingStrings = true) shouldBe 3
            statementsIn(text, standardConformingStrings = false) shouldBe 1
        }

        "a question gets a read-only transaction, and a second statement is refused without its text" {
            val connection = driverConnection()
            connection.beginQuestion("SELECT 1")
            verify(exactly = 1) { connection.isReadOnly = true }
            verify(exactly = 1) { connection.autoCommit = false }

            val refused = shouldThrow<QuestionRefused> { connection.beginQuestion("SELECT 1; DELETE FROM payroll") }
            refused.code shouldBe "more_than_one_statement"
            refused.message shouldContain "has 2"
            refused.message shouldNotContain "payroll"
        }

        "a connection whose URL switches the protection off answers no question, and says which setting" {
            mapOf(
                "readOnlyMode=ignore" to driverConnection(readOnlyHeld = false),
                "preferQueryMode=simple" to driverConnection(queryMode = PreferQueryMode.SIMPLE),
            ).forEach { (setting, connection) ->
                val refused = shouldThrow<QuestionRefused> { connection.beginQuestion("SELECT 1") }
                refused.code shouldBe "connection_not_for_questions"
                refused.message shouldContain setting
            }
        }
    })
