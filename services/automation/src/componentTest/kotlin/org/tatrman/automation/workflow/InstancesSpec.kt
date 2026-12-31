// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.parameter
import io.ktor.client.statement.bodyAsText
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.install
import io.ktor.server.auth.Authentication
import io.ktor.server.auth.authenticate
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.tatrman.automation.api.AutomationException
import org.tatrman.automation.api.ErrorCode
import org.tatrman.automation.api.installAutomationErrors
import org.tatrman.automation.api.installRequestErrors
import org.tatrman.automation.api.instanceRoutes
import org.tatrman.automation.api.ownRoles
import org.tatrman.automation.bundle.WorkflowBundles
import org.tatrman.automation.identity.AUTOMATION_AUTH
import org.tatrman.automation.identity.AutomationBearerProvider
import org.tatrman.automation.identity.CallerVerifier
import org.tatrman.automation.identity.TestRealm
import org.tatrman.automation.runner.ProcedureRoute
import org.tatrman.automation.staging.LocalStagingStore
import org.tatrman.mcp.identity.HttpJwksKeySource
import org.tatrman.mcp.identity.JwksBearerVerifier
import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.sql.PreparedStatement
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.sql.DataSource

/** The list of the runs and one of them, over the ledger and the journal of real runs. */
class InstancesSpec :
    StringSpec({
        val realm = TestRealm()
        afterSpec { realm.close() }
        val verifier =
            CallerVerifier(JwksBearerVerifier(HttpJwksKeySource(realm.jwksUrl), issuer = TestRealm.ISSUER))
        val olga = realm.person("olga", listOf("ops"))
        lateinit var dir: Path
        beforeEach {
            WorkflowRig.reset()
            dir = WorkflowBundles.compiledNow()
        }
        afterEach { dir.toFile().deleteRecursively() }

        fun replica(
            name: String,
            door: RoundsDoor,
        ): BundleReplica {
            val staging = LocalStagingStore(Files.createTempDirectory("instances"))
            val performers =
                ServicePerformers(
                    QueryCall(door, setOf("hero/erp"), staging, 5_000),
                    CallDefaults(),
                    DecideStep(Decisions(door, 1_000, 1_000_000, Long.MAX_VALUE), staging, Duration.ofSeconds(60)),
                    ProcedureCall(door, mapOf("hero/hartland_erp" to ProcedureRoute("erp-write", "erp-main"))),
                    1_000,
                    Long.MAX_VALUE,
                )
            return BundleReplica(name, { WorkflowBundles.checkout(dir) }, performers)
        }

        /** The status and the body of `GET /automation/instances`, or of one of them. */
        fun BundleReplica.get(
            path: String = "",
            vararg query: Pair<String, String>,
            token: String = olga,
            instances: Instances = Instances(rig.db),
        ): Pair<Int, JsonObject> {
            lateinit var answer: Pair<Int, JsonObject>
            testApplication {
                application {
                    install(ContentNegotiation) { json() }
                    install(Authentication) { AutomationBearerProvider.register(this, verifier) }
                    install(StatusPages) {
                        installAutomationErrors()
                        installRequestErrors()
                    }
                    routing {
                        authenticate(AUTOMATION_AUTH) {
                            instanceRoutes(instances, setOf("ops"), ownRoles(verifier))
                        }
                    }
                }
                val got =
                    client.get("/automation/instances$path") {
                        bearerAuth(token)
                        query.forEach { (name, value) -> parameter(name, value) }
                    }
                answer = got.status.value to Json.parseToJsonElement(got.bodyAsText()).jsonObject
            }
            return answer
        }

        fun Pair<Int, JsonObject>.runs(): List<String> =
            withClue("$this") {
                first shouldBe 200
                second.getValue("instances").jsonArray.map { it.jsonObject.text("runId") }
            }

        fun Pair<Int, JsonObject>.code() = second.getValue("error").jsonObject.text("code")

        fun BundleReplica.ask(
            workflow: String,
            id: String = "one",
        ): UUID =
            rig.runs
                .request(
                    WorkflowRig.CALLER,
                    """{"workflow": "$workflow", "requestId": "$id", "key": {"order": 3}, "origin": "a spec"}""",
                ).id

        "a run is in the innermost of its steps, in a do in a round in a round, and another replica says so" {
            val reached = CountDownLatch(1)
            val goOn = CountDownLatch(1)
            var at = ""
            val door =
                RoundsDoor { query ->
                    when {
                        query.label == "blocks" -> listOf(listOf(1L, "stock"))
                        query.label.endsWith("/lines") -> listOf(listOf(11L, 1L))
                        else -> {
                            at = query.label
                            reached.countDown()
                            check(goOn.await(60, TimeUnit.SECONDS)) { "nobody let it go on" }
                            listOf(listOf("a remark from the ERP", null))
                        }
                    }
                }
            asCaller {
                replica("r0", door).use { a ->
                    replica("r1", door).use { b ->
                        a.refresh()
                        b.bundles.follow()
                        a.rig.engine.start()
                        val before = Instant.now()
                        val run = a.ask("lines_of_each")
                        try {
                            check(reached.await(60, TimeUnit.SECONDS)) { "the run did not get to its innermost step" }
                            // Both rounds, the do and the step in it are begun, and none has ended.
                            val begun = a.rig.journal(run).filter { " started" in it }
                            begun.map { it.substringBefore(' ') } shouldBe
                                listOf(
                                    "for_each_1[0]",
                                    "for_each_1[0]/per_line[0]",
                                    "for_each_1[0]/per_line[0]/said",
                                    "for_each_1[0]/per_line[0]/said/block",
                                )
                            val (status, one) = b.get("/$run")
                            withClue("$one") {
                                status shouldBe 200
                                val step = one.getValue("step").jsonObject
                                step.text("path") shouldBe at
                                step.text("kind") shouldBe "call"
                                step.text("replica") shouldBe "r0"
                                (Instant.parse(step.text("since")) >= before.minusSeconds(5)) shouldBe true
                                one.text("state") shouldBe "running"
                                one.text("workflow") shouldBe "lines_of_each"
                                one.text("origin") shouldBe "a spec"
                                one["key"] shouldBe json("""{"order": 3}""")
                                (Instant.parse(one.text("deadline")) > before) shouldBe true
                                one["sealedAt"].shouldBeNull()
                                one.getValue("steps").jsonArray.map { it.jsonObject.text("path") } shouldContain at
                            }
                            val listed = b.get("", "state" to "running")
                            listed.runs() shouldContainExactly listOf("$run")
                            listed.second
                                .getValue("instances")
                                .jsonArray
                                .single() shouldBe JsonObject(one - "steps")
                        } finally {
                            goOn.countDown()
                        }
                        a.sealed(run)
                        val one = b.get("/$run").second
                        withClue("$one") {
                            one["step"].shouldBeNull()
                            one.text("sealedAt") shouldBe a.sealed(run).text("sealedAt")
                            one.text("state") shouldBe a.sealed(run).text("status")
                            val steps = one.getValue("steps").jsonArray.map { it.jsonObject }
                            steps.map { it.text("path") } shouldContainExactlyInAnyOrder
                                a.rig.journal(run).map { it.substringBefore(' ') }
                            steps.filter { "finishedAt" !in it } shouldBe emptyList()
                            // Nothing that was read is told, not even which row a round is about.
                            "$one" shouldNotContain "a remark from the ERP"
                            "$one" shouldNotContain "stock"
                        }
                        b.get("", "state" to "running").runs() shouldBe emptyList()
                    }
                }
            }
        }

        "a step that failed says how in the service's own words, and the database's stay in the journal" {
            val words = "ERROR: relation \"erp_7.blocks\" does not exist (db-7.internal:5432)"
            // Not one of the codes for which the step is entered again.
            val code = buildJsonObject { put("code", "worker_execution_failed") }
            val door =
                RoundsDoor {
                    if (it.label != "blocks") throw AutomationException(ErrorCode.DOOR_REFUSED, words, code)
                    listOf(listOf(1L, "stock"))
                }
            asCaller {
                replica("r0", door).use { r ->
                    r.refresh()
                    r.rig.engine.start()
                    val run = r.ask("lines_of_each")
                    r.sealed(run)
                    val at = "for_each_1[0]/lines"
                    val kept = "FROM automation.effects WHERE run_id = ? AND step_path = ?"
                    r.rig.rows("SELECT error $kept", run, at) { it.getString(1) }.single() shouldContain words

                    fun told(message: String) {
                        val one = r.get("/$run").second
                        val steps = one.getValue("steps").jsonArray.map { it.jsonObject }
                        withClue("$one") {
                            val failure = steps.single { it.text("path") == at }.getValue("failure").jsonObject
                            failure.text("kind") shouldBe "step"
                            failure.text("message") shouldBe message
                            steps.single { it.text("path") == "blocks" }["failure"].shouldBeNull()
                        }
                        for (answer in listOf("$one", "${r.get("").second}")) {
                            answer shouldContain "$run"
                            for (word in listOf("erp_7", "db-7.internal", "relation")) answer shouldNotContain word
                        }
                    }
                    told("worker_execution_failed: the database raised an error")
                    // Of a row without a code nobody knows whose words it has.
                    val coded = "UPDATE automation.effects SET failure_code = NULL WHERE run_id = ? AND step_path = ?"
                    r.rig.execute(coded, run, at) shouldBe 1
                    told("step-broken: an unexpected error ended the step")
                }
            }
        }

        /** One run that has ended, and copies of it that differ in what a filter asks. */
        fun listed(block: BundleReplica.(copy: (minutes: Int, changes: Map<String, String?>) -> String) -> Unit) =
            asCaller {
                replica("r0", RoundsDoor { emptyList() }).use { r ->
                    r.refresh()
                    r.rig.engine.start()
                    val first = r.ask("lines_of_each")
                    r.sealed(first)
                    var n = 0
                    r.block { minutes, changes ->
                        val id = UUID.randomUUID().toString()
                        val all =
                            mapOf(
                                "id" to id,
                                "request_id" to "copy ${n++}",
                                "started_at" to "${BASE.plusSeconds(60L * minutes)}",
                            ) + changes
                        val json = JsonObject(all.mapValues { (_, v) -> v?.let(::JsonPrimitive) ?: JsonNull })
                        r.rig.execute(
                            "INSERT INTO automation.runs SELECT (jsonb_populate_record(r, ?::jsonb)).* " +
                                "FROM automation.runs r WHERE r.id = ?",
                            "$json",
                            first,
                        )
                        id
                    }
                }
            }

        /** The statement that the list sends for its first page. */
        fun BundleReplica.sent(state: Instances.State? = null): String {
            val heard = Heard(rig.db)
            Instances(heard).page(Instances.Filter(state = state), null, 50)
            return heard.statements.last()
        }

        "each filter lists the runs it names, and a trial is there only by its slot" {
            listed { copy ->
                val done = copy(1, emptyMap())
                val partial = copy(2, mapOf("partial" to "true"))
                val failed = copy(3, mapOf("status" to "failed"))
                val open = mapOf("status" to "running", "result" to null, "sealed_at" to null, "ended_at" to null)
                val running = copy(4, open)
                val other = copy(5, mapOf("recipe" to "another", "workflow" to "another", "origin" to "elsewhere"))
                val dry = copy(6, mapOf("dry_run" to "true"))
                val trial =
                    copy(
                        7,
                        mapOf(
                            "dry_run" to "true",
                            "slot" to "model/maya/1",
                            "slot_issuer" to "i",
                            "slot_subject" to "s",
                            "world" to "hero",
                        ),
                    )
                val until = "to" to "${BASE.plusSeconds(600)}"

                fun by(vararg query: Pair<String, String>) = get("", until, *query).runs()
                by() shouldContainExactly listOf(dry, other, running, failed, partial, done)
                by("slot" to "main") shouldBe by()
                by("slot" to "model/maya/1") shouldContainExactly listOf(trial)
                by("slot" to "model/maya/2") shouldBe emptyList()
                by("state" to "done") shouldContainExactly listOf(dry, other, done)
                by("state" to "partial") shouldContainExactly listOf(partial)
                by("state" to "failed") shouldContainExactly listOf(failed)
                by("state" to "running") shouldContainExactly listOf(running)
                by("workflow" to "another") shouldContainExactly listOf(other)
                by("origin" to "elsewhere") shouldContainExactly listOf(other)
                by("dryRun" to "true") shouldContainExactly listOf(dry)
                by("dryRun" to "false", "state" to "done") shouldContainExactly listOf(other, done)
                // From the start on, and before the end.
                val (second, fourth) = listOf(120L, 240L).map { "${BASE.plusSeconds(it)}" }
                get("", "from" to second, "to" to fourth).runs() shouldContainExactly listOf(failed, partial)
                val elsewhere = "from" to "2025-01-01T03:00:00+02:00"
                get("", elsewhere, "to" to "2025-01-01T01:02:30Z").runs() shouldContainExactly listOf(partial, done)
            }
        }

        "a run that begins between two pages is on none of them, and runs of one moment are each there once" {
            listed { copy ->
                val old = listOf(1, 1, 1, 2, 3).map { copy(it, emptyMap()) }
                val until = "to" to "${BASE.plusSeconds(600)}"
                val all = get("", until).runs()
                all shouldContainExactlyInAnyOrder old
                val seen = mutableListOf<String>()
                var next: String? = null
                do {
                    val after = listOfNotNull(next?.let { "cursor" to it }).toTypedArray()
                    val page = get("", until, "limit" to "2", *after)
                    seen += page.runs()
                    next = page.second["next"]?.let { page.second.text("next") }
                    copy(5, emptyMap())
                } while (next != null)
                seen shouldContainExactly all
            }
        }

        "a page looks at so many runs and no more, and goes on where it stopped" {
            listed { copy ->
                val rare = copy(1, mapOf("origin" to "rare"))
                repeat(6) { copy(2 + it, emptyMap()) }
                val until = "to" to "${BASE.plusSeconds(600)}"
                val few = Instances(rig.db, lookedAt = 3)
                val pages = mutableListOf<List<String>>()
                var next: String? = null
                do {
                    val after = listOfNotNull(next?.let { "cursor" to it }).toTypedArray()
                    val page = get("", until, "origin" to "rare", *after, instances = few)
                    pages += page.runs()
                    next = page.second["next"]?.let { page.second.text("next") }
                } while (next != null)
                pages shouldContainExactly listOf(emptyList(), emptyList(), listOf(rare))
                val whole = get("", until, "origin" to "rare")
                whole.runs() shouldContainExactly listOf(rare)
                whole.second["next"].shouldBeNull()
            }
        }

        "of a run with very many steps the first are there, and that there are more" {
            asCaller {
                replica("r0", RoundsDoor { if (it.label == "blocks") listOf(listOf(1L, "stock")) else emptyList() })
                    .use { r ->
                        r.refresh()
                        r.rig.engine.start()
                        val run = r.ask("lines_of_each")
                        r.sealed(run)
                        val all = r.get("/$run").second
                        all["more"].shouldBeNull()
                        val steps = all.getValue("steps").jsonArray
                        (steps.size > 2) shouldBe true
                        val cut = r.get("/$run", instances = Instances(r.rig.db, mostSteps = 2)).second
                        cut.getValue("steps").jsonArray.toList() shouldBe steps.take(2)
                        cut["more"] shouldBe JsonPrimitive(true)
                    }
            }
        }

        "the list is of the runs that the two indexes are over, and of no other kind" {
            listed {
                val quoted = Regex("'\\w+'")

                fun kinds(text: String) = quoted.findAll(text).map { it.value }.toSet()
                val sql = "SELECT indexdef FROM pg_indexes WHERE indexname IN ('runs_newest', 'runs_open')"
                val indexes = rig.rows(sql) { it.getString(1) }
                indexes.size shouldBe 2
                val asked = checkNotNull(Regex("r\\.kind IN \\([^)]*\\)").find(sent())).value
                for (index in indexes) withClue(index) { kinds(index) shouldBe kinds(asked) }
            }
        }

        "a query that cannot be read is refused, and nobody else reads any" {
            listed { copy ->
                val run = copy(1, emptyMap())
                for (query in listOf(
                    "state" to "ended",
                    "stat" to "done",
                    "dryRun" to "yes",
                    "limit" to "0",
                    "limit" to "201",
                    "from" to "yesterday",
                    "from" to "2025-01-01T00:00:00",
                    "to" to "+99999-01-01T00:00:00Z",
                    "cursor" to "bm90aGluZw",
                    "cursor" to Instances.Cursor(Instant.parse("+1000000-01-01T00:00:00Z"), UUID.randomUUID()).text(),
                    "origin" to "",
                    "origin" to "a\u0000b",
                )) {
                    withClue("$query") { get("", query).let { it.first to it.code() } shouldBe (400 to "bad-request") }
                }
                get("", "origin" to "a", "origin" to "b").first shouldBe 400
                get("/nothing").first shouldBe 400
                get("/${UUID.randomUUID()}").let { it.first to it.code() } shouldBe (404 to "request_unknown")
                val maya = realm.person("maya", listOf("other"))
                for (path in listOf("", "/$run", "/${UUID.randomUUID()}", "/nothing")) {
                    get(path, token = maya).let { it.first to it.code() } shouldBe (403 to "identity")
                }
            }
        }

        "the list needs no sort and no look at the runs that it does not show" {
            listed { _ ->
                fun plan(sql: String) =
                    rig.db.connection.use { c ->
                        c.createStatement().use { s ->
                            s.execute("SET enable_seqscan = off")
                            try {
                                s.executeQuery("EXPLAIN $sql").use { rows ->
                                    buildList { while (rows.next()) add(rows.getString(1)) }.joinToString("\n")
                                }
                            } finally {
                                s.execute("RESET enable_seqscan")
                            }
                        }
                    }
                plan(sent()) shouldContain "runs_newest"
                plan(sent(Instances.State.RUNNING)) shouldContain "runs_open"
            }
        }
    })

/** The database [own], and what is sent to it. */
private class Heard(
    private val own: DataSource,
) : DataSource by own {
    val statements = mutableListOf<String>()

    override fun getConnection(): Connection {
        val real = own.connection
        return object : Connection by real {
            override fun prepareStatement(sql: String): PreparedStatement {
                statements += sql
                return real.prepareStatement(sql)
            }
        }
    }
}

private val BASE = Instant.parse("2025-01-01T01:00:00Z")

private fun json(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject
