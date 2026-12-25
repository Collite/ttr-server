// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.engine

import java.net.http.HttpClient
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.time.Duration
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory

/** The HTTP client for the configured process engine. */
object EngineHttp {
    fun client(
        ca: String?,
        timeout: Duration,
    ): HttpClient =
        HttpClient
            .newBuilder()
            .connectTimeout(timeout)
            .apply { ca?.let { sslContext(sslContext(Path.of(it))) } }
            .build()

    /** A TLS context that trusts exactly the certificates of a PEM bundle. */
    fun sslContext(pem: Path): SSLContext {
        val certificates =
            Files.newInputStream(pem).use { CertificateFactory.getInstance("X.509").generateCertificates(it) }
        require(certificates.isNotEmpty()) { "automation.engine.ca holds no certificate" }
        val store =
            KeyStore.getInstance(KeyStore.getDefaultType()).apply {
                load(null, null)
                certificates.forEachIndexed { i, c -> setCertificateEntry("engine-ca-$i", c) }
            }
        val trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(store) }
        return SSLContext.getInstance("TLS").apply { init(null, trust.trustManagers, null) }
    }
}
