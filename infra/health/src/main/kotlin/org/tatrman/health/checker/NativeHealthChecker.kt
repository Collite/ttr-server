// SPDX-License-Identifier: Apache-2.0
package org.tatrman.health.checker

import org.tatrman.health.service.HealthCheckResult
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.engine.apache.Apache
import io.ktor.client.request.get
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import org.tatrman.health.config.StrictHttpsConfig

class NativeHealthChecker(
    override val technology: String,
    url: String,
    healthEndpoint: String,
    private val timeout: Long = 5000,
    private val expectedStatus: ExpectedStatus = ExpectedStatus.AnySuccess,
    strictHttps: StrictHttpsConfig? = null,
) : HealthChecker {
    private val fullUrl = "$url$healthEndpoint"
    private val strictTrust = strictHttps?.let { strictHttpsTrust(technology, url, fullUrl, it.caFile) }

    private var client: HttpClient =
        HttpClient(Apache) {
            if (strictTrust != null) followRedirects = false
            engine {
                connectTimeout = timeout.toInt()
                socketTimeout = timeout.toInt()
                if (strictTrust != null) {
                    // The Apache engine uses its standard hostname verifier with this context.
                    sslContext = strictTrust
                    followRedirects = false
                }
            }
        }

    fun replaceClient(newClient: HttpClient) {
        client.close()
        client = newClient
    }

    enum class ExpectedStatus {
        AnySuccess,
        StatusField,
        TextResponse,
    }

    override suspend fun check(): HealthCheckResult =
        try {
            val response: HttpResponse = client.get(fullUrl)
            val isHealthy =
                if (strictTrust != null) {
                    response.status == HttpStatusCode.OK &&
                        response.body<ByteArray>().contentEquals("OK".encodeToByteArray())
                } else {
                    when (expectedStatus) {
                        ExpectedStatus.AnySuccess -> response.status.value in 200..299
                        ExpectedStatus.StatusField -> parseStatusField(response.bodyAsText())
                        ExpectedStatus.TextResponse -> response.status == HttpStatusCode.OK
                    }
                }
            if (isHealthy) {
                HealthCheckResult.healthy(
                    technology = technology,
                    source = "native",
                    details = mapOf("url" to fullUrl, "statusCode" to response.status.value.toString()),
                )
            } else {
                HealthCheckResult.unhealthy(
                    technology = technology,
                    source = "native",
                    error =
                        if (strictTrust != null && response.status == HttpStatusCode.OK) {
                            "Strict HTTPS health response body must be OK"
                        } else {
                            "Unhealthy status code: ${response.status.value}"
                        },
                    details = mapOf("url" to fullUrl, "statusCode" to response.status.value.toString()),
                )
            }
        } catch (e: Exception) {
            HealthCheckResult.unhealthy(
                technology = technology,
                source = "native",
                error = e.message ?: "Unknown error",
                details = mapOf("url" to fullUrl),
            )
        }

    private fun parseStatusField(text: String): Boolean =
        try {
            val json = Json.parseToJsonElement(text)
            if (json is JsonObject) {
                val statusValue = json["status"]
                when (statusValue) {
                    is kotlinx.serialization.json.JsonPrimitive ->
                        statusValue.jsonPrimitive.content.lowercase() == "ok" ||
                            statusValue.jsonPrimitive.booleanOrNull == true ||
                            statusValue.jsonPrimitive.intOrNull == 1 ||
                            statusValue.jsonPrimitive.longOrNull == 1L ||
                            statusValue.jsonPrimitive.doubleOrNull == 1.0
                    else -> false
                }
            } else if (json is kotlinx.serialization.json.JsonPrimitive) {
                json.content.lowercase() == "ok" || json.booleanOrNull == true
            } else {
                false
            }
        } catch (e: Exception) {
            false
        }
}
