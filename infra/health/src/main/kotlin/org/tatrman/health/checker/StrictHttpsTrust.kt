// SPDX-License-Identifier: Apache-2.0
package org.tatrman.health.checker

import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.Base64
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory

private val pemCertificate = Regex("""-----BEGIN CERTIFICATE-----\s+([A-Za-z0-9+/=\s]+)-----END CERTIFICATE-----""")

internal fun strictHttpsTrust(
    technology: String,
    url: String,
    fullUrl: String,
    caFile: String,
): SSLContext {
    val base = runCatching { URI(url) }.getOrNull()
    val endpoint = runCatching { URI(fullUrl) }.getOrNull()
    require(
        base != null &&
            base.scheme.equals("https", ignoreCase = true) &&
            base.host != null &&
            base.rawUserInfo == null &&
            endpoint != null &&
            endpoint.rawAuthority == base.rawAuthority &&
            endpoint.rawFragment == null,
    ) { "Native health check '$technology' with strictHttps requires an HTTPS URL" }

    val ca =
        try {
            readCa(Path.of(caFile))
        } catch (e: Exception) {
            throw IllegalArgumentException("Native health check '$technology' requires a valid strictHttps.caFile", e)
        }

    val store =
        KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null)
            setCertificateEntry("health-probe-ca", ca)
        }
    val trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(store) }
    return SSLContext.getInstance("TLS").apply { init(null, trust.trustManagers, null) }
}

private fun readCa(path: Path): X509Certificate {
    val pem = pemCertificate.matchEntire(Files.readString(path).trim())
    requireNotNull(pem) { "Expected one PEM-encoded X.509 CA certificate" }
    val der = Base64.getDecoder().decode(pem.groupValues[1].filterNot(Char::isWhitespace))
    val certificate =
        der.inputStream().use { input ->
            val parsed = CertificateFactory.getInstance("X.509").generateCertificate(input) as X509Certificate
            require(input.available() == 0) { "Unexpected data after the CA certificate" }
            parsed
        }
    require(certificate.basicConstraints >= 0 && certificate.keyUsage?.getOrNull(5) != false) {
        "Certificate cannot sign certificates"
    }
    certificate.checkValidity()
    return certificate
}
