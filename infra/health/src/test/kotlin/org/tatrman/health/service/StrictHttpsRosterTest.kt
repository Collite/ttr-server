// SPDX-License-Identifier: Apache-2.0
package org.tatrman.health.service

import com.github.tomakehurst.wiremock.WireMockServer
import com.github.tomakehurst.wiremock.client.WireMock.aResponse
import com.github.tomakehurst.wiremock.client.WireMock.get
import com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor
import com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo
import com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig
import com.typesafe.config.ConfigException
import com.typesafe.config.ConfigFactory
import com.typesafe.config.ConfigUtil
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.tatrman.health.config.ConfigLoader
import java.nio.file.Path

class StrictHttpsRosterTest :
    StringSpec({
        val server =
            WireMockServer(
                wireMockConfig()
                    .bindAddress("127.0.0.1")
                    .dynamicPort()
                    .dynamicHttpsPort()
                    .keystorePath(fixture("server.p12").toString())
                    .keystoreType("PKCS12")
                    .keystorePassword("loopback-test-only")
                    .keyManagerPassword("loopback-test-only"),
            )
        val trustedCa = strictCa("probe-ca.pem")

        beforeSpec { server.start() }
        afterSpec { server.stop() }
        beforeTest { server.resetAll() }

        "a matching host and explicitly trusted CA with a literal 200 OK is healthy" {
            server.stubFor(get("/health").willReturn(aResponse().withStatus(200).withBody("OK")))
            val service = roster(native("probe", "https://localhost:${server.httpsPort()}", trustedCa))

            service.checkHealth("probe").status shouldBe "healthy"
            server.verify(1, getRequestedFor(urlEqualTo("/health")))
        }

        "a CA trusted by one target cannot be used by another strict or legacy target" {
            server.stubFor(get("/health").willReturn(aResponse().withStatus(200).withBody("OK")))
            val url = "https://localhost:${server.httpsPort()}"
            val service =
                roster(
                    native("trusted", url, trustedCa),
                    native("untrusted", url, strictCa("other-ca.pem")),
                    native("legacy", url),
                )

            service.checkHealth("trusted").status shouldBe "healthy"
            service.checkHealth("untrusted").status shouldBe "unhealthy"
            service.checkHealth("legacy").status shouldBe "unhealthy"
            server.verify(1, getRequestedFor(urlEqualTo("/health")))
        }

        "a trusted certificate for a different hostname fails before an HTTP request" {
            server.stubFor(get("/health").willReturn(aResponse().withStatus(200).withBody("OK")))
            val service = roster(native("probe", "https://127.0.0.1:${server.httpsPort()}", trustedCa))

            service.checkHealth("probe").status shouldBe "unhealthy"
            server.verify(0, getRequestedFor(urlEqualTo("/health")))
        }

        "an HTTPS redirect is unhealthy and never reaches the healthy destination" {
            server.stubFor(get("/health").willReturn(aResponse().withStatus(302).withHeader("Location", "/healthy")))
            server.stubFor(get("/healthy").willReturn(aResponse().withStatus(200).withBody("OK")))
            val service = roster(native("probe", "https://localhost:${server.httpsPort()}", trustedCa))

            val result = service.checkHealth("probe")
            result.status shouldBe "unhealthy"
            result.details["statusCode"] shouldBe "302"
            server.verify(1, getRequestedFor(urlEqualTo("/health")))
            server.verify(0, getRequestedFor(urlEqualTo("/healthy")))
        }

        "a 2xx status other than 200 is unhealthy even with the literal body" {
            server.stubFor(get("/health").willReturn(aResponse().withStatus(202).withBody("OK")))
            val service = roster(native("probe", "https://localhost:${server.httpsPort()}", trustedCa))

            val result = service.checkHealth("probe")
            result.status shouldBe "unhealthy"
            result.details["statusCode"] shouldBe "202"
        }

        "a 200 with a nonliteral body is unhealthy" {
            server.stubFor(get("/health").willReturn(aResponse().withStatus(200).withBody("OK\n")))
            val service = roster(native("probe", "https://localhost:${server.httpsPort()}", trustedCa))

            val result = service.checkHealth("probe")
            result.status shouldBe "unhealthy"
            result.details["statusCode"] shouldBe "200"
        }

        "an ordinary native HTTP target still follows redirects and accepts any 2xx body" {
            server.stubFor(get("/health").willReturn(aResponse().withStatus(302).withHeader("Location", "/legacy")))
            server.stubFor(get("/legacy").willReturn(aResponse().withStatus(202).withBody("legacy response")))
            val service = roster(native("legacy", "http://127.0.0.1:${server.port()}"))

            service.checkHealth("legacy").status shouldBe "healthy"
            server.verify(1, getRequestedFor(urlEqualTo("/legacy")))
        }

        "a present null or malformed strict configuration is rejected" {
            val url = "https://localhost:${server.httpsPort()}"
            shouldThrow<ConfigException> { roster(native("probe", url, "strictHttps = null")) }
            shouldThrow<ConfigException> { roster(native("probe", url, "strictHttps = true")) }
            shouldThrow<ConfigException> { roster(native("probe", url, "strictHttps = {}")) }
            shouldThrow<IllegalArgumentException> {
                roster(native("probe", url, strictCa("server.p12")))
            }.message!! shouldContain "strictHttps.caFile"
            shouldThrow<IllegalArgumentException> {
                roster(native("probe", url, "strictHttps.caFile = \"/nonexistent/example.test/ca.pem\""))
            }.message!! shouldContain "strictHttps.caFile"
        }

        "strict settings on a non-native target are rejected" {
            shouldThrow<IllegalArgumentException> {
                roster("tcp-probe { type = tcp, host = localhost, port = 443, $trustedCa }")
            }.message!! shouldContain "only to native health checks"
        }

        "a strict HTTP URL is rejected before contacting the target" {
            server.stubFor(get("/health").willReturn(aResponse().withStatus(200).withBody("OK")))
            shouldThrow<IllegalArgumentException> {
                roster(native("probe", "http://127.0.0.1:${server.port()}", trustedCa))
            }.message!! shouldContain "requires an HTTPS URL"
            server.verify(0, getRequestedFor(urlEqualTo("/health")))
        }
    })

private fun fixture(name: String): Path =
    Path.of(checkNotNull(StrictHttpsRosterTest::class.java.getResource("/strict-https/$name")).toURI())

private fun strictCa(name: String): String = "strictHttps.caFile = ${ConfigUtil.quoteString(fixture(name).toString())}"

private fun native(
    name: String,
    url: String,
    settings: String = "",
): String =
    """
    $name {
        type = native
        url = "$url"
        $settings
    }
    """.trimIndent()

private fun roster(vararg targets: String): HealthCheckService =
    HealthCheckService(
        ConfigLoader.load(
            ConfigFactory
                .parseString("health-check-service.roster.technologies {\n${targets.joinToString("\n")}\n}")
                .withFallback(ConfigFactory.parseResources("application.conf"))
                .resolve(),
        ),
    )
