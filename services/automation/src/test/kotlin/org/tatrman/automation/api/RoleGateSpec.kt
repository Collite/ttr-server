// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.api

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.header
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
import io.mockk.clearMocks
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.tatrman.automation.bundle.BundleFixture
import org.tatrman.automation.bundle.Bundles
import org.tatrman.automation.bundle.RefreshOutcome
import org.tatrman.automation.config.OpsConfig
import org.tatrman.automation.identity.AUTOMATION_AUTH
import org.tatrman.automation.identity.AutomationBearerProvider
import org.tatrman.automation.identity.CallerVerifier
import org.tatrman.automation.identity.TestRealm
import org.tatrman.automation.journal.Pause
import org.tatrman.automation.journal.PauseState
import org.tatrman.automation.ledger.Ledger
import org.tatrman.automation.protocol.ProtocolDocument
import org.tatrman.automation.protocol.ProtocolRecorder
import org.tatrman.automation.workflow.Instances
import org.tatrman.automation.workflow.Reviews
import org.tatrman.automation.workflow.RunCases
import org.tatrman.automation.workflow.WhyNot
import org.tatrman.mcp.identity.HttpJwksKeySource
import org.tatrman.mcp.identity.JwksBearerVerifier
import java.time.Instant
import java.util.UUID

/** Every route that asks a role, against everybody who can ask: whose role it is that counts. */
class RoleGateSpec :
    StringSpec({
        val realm = TestRealm()
        afterSpec { realm.close() }
        val served = servedWith(CHAT)
        val run = UUID.randomUUID()
        val nothing = JsonObject(emptyMap())

        val bundles = mockk<Bundles>()
        val pause = mockk<Pause>()
        val ledger = mockk<Ledger>()
        val why = mockk<WhyNot>()
        val cases = mockk<RunCases>()
        val instances = mockk<Instances>()
        val reviews = mockk<Reviews>()
        beforeEach {
            clearMocks(bundles, pause, ledger, why, cases, instances, reviews)
            every { bundles.served } returns served
            every { bundles.serves(any()) } returns true
            coEvery { bundles.refresh(any(), any()) } returns RefreshOutcome(served, changed = false)
            every { pause.state() } returns PauseState(paused = false, static = false)
            every { pause.set(any(), any(), any()) } returns PauseState(paused = true, static = false)
            every { ledger.isProtocolGetExpired(run) } returns false
            every { ledger.readProtocol(run) } returns ProtocolDocument(run.toString(), emptyMap(), "protocol/v2")
            every { why.of(run, "decide", "{}") } returns nothing
            every { why.isTrialOf(any(), any(), any()) } returns false
            every { cases.of(run) } returns "{}"
            every { cases.isTrialOf(any(), any(), any()) } returns false
            every { instances.page(any(), any(), any()) } returns nothing
            every { instances.of(run) } returns nothing
            every { reviews.page(any(), any(), any()) } returns nothing
            every { reviews.judge(any(), any(), any(), any()) } returns nothing
        }

        /** Each with what it answers a person without the role, and a client that asks for such a person. */
        class Asked(
            val path: String,
            val refused: String = "403 identity",
            val refusedForAPerson: String = refused,
            val method: HttpMethod = HttpMethod.Get,
            val body: String? = null,
            /** What a client gets that has the role and asks for nobody. */
            val forAClient: String = "200",
        )
        val routes =
            listOf(
                Asked("/automation/pause"),
                Asked("/automation/pause", method = HttpMethod.Put, body = """{"paused": true}"""),
                Asked("/automation/runs/$run/protocol"),
                Asked("/automation/runs/$run/steps/decide/why?key=%7B%7D", refusedForAPerson = "404 request_unknown"),
                Asked("/automation/requests/$run/case", refusedForAPerson = "404 request_unknown"),
                Asked("/automation/ops/package.ttrm"),
                Asked("/automation/ops/policies.conf"),
                Asked("/automation/refresh", refused = "403 refresh-forbidden", method = HttpMethod.Post),
                Asked("/automation/workflows/release_order/graph"),
                Asked("/automation/rule-sets/block_state/table"),
                Asked("/automation/instances"),
                Asked("/automation/instances/$run"),
                Asked("/automation/reviews"),
                Asked(
                    "/automation/reviews/$run",
                    method = HttpMethod.Post,
                    body = """{"verdict": "confirmed"}""",
                    // A verdict says that a person has looked.
                    forAClient = "403 identity",
                ),
            )

        /** The status, and the code of an error. */
        fun ask(
            route: Asked,
            token: String,
            user: String?,
            reviewRoles: Set<String> = setOf("ops"),
        ): String {
            lateinit var answer: String
            testApplication {
                application {
                    install(ContentNegotiation) { json() }
                    install(StatusPages) {
                        installAutomationErrors()
                        installRequestErrors()
                    }
                    val keys = HttpJwksKeySource(realm.jwksUrl)
                    val verifier = CallerVerifier(JwksBearerVerifier(keys, issuer = TestRealm.ISSUER))
                    install(Authentication) { AutomationBearerProvider.register(this, verifier) }
                    val gate = RoleGate({ served }, verifier)
                    val roles = setOf("ops")
                    val readers = DecisionReaders(roles, gate)
                    val protocol = ProtocolRecorder(ledger)
                    routing {
                        authenticate(AUTOMATION_AUTH) {
                            pauseRoutes(pause, roles, gate)
                            protocolRoutes(protocol, roles, gate)
                            whyRoutes(why, protocol, readers)
                            caseRoutes(cases, protocol, readers)
                            opsRoutes(OpsConfig(roles, readerSubjects = setOf("sub-reader")), gate)
                            val pieces = PieceReaders(bundles, mockk(), roles, gate, readers)
                            graphRoutes(pieces)
                            ruleTableRoutes(pieces)
                            instanceRoutes(instances, roles, gate)
                            reviewRoutes(reviews, reviewRoles, gate)
                            descriptorRoutes(BundleFixture.sources(bundles, refreshRoles = roles, gate = gate))
                        }
                    }
                }
                val got =
                    client.request(route.path) {
                        method = route.method
                        bearerAuth(token)
                        user?.let { header(ON_BEHALF_OF, it) }
                        route.body?.let(::setBody)
                    }
                val code =
                    if (got.status.value < 400) {
                        null
                    } else {
                        val error = Json.parseToJsonElement(got.bodyAsText()).jsonObject["error"]
                        error
                            ?.jsonObject
                            ?.get("code")
                            ?.jsonPrimitive
                            ?.content
                    }
                answer = listOfNotNull(got.status.value, code).joinToString(" ")
            }
            return answer
        }

        val olga = realm.person("olga", listOf("ops"))
        val karel = realm.person("karel", listOf("other"))

        fun client(
            id: String,
            role: String,
        ) = realm.service(id, listOf(role))

        "without a person the caller's own role counts, and with one the person's alone" {
            for (route in routes) {
                withClue("${route.method.value} ${route.path}") {
                    ask(route, olga, null) shouldBe "200"
                    ask(route, client("chat", "ops"), null) shouldBe route.forAClient
                    ask(route, client("chat", "other"), olga) shouldBe "200"
                    ask(route, karel, null) shouldBe route.refused
                    ask(route, client("chat", "other"), null) shouldBe route.refused
                    ask(route, client("chat", "ops"), karel) shouldBe route.refusedForAPerson
                }
            }
        }

        "who may not ask for a person is refused, whatever the roles of the two are" {
            val old = realm.person("olga", listOf("ops"), expiresAt = Instant.now().minusSeconds(600))
            for (route in routes) {
                withClue("${route.method.value} ${route.path}") {
                    ask(route, client("process-engine", "ops"), olga) shouldBe "403 impersonation_not_allowed"
                    ask(route, client("shy", "ops"), olga) shouldBe "403 client_unknown"
                    ask(route, client("chat", "ops"), client("chat", "ops")) shouldBe "403 user_not_allowed"
                    ask(route, client("chat", "ops"), old) shouldBe "401 unauthenticated"
                }
            }
        }

        "what a person does through a client is theirs: the pause has their name, and the refresh is for them" {
            val put = routes.first { it.method == HttpMethod.Put }
            ask(put, client("chat", "other"), olga) shouldBe "200"
            verify { pause.set(true, null, "olga") }
            ask(routes.first { it.method == HttpMethod.Post }, client("chat", "other"), olga) shouldBe "200"
            coVerify { bundles.refresh(null, match { it.sub == "sub-olga" && it.principal == "olga" }) }
        }

        "who reviews is a role of its own: it opens the reviews alone, and no other role opens them" {
            val (own, others) = routes.partition { "/reviews" in it.path }
            own.size shouldBe 2
            val rita = realm.person("rita", listOf("reviewers"))
            for (route in own) {
                withClue("${route.method.value} ${route.path}") {
                    ask(route, rita, null, setOf("reviewers")) shouldBe "200"
                    ask(route, client("chat", "other"), rita, setOf("reviewers")) shouldBe "200"
                    ask(route, olga, null, setOf("reviewers")) shouldBe "403 identity"
                    withClue("nobody has the role") { ask(route, olga, null, emptySet()) shouldBe "403 identity" }
                }
            }
            for (route in others) {
                withClue("${route.method.value} ${route.path}") {
                    ask(route, rita, null, setOf("reviewers")) shouldBe route.refused
                }
            }
        }

        "a verdict is the person's, by what the realm calls them, with their own token and through a client" {
            val post = routes.single { it.body == """{"verdict": "confirmed"}""" }
            ask(post, olga, null) shouldBe "200"
            ask(post, client("chat", "other"), olga) shouldBe "200"
            val person = Reviews.Reviewer("olga", TestRealm.ISSUER, "sub-olga")
            verify(exactly = 2) { reviews.judge(run, Reviews.Verdict.CONFIRMED, null, person) }
        }

        "a service that the installation names reads the operators' package as itself, also when it asks for somebody" {
            val named = realm.service("reader", listOf("other"))
            for (route in routes.filter { "/ops/" in it.path }) {
                ask(route, named, null) shouldBe "200"
                ask(route, named, karel) shouldBe "200"
            }
        }
    })
