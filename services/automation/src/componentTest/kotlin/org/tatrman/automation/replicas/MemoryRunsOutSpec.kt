// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.replicas

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.tatrman.automation.LedgerTestDb
import org.tatrman.automation.identity.TestRealm
import org.tatrman.automation.journal.query
import org.tatrman.automation.journal.readCommitted
import org.tatrman.automation.workflow.WORKFLOW
import org.tatrman.automation.workflow.WorkflowRig
import org.tatrman.automation.workflow.await
import org.tatrman.automation.workflow.text
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration

/** A process of the whole service whose heap is really used up by a step, while a write of another run is in flight. */
class MemoryRunsOutSpec :
    StringSpec({
        val realm = TestRealm()
        val client = realm.service("demo-client")
        lateinit var dir: Path
        beforeEach {
            WorkflowRig.reset()
            dir = Files.createTempDirectory("memory-")
        }
        afterEach { dir.toFile().deleteRecursively() }
        afterSpec { realm.close() }

        fun Replica.request(id: String): String {
            val body = """{"workflow": "$WORKFLOW", "key": {"order": 1}, "requestId": "$id"}"""
            val answer = post("/automation/requests", body, client)
            withClue(answer.body()) { answer.statusCode() shouldBe 202 }
            return answer
                .headers()
                .firstValue("Location")
                .get()
                .substringAfterLast('/')
        }

        fun Replica.sealed(run: String): JsonObject =
            await("run $run is sealed", Duration.ofSeconds(20)) {
                Json
                    .parseToJsonElement(get("/automation/requests/$run", client).body())
                    .jsonObject
                    .takeIf { it.text("status") != "running" }
            }

        fun journal(run: String): List<String> =
            LedgerTestDb.ready().getDataSource().readCommitted { c ->
                c.query(
                    "SELECT concat_ws(' ', step_path, replica, state, coalesce(effect, '-')) FROM automation.effects " +
                        "WHERE run_id = ?::uuid ORDER BY started_at",
                    run,
                ) { it.getString(1) }
            }

        "the step fails, the write in flight ends, the process ends with its code, and a new one works" {
            Replica("r0", dir, realm, heap = "256m").use { a ->
                a.ready()
                val inFlight = a.request("in-flight")
                await("the write is in flight") { a.entered(inFlight).takeIf { it } }
                a.fills()
                val full = a.request("full")

                await("it is not ready any more", Duration.ofSeconds(20)) {
                    a.get("/ready").statusCode().takeIf { it == 503 }
                }
                a.get("/health").statusCode() shouldBe 200
                a.post("/automation/requests", "not read").let {
                    it.statusCode() shouldBe 503
                    it.body() shouldContain "\"draining\""
                }
                a
                    .sealed(full)
                    .getValue("failure")
                    .jsonObject
                    .text("message") shouldBe
                    "the service ran out of memory while it performed the step"
                journal(full) shouldContainExactly listOf("read_type r0 failed -")

                Replica("r1", dir, realm).use { b ->
                    b.ready().open()
                    b.sealed(b.request("meanwhile")).text("status") shouldBe "done"
                    withClue(a.log().takeLast(2000)) { a.alive shouldBe true }
                    a.get("/health").statusCode() shouldBe 200

                    a.open()
                    withClue(a.log().takeLast(2000)) { a.ended(Duration.ofSeconds(20)) shouldBe true }
                    a.exitCode shouldBe 3
                    a.log().lines().filter { "the memory of this process ran out" in it } shouldHaveSize 1
                    b.sealed(inFlight).text("status") shouldBe "done"
                    journal(inFlight) shouldContainExactly
                        listOf(
                            "read_type r0 finished -",
                            "release r0 finished done_confirmed",
                            "read_tail r1 finished -",
                        )
                }
            }
            // As Kubernetes starts it again.
            Replica("r0", dir, realm, heap = "256m").use { again ->
                again.ready()
                again.sealed(again.request("after")).text("status") shouldBe "done"
            }
        }
    })
