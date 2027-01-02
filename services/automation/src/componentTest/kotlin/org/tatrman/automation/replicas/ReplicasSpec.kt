// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.replicas

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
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
                a.ready()
                val run = a.request("killed")
                await("the write is in flight") { a.entered(run).takeIf { it } }
                // Not before: any replica that works may take a new run.
                Replica("r1", dir, realm).use { b ->
                    b.ready().open()
                    a.kill()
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
                    // The code of a stop by signal, and nobody takes the stop for a loss.
                    a.exitCode shouldBe 143
                    a.log() shouldNotContain "The server is lost"
                    journal(inFlight) shouldContainExactly
                        listOf("read_type r0 -", "release r0 done_confirmed", "read_tail r1 -")
                    runs.filter { a.entered(it) } shouldContainExactlyInAnyOrder listOf(inFlight)
                }
            }
        }

        "a pause set on one replica holds the writes of the other and refuses its requests, until it ends" {
            val settings =
                """
                automation.engine.threads = 1
                automation.auth.audience = "${TestRealm.AUDIENCE}"
                automation.ops.roles = ["ops"]
                automation.ops.pauseRoles = "pausers"
                automation.ops.reviewRoles = "reviewers"
                """.trimIndent()
            val pauser = realm.person(roles = listOf("pausers"))

            fun Replica.pause(body: String): JsonObject {
                val answer = put("/automation/pause", body, pauser)
                withClue(answer.body()) { answer.statusCode() shouldBe 200 }
                return json(answer.body())
            }
            Replica("r0", dir, realm, settings).use { a ->
                a.ready()
                a.get("/automation/pause", operator).statusCode() shouldBe 403
                // One write is in flight on the first replica's one thread, and its queue has the other runs.
                val runs = (1..4).map { a.request("paused-$it") }
                val inFlight = await("a write is in flight") { runs.singleOrNull(a::entered) }
                // Not before: any replica that works may take a new run.
                Replica("r1", dir, realm, settings).use { b ->
                    b.ready()
                    val path = "/automation/runs/$inFlight/protocol"
                    val protocol = { a.get(path, operator).statusCode() }
                    val before = protocol()
                    before shouldBe 200
                    json(a.get(path, operator).body()).text("schema") shouldBe "protocol/v2"
                    withClue("not even to who asked for the run") { a.get(path, client).statusCode() shouldBe 403 }

                    val state = b.pause("""{"paused": true, "reason": "stocktaking"}""")
                    listOf("paused", "reason", "by", "static").map(state::text) shouldBe
                        listOf("true", "stocktaking", "maya", "false")
                    json(a.get("/automation/pause", pauser).body()) shouldBe state

                    listOf(a, b).forEach { it.open() }
                    // Its gate was passed before the pause.
                    a.sealed(inFlight, Duration.ofSeconds(20)).text("status") shouldBe "done"
                    val held = runs - inFlight
                    val results = held.map { a.sealed(it, Duration.ofSeconds(20)) }
                    for ((run, result) in held.zip(results)) {
                        result.getValue("failure").jsonObject.text("kind") shouldBe "paused"
                        result.getValue("effects").jsonArray.size shouldBe 0
                        journal(run).size shouldBe 2
                        listOf(a, b).map { it.entered(run) } shouldBe listOf(false, false)
                    }
                    withClue("held by the replica that was not told") {
                        held.any { "release r0 -" in journal(it) } shouldBe true
                    }

                    val known = """{"workflow": "$WORKFLOW", "key": {"order": 1}, "requestId": "paused-1"}"""
                    for (refused in listOf(
                        a.post("/automation/requests", known.replace("paused-1", "new"), client),
                        a.post("/automation/requests", known, client),
                        a.post("/automation/requests", known),
                        a.post("/automation/query", "{}", client),
                        a.post("/automation/query", "{}"),
                    )) {
                        refused.statusCode() shouldBe 503
                        refused.body() shouldContain "\"paused\""
                        refused.headers().firstValue("Retry-After").get() shouldBe "30"
                    }
                    LedgerTestDb.ready().getDataSource().readCommitted { c ->
                        c.query("SELECT count(*) FROM automation.admission_refusals") { it.getInt(1) }
                    } shouldBe listOf(0)
                    a.get("/automation/requests/$inFlight", client).statusCode() shouldBe 200
                    withClue("answered as without the pause") { protocol() shouldBe before }
                    json(a.get("/automation/health").body()).text("paused") shouldBe "true"
                    json(a.get("/automation/", operator).body()).text("paused") shouldBe "true"
                    // A review writes nothing outside the ledger.
                    val reviewer = realm.person("rita", listOf("reviewers"))
                    a.get("/automation/reviews", reviewer).statusCode() shouldBe 200
                    val unknown = "/automation/reviews/$inFlight"
                    a.post(unknown, """{"verdict": "wrong"}""", reviewer).statusCode() shouldBe 404
                    a.get("/automation/reviews", operator).statusCode() shouldBe 403

                    b.pause("""{"paused": false}""").text("paused") shouldBe "false"
                    val next = listOf(a, b).mapIndexed { i, replica -> replica.request("after-$i") }
                    next.forEach { b.sealed(it, Duration.ofSeconds(20)).text("status") shouldBe "done" }
                    held.map { json(a.get("/automation/requests/$it", client).body()) } shouldBe results
                }
            }
        }

        "a replica that its installation has paused sends no write and refuses requests" {
            Replica("r0", dir, realm, "automation.engine.threads = 1").use { a ->
                a.ready()
                val runs = (1..4).map { a.request("static-$it") }
                val inFlight = await("a write is in flight") { runs.singleOrNull(a::entered) }
                val waiting = runs - inFlight
                Replica("r1", dir, realm, "automation.paused = true").use { b ->
                    b.ready().open()
                    // The runs in its queue go to the other replica.
                    a.terminate()
                    for (run in waiting) {
                        val result = b.sealed(run, Duration.ofSeconds(20))
                        result.getValue("failure").jsonObject.text("kind") shouldBe "paused"
                        b.entered(run) shouldBe false
                    }
                    val refused = b.post("/automation/requests", "not read")
                    refused.statusCode() shouldBe 503
                    refused.body() shouldContain "\"paused\""
                    json(b.get("/automation/health").body()).text("paused") shouldBe "true"
                    a.open()
                    b.sealed(inFlight, Duration.ofSeconds(20)).text("status") shouldBe "done"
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
