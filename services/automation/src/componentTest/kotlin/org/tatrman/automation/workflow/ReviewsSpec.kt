// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.parameter
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpMethod
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.install
import io.ktor.server.auth.Authentication
import io.ktor.server.auth.authenticate
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.tatrman.automation.LedgerTestDb
import org.tatrman.automation.api.RequestErrorCode
import org.tatrman.automation.api.RequestRefused
import org.tatrman.automation.api.installAutomationErrors
import org.tatrman.automation.api.installRequestErrors
import org.tatrman.automation.api.ownRoles
import org.tatrman.automation.api.reviewRoutes
import org.tatrman.automation.identity.AUTOMATION_AUTH
import org.tatrman.automation.identity.AutomationBearerProvider
import org.tatrman.automation.identity.CallerVerifier
import org.tatrman.automation.identity.TestRealm
import org.tatrman.automation.journal.exec
import org.tatrman.automation.journal.query
import org.tatrman.automation.journal.readCommitted
import org.tatrman.automation.workflow.DrawnRuns.Decision
import org.tatrman.mcp.identity.HttpJwksKeySource
import org.tatrman.mcp.identity.JwksBearerVerifier
import java.sql.Connection
import java.sql.SQLException
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/** The items of a review: their list, and the one verdict that each gets. */
class ReviewsSpec :
    StringSpec({
        val realm = TestRealm()
        afterSpec { realm.close() }
        val verifier =
            CallerVerifier(JwksBearerVerifier(HttpJwksKeySource(realm.jwksUrl), issuer = TestRealm.ISSUER))
        val rita = realm.person("rita", listOf(ROLE))
        val runs = DrawnRuns()
        beforeEach { LedgerTestDb.reset() }

        /** The status and the body of a call of `/automation/reviews`. */
        fun call(
            path: String = "",
            vararg query: Pair<String, String>,
            body: String? = null,
            token: String = rita,
            reviews: Reviews = Reviews(runs.db),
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
                        authenticate(AUTOMATION_AUTH) { reviewRoutes(reviews, setOf(ROLE), ownRoles(verifier)) }
                    }
                }
                val got =
                    client.request("/automation/reviews$path") {
                        method = if (body == null) HttpMethod.Get else HttpMethod.Post
                        bearerAuth(token)
                        query.forEach { (name, value) -> parameter(name, value) }
                        body?.let(::setBody)
                    }
                answer = got.status.value to Json.parseToJsonElement(got.bodyAsText()).jsonObject
            }
            return answer
        }

        fun Pair<Int, JsonObject>.items(): List<JsonObject> =
            withClue("$this") {
                first shouldBe 200
                second.getValue("items").jsonArray.map { it.jsonObject }
            }

        fun Pair<Int, JsonObject>.code() = first to second.getValue("error").jsonObject.text("code")

        /** The runs of the listed items, in their order. */
        fun listed(vararg query: Pair<String, String>): List<String> = call("", *query).items().map { it.text("runId") }

        fun judge(
            item: String,
            verdict: String = "confirmed",
            note: String? = null,
            token: String = rita,
        ): Pair<Int, JsonObject> {
            val body = mapOf("verdict" to verdict) + listOfNotNull(note?.let { "note" to it })
            return call("/$item", body = "${JsonObject(body.mapValues { JsonPrimitive(it.value) })}", token = token)
        }

        fun one(
            route: String = "release",
            workflow: String = "release_each",
            recipe: String = workflow,
        ): UUID = runs.sealed(ALL, listOf(Decision("h", route)), workflow = workflow, recipe = recipe)

        /** The one item of [run], or the one of its step [step]. */
        fun itemOf(
            run: UUID,
            step: String = "decide",
        ): String =
            runs.db
                .readCommitted { c ->
                    c.query("SELECT id FROM automation.review_items WHERE run_id = ? AND step_path = ?", run, step) {
                        it.getString(1)
                    }
                }.single()

        fun addenda(run: UUID): List<JsonObject> =
            runs.db.readCommitted { c ->
                c.query(
                    "SELECT payload::text FROM automation.run_protocol WHERE run = ? AND section = 'addendum' " +
                        "ORDER BY seq",
                    run,
                ) { Json.parseToJsonElement(it.getString(1)).jsonObject }
            }

        /** Lets all of [asks] wait for the row of [run]; the transaction that holds it does [meanwhile] in the wait. */
        fun <T> held(
            run: UUID,
            vararg asks: () -> T,
            meanwhile: (Connection) -> Unit = {},
        ): List<Result<T>> =
            LedgerTestDb.dataSource("automation", "automation", "automation").connection.use { holder ->
                holder.autoCommit = false
                holder.query("SELECT 1 FROM automation.runs WHERE id = ? FOR UPDATE", run) {}
                val asked = asks.map { ask -> CompletableFuture.supplyAsync { runCatching(ask) } }
                await("all of them wait for the run's row") {
                    // In a transaction of its own each time: within one the activity is read once.
                    runs.db
                        .readCommitted { c ->
                            c.query("SELECT count(*) FROM pg_stat_activity WHERE wait_event_type = 'Lock'") {
                                it.getInt(1)
                            }
                        }.single()
                        .takeIf { it == asks.size }
                }
                meanwhile(holder)
                holder.commit()
                asked.map { it.get(20, TimeUnit.SECONDS) }
            }

        "an item says what was decided, for which candidate and why, and keeps every digit of the key" {
            val candidate = """{"order": 9007199254740993, "share": 0.10}"""
            val review = mapOf("release" to "0.5", "keep" to "1")
            val decisions =
                listOf(Decision("h", "release", candidate = candidate, ordinal = 0)) +
                    Decision("h", "keep", candidate = candidate, ordinal = 1) +
                    Decision("h", "tell", candidate = candidate, ordinal = 2)
            val run = runs.sealed(review, decisions)
            val item = call().items().single()
            "$item" shouldContain """"candidate":{"order":9007199254740993,"share":0.10}"""
            (Instant.parse(item.text("keptUntil")) > Instant.parse(item.text("drawnAt"))) shouldBe true
            JsonObject(item - "drawnAt" - "keptUntil") shouldBe
                json(
                    """{"itemId": "${itemOf(run)}", "runId": "$run", "workflow": "release_each", "step": "decide",
                        "candidate": $candidate, "route": "keep", "because": "because 1", "rate": 1,
                        "decisions": [{"route": "release", "because": "because 0"},
                                      {"route": "keep", "because": "because 1"},
                                      {"route": "tell", "because": "because 2"}]}""",
                )
            withClue("by the item's own route, and by no other that the candidate got") {
                listed("route" to "keep").size shouldBe 1
                listed("route" to "release") shouldBe emptyList()
            }
        }

        "the open and the done, the newest first, by the workflow or the recipe and by the route" {
            val first = one()
            val second = one(route = "keep", workflow = "no_longer_served")
            val third = one(workflow = RECIPE, recipe = "still_blocked")
            listed() shouldContainExactly listOf(third, second, first).map { "$it" }
            listed("state" to "open") shouldBe listed()
            listed("state" to "done") shouldBe emptyList()
            listed("workflow" to "no_longer_served") shouldContainExactly listOf("$second")
            listed("workflow" to "still_blocked", "route" to "release") shouldContainExactly listOf("$third")
            listed("workflow" to "nobody_has_it") shouldBe emptyList()
            listed("route" to "keep") shouldContainExactly listOf("$second")
            call("", "workflow" to "still_blocked").items().single().let {
                it.text("recipe") shouldBe "still_blocked"
                it["workflow"].shouldBeNull()
            }

            judge(itemOf(second), "wrong", "it was paid").first shouldBe 200
            listed() shouldContainExactly listOf(third, first).map { "$it" }
            val done = call("", "state" to "done", "workflow" to "no_longer_served", "route" to "keep").items().single()
            done.text("runId") shouldBe "$second"
            listOf("verdict", "note", "reviewer").map(done::text) shouldBe listOf("wrong", "it was paid", "rita")
        }

        "the pages have each item once, also those of one moment, and one that is drawn meanwhile is on none" {
            // All items of a seal have its moment.
            repeat(2) { runs.sealed(ALL, (1..3).map { Decision("h$it", "release") }) }
            val all = call().items().map { it.text("itemId") }
            all.size shouldBe 6
            val seen = mutableListOf<String>()
            var next: String? = null
            do {
                val after = listOfNotNull(next?.let { "cursor" to it }).toTypedArray()
                val page = call("", "limit" to "2", *after)
                seen += page.items().map { it.text("itemId") }
                next = page.second["next"]?.let { page.second.text("next") }
                one()
            } while (next != null)
            seen shouldContainExactly all
        }

        "a page looks at so many items and no more: without a hit it is empty, and goes on" {
            val rare = one(route = "keep")
            runs.sealed(ALL, (1..6).map { Decision("h$it", "release") })
            val few = Reviews(runs.db, lookedAt = 3)
            val pages = mutableListOf<List<String>>()
            var next: String? = null
            do {
                val after = listOfNotNull(next?.let { "cursor" to it }).toTypedArray()
                val page = call("", "route" to "keep", *after, reviews = few)
                pages += page.items().map { it.text("runId") }
                next = page.second["next"]?.let { page.second.text("next") }
            } while (next != null)
            pages shouldContainExactly listOf(emptyList(), emptyList(), listOf("$rare"))
        }

        "what cannot be read is refused, and without the role everything is, whether it is there or not" {
            val item = itemOf(one())
            for (query in listOf(
                "state" to "closed",
                "status" to "open",
                "limit" to "0",
                "limit" to "201",
                "cursor" to "bm90aGluZw",
                "route" to "",
                "workflow" to "a\u0000b",
            )) {
                withClue("$query") { call("", query).code() shouldBe (400 to "bad-request") }
            }
            val bodies =
                listOf(
                    "",
                    "no json",
                    "[]",
                    "{}",
                    """{"verdict": "right"}""",
                    """{"verdict": true}""",
                    """{"verdict": "confirmed", "note": 7}""",
                    """{"verdict": "confirmed", "note": {}}""",
                    """{"verdict": "confirmed", "comment": "seen"}""",
                    """{"verdict": "confirmed", "note": "${"x".repeat(501)}"}""",
                    """{"verdict": "confirmed", "note": "a\u0000b"}""",
                )
            for (body in bodies) {
                withClue(body.take(60)) { call("/$item", body = body).code() shouldBe (400 to "bad-request") }
            }
            judge("nothing").code() shouldBe (400 to "bad-request")
            judge("${UUID.randomUUID()}").code() shouldBe (404 to "request_unknown")
            withClue("nothing of these was taken") { listed().size shouldBe 1 }

            val olga = realm.person("olga", listOf("ops"))
            for (path in listOf(item, "${UUID.randomUUID()}", "nothing")) {
                withClue(path) { judge(path, token = olga).code() shouldBe (403 to "identity") }
            }
            call("/$item", body = "no json", token = olga).code() shouldBe (403 to "identity")
            call("", "state" to "closed", token = olga).code() shouldBe (403 to "identity")
        }

        // A verdict says that somebody has looked. With their own token a person needs no client for it.
        "a client without a person reads the list and gives no verdict, and a person by themselves gives one" {
            val item = itemOf(one())
            val client = realm.service("review-desk", listOf(ROLE))
            call(token = client).items().size shouldBe 1
            judge(item, token = client).code() shouldBe (403 to "identity")
            listed("state" to "done") shouldBe emptyList()
            judge(item, token = rita).second.text("reviewer") shouldBe "rita"
        }

        "a verdict is there with its person, its moment and its note, and in the run's protocol" {
            val longest = "ž".repeat(500)
            for ((verdict, note) in listOf("confirmed" to null, "wrong" to longest, "confirmed" to " ")) {
                val run = one()
                val open = call().items().single()
                val (status, judged) = judge(itemOf(run), verdict, note)
                withClue("$judged") {
                    status shouldBe 200
                    val kept = note?.ifBlank { null }
                    judged["note"] shouldBe kept?.let(::JsonPrimitive)
                    judged.text("verdict") shouldBe verdict
                    judged.text("reviewer") shouldBe "rita"
                    (Instant.parse(judged.text("at")) >= Instant.parse(judged.text("drawnAt"))) shouldBe true
                    JsonObject(judged - setOf("verdict", "note", "reviewer", "at")) shouldBe open
                    addenda(run) shouldContainExactly
                        listOf(
                            JsonObject(
                                mapOf("what" to JsonPrimitive("review")) +
                                    judged.filterKeys { it in PROTOCOL },
                            ),
                        )
                }
            }
        }

        "two verdicts about one candidate in two rounds can be told apart in the protocol" {
            val (one, two) = listOf("per_block[0]/verdict", "per_block[1]/verdict")
            val run = runs.sealed(ALL, listOf(one, two).map { Decision("h", "release", it) })
            judge(itemOf(run, two), "wrong").first shouldBe 200
            judge(itemOf(run, one), "confirmed").first shouldBe 200
            addenda(run).map { listOf(it.text("itemId"), it.text("step"), it.text("verdict")) } shouldContainExactly
                listOf(listOf(itemOf(run, two), two, "wrong"), listOf(itemOf(run, one), one, "confirmed"))
        }

        "one candidate in two runs is two items, and a verdict on one leaves the other open" {
            val (first, second) = one() to one()
            judge(itemOf(first)).first shouldBe 200
            listed() shouldContainExactly listOf("$second")
        }

        "the same verdict by the same person again is answered with what is stored" {
            val run = one()
            val first = judge(itemOf(run), "wrong", "the first note")
            first.first shouldBe 200
            judge(itemOf(run), "wrong", "another note") shouldBe first
            judge(itemOf(run), "wrong") shouldBe first
            addenda(run).size shouldBe 1
        }

        "any other verdict is refused, and says who gave the first one and when" {
            val run = one()
            val first = judge(itemOf(run), "wrong", "a note for the desk").second
            val told = JsonObject(first.filterKeys { it in setOf("verdict", "reviewer", "at") })
            for (other in listOf(
                judge(itemOf(run), "confirmed"),
                judge(itemOf(run), "wrong", token = realm.person("sven", listOf(ROLE))),
            )) {
                other.code() shouldBe (409 to "review_done")
                val error = other.second.getValue("error").jsonObject
                error["detail"] shouldBe told
            }
            call("", "state" to "done").items().single() shouldBe first
            addenda(run).size shouldBe 1
        }

        "who the person is says the realm, and not the name" {
            val run = one()
            judge(itemOf(run), "wrong").first shouldBe 200
            val renamed = realm.person("rita_new", listOf(ROLE), subject = "sub-rita")
            judge(itemOf(run), "wrong", token = renamed).let {
                it.first shouldBe 200
                it.second.text("reviewer") shouldBe "rita"
            }
            val namesake = realm.person("rita", listOf(ROLE), subject = "sub-another")
            judge(itemOf(run), "wrong", token = namesake).code() shouldBe (409 to "review_done")
            val elsewhere = Reviews.Reviewer("rita", "https://another.example/realms/hartland", "sub-rita")
            shouldThrow<RequestRefused> {
                Reviews(runs.db).judge(UUID.fromString(itemOf(run)), Reviews.Verdict.WRONG, null, elsewhere)
            }.code shouldBe RequestErrorCode.REVIEW_DONE
        }

        "of two verdicts at once one is taken, and the same one twice at once is taken once" {
            val (person, other) = listOf("rita", "sven").map { Reviews.Reviewer(it, TestRealm.ISSUER, "sub-$it") }
            for ((second, codes) in mapOf(
                (Reviews.Verdict.CONFIRMED to other) to listOf(null, RequestErrorCode.REVIEW_DONE),
                (Reviews.Verdict.WRONG to person) to listOf(null, null),
            )) {
                val run = one()
                val item = UUID.fromString(itemOf(run))
                val (verdict, by) = second
                val answers =
                    held(
                        run,
                        { Reviews(runs.db).judge(item, Reviews.Verdict.WRONG, null, person) },
                        { Reviews(runs.db).judge(item, verdict, null, by) },
                    )
                answers.map { (it.exceptionOrNull() as? RequestRefused)?.code } shouldContainExactlyInAnyOrder codes
                answers.count { it.isSuccess } shouldBe codes.count { it == null }
                addenda(run).size shouldBe 1
            }
        }

        "two verdicts at once about two items of one run are both taken, and both in the protocol" {
            val run = runs.sealed(ALL, listOf("decide", "again").map { Decision("h", "release", it) })
            val person = Reviews.Reviewer("rita", TestRealm.ISSUER, "sub-rita")
            val asks =
                listOf("decide", "again").map { step ->
                    val item = UUID.fromString(itemOf(run, step))
                    val ask = { Reviews(runs.db).judge(item, Reviews.Verdict.CONFIRMED, null, person) }
                    ask
                }
            held(run, *asks.toTypedArray()).map { it.getOrThrow().text("verdict") } shouldBe
                listOf("confirmed", "confirmed")
            addenda(run).map { it.text("step") } shouldContainExactlyInAnyOrder listOf("decide", "again")
        }

        "a verdict and its entry in the protocol are one" {
            val run = one()
            runs.execute(
                "CREATE FUNCTION automation.refuse_entry() RETURNS trigger LANGUAGE plpgsql AS " +
                    "'BEGIN RAISE EXCEPTION ''refused''; END'",
            )
            try {
                runs.execute(
                    "CREATE TRIGGER refuse_entry BEFORE INSERT ON automation.run_protocol FOR EACH ROW " +
                        "WHEN (NEW.section = 'addendum') EXECUTE FUNCTION automation.refuse_entry()",
                )
                shouldThrow<SQLException> {
                    Reviews(runs.db).judge(
                        UUID.fromString(itemOf(run)),
                        Reviews.Verdict.WRONG,
                        null,
                        Reviews.Reviewer("rita", TestRealm.ISSUER, "sub-rita"),
                    )
                }
            } finally {
                runs.execute("DROP FUNCTION automation.refuse_entry() CASCADE")
            }
            listed() shouldContainExactly listOf("$run")
            judge(itemOf(run)).first shouldBe 200
        }

        "after its time an item is in no list and takes no verdict, by the clock of the database" {
            val over = "UPDATE automation.review_items SET kept_until = clock_timestamp() WHERE run_id = ?"
            val (open, done) = one() to one()
            judge(itemOf(done), "wrong").first shouldBe 200
            for (run in listOf(open, done)) runs.execute(over, run) shouldBe 1
            for (state in listOf("open", "done")) listed("state" to state) shouldBe emptyList()
            judge(itemOf(open)).code() shouldBe (404 to "request_unknown")
            withClue("also the verdict that it has") {
                judge(itemOf(done), "wrong").code() shouldBe (404 to "request_unknown")
            }

            // The time passes while the verdict waits for the run's row.
            val late = one()
            val item = UUID.fromString(itemOf(late))
            val person = Reviews.Reviewer("rita", TestRealm.ISSUER, "sub-rita")
            val ask = { Reviews(runs.db).judge(item, Reviews.Verdict.WRONG, null, person) }
            val answer = held(late, ask) { it.exec(over, late) }
            (answer.single().exceptionOrNull() as? RequestRefused)?.code shouldBe RequestErrorCode.REQUEST_UNKNOWN
            addenda(late) shouldBe emptyList()
        }
    })

private const val ROLE = "reviewers"

/** What the ledger has for the workflow of a run that is one recipe. */
private const val RECIPE = "(recipe)"
private val ALL = mapOf("release" to "1", "keep" to "1")
private val PROTOCOL = setOf("itemId", "step", "candidate", "route", "verdict", "note", "reviewer", "at")

private fun json(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject
