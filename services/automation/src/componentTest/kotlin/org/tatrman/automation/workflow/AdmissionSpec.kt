// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import kotlinx.serialization.json.JsonNull
import java.sql.ResultSet
import java.nio.file.Files
import kotlinx.serialization.json.jsonArray
import org.tatrman.automation.journal.readCommitted
import org.tatrman.automation.journal.query
import org.tatrman.automation.journal.exec
import org.tatrman.automation.bundle.Bundle
import org.tatrman.automation.bundle.LoadedPiece
import org.tatrman.automation.module
import org.tatrman.automation.LedgerTestDb
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.Database
import org.eclipse.jgit.lib.PersonIdent
import org.eclipse.jgit.api.Git
import kotlinx.coroutines.withTimeoutOrNull
import com.typesafe.config.ConfigFactory
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.ints.shouldBeGreaterThanOrEqual
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldNotContain
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.contentType
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.install
import io.ktor.server.auth.Authentication
import io.ktor.server.auth.authenticate
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.tatrman.automation.api.ON_BEHALF_OF
import org.tatrman.automation.api.installAutomationErrors
import org.tatrman.automation.api.installRequestErrors
import org.tatrman.automation.api.requestRoutes
import org.tatrman.automation.bundle.ApprovalFps
import org.tatrman.automation.bundle.Approver
import org.tatrman.automation.bundle.WorkflowBundles
import org.tatrman.automation.bundle.WorkflowBundles.declare
import org.tatrman.automation.bundle.WorkflowBundles.recipes
import org.tatrman.automation.bundle.WorkflowStep
import org.tatrman.automation.identity.AUTOMATION_AUTH
import org.tatrman.automation.identity.AutomationBearerProvider
import org.tatrman.automation.identity.CallerVerifier
import org.tatrman.automation.identity.TestRealm
import org.tatrman.automation.ledger.LedgerBundles
import org.tatrman.mcp.identity.HttpJwksKeySource
import org.tatrman.mcp.identity.JwksBearerVerifier
import java.nio.file.Path
import java.time.Instant
import java.util.UUID
import kotlin.io.path.readText
import kotlin.io.path.writeText

/** Who may ask for which run: compiled workflows, a world with clients, grants and deployments, real tokens. */
class AdmissionSpec :
    StringSpec({
        val realm = TestRealm()
        afterSpec { realm.close() }
        val verifier =
            CallerVerifier(JwksBearerVerifier(HttpJwksKeySource(realm.jwksUrl), issuer = TestRealm.ISSUER))
        val desk = listOf("hartland-order-desk")
        val engine = realm.service("process-engine", desk)
        val chat = realm.service("chat", desk)
        val maya = realm.person("maya", desk)

        lateinit var dir: Path
        beforeEach {
            WorkflowRig.reset()
            dir = WorkflowBundles.compiled()
            dir.world { it.replaceFirst("    def grant {", "$MORE\n    def grant {") }
            dir.recipes()
        }
        afterEach { dir.toFile().deleteRecursively() }

        fun replica(
            name: String = "r0",
            performers: Performers = BundleReplica.answering(),
            compared: Boolean = true,
        ) = BundleReplica(name, { WorkflowBundles.checkout(dir) }, performers, compared = compared) { bundles ->
            ServedAdmission({ bundles.served }, performers, LedgerBundles(), verifier, bundles::previewAt)
        }

        suspend fun BundleReplica.api(block: suspend ApplicationTestBuilder.() -> Unit) =
            testApplication {
                application {
                    install(ContentNegotiation) { json() }
                    install(Authentication) { AutomationBearerProvider.register(this, verifier) }
                    install(StatusPages) {
                        installAutomationErrors()
                        installRequestErrors()
                    }
                    routing { authenticate(AUTOMATION_AUTH) { requestRoutes(rig.runs) { false } } }
                }
                block()
            }

        /** A replica that serves the fixture with everything approved. */
        suspend fun served(
            performers: Performers = BundleReplica.answering(),
            approve: Boolean = true,
            compared: Boolean = true,
            block: suspend ApplicationTestBuilder.(BundleReplica) -> Unit,
        ) = replica(performers = performers, compared = compared).use { r ->
            r.refresh()
            if (approve) r.approveAll()
            r.api { block(r) }
        }

        suspend fun ApplicationTestBuilder.ask(ask: Ask): HttpResponse =
            client.post("/automation/requests") {
                bearerAuth(ask.token)
                ask.user?.let { header(ON_BEHALF_OF, it) }
                contentType(ContentType.Application.Json)
                setBody(ask.body())
            }

        val plain = Ask(engine)
        val unknownToRealm = realm.person("maya", desk, signWith = TestRealm.rsaPair())

        /** What each refusal needs, and what its record holds: the client and the workflow asked for. */
        val refusals =
            listOf(
                Refused(
                    "no client declared",
                    403,
                    "client_unknown",
                    plain.copy(token = realm.service("stranger", desk)),
                    "stranger",
                ),
                Refused(
                    "a person's token names no client declared",
                    403,
                    "client_unknown",
                    plain.copy(token = maya),
                    null,
                ),
                Refused("a field of the wrong kind", 400, "bad-request", plain.copy(more = """, "origin": 7""")),
                Refused("a user from a client that may not", 403, "impersonation_not_allowed", plain.copy(user = maya)),
                Refused(
                    "a user without the role",
                    403,
                    "user_not_allowed",
                    Ask(chat, user = realm.person("eve", listOf("hartland-sales"))),
                    "chat",
                ),
                Refused(
                    "a client that names no user roles",
                    403,
                    "user_not_allowed",
                    Ask(realm.service("shy", desk), user = maya),
                    "shy",
                ),
                Refused("no such workflow", 404, "workflow_unknown", plain.copy(workflow = "nothing")),
                Refused("no deployment", 404, "workflow_unknown", plain.copy(workflow = "trailing_loop")),
                Refused(
                    "several deployments and none named",
                    404,
                    "workflow_unknown",
                    plain.copy(workflow = "ask_first", key = TEXTS),
                ),
                Refused(
                    "a deployment of another workflow",
                    404,
                    "workflow_unknown",
                    plain.copy(more = """, "deployment": "ask_a""""),
                ),
                Refused(
                    "a deployment that is not enabled",
                    404,
                    "workflow_unknown",
                    plain.copy(workflow = "trailing_loop", key = ORDER, more = """, "deployment": "loop_off""""),
                ),
                Refused(
                    "a deployment of a recipe, named by the recipe",
                    404,
                    "workflow_unknown",
                    plain.copy(workflow = "release_payment_block"),
                ),
                Refused(
                    "a deployment of a recipe, named by itself",
                    404,
                    "workflow_unknown",
                    plain.copy(more = """, "deployment": "pick_payment""""),
                ),
                Refused(
                    "on behalf of a user, and none",
                    422,
                    "user_required",
                    plain.copy(workflow = "trailing_names", key = ORDER, more = FOR_USER),
                ),
                Refused(
                    "a named identity that takes no user",
                    422,
                    "user_not_accepted",
                    Ask(chat, user = maya, workflow = "trailing_names", key = ORDER, more = PLAIN_NAMES),
                    "chat",
                ),
                Refused(
                    "a caller without the grant's role",
                    403,
                    "no_grant",
                    plain.copy(token = realm.service("process-engine", listOf("hartland-sales"))),
                ),
                Refused(
                    "a grant for another identity than the deployment's",
                    403,
                    "no_grant",
                    plain.copy(workflow = "trailing_names", key = ORDER, more = PLAIN_NAMES),
                ),
                Refused("a key that does not fit", 422, "key_invalid", plain.copy(key = """{"route": 1}""")),
                Refused(
                    "an address that is not allowed",
                    422,
                    "callback_address_not_allowed",
                    plain.copy(more = callback("https://other.example/engine-rest")),
                ),
                Refused(
                    "a callback to a client that polls",
                    422,
                    "callback_address_not_allowed",
                    Ask(chat, more = callback("https://chat.example/")),
                    "chat",
                ),
            )

        for (it in refusals) {
            "refused ${it.code}: ${it.why}; no run is made, and one record is left" {
                served { r ->
                    val answer = ask(it.ask)
                    answer.status.value to answer.code() shouldBe (it.status to it.code)
                    r.nothingStarted()
                    r.refused() shouldContainExactly listOf(listOf(it.client, "r-1", it.ask.workflow, it.code))
                }
            }
        }

        "a decimal with too many digits is refused by its name; zeros at the end are not digits" {
            dir.declare("quote_parcel", "request.properties.weight", """{"precision": 19, "scale": 2}""")
            dir.world { it.replaceFirst("    def grant {", "$PARCEL\n    def grant {") }
            served { r ->
                val parcel = plain.copy(workflow = "quote_parcel")
                val refused = ask(parcel.copy(key = """{"weight": 1.005}"""))
                refused.status.value to refused.code() shouldBe (422 to "key_invalid")
                "${refused.detail()}" shouldBe """{"problems":["weight must have at most 2 digits after the point"]}"""
                r.nothingStarted()
                ask(parcel.copy(key = """{"weight": 1.500}""")).status.value shouldBe 202
            }
        }

        val blocked = plain.copy(workflow = "release_blocked_order", key = """{"order": 1, "block": 2}""")
        for (piece in listOf(
            "workflow release_blocked_order",
            "values release_blocked_order",
            "recipe release_payment_block",
            "values release_payment_block",
            "rule_set who_may_release",
            "context payment_history",
            "workflow format_release",
            "values format_release",
            "deployment release_blocked_order",
        )) {
            "refused not_approved: the $piece has no approval, and is named" {
                served { r ->
                    val (kind, name) = piece.split(' ')

                    fun set(status: String) =
                        r.rig.execute(
                            "UPDATE automation.approvals SET status = ? WHERE kind = ? AND object = ?",
                            status,
                            kind,
                            name,
                        )
                    set("superseded") shouldBe 1
                    val answer = ask(blocked)
                    answer.status.value to answer.code() shouldBe (409 to "not_approved")
                    answer.detail().let { "${it.text("kind")} ${it.text("name")}" } shouldBe piece
                    r.nothingStarted()
                    r.refused() shouldBe listOf(listOf("process-engine", "r-1", blocked.workflow, "not_approved"))
                    set("approved")
                    ask(blocked).status.value shouldBe 202
                }
            }
        }

        "refused not_approved: the deployment, when a rate of its review has changed under the same name" {
            // Not the parameter of the sample, which a recipe uses too.
            fun rate(value: String) =
                dir.resolve("automation/share.ttrm").writeText(
                    "package hartland.automation\nmodel automation\n\n" +
                        "def parameter share { type: decimal, value: $value }\n",
                )
            rate("0.05")
            dir.world { it.replace("released: released_sample", "released: share") }
            served { r ->
                ask(blocked).status.value shouldBe 202
                rate("0.5")
                r.commit = "f".repeat(40)
                r.refresh()
                val next = blocked.copy(id = "r-2")
                val answer = ask(next)
                answer.status.value to answer.code() shouldBe (409 to "not_approved")
                answer.detail().let { "${it.text("kind")} ${it.text("name")}" } shouldBe
                    "deployment release_blocked_order"
                r.approveAll()
                ask(next).status.value shouldBe 202
                r.rig.rows("SELECT review::text FROM automation.runs ORDER BY started_at") {
                    it.getString(1)
                } shouldBe listOf("""{"released": "0.05"}""", """{"released": "0.5"}""")
            }
        }

        "a used piece of another build, and one of a kind that cannot be approved or is not known, are not approved" {
            for ((change, piece) in listOf<Pair<(String) -> String, String>>(
                { it: String -> it.replace(Regex("(\"text\": \"sha256:)."), "$1x") } to
                    "recipe release_comment_block",
                { it: String -> it.replace("\"kind\": \"context\"", "\"kind\": \"llm_call\"") } to
                    "llm_call payment_history",
                { it: String -> it.replace("\"kind\": \"rule_set\"", "\"kind\": \"decision_table\"") } to
                    "decision_table who_may_release",
            )) {
                dir.recipes(change)
                served(compared = false) {
                    val answer = ask(blocked)
                    answer.status.value to answer.code() shouldBe (409 to "not_approved")
                    answer.detail().let { "${it.text("kind")} ${it.text("name")}" } shouldBe piece
                }
                WorkflowRig.reset()
            }
        }

        "a token that does not verify is answered 401, the caller's or the user's, and nothing is recorded" {
            served { r ->
                for (user in listOf(
                    unknownToRealm,
                    realm.person("maya", desk, expiresAt = Instant.now().minusSeconds(600)),
                    "",
                    "no token",
                    "$maya,$maya",
                )) {
                    withClue("the user's token, as ${user.take(8)}") {
                        val answer = ask(Ask(chat, user = user))
                        answer.status.value to answer.code() shouldBe (401 to "unauthenticated")
                    }
                }
                ask(plain.copy(token = unknownToRealm)).status.value shouldBe 401
                r.nothingStarted()
                r.refused() shouldBe emptyList()
            }
        }

        val noRole = realm.service("process-engine", listOf("hartland-sales"))
        val badKey = """{"route": 1}"""
        val elsewhere = callback("https://other.example/engine-rest")
        for ((codes, asked) in listOf(
            "client_unknown before bad-request" to
                plain.copy(token = realm.service("stranger", desk), more = """, "origin": 7"""),
            "bad-request before impersonation_not_allowed" to plain.copy(user = maya, more = """, "origin": 7"""),
            "impersonation_not_allowed before unauthenticated" to plain.copy(user = unknownToRealm),
            "unauthenticated before a known id" to Ask(chat, user = unknownToRealm, id = "used"),
            "user_not_allowed before a known id" to
                Ask(chat, user = realm.person("eve", listOf("hartland-sales")), id = "used"),
            "user_not_allowed before a known id, for a service's token" to Ask(chat, user = chat, id = "used"),
            "request_id_conflict before workflow_unknown" to Ask(chat, id = "used", workflow = "nothing"),
            "workflow_unknown before no_grant" to plain.copy(token = noRole, workflow = "nothing", key = badKey),
            "workflow_not_supported before user_not_accepted" to
                Ask(chat, user = maya, workflow = "release_order", key = badKey),
            "user_not_accepted before no_grant" to
                Ask(
                    realm.service("chat", listOf("hartland-sales")),
                    user = maya,
                    workflow = "trailing_names",
                    more = PLAIN_NAMES,
                ),
            "user_required before no_grant" to
                plain.copy(token = noRole, workflow = "trailing_names", more = FOR_USER),
            "no_grant before not_approved" to plain.copy(token = noRole, workflow = "answer_only", key = badKey),
            "not_approved before key_invalid" to plain.copy(workflow = "answer_only", key = badKey),
            "key_invalid before callback_address_not_allowed" to plain.copy(key = badKey, more = elsewhere),
            "callback_address_not_allowed before bundle_not_loaded" to plain.copy(more = elsewhere),
            "bundle_not_loaded last" to plain,
        )) {
            "of two reasons the earlier one is the answer: $codes" {
                // Of the workflows that are asked for, `release_order` alone has a loop.
                served(lacking { it.kind == "for_each" }) { r ->
                    ask(Ask(chat, id = "used")).status.value shouldBe 202
                    r.rig.execute("UPDATE automation.approvals SET status = 'superseded' WHERE object = 'answer_only'")
                    r.rig.execute("DELETE FROM automation.bundle_files")
                    val answer = ask(asked)
                    answer.code() shouldBe codes.substringBefore(' ')
                    if (answer.status.value == 503) answer.headers[HttpHeaders.RetryAfter] shouldBe "1"
                    r.rig.rows("SELECT request_id FROM automation.runs") { it.getString(1) } shouldBe listOf("used")
                    r.refused().map { it.last() } shouldBe listOf(answer.code()).filter { it != "unauthenticated" }
                }
            }
        }

        "the record of a refusal keeps the key where the piece asked for declares it, and else none" {
            val stranger = realm.service("process-engine", listOf("hartland-sales"))
            val nul = """{"order": "a\u0000b", "block": 2}"""
            val asked =
                listOf(
                    blocked.copy(token = stranger) to """{"block": 2, "order": 1}""",
                    blocked.copy(key = """{"order": 1}""") to null,
                    blocked.copy(workflow = "nothing") to null,
                    blocked.copy(key = nul) to null,
                    blocked.copy(raw = """{"workflow": "release_blocked_order", "key": {"order": """) to null,
                )
            served { r ->
                for ((request, kept) in asked) {
                    withClue(request.body()) {
                        val before = r.refusedKeys().size
                        ask(request).status.value shouldBeGreaterThanOrEqual 400
                        // Always recorded, also when its key cannot be.
                        r.refusedKeys().drop(before) shouldBe listOf(kept)
                    }
                }
                r.nothingStarted()
            }
        }

        "a request with a callback, from a client that polls, is told why it is refused" {
            served {
                val answer = ask(Ask(chat, more = callback("https://chat.example/")))
                answer.code() shouldBe "callback_address_not_allowed"
                answer.error()["detail"] shouldBe JsonObject(mapOf("delivery" to JsonPrimitive("poll")))
            }
        }

        "a callback's address with a query is refused, and the answer says that it is the query" {
            served {
                val answer = ask(plain.copy(more = callback("https://process-engine.hartland.example/engine-rest?a=b")))
                answer.status.value to answer.code() shouldBe (422 to "callback_address_not_allowed")
                answer.error()["detail"] shouldBe JsonObject(mapOf("reason" to JsonPrimitive("query")))
            }
        }

        "a message to a process needs the correlation that names it" {
            served { r ->
                for (without in listOf("", """, "correlation": null""", """, "correlation": " """")) {
                    val more = callback("https://process-engine.hartland.example/engine-rest", without)
                    val answer = ask(plain.copy(more = more))
                    withClue(without) { answer.status.value to answer.code() shouldBe (400 to "bad-request") }
                }
                r.nothingStarted()
            }
        }

        "a grant opens the deployments that run as its `as` says, and no others" {
            val deployments =
                mapOf(
                    "caller" to Ask(chat, workflow = "trailing_names", key = ORDER, more = AS_CALLER),
                    "on_behalf_of" to
                        Ask(chat, user = maya, workflow = "trailing_names", key = ORDER, more = FOR_USER),
                    "identity.automation_decider" to
                        Ask(chat, workflow = "trailing_names", key = ORDER, more = PLAIN_NAMES),
                    "author" to Ask(chat, workflow = "trailing_names", key = ORDER, more = AS_AUTHOR),
                    "identity.owner" to Ask(chat, workflow = "trailing_names", key = ORDER, more = AS_OWNER),
                )
            val written = "def grant { who: role.order_desk, workflow: trailing_names, as: author }"
            for (granted in deployments.keys + "nothing") {
                WorkflowRig.reset()
                val before = dir.resolve(WORLD).readText()
                val grant = if (granted == "nothing") "" else written.replace("author", granted)
                dir.world { it.replace(written, grant).also { new -> check(granted == "author" || new != it) } }
                served { r ->
                    for ((mode, asked) in deployments) {
                        withClue("the grant is as $granted, the deployment runs as $mode") {
                            val answer = ask(asked.copy(id = mode))
                            if (mode == granted) {
                                answer.code() shouldBe "no refusal, 202"
                            } else {
                                answer.status.value to answer.code() shouldBe (403 to "no_grant")
                                answer.error().text("message") shouldBe
                                    "no grant lets chat run the workflow trailing_names as $mode"
                            }
                        }
                    }
                    r.rig.rows("SELECT request_id FROM automation.runs") { it.getString(1) } shouldBe
                        listOf(granted).filter { it != "nothing" }
                }
                dir.resolve(WORLD).writeText(before)
            }
        }

        "a run as its caller or for a user has no identity, and keeps the user only where one takes part" {
            dir.world { it.replaceFirst("    def grant {", "$PERSONAL\n    def grant {") }
            served { r ->
                r.rig.engine.start()

                suspend fun kept(asked: Ask): List<String?> {
                    val answer = ask(asked)
                    answer.code() shouldBe "no refusal, 202"
                    val run = answer.json().text("runId")
                    r.sealed(run).text("status") shouldBe "done"
                    return r.rig
                        .rows(
                            "SELECT mode, identity, caller_principal, user_principal, user_roles " +
                                "FROM automation.runs WHERE id = ?::uuid",
                            run,
                        ) { rs -> (1..5).map { rs.getString(it) } }
                        .single()
                }
                val names = Ask(chat, workflow = "trailing_names", key = ORDER)
                kept(names.copy(id = "a", more = AS_CALLER)) shouldBe
                    listOf("caller", null, "chat", null, null)
                // The user belongs to the request and has no part in the run.
                kept(names.copy(id = "b", more = AS_CALLER, user = maya)) shouldBe
                    listOf("caller", null, "chat", null, null)
                kept(names.copy(id = "c", more = FOR_USER, user = maya)) shouldBe
                    listOf("on_behalf_of", null, "chat", "maya", """["hartland-order-desk"]""")
                ask(names.copy(id = "d", more = FOR_USER)).code() shouldBe "user_required"
            }
        }

        "the protocol of a run says who was admitted, by which grant and under which settings, in every mode" {
            dir.world { it.replaceFirst("    def grant {", "$PERSONAL\n    def grant {") }
            served { r ->
                val order = Ask(chat, workflow = "trailing_names", key = ORDER)
                val roles = """["hartland-order-desk"]"""
                val chats = """"caller": {"principal": "chat", "roles": $roles}"""
                val mayas = """"user": {"principal": "maya", "roles": $roles}"""

                fun expected(
                    who: String,
                    mode: String,
                    identity: String?,
                    workflow: String,
                    runAs: String,
                    deployment: String,
                    dry: Boolean = false,
                ) = Json.parseToJsonElement(
                    """{$who, "mode": "$mode", ${identity?.let { """"identity": "$it", """ }.orEmpty()}
                        "grant": {"who": "role.order_desk", "workflow": "$workflow", "as": "$runAs"},
                        "deployment": {"name": "$deployment", "runAs": "$runAs", "userGatesWrites": false,
                                       "dryRun": $dry},
                        "deadline": "PT2M", "dryRun": $dry}""",
                )
                val decider = "identity.automation_decider"
                for ((asked, section) in listOf(
                    plain to
                        expected(
                            """"caller": {"principal": "process-engine", "roles": $roles}""",
                            "identity",
                            "automation_decider",
                            "format_release",
                            decider,
                            "format_plain",
                            dry = true,
                        ),
                    order.copy(id = "a", more = AS_CALLER, user = maya) to
                        expected(chats, "caller", null, "trailing_names", "caller", "names_as_caller"),
                    order.copy(id = "b", more = FOR_USER, user = maya) to
                        expected(
                            "$chats, $mayas",
                            "on_behalf_of",
                            null,
                            "trailing_names",
                            "on_behalf_of",
                            "names_for_user",
                        ),
                    order.copy(id = "c", more = AS_AUTHOR) to
                        expected(chats, "author", "owner", "trailing_names", "author", "names_as_author"),
                )) {
                    val run = ask(asked).json().text("runId")
                    withClue(asked.more) {
                        r.rig.protocol(UUID.fromString(run), "admission") shouldBe listOf(section)
                    }
                }
                val gated = Ask(chat, maya, "release_blocked_order", """{"order": 1, "block": 2}""", "d")
                val settings =
                    r.rig
                        .protocol(UUID.fromString(ask(gated).json().text("runId")), "admission")
                        .single()
                        .getValue("deployment")
                        .jsonObject
                settings["userGatesWrites"] shouldBe JsonPrimitive(true)
                settings["deadline"] shouldBe JsonPrimitive("PT10M")
                settings["review"] shouldBe Json.parseToJsonElement("""{"released": "released_sample"}""")
            }
        }

        "the protocol has the first grant in the model's order that matches, and the deployment's target" {
            val narrow = """{"who": "role.order_desk", "workflow": "trailing_names", "as": "caller"}"""
            val wide = """{"who": "*", "workflow": "*", "as": "caller"}"""
            val anybody = "\n    def grant { who: *, workflow: *, as: caller }"
            val executor = "    def executor native { extends: native }"
            val before = dir.resolve(WORLD).readText()
            for ((grants, first) in listOf(PERSONAL + anybody to narrow, anybody + PERSONAL to wide)) {
                WorkflowRig.reset()
                dir.resolve(WORLD).writeText(
                    before
                        .replaceFirst("    def grant {", "$grants\n$executor\n    def grant {")
                        .replace("run_as: caller }", "run_as: caller, target: native }"),
                )
                served { r ->
                    val answer = ask(Ask(chat, workflow = "trailing_names", key = ORDER, more = AS_CALLER))
                    answer.code() shouldBe "no refusal, 202"
                    val section = r.rig.protocol(UUID.fromString(answer.json().text("runId")), "admission").single()
                    section["grant"] shouldBe Json.parseToJsonElement(first)
                    section.getValue("deployment").jsonObject["target"] shouldBe JsonPrimitive("native")
                }
            }
        }

        "a user has no part in a run as the author: the request is taken, and nothing of the user is kept" {
            served { r ->
                r.rig.engine.start()
                val asked = Ask(chat, user = maya, workflow = "answer_only", key = TEXTS)
                val answer = ask(asked)
                answer.code() shouldBe "no refusal, 202"
                val run = answer.json().text("runId")
                r.sealed(run).text("status") shouldBe "done"
                r.rig.rows("SELECT user_principal, user_roles FROM automation.runs") { rs ->
                    (1..2).map { rs.getString(it) }
                } shouldBe listOf(listOf(null, null))
                for (table in listOf("runs", "run_protocol", "effects")) {
                    val kept = r.rig.rows("SELECT row_to_json(t)::text FROM automation.$table t") { it.getString(1) }
                    kept.joinToString() shouldNotContain "maya"
                }

                // The request is still the user's: another user's is another one.
                ask(asked).status.value shouldBe 200
                ask(asked.copy(user = realm.person("nina", desk))).code() shouldBe "request_id_conflict"
                ask(asked.copy(user = null)).code() shouldBe "request_id_conflict"
            }
        }

        "a user on a deployment that runs as its caller does not stand in for the grant" {
            served {
                val asked = Ask(chat, user = maya, workflow = "trailing_names", key = ORDER, more = AS_CALLER)
                ask(asked).code() shouldBe "no_grant"
            }
        }

        "the user's token is checked also where the user has no part in the run" {
            served { r ->
                val asked = Ask(chat, workflow = "answer_only", key = TEXTS)
                ask(asked.copy(user = unknownToRealm)).code() shouldBe "unauthenticated"
                ask(asked.copy(user = realm.person("eve", listOf("hartland-sales")))).code() shouldBe "user_not_allowed"
                ask(asked.copy(token = engine, user = maya)).code() shouldBe "impersonation_not_allowed"
                r.nothingStarted()
            }
        }

        "a user is a person: a service's token, the client's own included, is no user's, in every mode" {
            served { r ->
                val tokens = mapOf("another service's" to realm.service("reporting", desk), "the client's own" to chat)
                for ((whose, token) in tokens) {
                    for (asked in listOf(
                        Ask(chat),
                        Ask(chat, workflow = "answer_only", key = TEXTS),
                        Ask(chat, workflow = "trailing_names", key = ORDER, more = FOR_USER),
                        Ask(chat, workflow = "trailing_names", key = ORDER, more = AS_CALLER),
                    )) {
                        withClue("$whose token, for ${asked.workflow}${asked.more}") {
                            val answer = ask(asked.copy(user = token))
                            answer.status.value to answer.code() shouldBe (403 to "user_not_allowed")
                            answer.error()["detail"] shouldBe NOT_A_PERSON
                        }
                    }
                }
                r.nothingStarted()
                r.refused().map { it.last() } shouldBe List(8) { "user_not_allowed" }
                ask(Ask(chat, user = maya, workflow = "answer_only", key = TEXTS)).status.value shouldBe 202
            }
        }

        "whether the user is a person is asked after the token verified, and before the user's roles" {
            served {
                val expired = realm.service("reporting", desk, expiresAt = Instant.now().minusSeconds(600))
                ask(Ask(chat, user = expired)).code() shouldBe "unauthenticated"
                val withoutRole = ask(Ask(chat, user = realm.service("reporting", listOf("hartland-sales"))))
                withoutRole.code() shouldBe "user_not_allowed"
                withoutRole.error()["detail"] shouldBe NOT_A_PERSON
                val person = ask(Ask(chat, user = realm.person("eve", listOf("hartland-sales"))))
                person.code() shouldBe "user_not_allowed"
                person.error()["detail"].let { it == null || it == JsonNull } shouldBe true
            }
        }

        "a run's row holds what it was admitted with, and no token is stored anywhere" {
            served { r ->
                r.rig.engine.start()
                val fields =
                    "workflow_fp, bundle_id, deployment, mode, identity, dry_run, client, caller_principal, " +
                        "caller_roles, user_principal, user_roles, round(extract(epoch FROM deadline - started_at))"

                fun row(run: String) =
                    r.rig
                        .rows("SELECT $fields FROM automation.runs WHERE id = ?::uuid", run) { rs ->
                            (1..12).map { rs.getString(it) }
                        }.single()

                fun fingerprint(name: String) =
                    r.bundles.served!!
                        .pieces
                        .getValue(name)
                        .manifest.fingerprints.text
                val bundle = r.bundles.served!!.id
                val roles = """["hartland-order-desk"]"""

                val first =
                    ask(plain.copy(more = callback("https://process-engine.hartland.example/engine-rest/message")))
                first.status.value shouldBe 202
                val run = first.json().text("runId")
                row(run) shouldBe
                    listOf(
                        fingerprint("format_release"),
                        bundle,
                        "format_plain",
                        "identity",
                        "automation_decider",
                        "t",
                        "process-engine",
                        "process-engine",
                        roles,
                        null,
                        null,
                        "120",
                    )
                r.sealed(run).text("status") shouldBe "done"

                val gated =
                    ask(
                        Ask(
                            chat,
                            user = maya,
                            workflow = "release_blocked_order",
                            key = """{"order": 1, "block": 2}""",
                        ),
                    ).json()
                        .text("runId")
                row(gated) shouldBe
                    listOf(
                        fingerprint("release_blocked_order"),
                        bundle,
                        "release_blocked_order",
                        "identity",
                        "automation_decider",
                        "f",
                        "chat",
                        "chat",
                        roles,
                        "maya",
                        roles,
                        "600",
                    )
                val authored = ask(plain.copy(workflow = "answer_only", key = TEXTS, id = "r-2")).json().text("runId")
                row(authored).slice(2..4) shouldBe listOf("answer_author", "author", "owner")

                val refused =
                    Ask(chat, user = maya, workflow = "trailing_names", key = ORDER, id = "r-3", more = PLAIN_NAMES)
                ask(refused).code() shouldBe "user_not_accepted"
                val stored =
                    listOf("runs", "run_protocol", "admission_refusals", "effects").flatMap { table ->
                        r.rig.rows("SELECT row_to_json(t)::text FROM automation.$table t") { it.getString(1) }
                    }
                stored.size shouldNotBe 0
                for (token in listOf(engine, chat, maya)) {
                    for (part in token.split('.').drop(1)) stored.joinToString() shouldNotContain part
                }
            }
        }

        "a run keeps what it is performed from: the bundle, the release, and every piece with who approved it" {
            served { r ->
                val ask =
                    Ask(chat, user = maya, workflow = "release_blocked_order", key = """{"order": 1, "block": 2}""")
                val run = ask(ask).json().text("runId")
                r.rig.rows("SELECT service_version FROM automation.runs WHERE id = ?::uuid", run) {
                    it.getString(1)
                } shouldBe listOf("dev")
                val pins =
                    r.rig
                        .rows(
                            "SELECT payload::text FROM automation.run_protocol WHERE run = ?::uuid AND section = 'pins'",
                            run,
                        ) { Json.parseToJsonElement(it.getString(1)).jsonObject }
                        .single()
                val bundle = r.bundles.served!!
                pins.text("bundle") shouldBe bundle.id
                pins.text("service") shouldBe "dev"
                val pieces = pins.getValue("pieces").jsonArray.map { it.jsonObject }
                val named = pieces.associateBy { it.text("kind") to it.text("name") }
                // Two pieces of the fixture use one operation, and it is named once.
                pieces.distinctBy { listOf(it.text("kind"), it.text("name"), it.text("fingerprint")) } shouldBe pieces
                for (name in listOf("release_comment_block", "release_payment_block", "release_stock_block")) {
                    val recipe = named.getValue("recipe" to name)
                    recipe.text("fingerprint") shouldBe
                        bundle.pieces
                            .getValue(name)
                            .manifest.fingerprints.text
                    recipe.getValue("approval").jsonObject.text("by") shouldBe "olga"
                    named.getValue("values" to name).containsKey("approval") shouldBe true
                }
                named.getValue("rule_set" to "who_may_release").text("fingerprint") shouldBe "sha256:r1"
                // Nobody is asked about an operation by itself: it is named, and has no approval.
                named.getValue("operation" to "read_order_block").containsKey("approval") shouldBe false
            }
        }

        "a known request id is answered without looking again: the grant is gone, then the workflow" {
            served { r ->
                r.rig.engine.start()
                val run = ask(plain).json().text("runId")
                r.sealed(run)
                dir.world { it.replace("workflow: format_release, as:", "workflow: ask_first, as:") }
                r.commit = "e".repeat(40)
                r.refresh()
                ask(plain.copy(id = "r-2")).code() shouldBe "no_grant"
                val again = ask(plain)
                again.status.value shouldBe 200
                again.json().text("runId") shouldBe run

                for (name in listOf("format_release", "release_blocked_order", "release_order", "trailing_loop")) {
                    dir.resolve("automation/$name").toFile().deleteRecursively()
                }
                r.commit = "f".repeat(40)
                r.refresh()
                ask(plain.copy(id = "r-2")).code() shouldBe "workflow_unknown"
                ask(plain).status.value shouldBe 200
                ask(plain.copy(key = """{"route": "x"}""")).code() shouldBe "request_id_conflict"
                r.refused().map { it.last() } shouldBe listOf("no_grant", "workflow_unknown", "request_id_conflict")
            }
        }

        "the user is a part of the content of a request" {
            served {
                val blocked =
                    Ask(chat, user = maya, workflow = "release_blocked_order", key = """{"order": 1, "block": 2}""")
                ask(blocked).status.value shouldBe 202
                ask(blocked.copy(user = realm.person("maya", desk))).status.value shouldBe 202
                ask(blocked.copy(user = realm.person("nina", desk))).code() shouldBe "request_id_conflict"
                ask(blocked.copy(user = null)).code() shouldBe "request_id_conflict"
            }
        }

        "a step the performers cannot perform refuses by its path, a branch and a called workflow included" {
            val blocked = plain.copy(workflow = "release_blocked_order", key = """{"order": 1, "block": 2}""")
            for ((missing, path) in listOf("if" to "if_1", "decide" to "comment", "let" to "route", "do" to "answer")) {
                served(lacking { it.kind == missing }) { r ->
                    val answer = ask(blocked)
                    answer.status.value to answer.code() shouldBe (501 to "workflow_not_supported")
                    answer.detail().text("step") shouldBe path
                    answer.detail().text("lacks") shouldBe "nothing performs it"
                    r.nothingStarted()
                }
            }
            served(lacking { it.name == "outcome" }) {
                ask(blocked).detail().text("step") shouldBe "answer/outcome"
            }
            served(lacking { it.kind == "return" }) {
                ask(plain).detail().text("step") shouldBe "ttr_return_1"
            }
        }

        "a loop that cannot be carried out refuses by its path, also in a called workflow" {
            dir.manifest("ask_first") {
                it
                    .replace(
                        "\"answer_only\"",
                        "\"release_order\"",
                    ).replace(dir.processKey("answer_only"), dir.processKey("release_order"))
                    .replace(dir.text("answer_only"), dir.text("release_order"))
            }
            served(lacking { it.kind == "for_each" }) { r ->
                val caller = ask(plain.copy(workflow = "ask_first", key = TEXTS, more = """, "deployment": "ask_a""""))
                caller.status.value to caller.code() shouldBe (501 to "workflow_not_supported")
                caller.detail().text("step") shouldBe "answer/per_block"
                r.nothingStarted()
                val own = ask(plain.copy(workflow = "release_order", key = ORDER))
                own.detail().text("step") shouldBe "per_block"
            }
        }

        "the service as it is built admits a workflow all of whose steps it can carry out, and no other" {
            dir.world {
                it.replace(
                    "    def deployment ask_a ",
                    "    def grant { who: role.order_desk, workflow: ask_first, as: identity.automation_decider }\n" +
                        "    def deployment ask_a ",
                )
            }
            served(ValuePerformers) { r ->
                for ((asked, step) in listOf(blocked to "block", plain.copy(workflow = "release_order") to "blocks")) {
                    val answer = ask(asked)
                    answer.status.value to answer.code() shouldBe (501 to "workflow_not_supported")
                    answer.detail().text("step") shouldBe step
                }
                r.nothingStarted()
                ask(plain).status.value shouldBe 202
                ask(plain.copy(id = "r-2", workflow = "answer_only", key = TEXTS)).status.value shouldBe 202
                val runs = plain.copy(workflow = "ask_first", key = TEXTS, more = """, "deployment": "ask_a"""")
                ask(runs.copy(id = "r-3")).status.value shouldBe 202
            }
        }

        "a step that hands on a set as a whole is refused before the run, and one that reads one value of it is not" {
            val reads =
                object : Performers by ValuePerformers {
                    override fun within(bundle: Bundle) = this

                    override fun lacks(
                        piece: LoadedPiece,
                        step: WorkflowStep,
                    ) = if (step.kind in setOf("call", "decide")) null else ValuePerformers.lacks(piece, step)
                }
            served(reads) { ask(blocked).status.value shouldBe 202 }
            WorkflowRig.reset()
            dir.declare("release_blocked_order", "steps.5.in", """{"reason": {"ref": "block", "set": true}}""")
            served(reads) { r ->
                val whole = ask(blocked)
                whole.status.value to whole.code() shouldBe (501 to "workflow_not_supported")
                whole.detail().text("step") shouldBe "answer"
                whole.detail().text("lacks") shouldBe
                    "it hands on the set block as a whole, and none can be yet"
                r.nothingStarted()
            }
        }

        /** The service as it is started, with nothing in the place of anything, on the specs' database. */
        suspend fun started(
            settings: String = "",
            block: suspend ApplicationTestBuilder.() -> Unit,
        ) {
            val own = Files.createTempDirectory("admission-service-")
            val config =
                """
                telemetry.enabled = false
                automation.door.queryUrl = "127.0.0.1:1"
                automation.door.metadataUrl = "127.0.0.1:1"
                automation.auth.jwksUrl = "${realm.jwksUrl}"
                automation.auth.issuer = "${TestRealm.ISSUER}"
                automation.pgSchemas = "hero=admission_hero"
                automation.staging.path = "${own.resolve("staging")}"
                automation.bundle.git.checkoutDir = "${own.resolve("checkout")}"
                automation.db { ${LedgerTestDb.config.root().render().trim().removeSurrounding("{", "}")} }
                """.trimIndent()
            try {
                testApplication {
                    application {
                        module(
                            ConfigFactory
                                .parseString("$config\n$settings")
                                .withFallback(ConfigFactory.parseResources("application.conf"))
                                .resolve(),
                        )
                    }
                    startApplication()
                    block()
                }
            } finally {
                // The service has closed the pool it made; the other specs go on with theirs.
                Database.connect(LedgerTestDb.ready().getDataSource())
                transaction { exec("DROP SCHEMA IF EXISTS admission_hero CASCADE") }
                own.toFile().deleteRecursively()
            }
        }

        fun <T> rows(
            sql: String,
            read: (ResultSet) -> T,
        ): List<T> = LedgerTestDb.ready().getDataSource().readCommitted { it.query(sql, read = read) }

        "the running service carries out a workflow of values, and starts no run of one with another step" {
            val owner = PersonIdent("Process Owner", "owner@example.org")
            Git.init().setDirectory(dir.toFile()).setInitialBranch("master").call().use {
                it.add().addFilepattern(".").call()
                it
                    .commit()
                    .setMessage("all")
                    .setAuthor(owner)
                    .setCommitter(owner)
                    .setSign(false)
                    .call()
            }
            WorkflowBundles.load(dir).approveAll()
            val ops = "automation.ops.roles = [\"$OPS\"]\nautomation.auth.audience = \"${TestRealm.AUDIENCE}\""
            started("automation.bundle.git.url = \"${dir.toUri()}\"\n$ops") {
                withTimeout(30_000) {
                    while (rows("SELECT 1 FROM automation.served_bundles") { it.getInt(1) }.isEmpty()) delay(50)
                }
                val refused = ask(blocked)
                refused.status.value to refused.code() shouldBe (501 to "workflow_not_supported")
                rows("SELECT count(*) FROM automation.runs") { it.getInt(1) } shouldBe listOf(0)

                suspend fun sealed(place: String): JsonObject =
                    // The first expression of a process loads DuckDB's library, which takes long on a busy machine.
                    withTimeout(90_000) {
                        val read = suspend { client.get(place) { bearerAuth(plain.token) }.json() }
                        var now = read()
                        while (now.text("status") == "running") {
                            delay(50)
                            now = read()
                        }
                        now
                    }

                val values = plain.copy(key = """{"route": "keep", "because": "the order is not paid"}""")
                val asked = ask(values)
                withClue(asked.bodyAsText()) { asked.status.value shouldBe 202 }
                val place = asked.headers["Location"]!!
                val result = sealed(place)
                result.text("status") shouldBe "done"
                result.getValue("returned") shouldBe
                    JsonObject(
                        mapOf(
                            "outcome" to JsonPrimitive("not resolved"),
                            "message" to JsonPrimitive("the order is not paid"),
                        ),
                    )

                // Only a dry run is a golden case. This deployment's runs all are dry, and that one's are not.
                val wet = ask(plain.copy(workflow = "answer_only", key = TEXTS, id = "r-wet")).headers["Location"]!!
                sealed(wet)
                val operator = realm.person("olga", listOf(OPS))
                client.get("$wet/case") { bearerAuth(operator) }.code() shouldBe "case_not_available"
                // Who made the request reads its result, and not its case.
                client.get("$place/case") { bearerAuth(plain.token) }.code() shouldBe "identity"
                val dry = ask(values.copy(id = "r-dry", more = """, "dryRun": true""")).headers["Location"]!!
                val end = sealed(dry)
                val case = client.get("$dry/case") { bearerAuth(operator) }
                withClue(case.bodyAsText()) {
                    case.status.value shouldBe 200
                    case
                        .json()
                        .getValue("request")
                        .jsonObject
                        .text("requestId") shouldBe "r-dry"
                    case.json().getValue("responses") shouldBe JsonObject(emptyMap())
                    case
                        .json()
                        .getValue("result")
                        .jsonObject
                        .getValue("returned") shouldBe end.getValue("returned")
                }
            }
        }

        "the running service deletes a refusal when the protocols of its time are over, and by no new number" {
            fun execute(
                sql: String,
                vararg args: Any?,
            ) = LedgerTestDb.ready().getDataSource().readCommitted { it.exec(sql, *args) }
            for ((client, days) in listOf("old" to 3, "young" to 1)) {
                execute(
                    "INSERT INTO automation.admission_refusals (at, client, principal, code) " +
                        "VALUES (now() - ? * interval '1 day', ?, 'p', 'no_grant')",
                    days,
                    client,
                )
            }

            fun kept() = rows("SELECT client FROM automation.admission_refusals ORDER BY client") { it.getString(1) }
            // The files of a bundle that nobody uses: a pass deletes them after the refusals.
            execute(
                "INSERT INTO automation.bundles (id, kind, commit, loaded_at) " +
                    "VALUES ('unused', 'preview', 'c', now() - interval '3 days')",
            )
            execute(
                "INSERT INTO automation.bundle_files (bundle_id, path, sha256, content) VALUES ('unused', 'f', 's', '')",
            )

            fun files() = rows("SELECT count(*) FROM automation.bundle_files") { it.getInt(1) }.single()
            started("automation.retention.protocolDays = 2") {
                withTimeoutOrNull(10_000) { while (files() > 0) delay(50) }
                withClue("a pass is over") { files() shouldBe 0 }
                kept() shouldBe listOf("old", "young")
            }
            execute("UPDATE automation.protocol_retention SET since = now() - interval '8 days'") shouldBe 1
            started("automation.retention.protocolDays = 2") {
                withTimeoutOrNull(10_000) { while ("old" in kept()) delay(50) }
                kept() shouldBe listOf("young")
            }
        }

        "a grant on every recipe opens no workflow" {
            val onRecipes = "    def grant { who: role.order_desk, recipe: *, as: identity.automation_decider }"
            dir.world { it.replaceFirst("    def grant {", "$onRecipes\n    def grant {") }
            served {
                ask(plain.copy(workflow = "trailing_names", key = ORDER, more = PLAIN_NAMES)).code() shouldBe "no_grant"
            }
        }

        "a client is served the deployments of its own world only" {
            dir.resolve("model/worlds/other.ttrm").writeText(OTHER_WORLD)
            val there = """, "deployment": "format_elsewhere""""
            served {
                ask(plain.copy(more = there)).code() shouldBe "workflow_unknown"
                ask(Ask(realm.service("elsewhere", desk), more = there)).code() shouldBe "no refusal, 202"
            }
        }

        "a replica that serves nothing yet says so" {
            replica().use { r ->
                r.api {
                    val answer = ask(plain)
                    answer.status.value to answer.code() shouldBe (503 to "bundle_not_loaded")
                    ask(plain.copy(token = maya)).code() shouldBe "client_unknown"
                }
            }
        }

        "the files of a bundle are not deleted while a run is being admitted to it, on two replicas" {
            val book = LedgerBundles()
            val later = Instant.now().plusSeconds(3600)
            replica("r0").use { a ->
                a.refresh()
                a.approveAll()
                val old = a.bundles.served!!.id
                replica("r1").use { b ->
                    b.bundles.follow()
                    // The other replica goes on to a new commit; this one still serves the old.
                    b.commit = "f".repeat(40)
                    b.refresh()
                    a.api {
                        coroutineScope {
                            val answer =
                                b.rig.db.connection.use { c ->
                                    // The request stops at its row, behind the check of the files.
                                    c.autoCommit = false
                                    c.createStatement().use { it.execute("LOCK TABLE automation.runs IN SHARE MODE") }
                                    val answer = async(Dispatchers.IO) { ask(plain).status.value }
                                    withTimeout(10_000) {
                                        while (b.rig.rows(WAITING) { it.getInt(1) }.single() == 0) delay(20)
                                    }
                                    book.deleteUnusedFiles(later) shouldBe emptyList()
                                    c.rollback()
                                    c.autoCommit = true
                                    answer
                                }
                            answer.await() shouldBe 202
                        }
                        book.deleteUnusedFiles(later) shouldBe emptyList()
                        a.rig.execute("UPDATE automation.runs SET result = '{}', sealed_at = now()")
                        book.deleteUnusedFiles(later) shouldBe listOf(old)
                        ask(plain.copy(id = "r-2")).code() shouldBe "bundle_not_loaded"
                    }
                    b.rig.rows("SELECT count(*) FROM automation.runs") { it.getInt(1) } shouldBe listOf(1)
                }
            }
        }

        "a refusal is kept as long as the protocols are, and what was sent is cut to a size" {
            served { r ->
                ask(plain.copy(workflow = "w".repeat(5000), id = "i".repeat(5000)))
                ask(plain.copy(raw = "[1"))
                ask(plain.copy(raw = """{"workflow": 1, "requestId": {}}"""))
                r.refused() shouldBe
                    listOf(
                        listOf("process-engine", "i".repeat(200), "w".repeat(200), "bad-request"),
                        listOf("process-engine", null, null, "bad-request"),
                        listOf("process-engine", null, null, "bad-request"),
                    )
                r.rig.execute(
                    "UPDATE automation.admission_refusals SET at = now() - interval '2 days' WHERE request_id IS NULL",
                )
                val refusals = AdmissionRefusals(r.rig.db)
                r.rig.db.readCommitted { refusals.purge(it, Instant.now().minusSeconds(86_400)) } shouldBe 2
                r.refused().size shouldBe 1
            }
        }

        "a request on main is the same with its slot and without it, and names no bundle" {
            served { r ->
                val run = ask(plain).json().text("runId")
                ask(plain.copy(more = """, "slot": "main"""")).json().text("runId") shouldBe run
                val answer = ask(plain.copy(id = "r-2", more = """, "slot": "main", "bundleId": "b""""))
                answer.status.value to answer.code() shouldBe (400 to "bad-request")
                r.rig.rows("SELECT slot FROM automation.runs") { it.getString(1) } shouldBe listOf(null)
            }
        }

        "a dry run on main ignores a user its named identity does not take, and has its callback" {
            served { r ->
                val names = Ask(chat, user = maya, workflow = "format_release")
                val run = ask(names).json().text("runId")
                r.rig.rows("SELECT dry_run::text, user_principal FROM automation.runs WHERE id = ?::uuid", run) {
                    it.getString(1) to it.getString(2)
                } shouldBe listOf("true" to null)

                val address = "https://process-engine.hartland.example/engine-rest"
                val called = plain.copy(id = "r-2", more = callback(address) + """, "dryRun": true""")
                val other = ask(called).json().text("runId")
                r.rig.rows("SELECT dry_run::text, callback_address FROM automation.runs WHERE id = ?::uuid", other) {
                    it.getString(1) to it.getString(2)
                } shouldBe listOf("true" to address)
            }
        }

        "a recipe without a deployment is not served" {
            served { r ->
                val body = """{"recipe": "release_comment_block", "key": {"block_id": 1}, "requestId": "r"}"""
                val answer = ask(plain.copy(raw = body))
                answer.status.value to answer.code() shouldBe (404 to "workflow_unknown")
                r.nothingStarted()
            }
        }

        "a request can make its run dry, never the other way, and it is another content" {
            served { r ->
                suspend fun dry(ask: Ask) =
                    ask(ask).json().text("runId").let { run ->
                        r.rig.rows("SELECT dry_run FROM automation.runs WHERE id = ?::uuid", run) { it.getBoolean(1) }
                    }

                val wet = plain.copy(workflow = "answer_only", key = TEXTS)
                dry(wet.copy(id = "a")) shouldBe listOf(false)
                dry(wet.copy(id = "b", more = """, "dryRun": true""")) shouldBe listOf(true)
                dry(plain.copy(id = "c", more = """, "dryRun": false""")) shouldBe listOf(true)
                ask(wet.copy(id = "a", more = """, "dryRun": true""")).code() shouldBe "request_id_conflict"
                dry(wet.copy(id = "a", more = """, "dryRun": false""")) shouldBe listOf(false)
            }
        }
    })

/** How many statements wait for the table of the runs. */
private const val WAITING =
    "SELECT count(*) FROM pg_locks WHERE NOT granted AND relation = 'automation.runs'::regclass"
private const val OPS = "hartland-ops"
private const val TEXTS = """{"outcome": "a", "message": "b"}"""
private const val ORDER = """{"order": 1}"""
private val NOT_A_PERSON = JsonObject(mapOf("reason" to JsonPrimitive("not_a_person")))
private const val FOR_USER = """, "deployment": "names_for_user""""

private const val PLAIN_NAMES = """, "deployment": "names_plain""""
private const val AS_CALLER = """, "deployment": "names_as_caller""""
private const val AS_AUTHOR = """, "deployment": "names_as_author""""
private const val AS_OWNER = """, "deployment": "names_as_owner""""
private const val WORLD = "model/worlds/hero.ttrm"

private val PERSONAL =
    """
    def grant { who: role.order_desk, workflow: trailing_names, as: caller }
    def grant { who: role.order_desk, workflow: trailing_names, as: on_behalf_of }
    """.trimEnd()

private fun callback(
    address: String,
    correlation: String = ", \"correlation\": \"p-1\"",
) = """, "callback": {"address": "$address"$correlation}"""

/** Beside the compiled world's own client, grant and deployment. */
private val MORE =
    """
    def identity owner { principal: "owner@example.org", credential: TTR_CONN_OWNER }

    def client chat {
        keycloak_client: "chat", delivery: poll, may_impersonate: true, user_roles: [role.order_desk]
    }
    def client shy { keycloak_client: "shy", delivery: poll, may_impersonate: true }

    def grant { who: role.order_desk, workflow: format_release, as: identity.automation_decider }
    def grant { who: role.order_desk, workflow: release_order, as: identity.automation_decider }
    def grant { who: role.order_desk, workflow: answer_only, as: author }
    def grant { who: role.order_desk, workflow: trailing_names, as: author }

    def deployment format_plain { workflow: format_release, run_as: identity.automation_decider, dry_run: true }
    def deployment loop_off { workflow: trailing_loop, run_as: identity.automation_decider, enabled: false }
    def deployment answer_author { workflow: answer_only, run_as: author }
    def deployment ask_a { workflow: ask_first, run_as: identity.automation_decider }
    def deployment ask_b { workflow: ask_first, run_as: identity.automation_decider }
    def deployment orders { workflow: release_order, run_as: identity.automation_decider }
    def deployment names_for_user { workflow: trailing_names, run_as: on_behalf_of }
    def deployment names_as_caller { workflow: trailing_names, run_as: caller }
    def deployment names_as_author { workflow: trailing_names, run_as: author }
    def deployment names_as_owner { workflow: trailing_names, run_as: identity.owner }
    def deployment names_plain { workflow: trailing_names, run_as: identity.automation_decider }
    def deployment pick_payment { recipe: release_payment_block, run_as: identity.automation_decider }
    """.trimEnd()

private val PARCEL =
    """
    def grant { who: role.order_desk, workflow: quote_parcel, as: identity.automation_decider }
    def deployment parcels { workflow: quote_parcel, run_as: identity.automation_decider }
    """.trimEnd()

private val OTHER_WORLD =
    """
    package hartland.worlds
    model world

    def world other {
        def identity automation_decider { principal: "svc-other", credential: TTR_CONN_OTHER }
        def client elsewhere { keycloak_client: "elsewhere", delivery: poll }
        def grant { who: role.order_desk, workflow: format_release, as: identity.automation_decider }
        def deployment format_elsewhere { workflow: format_release, run_as: identity.automation_decider }
    }
    """.trimIndent()

private data class Ask(
    val token: String,
    val user: String? = null,
    val workflow: String = "format_release",
    val key: String = "{}",
    val id: String = "r-1",
    /** Further fields of the body, each behind a comma. */
    val more: String = "",
    val raw: String? = null,
) {
    fun body() = raw ?: """{"workflow": "$workflow", "key": $key, "requestId": "$id"$more}"""
}

private class Refused(
    val why: String,
    val status: Int,
    val code: String,
    val ask: Ask,
    val client: String? = "process-engine",
)

private fun lacking(which: (WorkflowStep) -> Boolean): Performers {
    val all = BundleReplica.answering()
    return object : Performers by all {
        override fun within(bundle: Bundle) = this

        override fun lacks(
            piece: LoadedPiece,
            step: WorkflowStep,
        ) = if (which(step)) "nothing performs it" else null
    }
}

private suspend fun HttpResponse.json(): JsonObject = Json.parseToJsonElement(bodyAsText()).jsonObject

private suspend fun HttpResponse.error(): JsonObject = json().getValue("error").jsonObject

/** Of an answer that is no refusal, its status. */
private suspend fun HttpResponse.code(): String =
    json()["error"]?.jsonObject?.text("code") ?: "no refusal, ${status.value}"

private suspend fun HttpResponse.detail(): JsonObject = error().getValue("detail").jsonObject

private fun Path.world(change: (String) -> String) = resolve(WORLD).let { it.writeText(change(it.readText())) }

private fun Path.manifest(
    name: String,
    change: (String) -> String,
) = resolve(WorkflowBundles.manifest(name)).let { it.writeText(change(it.readText())) }

private fun Path.text(name: String): String =
    Regex(
        "\"text\": \"(sha256:[0-9a-f]{64})\"",
    ).find(resolve(WorkflowBundles.manifest(name)).readText())!!.groupValues[1]

private fun Path.processKey(name: String): String =
    Regex(
        "\"processKey\": \"(wf_${name}_[0-9a-f]{12})\"",
    ).find(resolve(WorkflowBundles.manifest(name)).readText())!!.groupValues[1]

/** `client request-id workflow code` per recorded refusal. */
private fun BundleReplica.refused(): List<List<String?>> =
    rig.rows("SELECT client, request_id, workflow, code FROM automation.admission_refusals ORDER BY id") { rs ->
        (1..4).map { rs.getString(it) }
    }

private fun BundleReplica.refusedKeys(): List<String?> =
    rig.rows("SELECT key::text FROM automation.admission_refusals ORDER BY id") { it.getString(1) }

/** The result, once there is one, whoever asked for it. */
private suspend fun BundleReplica.sealed(run: String): JsonObject =
    withTimeout(20_000) {
        while (true) {
            rig
                .rows("SELECT result::text FROM automation.runs WHERE id = ?::uuid", run) { it.getString(1) }
                .single()
                ?.let { return@withTimeout Json.parseToJsonElement(it).jsonObject }
            delay(50)
        }
        error("not reached")
    }

private fun BundleReplica.nothingStarted() {
    for (table in listOf(
        "automation.runs",
        "automation.run_protocol",
        "automation.effects",
        "engine.act_ru_execution",
    )) {
        withClue(table) { rig.rows("SELECT count(*) FROM $table") { it.getInt(1) } shouldBe listOf(0) }
    }
}

/** Every piece and every deployment of the served bundle, under what it is now. */
private fun BundleReplica.approveAll() = bundles.served!!.approveAll()

private fun Bundle.approveAll() {
    val bundle = this
    val approver = Approver({ bundle }, LedgerBundles(), Instant::now)
    for (piece in bundle.pieces.values.map { it.manifest }) {
        val fps = ApprovalFps(piece.fingerprints.text, piece.fingerprints.values)
        approver.approve(piece.kind, piece.name, fps, piece.kind, "olga")
        approver.approve(piece.kind, piece.name, fps, "values", "olga")
        for (use in piece.uses.filter { it.kind == "rule_set" || it.kind == "context" }) {
            approver.approve(use.kind, use.name, ApprovalFps(fp = use.fingerprint), use.kind, "olga")
        }
    }
    for ((name, fp) in bundle.deploymentFps) {
        approver.approve("deployment", name, ApprovalFps(fp = fp), "deployment", "olga")
    }
}
