// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.replicas

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.tatrman.automation.LedgerTestDb
import org.tatrman.automation.identity.TestRealm
import org.tatrman.automation.journal.query
import org.tatrman.automation.journal.readCommitted
import org.tatrman.automation.workflow.WorkflowRig
import java.io.InputStream
import java.net.http.HttpRequest.BodyPublisher
import java.net.http.HttpRequest.BodyPublishers
import java.nio.file.Files
import java.nio.file.Path

private const val LIMIT = 1_048_576L

/** The whole service in a process whose heap is smaller than the body that it is sent. */
class LargeBodySpec :
    StringSpec({
        val realm = TestRealm()
        val client = realm.service("demo-client")
        lateinit var dir: Path
        beforeEach {
            WorkflowRig.reset()
            dir = Files.createTempDirectory("large-body-")
        }
        afterEach { dir.toFile().deleteRecursively() }
        afterSpec { realm.close() }

        /** [bytes] spaces, made while they are sent. */
        fun spaces(bytes: Long): BodyPublisher =
            BodyPublishers.ofInputStream {
                object : InputStream() {
                    private var left = bytes

                    override fun read(): Int = if (left-- > 0) ' '.code else -1

                    override fun read(
                        into: ByteArray,
                        from: Int,
                        most: Int,
                    ): Int {
                        if (left <= 0) return -1
                        val now = minOf(left, most.toLong()).toInt()
                        into.fill(' '.code.toByte(), from, from + now)
                        left -= now
                        return now
                    }
                }
            }

        fun named(bytes: Long): BodyPublisher = BodyPublishers.fromPublisher(spaces(bytes), bytes)

        "a body larger than the heap is refused, and the process goes on answering" {
            Replica("r0", dir, realm, heap = "256m").use { r ->
                r.ready()
                val larger = 400L * 1024 * 1024
                for ((clue, body) in listOf(
                    "larger than the heap, length named" to named(larger),
                    "larger than the heap" to spaces(larger),
                    "one byte over, length named" to named(LIMIT + 1),
                    "one byte over" to spaces(LIMIT + 1),
                )) {
                    withClue("$clue\n${r.log().takeLast(1000)}") {
                        val answer = r.post("/automation/requests", body, client)
                        answer.statusCode() shouldBe 413
                        answer.body() shouldContain "\"request_too_large\""
                        r.get("/ready").statusCode() shouldBe 200
                    }
                }
                // One that names five bytes and sends more in a piece with a length of its own: the server lets none pass
                // that says both, so no false length comes to the service.
                val head =
                    listOf(
                        "POST /automation/requests HTTP/1.1",
                        "Host: 127.0.0.1",
                        "Authorization: Bearer $client",
                        "Content-Type: application/json",
                        "Content-Length: 5",
                        "Transfer-Encoding: chunked",
                    ).joinToString("\r\n")
                val over = (LIMIT + 1).toInt()
                val piece = over.toString(16) + "\r\n" + " ".repeat(over)
                withClue("one byte over, a false length\n${r.log().takeLast(1000)}") {
                    r.raw("$head\r\n\r\n$piece\r\n0\r\n\r\n").orEmpty() shouldContain " 400 Bad Request"
                }
                // At the limit it is read, and is no request.
                for (body in listOf(named(LIMIT), spaces(LIMIT))) {
                    r.post("/automation/requests", body, client).statusCode() shouldBe 400
                }
                r.alive shouldBe true
            }
            LedgerTestDb.ready().getDataSource().readCommitted { c ->
                c.query(
                    "SELECT concat_ws(' ', client, workflow, code, coalesce(request_id, '-')) " +
                        "FROM automation.admission_refusals WHERE code = 'request_too_large'",
                ) { it.getString(1) }
            } shouldContainExactly List(4) { "demo-client /automation/requests request_too_large -" }
        }
    })
