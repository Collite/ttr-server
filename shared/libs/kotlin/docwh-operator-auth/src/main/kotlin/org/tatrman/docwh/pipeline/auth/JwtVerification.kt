// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.pipeline.auth

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.security.PublicKey
import java.security.Signature
import java.util.Base64

fun interface JwksProvider {
    fun key(kid: String): PublicKey?
}

fun interface JwtSignatureVerifier {
    fun verify(
        token: String,
        nowEpochSeconds: Long,
    ): JsonObject?
}

/** Verify an RS256 access token before exposing its claims. */
class RsaJwksSignatureVerifier(
    private val provider: JwksProvider,
    private val issuer: String? = null,
    private val audience: String? = null,
) : JwtSignatureVerifier {
    override fun verify(
        token: String,
        nowEpochSeconds: Long,
    ): JsonObject? =
        runCatching {
            val parts = token.split('.')
            if (parts.size != 3) return null
            val (encodedHeader, encodedClaims, encodedSignature) = parts
            val header = decodeJwtObject(encodedHeader)
            if (header.claim("alg") != "RS256") return null
            val key = header.claim("kid")?.let(provider::key) ?: return null
            val signature = Signature.getInstance("SHA256withRSA")
            signature.initVerify(key)
            signature.update("$encodedHeader.$encodedClaims".toByteArray(Charsets.US_ASCII))
            if (!signature.verify(decodeBase64Url(encodedSignature))) return null

            val claims = decodeJwtObject(encodedClaims)
            val expiration = claims["exp"]?.jsonPrimitive?.longOrNull ?: return null
            if (expiration <= nowEpochSeconds || (issuer != null && claims.claim("iss") != issuer)) return null
            if (audience != null && !includesAudience(claims, audience)) return null
            claims
        }.getOrNull()

    private fun includesAudience(
        claims: JsonObject,
        expected: String,
    ): Boolean =
        when (val value = claims["aud"]) {
            is JsonPrimitive -> value.contentOrNull == expected
            is JsonArray -> value.any { it.jsonPrimitive.contentOrNull == expected }
            else -> false
        }
}

internal fun decodeBase64Url(value: String): ByteArray = Base64.getUrlDecoder().decode(value)

internal fun decodeJwtObject(value: String): JsonObject =
    Json.parseToJsonElement(decodeBase64Url(value).decodeToString()).jsonObject

internal fun JsonObject.claim(name: String): String? = this[name]?.jsonPrimitive?.contentOrNull
