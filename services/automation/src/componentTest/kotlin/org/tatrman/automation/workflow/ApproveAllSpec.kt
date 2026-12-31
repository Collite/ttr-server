// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import java.time.Duration
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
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
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.tatrman.automation.api.ownRoles
import org.tatrman.automation.api.DescriptorSources
import org.tatrman.automation.api.descriptorRoutes
import org.tatrman.automation.api.devRoutes
import org.tatrman.automation.api.installAutomationErrors
import org.tatrman.automation.api.installRequestErrors
import org.tatrman.automation.api.requestRoutes
import org.tatrman.automation.bundle.Approver
import org.tatrman.automation.bundle.ExecutorType
import org.tatrman.automation.bundle.Registry
import org.tatrman.automation.bundle.WorkflowBundles
import org.tatrman.automation.bundle.WorkflowBundles.recipes
import org.tatrman.automation.identity.AUTOMATION_AUTH
import org.tatrman.automation.identity.AutomationBearerProvider
import org.tatrman.automation.identity.CallerVerifier
import org.tatrman.automation.identity.ServiceTokens
import org.tatrman.automation.identity.TestRealm
import org.tatrman.automation.ledger.LedgerBundles
import org.tatrman.mcp.identity.HttpJwksKeySource
import org.tatrman.mcp.identity.JwksBearerVerifier
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.util.concurrent.TimeUnit
import kotlin.io.path.appendText
import kotlin.io.path.deleteIfExists
import kotlin.io.path.readText
import kotlin.io.path.writeText

/** `scripts/approve-all.sh` approves what admission asks: its bodies, from the service's answer, sent to the seed. */
class ApproveAllSpec :
    StringSpec({
        val realm = TestRealm()
        afterSpec { realm.close() }
        val verifier =
            CallerVerifier(JwksBearerVerifier(HttpJwksKeySource(realm.jwksUrl), issuer = TestRealm.ISSUER))
        val engine = realm.service("process-engine", listOf("hartland-order-desk"))
        val olga = realm.person("olga", listOf("hartland-ops"))

        lateinit var dir: Path
        beforeEach {
            WorkflowRig.reset()
            dir = WorkflowBundles.compiled()
            dir.recipes()
            // A workflow that is only called by another uses a recipe that the caller does not name.
            dir.resolve(WorkflowBundles.manifest("answer_only")).let {
                val recipe = dir.resolve(WorkflowBundles.manifest("release_stock_block")).readText()
                val text = Regex("\"text\": \"([^\"]+)\"").find(recipe)!!.groupValues[1]
                val use = """{"kind": "recipe", "name": "release_stock_block", "fingerprint": "$text"}"""
                it.writeText(it.readText().replaceFirst("\"uses\": []", "\"uses\": [$use]"))
            }
            dir
                .resolve("automation/operations.ttrm")
                .appendText("\ndef role ops { resolve: keycloak_group \"hartland-ops\" }\n")
            dir.resolve("model/worlds/hero.ttrm").let { world ->
                world.writeText(world.readText().replaceFirst("    def grant {", "$DEPLOYMENTS\n    def grant {"))
            }
        }
        afterEach { dir.toFile().deleteRecursively() }

        /** The descriptor, the seed and the requests, as the service mounts them. */
        suspend fun served(block: suspend ApplicationTestBuilder.(BundleReplica) -> Unit) {
            val book = LedgerBundles()
            val performers = BundleReplica.answering()
            BundleReplica("r0", { WorkflowBundles.checkout(dir) }, performers) { bundles ->
                ServedAdmission({ bundles.served }, performers, book, verifier, bundles::previewAt)
            }.use { r ->
                r.refresh()
                val approver = Approver({ r.bundles.served }, book, Instant::now)
                val sources =
                    DescriptorSources(
                        bundles = r.bundles,
                        registry = Registry(ExecutorType.builtin()),
                        approvals = book,
                        tokens = ServiceTokens(emptyMap(), { error("no token exchange in a descriptor") }),
                        metadata = null,
                        paused = { false },
                        refreshRoles = emptySet(),
                        defaultDeadline = Duration.ofMinutes(2),
                        gate = ownRoles(verifier),
                    )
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
                                descriptorRoutes(sources)
                                devRoutes(true, ownRoles(verifier), approver) { r.bundles.served }
                                requestRoutes(r.rig.runs) { false }
                            }
                        }
                    }
                    block(r)
                }
            }
        }

        suspend fun ApplicationTestBuilder.descriptor(): String =
            client.get("/automation/") { bearerAuth(olga) }.bodyAsText()

        suspend fun ApplicationTestBuilder.send(
            path: String,
            token: String,
            body: String,
        ): HttpResponse =
            client.post(path) {
                bearerAuth(token)
                contentType(ContentType.Application.Json)
                setBody(body)
            }

        /** The code of the answer to a request for the deployment of [entry], or its status if it is no refusal. */
        suspend fun ApplicationTestBuilder.ask(
            entry: JsonObject,
            id: String,
        ): Pair<String, JsonObject?> {
            val deployment = entry.text("deployment")
            val body =
                """{"workflow": "${entry.text("workflow")}", "deployment": "$deployment", """ +
                    """"key": ${KEYS.getValue(deployment)}, "requestId": "$id"}"""
            val answer = send("/automation/requests", engine, body)
            val error = Json.parseToJsonElement(answer.bodyAsText()).jsonObject["error"]?.jsonObject
            return (error?.text("code") ?: "${answer.status.value}") to error?.get("detail") as? JsonObject
        }

        suspend fun ApplicationTestBuilder.seed(descriptor: String) {
            for (body in dryRun(descriptor)) {
                withClue(body) { send("/automation/dev/approvals", olga, body).status.value shouldBe 201 }
            }
        }

        "after the script no deployment of the bundle is refused for an approval" {
            served {
                val descriptor = descriptor()
                val asked = descriptor.workflows().filter { "workflow" in it }
                asked.map { it.text("deployment") }.toSet() shouldBe KEYS.keys
                for (entry in asked) {
                    withClue(entry.text("deployment")) { ask(entry, "before").first shouldBe "not_approved" }
                }
                seed(descriptor)
                for (entry in asked) {
                    withClue(entry.text("deployment")) {
                        ask(entry, "after-${entry.text("deployment")}").first shouldBe "202"
                    }
                }
            }
        }

        "what a called workflow uses is asked for, approved by the script, and needed" {
            served { r ->
                val descriptor = descriptor()
                val first = descriptor.workflows().single { it.text("deployment") == "ask_deep" }
                first.getValue("asks").jsonArray.map {
                    it.jsonObject.let { a ->
                        "${a.text("kind")} ${a.text("object")}"
                    }
                } shouldBe
                    listOf(
                        "workflow ask_first",
                        "values ask_first",
                        "workflow answer_only",
                        "values answer_only",
                        "recipe release_stock_block",
                        "values release_stock_block",
                        "deployment ask_deep",
                    )
                seed(descriptor)
                ask(first, "deep").first shouldBe "202"
                r.rig.execute(
                    "UPDATE automation.approvals SET status = 'superseded' WHERE kind = 'recipe' AND object = ?",
                    "release_stock_block",
                ) shouldBe 1
                val (code, detail) = ask(first, "deeper")
                code to detail?.text("name") shouldBe ("not_approved" to "release_stock_block")
            }
        }

        "without any one of the approvals it names, a request is refused for that one" {
            served { r ->
                val descriptor = descriptor()
                seed(descriptor)
                val hero = descriptor.workflows().single { it.text("deployment") == HERO }
                val asks = hero.getValue("asks").jsonArray.map { it.jsonObject }
                asks.size shouldBe 13
                for ((i, one) in asks.withIndex()) {
                    fun set(status: String) =
                        r.rig.execute(
                            "UPDATE automation.approvals SET status = ? WHERE kind = ? AND object = ?",
                            status,
                            one.text("kind"),
                            one.text("object"),
                        )
                    withClue(one) {
                        set("superseded") shouldBe 1
                        val (code, detail) = ask(hero, "r-$i")
                        code shouldBe "not_approved"
                        listOf("kind", "name").map { detail?.text(it) } shouldBe
                            listOf("kind", "object").map { one.text(it) }
                        set("approved")
                    }
                }
                ask(hero, "r-all").first shouldBe "202"
            }
        }
    })

private const val HERO = "release_blocked_order"

/** The deployments of workflows, each with a key it can be asked for with. */
private val KEYS =
    mapOf(
        HERO to """{"order": 1, "block": 2}""",
        "format_plain" to "{}",
        "names_plain" to """{"order": 1}""",
        "ask_deep" to """{"outcome": "a", "message": "b"}""",
    )

private val DEPLOYMENTS =
    """
    def grant { who: role.order_desk, workflow: format_release, as: identity.automation_decider }
    def grant { who: role.order_desk, workflow: trailing_names, as: identity.automation_decider }
    def deployment format_plain { workflow: format_release, run_as: identity.automation_decider }
    def deployment names_plain { workflow: trailing_names, run_as: identity.automation_decider }
    def grant { who: role.order_desk, workflow: ask_first, as: identity.automation_decider }
    def deployment ask_deep { workflow: ask_first, run_as: identity.automation_decider }
    def deployment pick_payment { recipe: release_payment_block, run_as: identity.automation_decider }
    """.trimEnd()

private fun String.workflows(): List<JsonObject> =
    Json
        .parseToJsonElement(this)
        .jsonObject["workflows"]
        ?.jsonArray
        .orEmpty()
        .map { it.jsonObject }

/** The bodies the script would send for [descriptor], one a line. */
private fun dryRun(descriptor: String): List<String> {
    val file = Files.createTempFile("descriptor", ".json")
    val out = Files.createTempFile("bodies", ".jsonl")
    try {
        file.writeText(descriptor)
        val script = Path.of("../../scripts/approve-all.sh").toAbsolutePath().normalize()
        val run =
            ProcessBuilder("bash", "$script", "--dry-run", "--descriptor", "$file")
                .redirectOutput(out.toFile())
                .redirectError(ProcessBuilder.Redirect.INHERIT)
                .start()
        if (!run.waitFor(30, TimeUnit.SECONDS)) {
            run.destroyForcibly()
            error("the script does not end")
        }
        run.exitValue() shouldBe 0
        return out.readText().lines().filter { it.isNotBlank() }
    } finally {
        file.deleteIfExists()
        out.deleteIfExists()
    }
}
