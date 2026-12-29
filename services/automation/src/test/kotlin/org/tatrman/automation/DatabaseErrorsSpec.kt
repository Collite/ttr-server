// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import java.sql.SQLException

class DatabaseErrorsSpec :
    StringSpec({
        val lost = SQLException("connection lost", "08006")

        "a database's own error, and one that another failure wraps" {
            lost.databaseError() shouldBe ": java.sql.SQLException sqlstate=08006"
            val wrapped = IllegalStateException("no", RuntimeException(lost))
            wrapped.databaseError() shouldBe ": java.lang.IllegalStateException sqlstate=08006"
            wrapped.sqlState() shouldBe "08006"
        }

        "the database fails while another failure is dealt with: its class is told, not the other's" {
            val first = IllegalStateException("no", IllegalArgumentException("why").apply { addSuppressed(lost) })
            first.sqlState() shouldBe "08006"
            first.databaseError() shouldBe ": java.sql.SQLException sqlstate=08006"
        }

        "the failure's own code comes before that of a later one" {
            val first = SQLException("no such table", "42P01").apply { addSuppressed(lost) }
            first.databaseError() shouldBe ": java.sql.SQLException sqlstate=42P01"
        }

        "any other failure has none, also when its causes go round in a circle" {
            val one = IllegalStateException("one")
            one.initCause(IllegalStateException("two", one))
            for (e in listOf(one, SQLException("without a code"), SQLException("an empty one", ""))) {
                e.sqlState() shouldBe null
                e.databaseError() shouldBe ""
            }
        }
    })
