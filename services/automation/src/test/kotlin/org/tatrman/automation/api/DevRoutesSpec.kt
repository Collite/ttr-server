// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.api

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.install
import io.ktor.server.auth.Authentication
import io.ktor.server.auth.authenticate
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.tatrman.automation.bundle.ApprovalBook
import org.tatrman.automation.bundle.ApprovalFps
import org.tatrman.automation.bundle.Approver
import org.tatrman.automation.bundle.Bundle
import org.tatrman.automation.bundle.BundleFixture
import org.tatrman.automation.bundle.WorkflowBundles
import org.tatrman.automation.bundle.WorkflowBundles.recipes
import org.tatrman.automation.identity.AUTOMATION_AUTH
import org.tatrman.automation.identity.AutomationBearerProvider
import org.tatrman.automation.identity.CallerVerifier
import org.tatrman.mcp.identity.HttpJwksKeySource
import org.tatrman.mcp.identity.JwksBearerVerifier
import org.tatrman.automation.identity.RoleDecl
import org.tatrman.automation.identity.TestRealm
import java.time.Instant
import kotlin.io.path.readText
import kotlin.io.path.writeText

/** The approvals seed: 404 unless AUTOMATION_DEV_ROUTES=true, 403 without role.ops, and through the same approve(). */
class DevRoutesSpec :
    StringSpec({
        val realm = TestRealm()
        afterSpec { realm.close() }
        val bundle = BundleFixture.load()
        val written = mutableListOf<org.tatrman.automation.bundle.ApprovalRecord>()
        val book = ApprovalBook { it.also(written::add) }
        val now = { BundleFixture.clock.instant() }
        val recipe = "release_order"
        val fps =
            bundle.recipes
                .getValue(recipe)
                .recipe.fingerprints

        fun approval(kind: String) =
            """{"objectKind":"recipe","object":"$recipe","kind":"$kind",""" +
                """"fps":{"text":"${fps.text}","values":"${fps.values}"},"note":"seed"}"""

        suspend fun post(
            enabled: Boolean,
            token: String,
            path: String,
            body: String? = null,
            served: Bundle = bundle,
            user: String? = null,
            declaring: Bundle? = null,
        ): Pair<HttpStatusCode, String> {
            var answer: Pair<HttpStatusCode, String>? = null
            val approver = Approver({ served }, book, now)
            testApplication {
                application {
                    install(ContentNegotiation) { json() }
                    install(StatusPages) { installAutomationErrors() }
                    val keys = HttpJwksKeySource(realm.jwksUrl)
                    val callers = CallerVerifier(JwksBearerVerifier(keys, TestRealm.ISSUER, TestRealm.AUDIENCE))
                    install(Authentication) { AutomationBearerProvider.register(this, callers) }
                    val gate = RoleGate({ declaring }, callers)
                    routing { authenticate(AUTOMATION_AUTH) { devRoutes(enabled, gate, approver) { served } } }
                }
                val response =
                    client.post(path) {
                        bearerAuth(token)
                        user?.let { header(ON_BEHALF_OF, it) }
                        if (body != null) {
                            contentType(ContentType.Application.Json)
                            setBody(body)
                        }
                    }
                answer = response.status to response.bodyAsText()
            }
            return answer!!
        }

        "the approvals seed is 404 unless AUTOMATION_DEV_ROUTES=true, and 403 without role.ops; nothing is written" {
            written.clear()
            post(false, realm.person(roles = listOf("hartland-ops")), "/automation/dev/approvals", approval("values"))
                .first shouldBe HttpStatusCode.NotFound
            val (status, body) =
                post(
                    true,
                    realm.person(roles = listOf("hartland-sales-managers")),
                    "/automation/dev/approvals",
                    approval("values"),
                )
            status shouldBe HttpStatusCode.Forbidden
            Json.parseToJsonElement(body).jsonObject["error"]!!.jsonObject["code"] shouldBe JsonPrimitive("identity")
            written shouldBe emptyList()
        }

        "role.ops seeds an approval through approve(): 201 {id}, approver = the caller, the served toolchain recorded" {
            written.clear()
            val (status, body) =
                post(
                    true,
                    realm.person(username = "olga", roles = listOf("hartland-ops")),
                    "/automation/dev/approvals",
                    approval("values"),
                )
            status shouldBe HttpStatusCode.Created
            val record = written.single()
            Json.parseToJsonElement(body).jsonObject["id"] shouldBe JsonPrimitive(record.id)
            record.kind shouldBe "values"
            record.approver shouldBe "olga"
            record.note shouldBe "seed"
            record.toolchain shouldBe
                bundle.recipes
                    .getValue(recipe)
                    .manifest.toolchain
                    .ifBlank { null }
        }

        "through a client the person's role counts, and the approval is the person's" {
            written.clear()
            val chat = servedWith(CHAT)
            val path = "/automation/dev/approvals"

            suspend fun by(
                role: String,
                user: String,
            ) = post(
                true,
                realm.service("chat", listOf(role)),
                path,
                approval("values"),
                user = user,
                declaring = chat,
            ).first
            by("hartland-ops", realm.person("karel", listOf("other"))) shouldBe HttpStatusCode.Forbidden
            written shouldBe emptyList()
            by("other", realm.person("olga", listOf("hartland-ops"))) shouldBe HttpStatusCode.Created
            written.single().approver shouldBe "olga"
        }

        "what only a recipe's deployment holds is approved by the ops role of that deployment's world" {
            written.clear()
            val dir = WorkflowBundles.compiled().also { it.recipes() }
            dir.resolve("model/worlds/hero.ttrm").let { world ->
                val pick = "def deployment pick { recipe: release_payment_block, run_as: identity.automation_decider }"
                // The workflow's deployment holds the recipe too: here it goes, and its review with the recipe's route.
                world.writeText(
                    world
                        .readText()
                        .replace(
                            "workflow: release_blocked_order,\n        run_as",
                            "workflow: format_release,\n        run_as",
                        ).replace(",\n        review: { released: released_sample }", "")
                        .replaceFirst("    def grant {", "    $pick\n    def grant {"),
                )
            }
            val loaded = WorkflowBundles.load(dir)
            val hero = loaded.worlds.values.single()

            fun ops(group: String) = listOf(RoleDecl("ops", setOf(group), "keycloak_group"))
            val served =
                loaded.copy(
                    worlds =
                        mapOf(
                            hero.name to hero.copy(roles = ops("hero-ops")),
                            "other" to
                                hero.copy(name = "other", roles = ops("other-ops"), workflowDeployments = emptyList()),
                        ),
                )
            val text =
                loaded.pieces
                    .getValue("release_payment_block")
                    .manifest.fingerprints.text
            val recipeBody =
                """{"objectKind":"recipe","object":"release_payment_block","kind":"recipe","fps":{"text":"$text"}}"""

            // What the recipe uses is of its world as well.
            val ruleSet =
                """{"objectKind":"rule_set","object":"who_may_release","kind":"rule_set","fps":{"fp":"sha256:r1"}}"""

            suspend fun by(
                group: String,
                body: String,
            ) = post(true, realm.person(roles = listOf(group)), "/automation/dev/approvals", body, served).first
            for (body in listOf(recipeBody, ruleSet)) by("other-ops", body) shouldBe HttpStatusCode.Forbidden
            written shouldBe emptyList()
            for (body in listOf(recipeBody, ruleSet)) by("hero-ops", body) shouldBe HttpStatusCode.Created
            written.map { it.obj } shouldBe listOf("release_payment_block", "who_may_release")
        }

        "an LLM call is approved on the fingerprint its recipe was compiled with, and on no other" {
            written.clear()
            val loaded = WorkflowBundles.load(WorkflowBundles.compiledNow())
            val fp =
                loaded.pieces
                    .getValue("release_comment_block")
                    .manifest.uses
                    .single { it.kind == "llm_call" }
                    .fingerprint
            val approver = Approver({ loaded }, { it.also(written::add) }, { Instant.parse("2026-01-02T03:04:05Z") })

            fun approve(of: String) =
                approver.approve("llm_call", "order_remark_type", ApprovalFps(fp = of), "llm_call", "maya")
            shouldThrow<AutomationException> { approve("sha256:other") }.code shouldBe ErrorCode.RECIPE_STALE
            written shouldBe emptyList()
            approve(fp).fps shouldBe ApprovalFps(fp = fp)
            written.single().kind shouldBe "llm_call"
        }

        "a recipe approval of a recipe without a golden case is 409 golden-required (D-89, the same approve())" {
            written.clear()
            val noGolden = bundle.recipes.values.first { it.recipe.tests.isEmpty() }
            val f = noGolden.recipe.fingerprints
            val (status, body) =
                post(
                    true,
                    realm.person(roles = listOf("hartland-ops")),
                    "/automation/dev/approvals",
                    """{"objectKind":"recipe","object":"${noGolden.name}","kind":"recipe",""" +
                        """"fps":{"text":"${f.text}","values":"${f.values}"}}""",
                )
            status shouldBe HttpStatusCode.Conflict
            Json.parseToJsonElement(body).jsonObject["error"]!!.jsonObject["code"] shouldBe
                JsonPrimitive("golden-required")
            written shouldBe emptyList()
        }
    })
