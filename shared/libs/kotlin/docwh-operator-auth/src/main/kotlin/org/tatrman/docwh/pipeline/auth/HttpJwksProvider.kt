// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.pipeline.auth

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import java.math.BigInteger
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.security.KeyFactory
import java.security.PublicKey
import java.security.spec.RSAPublicKeySpec
import java.time.Duration
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlin.time.toKotlinDuration

/** Cache signing keys by kid and bound refresh attempts on a cache miss. */
class HttpJwksProvider(
    private val jwksUri: String,
    private val http: HttpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build(),
    private val minRefreshInterval: Duration = Duration.ofSeconds(30),
    private val elapsedTime: TimeSource = TimeSource.Monotonic,
    private val maxKeyAge: Duration? = null,
) : JwksProvider {
    private data class Keys(
        val byId: Map<String, PublicKey>,
        val loaded: TimeMark,
    )

    @Volatile
    private var keys: Keys? = null

    private var lastAttempt: TimeMark? = null

    init {
        require(maxKeyAge == null || (!maxKeyAge.isZero && maxKeyAge >= minRefreshInterval)) {
            "Maximum JWKS key age must cover the refresh interval"
        }
    }

    override fun key(kid: String): PublicKey? = cachedKey(kid) ?: refreshKey(kid)

    private fun cachedKey(kid: String): PublicKey? {
        val cached = keys ?: return null
        if (maxKeyAge != null && cached.loaded.elapsedNow() >= maxKeyAge.toKotlinDuration()) return null
        return cached.byId[kid]
    }

    @Synchronized
    private fun refreshKey(kid: String): PublicKey? {
        cachedKey(kid)?.let { return it }
        if (lastAttempt?.elapsedNow()?.let { it < minRefreshInterval.toKotlinDuration() } == true) return null

        lastAttempt = elapsedTime.markNow()
        val replacement = fetch() ?: return cachedKey(kid)
        keys = Keys(replacement, elapsedTime.markNow())
        return replacement[kid]
    }

    private fun fetch(): Map<String, PublicKey>? =
        try {
            val request =
                HttpRequest
                    .newBuilder(URI.create(jwksUri))
                    .timeout(Duration.ofSeconds(5))
                    .GET()
                    .build()
            val response = http.send(request, HttpResponse.BodyHandlers.ofString())
            if (response.statusCode() in 200..299) parseKeys(response.body()) else null
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            null
        } catch (_: Exception) {
            null
        }

    private fun parseKeys(document: String): Map<String, PublicKey> {
        val entries =
            Json
                .parseToJsonElement(document)
                .jsonObject["keys"]
                ?.jsonArray
                .orEmpty()
        return buildMap {
            for (entry in entries) {
                val jwk = entry.jsonObject
                if (jwk.claim("kty") != "RSA" || jwk.claim("use") !in setOf(null, "sig")) continue
                val kid = jwk.claim("kid") ?: continue
                val modulus = jwk.claim("n") ?: continue
                val exponent = jwk.claim("e") ?: continue
                val key = runCatching { rsaKey(modulus, exponent) }.getOrNull() ?: continue
                put(kid, key)
            }
        }
    }

    private fun rsaKey(
        modulus: String,
        exponent: String,
    ): PublicKey {
        val spec = RSAPublicKeySpec(BigInteger(1, decodeBase64Url(modulus)), BigInteger(1, decodeBase64Url(exponent)))
        return KeyFactory.getInstance("RSA").generatePublic(spec)
    }
}
