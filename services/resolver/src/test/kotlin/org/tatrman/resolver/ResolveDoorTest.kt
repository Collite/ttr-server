// SPDX-License-Identifier: Apache-2.0
package org.tatrman.resolver

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequest
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequestParams
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.tatrman.mcp.identity.IdentityPolicy
import org.tatrman.nlp.v1.AnalyzeResponse
import org.tatrman.resolver.mcp.ResolveDoor
import org.tatrman.resolver.mcp.ResolveDoorHandler
import org.tatrman.resolver.mcp.installResolveDoor
import org.tatrman.resolver.pipeline.KernelPickException
import org.tatrman.resolver.token.ResumeTokenException
import org.tatrman.resolver.v1.AwaitingClarification
import org.tatrman.resolver.v1.Capabilities
import org.tatrman.resolver.v1.Option
import org.tatrman.resolver.v1.ResolveRequest
import org.tatrman.resolver.v1.ResolveResponse
import org.tatrman.resolver.v1.Resolution
import shared.ktor.mcp.installMcpRequestHeaders
import shared.ktor.mcp.safeMcpTool
import java.util.Base64

/**
 * RG-P6.S1.T1 — the `resolve.bind:v1` door contract, driven at the handler seam
 * with a fake `resolve` fn (real proto responses, ZERO LLM / upstreams). Asserts:
 * a fresh question returns bindings + the `parse` passthrough (F-T1) + the
 * `capabilities` echo (F-T3); a clarification carries options + an opaque
 * resume_token that round-trips through a SECOND tool call and marshals into a
 * resume request; and H-2 fail-closed — a call with no identity is refused before
 * any resolution work, and a token/user_id spoof is refused.
 */
class ResolveDoorTest :
    StringSpec({

        // A fake core: records requests and answers by shape (fresh vs resume;
        // an ambiguous "QT" text yields a clarification). No signing — the door
        // only passes the opaque token through; token crypto is ResumeTokenTest's job.
        class FakeCore {
            val requests = mutableListOf<ResolveRequest>()

            suspend fun resolve(request: ResolveRequest): ResolveResponse {
                requests += request
                return when {
                    request.hasResume() ->
                        ResolveResponse
                            .newBuilder()
                            .setResolution(
                                Resolution.newBuilder().setConfidence(1.0).setRationale("resumed via signed pin"),
                            ).setTraceId("t-resume")
                            .build()
                    request.fresh.text.contains("QT") ->
                        ResolveResponse
                            .newBuilder()
                            .setAwaiting(
                                AwaitingClarification
                                    .newBuilder()
                                    .addOptions(Option.newBuilder().setId("M:qt-orlak").setLabel("QT ORLAK"))
                                    .addOptions(Option.newBuilder().setId("M:qt-belus").setLabel("QT BELUS"))
                                    .setResumeToken("tok-abc"),
                            ).setCapabilities(Capabilities.newBuilder().setFuzzyReady(true))
                            .build()
                    else ->
                        ResolveResponse
                            .newBuilder()
                            .setParse(AnalyzeResponse.newBuilder().setLanguage("cs"))
                            .setResolution(
                                Resolution.newBuilder().setConfidence(0.9).setRationale("deterministic bind: 1 domain"),
                            ).setCapabilities(Capabilities.newBuilder().setLanguage("cs").setFuzzyReady(true))
                            .setTraceId("t-fresh")
                            .build()
                }
            }
        }

        fun unsignedJwt(username: String): String {
            val enc = Base64.getUrlEncoder().withoutPadding()
            val header = enc.encodeToString("""{"alg":"none","typ":"JWT"}""".toByteArray())
            val payload = enc.encodeToString("""{"preferred_username":"$username"}""".toByteArray())
            return "$header.$payload.sig"
        }

        fun args(vararg pairs: Pair<String, String>): JsonObject =
            buildJsonObject { pairs.forEach { (k, v) -> put(k, v) } }

        fun JsonObject.child(key: String): JsonObject = this[key]!!.jsonObject

        fun JsonObject.string(key: String): String = this[key]!!.jsonPrimitive.content

        "concurrent HTTP calls on one session keep their caller subjects separate" {
            val arrived = Channel<String>(2)
            val release = CompletableDeferred<Unit>()
            val door =
                ResolveDoor { request ->
                    arrived.send(request.callerSubject)
                    release.await()
                    ResolveResponse
                        .newBuilder()
                        .setResolution(Resolution.newBuilder().setRationale(request.callerSubject))
                        .build()
                }

            testApplication {
                application {
                    installMcpRequestHeaders()
                    installResolveDoor(door, ResolveDoorHandler(door, requireIdentity = true))
                }

                suspend fun postRpc(
                    payload: String,
                    session: String? = null,
                    user: String? = null,
                ) = client.post("/mcp") {
                    contentType(ContentType.Application.Json)
                    header("Host", "localhost")
                    header("Accept", "application/json, text/event-stream")
                    session?.let { header("Mcp-Session-Id", it) }
                    user?.let { header("Authorization", "Bearer ${unsignedJwt(it)}") }
                    setBody(payload)
                }

                val initialized =
                    postRpc(
                        """
                        {"jsonrpc":"2.0","id":1,"method":"initialize","params":{
                         "protocolVersion":"2025-11-25","capabilities":{},"clientInfo":{"name":"test","version":"0"}
                        }}
                        """.trimIndent(),
                    )
                initialized.status shouldBe HttpStatusCode.OK
                val session = requireNotNull(initialized.headers["Mcp-Session-Id"])
                val notification = """{"jsonrpc":"2.0","method":"notifications/initialized"}"""
                postRpc(notification, session).status shouldBe HttpStatusCode.Accepted

                fun callPayload(id: Int) =
                    """
                    {"jsonrpc":"2.0","id":$id,"method":"tools/call","params":{
                     "name":"resolve.bind:v1","arguments":{"conversation_id":"c-$id","text":"fixture"}
                    }}
                    """.trimIndent()

                withTimeout(5_000) {
                    val alice = async { postRpc(callPayload(2), session, "alice").bodyAsText() }
                    val bob = async { postRpc(callPayload(3), session, "bob").bodyAsText() }
                    setOf(arrived.receive(), arrived.receive()) shouldBe setOf("alice", "bob")
                    release.complete(Unit)
                    alice.await() shouldContain "alice"
                    bob.await() shouldContain "bob"
                    postRpc(callPayload(4), session).bodyAsText() shouldContain "missing_user_identity"
                }
            }
        }

        "fresh question → resolution with the parse passthrough (F-T1) and capabilities echo (F-T3)" {
            val core = FakeCore()
            val handler = ResolveDoorHandler(ResolveDoor(core::resolve), requireIdentity = false)

            val result = runBlocking { handler.handle(args("conversation_id" to "c-1", "text" to "kolik"), null, null) }

            result.isError shouldBe false
            val sc = result.structuredContent.shouldNotBeNull()
            sc.containsKey("resolution").shouldBeTrue()
            sc.containsKey("parse").shouldBeTrue() // E-T1 / F-T1 passthrough
            sc.containsKey("capabilities").shouldBeTrue() // F-T3 honest echo
            sc.child("resolution").string("rationale") shouldBe "deterministic bind: 1 domain"
            core.requests
                .single()
                .fresh.text shouldBe "kolik"
        }

        "missing conversation_id is an INVALID_ARGUMENT error (never a resolve)" {
            val core = FakeCore()
            val handler = ResolveDoorHandler(ResolveDoor(core::resolve), requireIdentity = false)

            val result = runBlocking { handler.handle(args("text" to "kolik"), null, null) }

            result.isError shouldBe true
            result.structuredContent.shouldNotBeNull().string("errorCode") shouldBe "INVALID_ARGUMENT"
            core.requests.isEmpty().shouldBeTrue()
        }

        "clarification carries options + an opaque resume_token that round-trips through a second call" {
            val core = FakeCore()
            val handler = ResolveDoorHandler(ResolveDoor(core::resolve), requireIdentity = false)

            // Call 1: an ambiguous span → AwaitingClarification with a resume token.
            val first = runBlocking { handler.handle(args("conversation_id" to "c-1", "text" to "za QT"), null, null) }
            first.isError shouldBe false
            val awaiting = first.structuredContent.shouldNotBeNull().child("awaiting")
            awaiting.string("resumeToken") shouldBe "tok-abc"
            val token = awaiting.string("resumeToken")

            // Call 2: resume with the opaque token + a chosen option id → pin binding.
            val second =
                runBlocking {
                    handler.handle(
                        args("conversation_id" to "c-1", "resume_token" to token, "selected_option_id" to "M:qt-orlak"),
                        null,
                        null,
                    )
                }
            second.isError shouldBe false
            second.structuredContent
                .shouldNotBeNull()
                .child("resolution")
                .string("rationale") shouldBe
                "resumed via signed pin"
            // The door marshalled the resume oneof faithfully.
            val resumeReq = core.requests.last()
            resumeReq.hasResume().shouldBeTrue()
            resumeReq.resume.token shouldBe "tok-abc"
            resumeReq.resume.selectedOptionId shouldBe "M:qt-orlak"
        }

        "resume without selected_option_id is an INVALID_ARGUMENT error" {
            val core = FakeCore()
            val handler = ResolveDoorHandler(ResolveDoor(core::resolve), requireIdentity = false)

            val result =
                runBlocking {
                    handler.handle(
                        args("conversation_id" to "c-1", "resume_token" to "tok-abc"),
                        null,
                        null,
                    )
                }

            result.isError shouldBe true
            result.structuredContent.shouldNotBeNull().string("errorCode") shouldBe "INVALID_ARGUMENT"
            core.requests.isEmpty().shouldBeTrue()
        }

        "H-2 fail-closed: a call with no identity is refused before any resolution work" {
            val core = FakeCore()
            val handler = ResolveDoorHandler(ResolveDoor(core::resolve), requireIdentity = true)

            val result = runBlocking { handler.handle(args("conversation_id" to "c-1", "text" to "kolik"), null, null) }

            result.isError shouldBe true
            result.structuredContent.shouldNotBeNull().string("errorCode") shouldBe "missing_user_identity"
            core.requests.isEmpty().shouldBeTrue() // never reached the core
        }

        "a resume that the core refuses keeps its words, and one that could not be asked has none of the cause" {
            val refused = ResumeTokenException("resume token was issued to a different caller than the one resuming it")
            val answered = KernelPickException(false, "„May“: chrono did not ground 'd1' — UNGROUNDABLE")
            val unasked = KernelPickException(true, "chrono could not be asked — UNAVAILABLE: chrono.internal:7120")

            suspend fun resume(failure: Exception): CallToolResult =
                safeMcpTool("resolve.bind:v1", 5_000) { ResolveDoor { throw failure }.call(it.arguments) }(
                    CallToolRequest(
                        CallToolRequestParams(
                            "resolve.bind:v1",
                            args("conversation_id" to "c1", "resume_token" to "t", "selected_option_id" to "d1"),
                        ),
                    ),
                )

            fun CallToolResult.said(key: String) = structuredContent.shouldNotBeNull().string(key)

            fun CallToolResult.text() = (content.single() as TextContent).text

            val token = resume(refused)
            token.isError shouldBe true
            token.said("errorCode") shouldBe "RG-RES-002"
            token.text() shouldBe refused.message // what gRPC says, and no more

            val pick = resume(answered)
            pick.isError shouldBe true
            pick.said("errorCode") shouldBe "EXECUTION_ERROR"
            pick.text() shouldBe answered.reason

            val later = resume(unasked)
            later.isError shouldBe true
            later.said("errorCode") shouldBe "EXECUTION_ERROR"
            later.said("error") shouldBe "The chosen option could not be checked just now. Try the same call again."
            later.text() shouldContain later.said("number")
            later.toString() shouldNotContain "chrono.internal"
        }

        "a valid OBO bearer is allowed through the secured door" {
            val core = FakeCore()
            val handler = ResolveDoorHandler(ResolveDoor(core::resolve), requireIdentity = true)

            val result =
                runBlocking {
                    handler.handle(
                        args("conversation_id" to "c-1", "text" to "kolik"),
                        "Bearer ${unsignedJwt("alice")}",
                        null,
                    )
                }

            result.isError shouldBe false
            result.structuredContent
                .shouldNotBeNull()
                .containsKey("resolution")
                .shouldBeTrue()
        }

        "a token/user_id spoof is refused (identity_conflict), never resolved" {
            val core = FakeCore()
            val handler = ResolveDoorHandler(ResolveDoor(core::resolve), requireIdentity = true)

            val result =
                runBlocking {
                    handler.handle(
                        args("conversation_id" to "c-1", "text" to "kolik", "user_id" to "bob"),
                        "Bearer ${unsignedJwt("alice")}",
                        null,
                    )
                }

            result.isError shouldBe true
            result.structuredContent.shouldNotBeNull().string("errorCode") shouldBe "identity_conflict"
            core.requests.isEmpty().shouldBeTrue()
        }

        // RG-P6 review A: under TOKEN_ONLY a caller-supplied user_id (even `admin:`) is
        // NOT an identity — it can neither satisfy require-identity nor reach the core.
        "TOKEN_ONLY door: a user_id-only call is refused and never reaches the core" {
            val core = FakeCore()
            val handler =
                ResolveDoorHandler(
                    ResolveDoor(core::resolve),
                    requireIdentity = true,
                    policy = IdentityPolicy.TOKEN_ONLY,
                )

            val result =
                runBlocking {
                    handler.handle(
                        args("conversation_id" to "c-1", "text" to "kolik", "user_id" to "admin:root"),
                        null,
                        null,
                    )
                }

            result.isError shouldBe true
            result.structuredContent.shouldNotBeNull().string("errorCode") shouldBe "missing_user_identity"
            core.requests.isEmpty().shouldBeTrue()
        }

        // RG-P6 review C (wiring): the gate's resolved subject is stamped on the request
        // so the pipeline can sign+re-check it on a resume token.
        "the resolved OBO subject is threaded into the request as caller_subject" {
            val core = FakeCore()
            val handler = ResolveDoorHandler(ResolveDoor(core::resolve), requireIdentity = true)

            runBlocking {
                handler.handle(
                    args("conversation_id" to "c-1", "text" to "kolik"),
                    "Bearer ${unsignedJwt("alice")}",
                    null,
                )
            }

            core.requests.single().callerSubject shouldBe "alice"
        }
    })
