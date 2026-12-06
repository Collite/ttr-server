// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.bundle

import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory

private val pemCertificate = Regex("-----BEGIN CERTIFICATE-----\\s+[A-Za-z0-9+/=\\s]+-----END CERTIFICATE-----")

/** Trust only the configured CA bundle for this preview client. */
internal fun previewCaContext(
    file: String,
    setting: String,
): SSLContext =
    try {
        val pem = Files.readString(Path.of(file))
        val entries = pemCertificate.findAll(pem).toList()
        require(entries.isNotEmpty() && pemCertificate.replace(pem, "").isBlank())
        val factory = CertificateFactory.getInstance("X.509")
        val store = KeyStore.getInstance(KeyStore.getDefaultType()).apply { load(null, null) }
        entries.forEachIndexed { index, entry ->
            val certificate = factory.generateCertificate(entry.value.byteInputStream()) as X509Certificate
            require(certificate.basicConstraints >= 0)
            store.setCertificateEntry("preview-ca-$index", certificate)
        }
        val trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(store) }
        SSLContext.getInstance("TLS").apply { init(null, trust.trustManagers, null) }
    } catch (e: Exception) {
        throw IllegalArgumentException("$setting must point to a readable PEM CA bundle", e)
    }
