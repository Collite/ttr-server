// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.pipeline.auth

import com.sun.net.httpserver.HttpServer
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import java.net.InetSocketAddress
import java.security.KeyPairGenerator
import java.security.interfaces.RSAPublicKey
import java.time.Duration
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

class HttpJwksProviderSpec :
    StringSpec({
        val generator = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }
        val original = generator.generateKeyPair().public as RSAPublicKey
        val rotated = generator.generateKeyPair().public as RSAPublicKey

        "caches a signing key and refreshes unknown keys at the rotation boundary" {
            LocalJwks(signingKeys("original", original)).use { endpoint ->
                val time = TestTimeSource()
                val keys = HttpJwksProvider(endpoint.uri, elapsedTime = time)
                endpoint.requests.get() shouldBe 0
                keys.key("original") shouldBe original
                keys.key("original") shouldBe original
                endpoint.reply.set(200 to signingKeys("rotated", rotated))
                time += 29.seconds
                keys.key("rotated") shouldBe null
                endpoint.requests.get() shouldBe 1
                time += 1.seconds
                keys.key("rotated") shouldBe rotated
                endpoint.requests.get() shouldBe 2
                keys.key("original") shouldBe null
            }
        }

        "refuses encryption keys and unavailable JWKS and bounds retry attempts" {
            LocalJwks(signingKeys("enc", original, use = "enc")).use { endpoint ->
                val time = TestTimeSource()
                val keys = HttpJwksProvider(endpoint.uri, elapsedTime = time)
                keys.key("enc") shouldBe null
                endpoint.reply.set(503 to "")
                time += 30.seconds
                keys.key("missing") shouldBe null
                keys.key("also-missing") shouldBe null
                endpoint.requests.get() shouldBe 2
            }
        }

        "failed refresh leaves a still-usable cached signing key intact" {
            LocalJwks(signingKeys("original", original)).use { endpoint ->
                val time = TestTimeSource()
                val keys = HttpJwksProvider(endpoint.uri, elapsedTime = time)
                keys.key("original") shouldBe original
                endpoint.reply.set(200 to "malformed")
                time += 30.seconds
                keys.key("unknown") shouldBe null
                keys.key("original") shouldBe original
                endpoint.requests.get() shouldBe 2
            }
        }

        "expires a cached key by elapsed time when a maximum age is configured" {
            LocalJwks(signingKeys("original", original)).use { endpoint ->
                val time = TestTimeSource()
                val keys =
                    HttpJwksProvider(
                        endpoint.uri,
                        minRefreshInterval = Duration.ofSeconds(1),
                        elapsedTime = time,
                        maxKeyAge = Duration.ofSeconds(3),
                    )
                keys.key("original") shouldBe original
                endpoint.reply.set(503 to "")
                time += 2.seconds
                keys.key("original") shouldBe original
                time += 1.seconds
                keys.key("original") shouldBe null
                endpoint.requests.get() shouldBe 2
            }
        }
    })

private class LocalJwks(
    initialResponse: String,
) : AutoCloseable {
    val reply = AtomicReference(200 to initialResponse)
    val requests = AtomicInteger()

    private val listener =
        HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/keys") { exchange ->
                exchange.use {
                    requests.incrementAndGet()
                    val (status, body) = reply.get()
                    val bytes = body.toByteArray()
                    exchange.sendResponseHeaders(status, bytes.size.toLong())
                    exchange.responseBody.write(bytes)
                }
            }
            start()
        }

    val uri: String get() = "http://127.0.0.1:${listener.address.port}/keys"

    override fun close() {
        listener.stop(0)
    }
}

private fun signingKeys(
    kid: String,
    key: RSAPublicKey,
    use: String = "sig",
): String {
    val encoder = Base64.getUrlEncoder().withoutPadding()
    val modulus = encoder.encodeToString(key.modulus.toByteArray())
    val exponent = encoder.encodeToString(key.publicExponent.toByteArray())
    return """{"keys":[{"kid":"$kid","kty":"RSA","use":"$use","n":"$modulus","e":"$exponent"}]}"""
}
