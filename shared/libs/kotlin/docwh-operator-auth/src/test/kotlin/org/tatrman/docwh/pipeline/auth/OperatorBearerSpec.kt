// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.pipeline.auth

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.Signature
import java.time.Instant
import java.util.Base64

private const val ISSUER = "https://issuer.example.invalid"
private const val AUDIENCE = "fixture-operator"
private const val NOW = 2000L

class OperatorBearerSpec :
    StringSpec({
        val generator = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }
        val signer = generator.generateKeyPair()
        val alternate = generator.generateKeyPair()
        val provider = JwksProvider { kid -> signer.public.takeIf { kid == "fixture-key" } }
        val verifier = RsaJwksSignatureVerifier(provider, issuer = ISSUER, audience = AUDIENCE)
        val authenticate =
            BearerAuthenticator(
                verifySignature = true,
                signatureVerifier = verifier,
                now = { Instant.ofEpochSecond(NOW) },
            )
        val local =
            BearerAuthenticator(
                tenantClaim = "group",
                defaultTenant = "local",
                verifySignature = false,
                now = { Instant.ofEpochSecond(NOW) },
            )

        "a default-constructed authenticator verifies: it refuses unsigned and signed bearers without a verifier" {
            val unsigned = "fixture.${base64("""{"sub":"local-user","exp":${NOW + 60}}""".toByteArray())}"
            BearerAuthenticator(now = { Instant.ofEpochSecond(NOW) }).authenticate("Bearer $unsigned") shouldBe null
            BearerAuthenticator().authenticate("Bearer $unsigned") shouldBe null
            BearerAuthenticator().authenticate("Bearer ${sign(claims(), signer.private)}") shouldBe null
        }

        "an identity's text form carries no token text" {
            val token = sign(claims(), signer.private)
            val identity = authenticate.authenticate("Bearer $token").shouldNotBeNull()
            val text = identity.toString()
            text shouldNotContain token
            token.split('.').forEach { segment -> text shouldNotContain segment }
            text shouldContain "bearer=<redacted>"
            text shouldContain "userId=fixture-user"
        }

        "signed identity retains subject, tenant, bearer and realm roles in their original order" {
            val payload = claims(audience = """["other", "$AUDIENCE"]""")
            val token = sign(payload, signer.private)
            authenticate.authenticate(" bEaReR  $token ") shouldBe
                CallerIdentity(
                    "fixture-user",
                    "fixture-tenant",
                    token,
                    listOf("docwh-operator", "platform-admin", "docwh-operator"),
                )
            val singleAudience = sign(claims(), signer.private)
            authenticate.authenticate("Bearer $singleAudience")?.roles shouldBe
                listOf("docwh-operator", "platform-admin", "docwh-operator")
        }

        "local fixtures preserve configured tenant fallback, role extraction and expiry" {
            val payload = """{"sub":"local-user","realm_access":{"roles":["docwh-operator"]}}"""
            val token = "fixture.${base64(payload.toByteArray())}"
            local.authenticate("Bearer $token") shouldBe
                CallerIdentity("local-user", "local", token, listOf("docwh-operator"))
            val custom = base64("""{"sub":"local-user","group":"other","exp":2001}""".toByteArray())
            local.authenticate("Bearer fixture.$custom")?.tenantId shouldBe "other"
            val expired = base64("""{"sub":"local-user","exp":2000}""".toByteArray())
            local.authenticate("Bearer fixture.$expired") shouldBe null
        }

        "signed mode rejects an invalid signature, unsupported algorithm and an unavailable key" {
            val tokens =
                listOf(
                    sign(claims(), alternate.private),
                    sign(claims(), signer.private, algorithm = "RS512"),
                    sign(claims(), signer.private, kid = "unknown-key"),
                )
            tokens.forEach { authenticate.authenticate("Bearer $it") shouldBe null }
        }

        "signed mode rejects wrong issuer or audience and expired or absent expiry" {
            val tokens =
                listOf(
                    claims(issuer = "https://other.example.invalid"),
                    claims(audience = "\"other\""),
                    claims(expiry = ", \"exp\": $NOW"),
                    claims(expiry = ""),
                ).map { sign(it, signer.private) }
            tokens.forEach { authenticate.authenticate("Bearer $it") shouldBe null }
        }

        "malformed bearer and required verification without a verifier fail closed" {
            val token = sign(claims(), signer.private)
            BearerAuthenticator(verifySignature = true).authenticate("Bearer $token") shouldBe null
            val malformed = sign("[]", signer.private)
            val noSubject = sign("""{"iss":"$ISSUER","aud":"$AUDIENCE","exp":2001}""", signer.private)
            listOf(null, "Basic $token", "Bearer invalid", "Bearer $malformed", "Bearer $noSubject").forEach {
                authenticate.authenticate(it) shouldBe null
            }
        }
    })

private fun claims(
    issuer: String = ISSUER,
    audience: String = "\"$AUDIENCE\"",
    expiry: String = ", \"exp\": 2001",
): String =
    """{"sub":"fixture-user","tenant":"fixture-tenant","realm_access":{"roles":["docwh-operator","platform-admin","docwh-operator"]},"iss":"$issuer","aud":$audience$expiry}"""

private fun sign(
    claims: String,
    key: PrivateKey,
    kid: String = "fixture-key",
    algorithm: String = "RS256",
): String {
    val header = base64("""{"alg":"$algorithm","kid":"$kid"}""".toByteArray())
    val content = "$header.${base64(claims.toByteArray())}"
    val signature =
        Signature
            .getInstance("SHA256withRSA")
            .apply {
                initSign(key)
                update(content.toByteArray())
            }.sign()
    return "$content.${base64(signature)}"
}

private fun base64(bytes: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
