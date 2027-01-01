// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.install
import io.ktor.server.auth.Authentication
import io.ktor.server.auth.authenticate
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.tatrman.automation.api.CHAT
import org.tatrman.automation.api.DecisionReaders
import org.tatrman.automation.api.ON_BEHALF_OF
import org.tatrman.automation.api.PieceReaders
import org.tatrman.automation.api.RoleGate
import org.tatrman.automation.api.graphRoutes
import org.tatrman.automation.api.installAutomationErrors
import org.tatrman.automation.api.installRequestErrors
import org.tatrman.automation.api.ruleTableRoutes
import org.tatrman.automation.bundle.ApprovalReader
import org.tatrman.automation.bundle.Fingerprints
import org.tatrman.automation.bundle.PreviewPerson
import org.tatrman.automation.bundle.WorkflowBundles
import org.tatrman.automation.identity.AUTOMATION_AUTH
import org.tatrman.automation.identity.AutomationBearerProvider
import org.tatrman.automation.identity.Caller
import org.tatrman.automation.identity.CallerVerifier
import org.tatrman.automation.identity.TestRealm
import org.tatrman.mcp.identity.HttpJwksKeySource
import org.tatrman.mcp.identity.JwksBearerVerifier
import java.nio.file.Path
import java.util.UUID
import kotlin.io.path.readText
import kotlin.io.path.writeText

/**
 * Whose bundle a graph is drawn from and a rule set's table is of: what is served, a preview, or what a run was pinned to;
 * and who sees which.
 */
class PieceReadersSpec :
    StringSpec({
        val realm = TestRealm()
        afterSpec { realm.close() }
        val verifier =
            CallerVerifier(JwksBearerVerifier(HttpJwksKeySource(realm.jwksUrl), issuer = TestRealm.ISSUER))
        val chat = realm.service("chat", listOf(DESK))
        val olga = realm.person("olga", listOf(OPS))
        val maya = realm.person("maya", listOf(DESK, Changes.REFRESHER))
        val karel = realm.person("karel", listOf(DESK))

        lateinit var dir: Path
        lateinit var changes: Changes
        beforeEach {
            WorkflowRig.reset()
            dir = WorkflowBundles.compiledNow()
            dir.resolve("model/worlds/hero.ttrm").let {
                it.writeText(it.readText().trimEnd().removeSuffix("}") + CHAT + GRANTED + "\n}\n")
            }
            changes = Changes(dir, PreviewPerson(TestRealm.ISSUER, "sub-maya"))
        }
        afterEach { dir.toFile().deleteRecursively() }

        fun replica(name: String): BundleReplica {
            val performers = BundleReplica.answering()
            return BundleReplica(name, { WorkflowBundles.checkout(dir) }, performers, changes, verifier) { bundles ->
                ServedAdmission(
                    { bundles.served },
                    performers,
                    ApprovalReader { _, _, _ -> true },
                    verifier,
                    bundles::previewAt,
                )
            }
        }

        /**
         * The id of the bundle that the answer to [path] is from, or the status and the code of the refusal. In [field] the
         * answer says [name].
         */
        fun BundleReplica.asked(
            path: String,
            token: String,
            user: String?,
            field: String,
            name: String,
        ): String {
            lateinit var answer: String
            testApplication {
                application {
                    install(ContentNegotiation) { json() }
                    install(Authentication) { AutomationBearerProvider.register(this, verifier) }
                    install(StatusPages) {
                        installAutomationErrors()
                        installRequestErrors()
                    }
                    val gate = RoleGate({ bundles.served }, verifier)
                    val roles = setOf(OPS)
                    routing {
                        authenticate(AUTOMATION_AUTH) {
                            val pieces = PieceReaders(bundles, rig.db, roles, gate, DecisionReaders(roles, gate))
                            graphRoutes(pieces)
                            ruleTableRoutes(pieces)
                        }
                    }
                }
                val got =
                    client.get("/automation/$path") {
                        bearerAuth(token)
                        user?.let { header(ON_BEHALF_OF, it) }
                    }
                val body = Json.parseToJsonElement(got.bodyAsText()).jsonObject
                answer =
                    (body["error"] as? JsonObject)?.let { "${got.status.value} ${it.text("code")}" }
                        ?: body.text("bundleId").also { body.text(field) shouldBe name }
            }
            return answer
        }

        fun BundleReplica.graph(
            query: String,
            token: String = olga,
            user: String? = null,
            name: String = "release_order",
        ) = asked("workflows/$name/graph$query", token, user, "workflow", name)

        fun BundleReplica.table(
            query: String,
            token: String = olga,
            user: String? = null,
            name: String = "block_state",
        ) = asked("rule-sets/$name/table$query", token, user, "ruleSet", name)

        fun BundleReplica.ask(
            id: String,
            more: String = "",
            user: String? = null,
        ): UUID =
            rig.runs
                .request(
                    checkNotNull(Caller.of(chat)),
                    """{"recipe": "still_blocked", "requestId": "$id", "key": {"block_id": 2}$more}""",
                    user,
                ).id

        "what is served is for the operators, and a preview for them and for its person, on every replica" {
            replica("r0").use { a ->
                replica("r1").use { b ->
                    val main = a.refresh().id
                    val preview = runBlocking { a.bundles.refresh(SLOT, checkNotNull(Caller.of(maya))) }.bundle.id
                    b.bundles.follow()
                    for (r in listOf(a, b)) {
                        withClue(r.name) {
                            r.graph("") shouldBe main
                            r.graph("?slot=main") shouldBe main
                            r.graph("?slot=$SLOT") shouldBe preview
                            r.graph("?slot=$SLOT", chat, olga) shouldBe preview
                            r.graph("?slot=$SLOT", chat, maya) shouldBe preview
                            r.graph("?slot=$SLOT", maya) shouldBe preview
                            r.graph("", chat, maya) shouldBe "403 identity"
                            // One answer for what is not there and for what is somebody else's.
                            r.graph("?slot=$SLOT", chat, karel) shouldBe "404 slot_unknown"
                            r.graph("?slot=$SLOT", chat) shouldBe "404 slot_unknown"
                            r.graph("?slot=model/maya/9", chat, maya) shouldBe "404 slot_unknown"
                            r.graph("?slot=model/maya/9") shouldBe "404 slot_unknown"
                            r.graph("", name = "nothing_of_the_kind") shouldBe "404 workflow_unknown"
                            // A recipe is a piece too, and has no steps.
                            r.graph("", name = "still_blocked") shouldBe "404 workflow_unknown"
                        }
                    }
                }
            }
        }

        "a rule set's table is of the same bundle and for the same people, and nobody else learns whether it is there" {
            replica("r0").use { r ->
                val first = r.refresh().id
                r.rig.engine.start()
                val preview = runBlocking { r.bundles.refresh(SLOT, checkNotNull(Caller.of(maya))) }.bundle.id
                val run = r.ask("one")
                r.commit = "1".repeat(40)
                val second = r.refresh().id
                second shouldNotBe first
                r.table("") shouldBe second
                r.table("?slot=$SLOT") shouldBe preview
                r.table("?slot=$SLOT", chat, maya) shouldBe preview
                r.table("?runId=$run") shouldBe first
                r.table("?slot=main&runId=$run") shouldBe "400 bad-request"
                for (name in listOf("block_state", "nothing_of_the_kind")) {
                    withClue(name) {
                        r.table("", maya, name = name) shouldBe "403 identity"
                        r.table("", chat, maya, name) shouldBe "403 identity"
                        r.table("?slot=$SLOT", chat, karel, name) shouldBe "404 slot_unknown"
                        r.table("?runId=$run", chat, maya, name) shouldBe "404 request_unknown"
                    }
                }
                r.table("", name = "nothing_of_the_kind") shouldBe "404 rule_set_unknown"
                r.table("?slot=$SLOT", chat, maya, "nothing_of_the_kind") shouldBe "404 rule_set_unknown"
            }
        }

        "by a run it is the bundle the run was pinned to, after another one is served, for as long as it is kept" {
            replica("r0").use { r ->
                val first = r.refresh().id
                r.rig.engine.start()
                val preview = runBlocking { r.bundles.refresh(SLOT, checkNotNull(Caller.of(maya))) }.bundle.id
                val run = r.ask("one")
                val trial = r.ask("two", """, "slot": "$SLOT", "dryRun": true""", maya)
                r.commit = "1".repeat(40)
                val second = r.refresh().id
                second shouldNotBe first
                r.graph("") shouldBe second
                r.graph("?runId=$run") shouldBe first
                r.graph("?runId=$run", chat, maya) shouldBe "404 request_unknown"
                r.graph("?runId=$run", maya) shouldBe "403 identity"
                r.graph("?runId=$trial") shouldBe preview
                r.graph("?runId=$trial", chat, maya) shouldBe preview
                r.graph("?runId=$trial", chat, karel) shouldBe "404 request_unknown"
                r.graph("?runId=${UUID.randomUUID()}") shouldBe "404 request_unknown"
                r.graph("?runId=$run&slot=main") shouldBe "400 bad-request"
                r.graph("?runId=nothing") shouldBe "400 bad-request"
                r.graph("?slot=main&slot=main") shouldBe "400 bad-request"
                r.graph("?runID=$run") shouldBe "400 bad-request"
                r.rig.execute("DELETE FROM automation.bundle_files WHERE bundle_id = ?", first)
            }
            // It has loaded none of them.
            replica("r1").use { r ->
                r.bundles.follow()
                val run =
                    r.rig
                        .rows("SELECT id FROM automation.runs WHERE slot IS NULL") {
                            it.getObject(1, UUID::class.java)
                        }.single()
                r.graph("?runId=$run") shouldBe "404 bundle_unknown"
                // Files that an earlier version took and this one does not. The sum fits, so none is damaged.
                val manifest = "{}".toByteArray()
                r.rig.execute(
                    "UPDATE automation.bundle_files SET content = ?, sha256 = ? " +
                        "WHERE bundle_id LIKE 'preview:%' AND path LIKE '%/release_order.bundle/manifest.json'",
                    manifest,
                    Fingerprints.sha256(manifest),
                ) shouldBe 1
                val trial =
                    r.rig
                        .rows("SELECT id FROM automation.runs WHERE slot IS NOT NULL") {
                            it.getObject(1, UUID::class.java)
                        }.single()
                r.graph("?slot=$SLOT") shouldBe "422 bundle-invalid"
                r.graph("?runId=$trial") shouldBe "422 bundle-invalid"
            }
        }
    })

private const val DESK = "hartland-order-desk"
private const val OPS = "hartland-ops"
private const val SLOT = "model/maya/1"
private const val GRANTED =
    """
    def grant { who: role.order_desk, recipe: *, as: caller }
    def deployment state { recipe: still_blocked, run_as: caller }
"""
