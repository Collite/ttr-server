// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.replicas

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.eclipse.jgit.api.Git
import org.eclipse.jgit.lib.PersonIdent
import org.tatrman.automation.LedgerTestDb
import org.tatrman.automation.bundle.ApprovalFixture
import org.tatrman.automation.bundle.completeWriterCatalogs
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

/** Two replicas of the whole service, each a process of its own, on one PostgreSQL. */
class ReplicasSpec :
    StringSpec({
        val realm = TestRealm()
        val client = realm.service("demo-client")
        val operator = realm.person(roles = listOf("ops"))
        lateinit var dir: Path
        beforeEach {
            WorkflowRig.reset()
            dir = Files.createTempDirectory("replicas-")
        }
        afterEach { dir.toFile().deleteRecursively() }
        afterSpec { realm.close() }

        fun json(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject

        fun Replica.request(id: String): String {
            val answer =
                post(
                    "/automation/requests",
                    """{"workflow": "$WORKFLOW", "key": {"order": 1}, "requestId": "$id"}""",
                    client,
                )
            withClue(answer.body()) { answer.statusCode() shouldBe 202 }
            return answer
                .headers()
                .firstValue("Location")
                .get()
                .substringAfterLast('/')
        }

        fun Replica.sealed(
            run: String,
            within: Duration,
        ): JsonObject =
            await("run $run is sealed", within) {
                json(get("/automation/requests/$run", client).body()).takeIf { it.text("status") != "running" }
            }

        /** `step replica effect` per journal row, in the order of the steps. */
        fun journal(run: String): List<String> =
            LedgerTestDb.ready().getDataSource().readCommitted { c ->
                c.query(
                    "SELECT concat_ws(' ', step_path, replica, coalesce(effect, '-')) FROM automation.effects " +
                        "WHERE run_id = ?::uuid ORDER BY started_at",
                    run,
                ) { it.getString(1) }
            }

        "a bundle refreshed on one replica is served by the other, which cannot reach git" {
            val source = ApprovalFixture.copyTo(dir.resolve("source")).also(::completeWriterCatalogs)
            val author = PersonIdent("Fixture Owner", "owner@example.org")

            fun commit(message: String): String =
                Git.init().setDirectory(source.toFile()).setInitialBranch("master").call().use { git ->
                    git.add().addFilepattern(".").call()
                    git
                        .commit()
                        .setMessage(message)
                        .setAuthor(author)
                        .setCommitter(author)
                        .setAllowEmpty(true)
                        .call()
                        .name
                }

            fun git(url: Any) = """automation.bundle.git.url = "$url""""

            fun Replica.served(): String? =
                (json(get("/automation/", operator).body())["served"] as? JsonObject)?.text("commit")

            val first = commit("first")
            Replica("r0", dir, realm, git(source.toUri())).use { a ->
                a.ready()
                await("the first commit is served") { a.served().takeIf { it == first } }
                Replica("r1", dir, realm, git(dir.resolve("nowhere").toUri())).use { b ->
                    b.ready()
                    withClue("served from its start") { b.served() shouldBe first }

                    val second = commit("second")
                    val refreshed = a.post("/automation/refresh", token = operator)
                    withClue(refreshed.body()) { refreshed.statusCode() shouldBe 200 }
                    withClue("served from the next request on") { b.served() shouldBe second }
                    json(b.get("/automation/health").body())
                        .getValue("served")
                        .jsonObject
                        .text("commit") shouldBe second
                }
            }
        }

        "a replica is killed with a write in flight: the other takes the run up and seals it" {
            Replica("r0", dir, realm).use { a ->
                Replica("r1", dir, realm).use { b ->
                    b.open()
                    a.ready()
                    val run = a.request("killed")
                    await("the write is in flight") { a.entered(run).takeIf { it } }
                    a.kill()
                    b.ready()
                    val result = b.sealed(run, Duration.ofSeconds(60))
                    result.text("status") shouldBe "done"
                    val effect =
                        result
                            .getValue("effects")
                            .jsonArray
                            .single()
                            .jsonObject
                    effect.text("why") shouldBe "restart"
                    journal(run) shouldContainExactly
                        listOf("read_type r0 -", "release r0 done_not_confirmed", "read_tail r1 -")
                }
            }
        }

        "a replica told to stop ends the step in flight and enters no other; the other replica goes on at once" {
            Replica("r0", dir, realm, "automation.engine.threads = 1").use { a ->
                a.ready()
                val runs = (1..4).map { a.request("stopped-$it") }
                val inFlight = await("a write is in flight") { runs.singleOrNull(a::entered) }
                val waiting = runs - inFlight
                Replica("r1", dir, realm).use { b ->
                    b.ready().open()
                    a.terminate()
                    val refused =
                        await("the stopping replica refuses new requests", Duration.ofSeconds(5)) {
                            runCatching { a.post("/automation/requests", "not read") }.getOrNull()?.takeIf {
                                it.statusCode() == 503
                            }
                        }
                    refused.body() shouldContain "\"draining\""
                    refused
                        .headers()
                        .firstValue("Retry-After")
                        .orElse(null)
                        .shouldNotBeNull()
                    // Answered before the token is read, so nobody's refusal.
                    LedgerTestDb.ready().getDataSource().readCommitted { c ->
                        c.query("SELECT count(*) FROM automation.admission_refusals") { it.getInt(1) }
                    } shouldBe listOf(0)

                    // Less than the 30 s after which the locks of a dead replica lapse.
                    waiting.forEach { b.sealed(it, Duration.ofSeconds(12)).text("status") shouldBe "done" }
                    a.alive shouldBe true
                    a.get("/automation/requests/$inFlight", client).statusCode() shouldBe 200

                    a.open()
                    b.sealed(inFlight, Duration.ofSeconds(12)).text("status") shouldBe "done"
                    withClue(a.log().takeLast(2000)) { a.ended(Duration.ofSeconds(15)) shouldBe true }
                    journal(inFlight) shouldContainExactly
                        listOf("read_type r0 -", "release r0 done_confirmed", "read_tail r1 -")
                    runs.filter { a.entered(it) } shouldContainExactlyInAnyOrder listOf(inFlight)
                }
            }
        }

        "a replica whose staging is a directory of its own does not start beside others" {
            Replica("r0", dir, realm, "automation.replicas = 2").use { a ->
                withClue("it must not go on") { a.ended(Duration.ofSeconds(60)) shouldBe true }
                a.log() shouldContain "automation.staging.kind"
            }
        }
    })
