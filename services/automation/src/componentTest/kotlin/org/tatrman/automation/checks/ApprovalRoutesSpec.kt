// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.checks

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldBeIn
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.ktor.client.HttpClient
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.install
import io.ktor.server.auth.Authentication
import io.ktor.server.auth.authenticate
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.tatrman.automation.api.DecisionReaders
import org.tatrman.automation.api.DescriptorSources
import org.tatrman.automation.api.ON_BEHALF_OF
import org.tatrman.automation.api.PieceReaders
import org.tatrman.automation.api.RoleGate
import org.tatrman.automation.api.approvalRoutes
import org.tatrman.automation.api.checkRoutes
import org.tatrman.automation.api.descriptorRoutes
import org.tatrman.automation.api.devRoutes
import org.tatrman.automation.api.graphRoutes
import org.tatrman.automation.api.installAutomationErrors
import org.tatrman.automation.api.installRequestErrors
import org.tatrman.automation.api.instanceRoutes
import org.tatrman.automation.api.requestRoutes
import org.tatrman.automation.api.ruleTableRoutes
import org.tatrman.automation.approvals.ApprovalRows
import org.tatrman.automation.approvals.PieceApprovals
import org.tatrman.automation.bundle.Approver
import org.tatrman.automation.bundle.ExecutorType
import org.tatrman.automation.bundle.Fingerprints
import org.tatrman.automation.bundle.NeededApproval
import org.tatrman.automation.bundle.Registry
import org.tatrman.automation.bundle.WorkflowBundles
import org.tatrman.automation.checks.GoldenCases.HOLD
import org.tatrman.automation.checks.GoldenCases.REMARKS
import org.tatrman.automation.checks.GoldenCases.fits
import org.tatrman.automation.checks.GoldenCases.line
import org.tatrman.automation.checks.GoldenCases.released
import org.tatrman.automation.checks.GoldenCases.thanks
import org.tatrman.automation.checks.GoldenCases.wait
import org.tatrman.automation.identity.AUTOMATION_AUTH
import org.tatrman.automation.identity.AutomationBearerProvider
import org.tatrman.automation.identity.Caller
import org.tatrman.automation.identity.CallerVerifier
import org.tatrman.automation.identity.ServiceTokens
import org.tatrman.automation.identity.TestRealm
import org.tatrman.automation.ledger.LedgerBundles
import org.tatrman.automation.workflow.Changes
import org.tatrman.automation.workflow.Instances
import org.tatrman.automation.workflow.ServedAdmission
import org.tatrman.automation.workflow.WorkflowRig
import org.tatrman.automation.workflow.text
import org.tatrman.mcp.identity.HttpJwksKeySource
import org.tatrman.mcp.identity.JwksBearerVerifier
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.util.UUID
import kotlin.io.path.appendText
import kotlin.io.path.readText
import kotlin.io.path.writeText

/** Approvals by the product's own routes: on a preview, before the merge, and only of what a check has passed. */
class ApprovalRoutesSpec :
    StringSpec({
        val realm = TestRealm()
        afterSpec { realm.close() }
        val verifier =
            CallerVerifier(JwksBearerVerifier(HttpJwksKeySource(realm.jwksUrl), issuer = TestRealm.ISSUER))
        val engine = realm.service("process-engine", listOf(DESK))
        val studio = realm.service("studio", listOf(DESK, APPROVER))
        val petra = realm.person("petra", listOf(APPROVER))
        val olga = realm.person("olga", listOf(OPERATOR))
        val maya = realm.person("maya", listOf(DESK, Changes.REFRESHER))
        val karel = realm.person("karel", listOf(DESK, Changes.REFRESHER))
        val asMaya = checkNotNull(Caller.of(maya))

        lateinit var main: Path
        lateinit var changed: Path
        beforeEach {
            WorkflowRig.reset()
            main = WorkflowBundles.compiledNow()
            changed = WorkflowBundles.compiledNow()
            for (dir in listOf(main, changed)) {
                dir.resolve("model/worlds/hero.ttrm").let {
                    it.writeText(it.readText().trimEnd().removeSuffix("}") + WORLD + "\n}\n")
                }
                // The seeding route asks for this role.
                dir
                    .resolve("automation/operations.ttrm")
                    .appendText("\ndef role ops { resolve: keycloak_group \"$OPERATOR\" }\n")
            }
        }
        afterEach {
            listOf(main, changed).forEach { it.toFile().deleteRecursively() }
            OwnStores.clear()
        }

        class Answer(
            val status: Int,
            val text: String,
        ) {
            val json = json(text)
            private val error = json["error"] as? JsonObject
            val code = error?.text("code")
            val detail = error?.get("detail") as? JsonObject ?: JsonObject(emptyMap())
            val said get() = status to code
        }

        /** What is sent to one replica. */
        class Client(
            private val http: HttpClient,
        ) {
            private suspend fun HttpResponse.answer() = Answer(status.value, bodyAsText())

            suspend fun get(
                path: String,
                token: String = petra,
                user: String? = null,
            ) = http
                .get(path) {
                    bearerAuth(token)
                    user?.let { header(ON_BEHALF_OF, it) }
                }.answer()

            suspend fun post(
                path: String,
                body: String,
                token: String = petra,
                user: String? = null,
            ) = http
                .post(path) {
                    bearerAuth(token)
                    user?.let { header(ON_BEHALF_OF, it) }
                    header("Content-Type", "application/json")
                    setBody(body)
                }.answer()

            suspend fun approve(
                asked: NeededApproval,
                slot: String = CheckRig.SLOT,
                /** Of `values` whose they are. */
                of: String = asked.kind,
                token: String = petra,
                user: String? = null,
                note: String = "seen",
            ) = post(
                APPROVALS,
                """{"slot": "$slot", "objectKind": "$of", "object": "${asked.name}", "kind": "${asked.kind}",
                    "fingerprint": "${asked.fingerprint}", "note": "$note"}""",
                token,
                user,
            )

            /** What [slot] has without an approval. */
            suspend fun needed(slot: String = CheckRig.SLOT): List<JsonObject> =
                get("$APPROVALS/needed?slot=$slot")
                    .json
                    .getValue("needed")
                    .jsonArray
                    .map { it.jsonObject }

            suspend fun withdraw(
                id: String,
                token: String = petra,
                note: String = "it paid twice",
            ) = post("$APPROVALS/$id/withdraw", """{"note": "$note"}""", token)

            /** The first refusal of a request for `release_once`, or its status. */
            suspend fun request(id: String): Answer =
                post(
                    "/automation/requests",
                    """{"workflow": "$ONCE", "deployment": "release_once", "key": {"block": 7}, "requestId": "$id"}""",
                    engine,
                )
        }

        fun rig(
            name: String = "r0",
            served: Boolean = true,
            compared: Boolean = true,
        ) = CheckRig(
            main,
            changed,
            callers = verifier,
            name = name,
            served = served,
            compared = compared,
            admissionOf = { performers ->
                { bundles ->
                    ServedAdmission({ bundles.served }, performers, LedgerBundles(), verifier, bundles::previewAt)
                }
            },
        )

        /** The routes of this replica as the service mounts them, the descriptor and the seed among them. */
        fun CheckRig.over(
            approvers: Set<String> = setOf(APPROVER),
            ask: suspend Client.() -> Unit,
        ) = testApplication {
            application { mounted(this@over, verifier, approvers, setOf(OPERATOR)) }
            Client(client).ask()
        }

        /** One replica with maya's Change. */
        fun one(
            compared: Boolean = true,
            ask: suspend Client.(CheckRig) -> Unit,
        ) = rig(compared = compared).use {
            it.preview(asMaya)
            it.over { ask(it) }
        }

        /** Two replicas on one ledger. The second has loaded nothing itself. */
        fun two(ask: suspend (Client, Client, CheckRig, CheckRig) -> Unit) =
            rig().use { a ->
                rig("r1", served = false).use { b ->
                    a.preview(asMaya)
                    b.replica.bundles.follow()
                    a.over { b.over { ask(this@over, this, a, b) } }
                }
            }

        /** The change is merged: `main` gets what the Change has. */
        fun merge(rig: CheckRig) {
            main.toFile().deleteRecursively()
            changed.toFile().copyRecursively(main.toFile())
            rig.next()
        }

        fun CheckRig.text(
            name: String,
            slot: String = CheckRig.SLOT,
        ) = bundleAt(slot).pieces.getValue(name).manifest.let {
            NeededApproval(it.kind, name, it.fingerprints.text)
        }

        fun CheckRig.values(
            name: String,
            slot: String = CheckRig.SLOT,
        ) = NeededApproval(
            "values",
            name,
            bundleAt(slot)
                .pieces
                .getValue(name)
                .manifest.fingerprints.values,
        )

        /** A rule set, a context or an LLM call as [user] uses it. */
        fun CheckRig.used(
            kind: String,
            name: String,
            user: String,
            slot: String = CheckRig.SLOT,
        ) = bundleAt(slot)
            .pieces
            .getValue(user)
            .manifest.uses
            .single { it.kind == kind && it.name == name }
            .let { NeededApproval(kind, name, it.fingerprint) }

        fun CheckRig.deployment(
            name: String = "release_once",
            slot: String = CheckRig.SLOT,
        ) = NeededApproval("deployment", name, bundleAt(slot).deploymentFps.getValue(name))

        fun CheckRig.rows(where: String = "true"): List<String> =
            replica.rig.rows(
                "SELECT kind || ' ' || object || ' ' || status FROM automation.approvals WHERE $where ORDER BY at, id",
            ) { it.getString(1) }

        /** The slots of the checks that a record rests on. */
        fun JsonObject.checks() = getValue("checks").jsonArray.map { it.jsonObject.text("slot") }

        fun JsonObject.pieces(field: String = "pieces") = getValue(field).jsonArray.map { it.jsonPrimitive.content }

        /** Approves all that a request for `release_once` asks for, and answers their ids: the text, the values, the deployment. */
        suspend fun Client.approved(
            rig: CheckRig,
            slot: String = CheckRig.SLOT,
            /** The change has another text only, so the other two are approved already. */
            textAlone: Boolean = false,
        ): List<String> {
            val rest = if (textAlone) 200 else 201
            return listOf(
                201 to approve(rig.text(ONCE, slot), slot),
                rest to approve(rig.values(ONCE, slot), slot, of = "workflow"),
                rest to approve(rig.deployment(slot = slot), slot),
            ).map { (expected, answer) ->
                withClue(answer.text) { answer.status shouldBe expected }
                answer.json.text("id")
            }
        }

        // The way of a change.

        "approved on its preview and merged, it answers the first request on every replica" {
            for (dir in listOf(main, changed)) dir.withCases("workflow", ONCE, released())
            changed.changed("workflow", ONCE)
            two { first, second, a, b ->
                a.checked("workflow:$ONCE", slot = "main")
                first.approved(a, "main")
                first.request("before").status shouldBe 202
                a.checked(slot = CheckRig.SLOT)
                withClue("the change is approved on the replica that did not take it in") {
                    second.approved(b, textAlone = true)
                }
                withClue("main still serves the earlier one") { first.request("meanwhile").status shouldBe 202 }
                merge(a)
                a.text(ONCE, "main") shouldBe a.text(ONCE)
                first.request("after").status shouldBe 202
                b.replica.bundles.follow()
                second.request("after, too").status shouldBe 202
            }
        }

        "a text that is put back runs at once, without a check and without an approval" {
            for (dir in listOf(main, changed)) dir.withCases("workflow", ONCE, released())
            changed.changed("workflow", ONCE)
            val before = Files.createTempDirectory("before").also { main.toFile().copyRecursively(it.toFile()) }
            one { rig ->
                rig.checked("workflow:$ONCE", slot = "main")
                approved(rig, "main")
                rig.checked(slot = CheckRig.SLOT)
                approved(rig, textAlone = true)
                merge(rig)
                main.toFile().deleteRecursively()
                before.toFile().copyRecursively(main.toFile())
                rig.next()
                request("put back").status shouldBe 202
                rig.rows("status <> 'approved'").shouldBeEmpty()
            }
            before.toFile().deleteRecursively()
        }

        "withdrawn it is refused, with who and why kept; and it can be approved again, by a new row" {
            main.withCases("workflow", ONCE, released())
            one { rig ->
                rig.checked("workflow:$ONCE", slot = "main")
                val (text) = approved(rig, "main")
                request("one").status shouldBe 202
                val gone = withdraw(text)
                withClue(gone.text) {
                    gone.status shouldBe 200
                    gone.json.text("status") shouldBe "withdrawn"
                    val by = gone.json.getValue("withdrawn").jsonObject
                    by.text("by") to by.text("note") shouldBe ("petra" to "it paid twice")
                    // Who approved it stays.
                    gone.json.text("approver") shouldBe "petra"
                }
                request("two").let {
                    it.said shouldBe (409 to "not_approved")
                    it.detail.text("name") shouldBe ONCE
                }
                // The same call again changes nothing, neither the time nor the note.
                withdraw(text, note = "another word").json shouldBe gone.json
                val again = approve(rig.text(ONCE, "main"), "main")
                again.status shouldBe 201
                again.json.text("id") shouldNotBe text
                request("three").status shouldBe 202
                rig.rows("kind = 'workflow'") shouldBe listOf("workflow $ONCE withdrawn", "workflow $ONCE approved")
                withdraw("${UUID.randomUUID()}").status shouldBe 404
                withdraw("nothing").said shouldBe (400 to "bad-request")
            }
        }

        "a withdrawal is not undone unnoticed: every slot shows it, and a refusal then names no compiler" {
            main.withCases("workflow", ONCE, released())
            changed.changed("recipe", FITS)
            changed.withCases("workflow", ONCE, released())
            one { rig ->
                rig.checked("workflow:$ONCE", slot = "main")
                approved(rig, "main")
                // Under the older compiler another text is approved, and it stays.
                main.changed("workflow", ONCE)
                main.declares(ONCE, "toolchain", JsonPrimitive("org.tatrman:ttrp:0.24.0"))
                changed.changed("workflow", ONCE)
                rig.next()
                rig.preview(asMaya)
                rig.checked("workflow:$ONCE", slot = "main")
                rig.text(ONCE) shouldBe rig.text(ONCE, "main")
                val text = approve(rig.text(ONCE, "main"), "main")
                withClue(text.text) { text.status shouldBe 201 }

                suspend fun once(slot: String) =
                    needed(slot).singleOrNull { it.text("kind") == "workflow" && it.text("object") == ONCE }
                once(CheckRig.SLOT) shouldBe null
                val gone = withdraw(text.json.text("id")).json.getValue("withdrawn")
                // In the slot of somebody whose change is about something else.
                for (slot in listOf("main", CheckRig.SLOT)) once(slot)?.get("withdrawn") shouldBe gone
                request("one").let {
                    it.said shouldBe (409 to "not_approved")
                    it.detail
                        .getValue("withdrawn")
                        .jsonObject.keys shouldBe setOf("at")
                    it.detail.keys
                        .intersect(setOf("approvedWith", "compiledWith"))
                        .shouldBeEmpty()
                }
                approve(rig.text(ONCE, "main"), "main").status shouldBe 201
                once("main") shouldBe null
                request("two").status shouldBe 202
            }
        }

        "the same fingerprint again is answered with the record that is there" {
            main.withCases("workflow", ONCE, released())
            one { rig ->
                rig.checked("workflow:$ONCE", slot = "main")
                val first = approve(rig.text(ONCE, "main"), "main")
                val second = approve(rig.text(ONCE, "main"), "main", note = "another word")
                first.status to second.status shouldBe (201 to 200)
                second.json shouldBe first.json
            }
        }

        "of two calls at once on two replicas one writes, and an approval and a withdrawal are in an order" {
            main.withCases("workflow", ONCE, released())
            two { first, second, a, b ->
                a.checked("workflow:$ONCE", slot = "main")
                b.replica.bundles.follow()
                repeat(10) {
                    val both =
                        coroutineScope {
                            listOf(first to a, second to b)
                                .map { (at, rig) ->
                                    async(Dispatchers.IO) { at.approve(rig.text(ONCE, "main"), "main") }
                                }.awaitAll()
                        }
                    both.map { it.status }.sorted() shouldBe listOf(200, 201)
                    both.map { it.json.text("id") }.distinct() shouldHaveSize 1
                    val id = both.first().json.text("id")
                    val (gone, again) =
                        coroutineScope {
                            val gone = async(Dispatchers.IO) { first.withdraw(id) }
                            val again = async(Dispatchers.IO) { second.approve(b.text(ONCE, "main"), "main") }
                            gone.await() to again.await()
                        }
                    gone.status shouldBe 200
                    // Either the approval met the old row, which went after it, or it is a new one that stands.
                    val standing = a.rows("kind = 'workflow' AND status = 'approved'").size
                    (again.status to standing) shouldBeIn listOf(200 to 0, 201 to 1)
                    if (standing == 1) first.withdraw(again.json.text("id")).status shouldBe 200
                }
            }
        }

        // No approval without a check.

        "a recipe and a workflow need a case of their own, whoever else has one" {
            changed.changed("workflow", ONCE)
            changed.withCases("workflow", ONCE, released())
            // It travels with the recipe, and is no case of it.
            changed.withFile("release_comment_block", "tests/remarks.yaml", REMARKS)
            one { rig ->
                rig.checked(slot = CheckRig.SLOT)
                approve(rig.text("write_inside")).said shouldBe (409 to "golden_required")
                approve(rig.text("release_comment_block")).said shouldBe (409 to "golden_required")
                approve(rig.text(ONCE)).status shouldBe 201
                rig.rows() shouldBe listOf("workflow $ONCE approved")
            }
        }

        "without a check it says what to check: the piece and all its users with a case, and that is enough" {
            changed.changed("recipe", FITS)
            changed.withCases("recipe", FITS, fits("as it was"))
            changed.withCases("workflow", DECIDES, line("short"))
            one { rig ->
                val users = listOf("recipe:$FITS", "workflow:$DECIDES")
                approve(rig.text(FITS)).let {
                    it.said shouldBe (409 to "check_missing")
                    withClue(it.text) {
                        it.detail.pieces() shouldContainExactlyInAnyOrder users
                        it.detail.pieces("notChecked") shouldContainExactlyInAnyOrder users
                    }
                }
                // Each alone decides nothing of the recipe.
                rig.checked("recipe:$FITS", slot = CheckRig.SLOT)
                val refused = approve(rig.text(FITS))
                refused.said shouldBe (409 to "check_missing")
                refused.detail.pieces() shouldContainExactlyInAnyOrder users
                refused.detail.pieces("notChecked") shouldBe listOf("workflow:$DECIDES")
                rig.checked("workflow:$DECIDES", slot = CheckRig.SLOT)
                approve(rig.text(FITS)).said shouldBe (409 to "check_missing")
                // Exactly what the refusal names.
                rig.checked(*refused.detail.pieces().toTypedArray(), slot = CheckRig.SLOT)
                approve(rig.text(FITS)).status shouldBe 201
            }
        }

        "a failed check is named with its slot, also when a user's case failed" {
            changed.changed("recipe", FITS)
            changed.withCases("recipe", FITS, fits("as it was"))
            changed.withCases("workflow", DECIDES, line("over"))
            one { rig ->
                val check = rig.checks.ask(WorkflowRig.CALLER, CheckRig.SLOT, null).also { rig.done(it) }
                approve(rig.text(FITS)).let {
                    it.said shouldBe (409 to "check_failed")
                    it.detail.text("checkId") to it.detail.text("slot") shouldBe ("$check" to CheckRig.SLOT)
                    // The recipe's own case passed.
                    it.detail.pieces("failed") shouldBe listOf("workflow:$DECIDES")
                }
                rig.rows().shouldBeEmpty()
            }
        }

        "a preview that fails does not hold up main, nor main a preview" {
            main.withCases("workflow", ONCE, released())
            changed.withCases("workflow", ONCE, released(status = "failed"))
            one { rig ->
                rig.checked("workflow:$ONCE", slot = "main")
                rig.checked("workflow:$ONCE", slot = CheckRig.SLOT)
                approve(rig.text(ONCE)).said shouldBe (409 to "check_failed")
                approve(rig.text(ONCE, "main"), "main").status shouldBe 201
            }
        }

        "values are judged by the piece they belong to, and need no case where nobody who uses it has one" {
            changed.changedParameter()
            one { rig -> approve(rig.values(PAYS), of = "recipe").status shouldBe 201 }
            WorkflowRig.reset()
            changed.withFile(PAYS, "tests/bad.yaml", "piece: { kind: recipe, name: $PAYS }\n")
            one { rig ->
                approve(rig.values(PAYS), of = "recipe").said shouldBe (409 to "check_missing")
                rig.checked(slot = CheckRig.SLOT)
                approve(rig.values(PAYS), of = "recipe").said shouldBe (409 to "check_failed")
            }
        }

        "new values of a recipe without a case are not approved unchecked when a workflow that uses it has one" {
            for (dir in listOf(main, changed)) {
                dir.withFile(PAID_BY, "tests/bad.yaml", "piece: { kind: workflow, name: $PAID_BY }\n")
            }
            changed.changedParameter()
            one { rig ->
                approve(rig.values(PAYS), of = "recipe").let {
                    it.said shouldBe (409 to "check_missing")
                    // Only a piece with a case has a verdict, and the workflow's is of these values too.
                    it.detail.pieces() shouldBe listOf("workflow:$PAID_BY")
                    it.detail.text("reason") shouldContain "recipe $PAYS has no golden case of its own"
                }
            }
        }

        "values of a recipe without a case rest on the case of the workflow that uses it, and its text does not" {
            changed.withCases("workflow", DECIDES, line("short"))
            one { rig ->
                approve(rig.values(FITS), of = "recipe").said shouldBe (409 to "check_missing")
                rig.checked("workflow:$DECIDES", slot = CheckRig.SLOT)
                approve(rig.values(FITS), of = "recipe").let {
                    it.status shouldBe 201
                    it.json.checks() shouldBe listOf(CheckRig.SLOT)
                }
                approve(rig.text(FITS)).said shouldBe (409 to "golden_required")
            }
        }

        "a rule set of two recipes rests on the verdicts of both, which can come from two checks" {
            changed.withCases("recipe", "still_blocked", active("still_blocked", STATE))
            changed.withCases("recipe", "block_before", active("block_before", STATE_BEFORE))
            one { rig ->
                val rules = rig.used("rule_set", "block_state", "still_blocked")
                rig.checked("recipe:still_blocked", slot = CheckRig.SLOT)
                approve(rules).let {
                    it.said shouldBe (409 to "check_missing")
                    it.detail.pieces() shouldBe listOf("recipe:block_before", "recipe:still_blocked")
                    it.detail.pieces("notChecked") shouldBe listOf("recipe:block_before")
                }
                rig.checked("recipe:block_before", slot = CheckRig.SLOT)
                approve(rules).let {
                    withClue(it.text) { it.status shouldBe 201 }
                    it.json.checks() shouldBe List(2) { CheckRig.SLOT }
                }
            }
        }

        "a rule set is refused when one of its recipes failed, also when another one passed" {
            changed.withCases("recipe", "still_blocked", active("still_blocked", STATE))
            changed.withCases("recipe", "block_before", active("block_before", STATE_BEFORE, route = "released"))
            one { rig ->
                val rules = rig.used("rule_set", "block_state", "still_blocked")
                rig.checked("recipe:still_blocked", "recipe:block_before", slot = CheckRig.SLOT)
                approve(rules).let {
                    it.said shouldBe (409 to "check_failed")
                    it.detail.pieces("failed") shouldBe listOf("recipe:block_before")
                }
                rig.rows().shouldBeEmpty()
            }
        }

        "a rule set and a context ask the verdicts of those that use them and have a case, and nothing without such" {
            changed.withCases("recipe", FITS, fits("as it was"))
            one { rig ->
                val band = rig.used("rule_set", "line_band", FITS)
                approve(band).let {
                    it.said shouldBe (409 to "check_missing")
                    it.detail.pieces() shouldBe listOf("recipe:$FITS")
                }
                rig.checked("recipe:$FITS", slot = CheckRig.SLOT)
                approve(band).let {
                    it.status shouldBe 201
                    it.json.checks() shouldBe listOf(CheckRig.SLOT)
                }
                approve(rig.used("context", "open_invoices", PAYS)).let {
                    it.status shouldBe 201
                    it.json.checks().shouldBeEmpty()
                }
            }
        }

        "an LLM call needs its measurement and no threshold, and the record has the score of every set" {
            changed.withCases(CALL, REMARK, thanks("one"), of = "release_comment_block")
            changed.withCases(CALL, REMARK, wait("two"), of = "ask_kind")
            one { rig ->
                rig.gateway.answering = { HOLD }
                repeat(2) { rig.gateway.says(HOLD, "X-Gateway-Model" to "small-7") }
                val call = rig.used(CALL, REMARK, "release_comment_block")
                approve(call).let {
                    it.said shouldBe (409 to "check_missing")
                    it.detail.pieces() shouldBe listOf("$CALL:$REMARK")
                }
                val measured = rig.checked("$CALL:$REMARK", slot = CheckRig.SLOT).getValue("scores").jsonArray
                // Whoever approves sees the numbers before, and has a way to the check, which they cannot start.
                val before = needed().single { it.text("kind") == CALL && it.text("object") == REMARK }
                val seen = before.getValue("scores").jsonArray.map { it.jsonObject }
                seen.map { it.getValue("score").jsonPrimitive.double }.toSet() shouldBe setOf(0.0, 1.0)
                val check =
                    before
                        .getValue("checks")
                        .jsonArray
                        .single()
                        .jsonObject
                check.text("slot") shouldBe CheckRig.SLOT
                get("$CHECKS/${check.text("id")}").let {
                    it.status shouldBe 200
                    it.json
                        .getValue("scores")
                        .jsonArray.size shouldBe 2
                }
                post(CHECKS, """{"slot": "${CheckRig.SLOT}"}""").said shouldBe (403 to "identity")
                get("$CHECKS/${check.text("id")}", karel).said shouldBe (404 to "check_unknown")
                val record = approve(call)
                withClue(record.text) {
                    record.status shouldBe 201
                    val scores =
                        record.json
                            .getValue("scores")
                            .jsonArray
                            .map { it.jsonObject }
                    scores.map { it.text("goldenSet") }.toSet() shouldBe
                        measured.map { it.jsonObject.text("goldenSet") }.toSet()
                    scores.map { it.getValue("score").jsonPrimitive.double }.toSet() shouldBe setOf(0.0, 1.0)
                    scores.forEach { it.pieces("models") shouldBe listOf("small-7") }
                    record.json["scores"] shouldBe before["scores"]
                    // No text of a set, and no case by its name.
                    record.text shouldNotContain "wrong"
                }
            }
        }

        "the record of a call whose score was taken over has the check that the score is from" {
            changed.withCases(CALL, REMARK, wait("one"), of = "release_comment_block")
            one { rig ->
                rig.gateway.answering = { HOLD }
                val first = rig.checks.ask(WorkflowRig.CALLER, CheckRig.SLOT, listOf("$CALL:$REMARK"))
                rig.done(first)
                val measure = listOf(MeasuredCall(REMARK, "typing-small"))
                val second = rig.checks.ask(WorkflowRig.CALLER, CheckRig.SLOT, null, measure)
                rig.done(second)
                val before = needed().single { it.text("kind") == CALL && it.text("object") == REMARK }
                val checks = before.getValue("checks").jsonArray.map { it.jsonObject.text("id") }
                checks shouldBe listOf("$second")
                val record = approve(rig.used(CALL, REMARK, "release_comment_block"))
                withClue(record.text) {
                    record.status shouldBe 201
                    val scores = record.json.getValue("scores").jsonArray
                    scores.map { it.jsonObject.text("checkId") } shouldBe listOf("$first")
                }
            }
        }

        "an LLM call without a golden set is not approved, and the refusal says that it has none" {
            one { rig ->
                approve(rig.used(CALL, REMARK, "release_comment_block")).let {
                    it.said shouldBe (409 to "check_missing")
                    it.detail.text("reason") shouldContain "no golden set"
                }
            }
        }

        "a deployment asks nothing of a check" {
            one { rig ->
                approve(rig.deployment()).let {
                    it.status shouldBe 201
                    it.json.checks().shouldBeEmpty()
                }
            }
        }

        "of two rule sets with one name each is approved by its own fingerprint" {
            val other = Fingerprints.sha256("another package's")
            changed.resolve(WorkflowBundles.manifest("still_blocked")).let {
                val uses = json(it.readText()).getValue("uses").jsonArray.map { use -> use.jsonObject }
                val own = uses.single { use -> use.text("name") == "block_state" }
                it.writeText(it.readText().replace(own.text("fingerprint"), other))
            }
            one(compared = false) { rig ->
                val (a, b) = listOf("still_blocked", "block_before").map { rig.used("rule_set", "block_state", it) }
                a.fingerprint shouldBe other
                approve(a).status shouldBe 201
                approve(b).status shouldBe 201
                rig.rows() shouldBe List(2) { "rule_set block_state approved" }
            }
        }

        // What is named has to be there.

        "a preview that moved between the look and the approval: nothing is approved" {
            changed.withCases("workflow", ONCE, released())
            one { rig ->
                rig.checked(slot = CheckRig.SLOT)
                val seen = rig.text(ONCE)
                changed.changed("workflow", ONCE)
                rig.preview(asMaya)
                approve(seen).let {
                    it.said shouldBe (409 to "recipe-stale")
                    it.detail
                        .getValue("current")
                        .jsonObject
                        .text("text") shouldBe rig.text(ONCE).fingerprint
                }
                rig.rows().shouldBeEmpty()
            }
        }

        "a slot and a piece that are not there are not found, and what nobody can read is refused" {
            one { rig ->
                val text = rig.text(ONCE)
                approve(text, slot = "model/karel/9").said shouldBe (404 to "slot_unknown")
                // A recipe is no workflow of the same name, and a rule set that nothing uses is not served.
                val others = listOf("recipe", "rule_set").map { text.copy(kind = it) }
                for (nobody in others + text.copy(name = "nobody")) {
                    approve(nobody).said shouldBe (404 to "piece_unknown")
                }
                val number = """{"slot": "main", "object": "$ONCE", "kind": 1}"""
                for (body in listOf("", "[]", "{}", """{"slot": "main"}""", number)) {
                    withClue(body) { post(APPROVALS, body).said shouldBe (400 to "bad-request") }
                }
                get("$APPROVALS?objct=$ONCE").said shouldBe (400 to "bad-request")
                rig.rows().shouldBeEmpty()
            }
        }

        // Who.

        "the approver is the person, themselves or through a client that may ask for them, whose role is not theirs" {
            rig().use { rig ->
                rig.preview(asMaya)
                rig.over {
                    val asked = rig.deployment()
                    // The client has the role, and maya has not.
                    approve(asked, token = studio, user = maya).said shouldBe (403 to "identity")
                    approve(asked, token = olga).said shouldBe (403 to "identity")
                    approve(asked, token = maya).said shouldBe (403 to "identity")
                    approve(asked, token = engine, user = petra).said shouldBe (403 to "impersonation_not_allowed")
                    rig.rows().shouldBeEmpty()
                    val record = approve(asked, token = studio, user = petra)
                    record.status to record.json.text("approver") shouldBe (201 to "petra")
                    withdraw(record.json.text("id"), token = olga).said shouldBe (403 to "identity")
                }
                // Without a configured role nobody approves, and nobody withdraws.
                rig.over(approvers = emptySet()) {
                    approve(rig.deployment("release_blocked_order")).said shouldBe (403 to "identity")
                    val ids = rig.replica.rig.rows("SELECT id::text FROM automation.approvals") { it.getString(1) }
                    withdraw(ids.single()).said shouldBe (403 to "identity")
                }
            }
        }

        "operators and approvers read the approvals, and the person of a preview those of its slot" {
            one { rig ->
                approve(rig.deployment()).status shouldBe 201
                for (path in listOf("$APPROVALS?slot=${CheckRig.SLOT}", "$APPROVALS/needed?slot=${CheckRig.SLOT}")) {
                    for (token in listOf(petra, olga, maya)) get(path, token).status shouldBe 200
                    get(path, studio, maya).status shouldBe 200
                    // To others it is a slot that is not there.
                    for (token in listOf(karel, engine)) get(path, token).said shouldBe (404 to "slot_unknown")
                }
                for (path in listOf(APPROVALS, "$APPROVALS?slot=main", "$APPROVALS/needed?slot=main")) {
                    for (token in listOf(petra, olga)) get(path, token).status shouldBe 200
                    get(path, maya).said shouldBe (403 to "identity")
                }

                // The branch was somebody else's when this was approved.
                suspend fun seen(token: String): Int {
                    val list = get("$APPROVALS?slot=${CheckRig.SLOT}", token).json
                    return list.getValue("approvals").jsonArray.size
                }
                seen(maya) shouldBe 1
                rig.replica.rig.execute("UPDATE automation.approvals SET slot_subject = 'karel'")
                seen(maya) shouldBe 0
                for (token in listOf(petra, olga)) seen(token) shouldBe 1
            }
        }

        "an approver sees the graph and the rule table of every slot, and no run's" {
            main.withCases("workflow", ONCE, released())
            one { rig ->
                rig.checked("workflow:$ONCE", slot = "main")
                approved(rig, "main")
                val run = request("one").json.text("runId")
                for (path in listOf("/automation/workflows/$ONCE/graph", "/automation/rule-sets/line_band/table")) {
                    for (slot in listOf("main", CheckRig.SLOT)) get("$path?slot=$slot").status shouldBe 200
                    get("$path?runId=$run").said shouldBe (403 to "identity")
                    get("$path?runId=$run", olga).status shouldBe 200
                }
                get("/automation/instances").said shouldBe (403 to "identity")
            }
        }

        // What is read.

        "the list has every row, also the withdrawn and the superseded, the newest first, and in pages" {
            main.withCases("workflow", ONCE, released())
            one { rig ->
                rig.checked("workflow:$ONCE", slot = "main")
                val ids = approved(rig, "main")
                withdraw(ids[0])
                val old = "UPDATE automation.approvals SET status = 'superseded' WHERE id = ?::uuid"
                rig.replica.rig.execute(old, ids[1])

                suspend fun page(query: String) = get("$APPROVALS?$query").json

                fun JsonObject.ids() = getValue("approvals").jsonArray.map { it.jsonObject.text("id") }
                page("").ids() shouldBe ids.reversed()
                page("").getValue("approvals").jsonArray.map { it.jsonObject.text("status") } shouldBe
                    listOf("approved", "superseded", "withdrawn")
                val first = page("limit=2")
                first.ids() shouldBe ids.reversed().take(2)
                page("limit=2&cursor=${first.text("next")}").let {
                    it.ids() shouldBe ids.take(1)
                    it["next"] shouldBe null
                }
                page("kind=values").ids() shouldBe listOf(ids[1])
                page("object=release_once").ids() shouldBe listOf(ids[2])
                page("fingerprint=${rig.text(ONCE, "main").fingerprint}").ids() shouldBe listOf(ids[0])
                page("slot=${CheckRig.SLOT}").ids().shouldBeEmpty()
            }
        }

        "what a slot needs approved is every piece without an approval, with the word of its check" {
            changed.changed("recipe", FITS)
            changed.withCases("recipe", FITS, fits("as it was"))
            changed.withCases("workflow", DECIDES, line("over"))
            changed.withCases("workflow", ONCE, released())
            one { rig ->
                rig.checked(slot = CheckRig.SLOT)
                approve(rig.text(ONCE)).status shouldBe 201
                val answer = get("$APPROVALS/needed?slot=${CheckRig.SLOT}").json
                answer.text("slot") shouldBe CheckRig.SLOT
                answer.text("bundleId") shouldBe rig.bundleAt(CheckRig.SLOT).id
                val needed = answer.getValue("needed").jsonArray.map { it.jsonObject }

                fun word(
                    kind: String,
                    name: String,
                ) = needed.single { it.text("kind") == kind && it.text("object") == name }.getValue("check")
                needed.none { it.text("object") == ONCE && it.text("kind") == "workflow" } shouldBe true
                word("workflow", DECIDES) shouldBe JsonPrimitive("failed")
                word("recipe", FITS) shouldBe JsonPrimitive("failed")
                word("values", ONCE) shouldBe JsonPrimitive("passed")
                // A text without a case asks for one; values and a context without a tested user ask nothing.
                word("workflow", "write_inside") shouldBe JsonPrimitive("missing")
                word("values", "write_inside") shouldBe JsonNull
                word("context", "open_invoices") shouldBe JsonNull
                word("deployment", "release_once") shouldBe JsonNull
                val deployments = needed.filter { it.text("kind") == "deployment" }
                val reviewed = deployments.single { it.text("object") == "release_blocked_order" }
                reviewed
                    .getValue("rates")
                    .jsonObject
                    .text("released")
                    .toBigDecimal() shouldBe "0.05".toBigDecimal()
                // Each says what the write then does.
                for (one in needed) {
                    val asked = NeededApproval(one.text("kind"), one.text("object"), one.text("fingerprint"))
                    val status = approve(asked, of = one.text("objectKind")).status
                    withClue("$one") { status shouldBe if (one["check"] in PASSES) 201 else 409 }
                }
            }
        }

        "the descriptor says of every served piece whether it is approved, and not by whom or when" {
            one { rig ->
                approve(rig.deployment(slot = "main"), "main").status shouldBe 201
                val answer = get("/automation/", engine)
                val pieces =
                    answer.json
                        .getValue("pieces")
                        .jsonArray
                        .map { it.jsonObject }
                pieces.forEach { it.keys shouldBe setOf("objectKind", "object", "kind", "fingerprint", "approved") }

                fun approved(name: String) =
                    pieces.filter { it.text("object") == name }.associate { it.text("kind") to it.getValue("approved") }
                approved("release_once") shouldBe mapOf("deployment" to JsonPrimitive(true))
                // No deployment reaches it.
                approved("write_inside").keys shouldBe setOf("workflow", "values")
                answer.text shouldNotContain "petra"
            }
        }

        "a request that is refused after an update of the compiler says with which one the piece was approved" {
            main.withCases("workflow", ONCE, released())
            one { rig ->
                rig.checked("workflow:$ONCE", slot = "main")
                approved(rig, "main")
                main.changed("workflow", ONCE)
                main.declares(ONCE, "toolchain", JsonPrimitive("org.tatrman:ttrp:0.24.0"))
                rig.next()
                request("one").let {
                    it.said shouldBe (409 to "not_approved")
                    it.detail.text("name") shouldBe ONCE
                    it.detail.text("approvedWith") shouldBe "org.tatrman:ttrp:0.23.4"
                    it.detail.text("compiledWith") shouldBe "org.tatrman:ttrp:0.24.0"
                }
            }
            WorkflowRig.reset()
            withClue("a piece that nobody ever approved says nothing of a compiler") {
                one {
                    request("one")
                        .detail.keys
                        .intersect(setOf("approvedWith", "compiledWith"))
                        .shouldBeEmpty()
                }
            }
        }

        // The seeding route of test clusters.

        "the seed asks no check, supersedes nothing, and still wants a recipe to have a case" {
            main.withCases("workflow", ONCE, released())
            one { rig ->
                suspend fun seed(name: String) =
                    rig.text(name, "main").let {
                        post(
                            "/automation/dev/approvals",
                            """{"objectKind": "${it.kind}", "object": "$name", "kind": "${it.kind}",
                                "fps": {"text": "${it.fingerprint}", "fp": "${it.fingerprint}"}}""",
                            olga,
                        )
                    }
                seed(ONCE).status shouldBe 201
                seed(FITS).said shouldBe (409 to "golden-required")
                main.changed("workflow", ONCE)
                rig.next()
                seed(ONCE).status shouldBe 201
                rig.rows() shouldBe List(2) { "workflow $ONCE approved" }
            }
        }
    })

/** A block that [recipe] finds active, with the [reads] it makes; [route] is what is expected. */
private fun active(
    recipe: String,
    reads: String,
    route: String = "active",
) = goldenCase(
    "an active block",
    """{"recipe": "$recipe", "key": {"block_id": 7}}""",
    """{"decide": {"reads": {$reads}}}""",
    """{"status": "done", "decisions": [{"step": "decide", "candidate": {"block_id": 7}, "route": "$route"}]}""",
)

/** The routes of [rig] that a client, an approver and an operator meet, as the service mounts them. */
private fun Application.mounted(
    rig: CheckRig,
    verifier: CallerVerifier,
    approvers: Set<String>,
    operators: Set<String>,
) {
    val bundles = rig.replica.bundles
    val db = rig.replica.rig.service
    val book = LedgerBundles()
    val rows = ApprovalRows(db)
    val gate = RoleGate({ bundles.served }, verifier)
    val readers = PieceReaders(bundles, db, operators + approvers, gate, DecisionReaders(operators, gate))
    val sources =
        DescriptorSources(
            bundles = bundles,
            registry = Registry(ExecutorType.builtin()),
            approvals = book,
            tokens = ServiceTokens(emptyMap(), { error("no token exchange in a descriptor") }),
            metadata = null,
            paused = { false },
            refreshRoles = emptySet(),
            defaultDeadline = Duration.ofMinutes(2),
            gate = gate,
        )
    install(ContentNegotiation) { json() }
    install(Authentication) { AutomationBearerProvider.register(this, verifier) }
    install(StatusPages) {
        installAutomationErrors()
        installRequestErrors()
    }
    routing {
        authenticate(AUTOMATION_AUTH) {
            approvalRoutes(
                PieceApprovals(bundles, book, book, rows, rig.checks, Instant::now),
                rows,
                readers,
                approvers,
                gate,
            )
            graphRoutes(readers)
            ruleTableRoutes(readers)
            instanceRoutes(Instances(db), operators, gate)
            checkRoutes(rig.checks, operators, operators + approvers, gate)
            requestRoutes(rig.replica.rig.runs) { false }
            devRoutes(true, gate, Approver({ bundles.served }, book, Instant::now)) { bundles.served }
            descriptorRoutes(sources)
        }
    }
}

private const val APPROVALS = "/automation/approvals"
private const val CHECKS = "/automation/checks"
private const val DESK = "hartland-order-desk"
private const val APPROVER = "hartland-approvers"
private const val OPERATOR = "hartland-ops"
private const val ONCE = "write_release"
private const val FITS = "line_fits"
private const val DECIDES = "decide_line"
private const val PAYS = "release_payment_block"
private const val PAID_BY = "decide_payment"
private const val CALL = "llm_call"
private const val REMARK = "order_remark_type"

/** What `still_blocked` reads, and what `block_before` reads, which has decided nothing before. */
private const val STATE = """"p_4f798033": [{"block_id": 7, "order_number": 10, "state": "active"}]"""
private const val STATE_BEFORE =
    """"p_517c7e1f": [],
        "p_c749649b": [{"block_id": 7, "order_number": 10, "block_type": "payment", "state": "active"}]"""

/** With these words of `needed` the write is done. */
private val PASSES = setOf(JsonNull, JsonPrimitive("passed"))

/** The Studio asks for its user, and `write_release` can be asked for by itself. */
private val WORLD =
    """
    def client studio {
        keycloak_client: "studio", delivery: poll, may_impersonate: true, user_roles: [role.order_desk]
    }
    def grant { who: role.order_desk, workflow: write_release, as: identity.automation_decider }
    def deployment release_once { workflow: write_release, run_as: identity.automation_decider }
    """
