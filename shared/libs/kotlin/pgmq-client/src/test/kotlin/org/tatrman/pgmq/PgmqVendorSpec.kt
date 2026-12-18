// SPDX-License-Identifier: Apache-2.0
package org.tatrman.pgmq

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import java.io.File
import java.security.MessageDigest

/**
 * Follows Server Automation's `PgmqVendorSpec` checks for the vendored SQL body, version and license.
 * The body must match the header's SHA-256, the filename must match its version, and the full license
 * must be present in the packaged resources.
 */
class PgmqVendorSpec :
    StringSpec({
        val vendored = File("src/main/resources/db/pgmq").listFiles { f -> f.name.startsWith("V2__pgmq_") }!!.single()

        "the body below the header hashes to the sha256 the header records" {
            val text = vendored.readText()
            val recorded =
                Regex("""--\s+sha256:\s+([0-9a-f]{64})""")
                    .find(text)
                    ?.groupValues
                    ?.get(1)
                    .shouldNotBeNull()
            val body = text.substring(text.indexOf("\n\n") + 2)
            MessageDigest
                .getInstance("SHA-256")
                .digest(body.toByteArray())
                .joinToString("") { "%02x".format(it) } shouldBe recorded
        }

        "the version in the file name is the one the header names and PgmqMigrations reports" {
            val version =
                vendored.name
                    .removePrefix("V2__pgmq_")
                    .removeSuffix(".sql")
                    .replace('_', '.')
            version shouldBe PgmqMigrations.VERSION
            vendored.readText() shouldContain "pgmq $version — the SQL-only install"
            vendored.readText() shouldContain "/blob/v$version/"
        }

        "the license travels with it" {
            val license = File("LICENSE-pgmq").readText()
            license shouldContain "The PostgreSQL License"
            requireNotNull(PgmqMigrations::class.java.getResource("/META-INF/LICENSE-pgmq")).readText() shouldBe license
        }

        "queue names: family dashes become underscores; the _hi lane; pgmq's 47-character cap" {
            Queues.work("review-extract") shouldBe "work_review_extract"
            Queues.work("review-extract", hi = true) shouldBe "work_review_extract_hi"
            Queues.DONE shouldBe "done"
            shouldThrow<IllegalArgumentException> { Queues.checked("work.split") }
            shouldThrow<IllegalArgumentException> { Queues.work("x".repeat(45)) }
        }
    })
