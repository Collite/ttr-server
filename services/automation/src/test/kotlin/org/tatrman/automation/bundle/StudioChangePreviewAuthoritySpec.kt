// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.bundle

import com.sun.net.httpserver.HttpServer
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import kotlinx.serialization.json.*
import org.tatrman.automation.api.AutomationException
import org.tatrman.automation.api.ErrorCode
import java.net.InetSocketAddress
import java.net.URI
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicReference

class StudioChangePreviewAuthoritySpec :
    StringSpec({
        "the callback sends only a dedicated bearer and the verified person and rejects binding drift" {
            val person = PreviewPerson("https://issuer.test", "creator")
            val proof =
                ChangePreviewProof(
                    "00000000-0000-0000-0000-000000000001",
                    "17",
                    "refs/heads/model/creator/1",
                    "a".repeat(40),
                    1,
                )
            val reply = AtomicReference(200 to Json.encodeToString(proof))
            val requests = LinkedBlockingQueue<Triple<String, String?, JsonObject>>()
            val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
            val path = "/internal/change-preview/authorize"
            server.createContext(path) { call ->
                call.use {
                    requests.add(
                        Triple(
                            call.requestMethod,
                            call.requestHeaders.getFirst("Authorization"),
                            Json.parseToJsonElement(call.requestBody.readBytes().decodeToString()).jsonObject,
                        ),
                    )
                    val (status, body) = reply.get()
                    val bytes = body.encodeToByteArray()
                    call.sendResponseHeaders(status, bytes.size.toLong())
                    call.responseBody.write(bytes)
                }
            }
            server.start()
            try {
                val authority =
                    StudioChangePreviewAuthority(
                        URI.create("http://127.0.0.1:" + server.address.port + path),
                        "17",
                        { "synthetic-dedicated-bearer" },
                    )
                authority.authorize(person, proof.fullRef, null) shouldBe proof
                val (method, token, body) = requests.remove()
                method shouldBe "POST"
                token shouldBe "Bearer synthetic-dedicated-bearer"
                body shouldBe
                    buildJsonObject {
                        put("repositoryId", proof.repositoryId)
                        put("fullRef", proof.fullRef)
                        put("person", Json.encodeToJsonElement(person))
                    }

                authority.authorize(person, proof.fullRef, proof) shouldBe proof
                requests.remove().third shouldBe
                    JsonObject(
                        body +
                            mapOf(
                                "expectedHead" to JsonPrimitive(proof.head),
                                "expectedChangeId" to JsonPrimitive(proof.changeId),
                                "expectedRevision" to JsonPrimitive(1),
                            ),
                    )
                reply.set(200 to Json.encodeToString(proof.copy(entitlementRevision = 2)))
                shouldThrow<AutomationException> {
                    authority.authorize(person, proof.fullRef, proof)
                }.code shouldBe ErrorCode.CHANGE_HEAD_CHANGED
                reply.set(200 to Json.encodeToString(proof.copy(repositoryId = "18")))
                shouldThrow<AutomationException> {
                    authority.authorize(person, proof.fullRef, null)
                }.code shouldBe ErrorCode.CHANGE_AUTHORITY_UNAVAILABLE

                for ((status, code) in mapOf(
                    403 to ErrorCode.REFRESH_FORBIDDEN,
                    409 to ErrorCode.CHANGE_HEAD_CHANGED,
                    401 to ErrorCode.CHANGE_AUTHORITY_UNAVAILABLE,
                    503 to ErrorCode.CHANGE_AUTHORITY_UNAVAILABLE,
                    302 to ErrorCode.CHANGE_AUTHORITY_UNAVAILABLE,
                )) {
                    reply.set(status to "{}")
                    shouldThrow<AutomationException> { authority.authorize(person, proof.fullRef, proof) }.code shouldBe
                        code
                }
            } finally {
                server.stop(0)
            }
        }
    })
