// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.pipeline.cli

import com.github.ajalt.clikt.core.parse
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.micrometer.prometheusmetrics.PrometheusConfig
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.tatrman.docwh.pipeline.Harness
import org.tatrman.docwh.pipeline.Registrations
import org.tatrman.docwh.pipeline.http.OperatorAuth
import org.tatrman.docwh.pipeline.manifest.PackState
import org.tatrman.docwh.pipeline.module
import org.tatrman.docwh.pipeline.auth.BearerAuthenticator
import java.io.ByteArrayOutputStream
import java.io.PrintStream

/**
 * `docwh-cli` against a live docwh-pipeline REST door (Netty on a free port, over the in-memory
 * loop): `catalogue` lists the PX documents with their plan states; `plan`, `run` (an id with a `/`) and `lineage`
 * answer; a refusal exits non-zero with the slug.
 */
class DocwhCliSpec :
    StringSpec({
        "docwh catalogue / plan / run / lineage against a running REST mirror" {
            val h = Harness()
            val sheet = h.register(Registrations.of("sheet-001.en"))
            val review = h.register(Registrations.of("review-001.en"))
            h.runToEnd()
            val server =
                embeddedServer(Netty, port = 0, host = "127.0.0.1") {
                    module(
                        PrometheusMeterRegistry(PrometheusConfig.DEFAULT),
                        PackState.Loaded(h.pack),
                        operations = h.operations,
                        auth = OperatorAuth("svc", BearerAuthenticator(verifySignature = false), h.store),
                    )
                }.start(wait = false)
            try {
                val port =
                    runBlocking {
                        server.engine
                            .resolvedConnectors()
                            .first()
                            .port
                    }

                fun cli(vararg args: String): String {
                    val out = ByteArrayOutputStream()
                    val stdout = System.out
                    System.setOut(PrintStream(out, true, Charsets.UTF_8))
                    try {
                        docwh().parse(listOf("--url", "http://127.0.0.1:$port", "--token", "svc") + args)
                    } finally {
                        System.setOut(stdout)
                    }
                    return out.toString(Charsets.UTF_8)
                }
                val catalogue = Json.parseToJsonElement(cli("catalogue")).jsonObject
                val versions =
                    catalogue["feeds"]!!.jsonArray.flatMap { f ->
                        f.jsonObject["documents"]!!.jsonArray.map { d ->
                            d.jsonObject["documentId"]!!.jsonPrimitive.content to
                                d.jsonObject["versions"]!!
                                    .jsonArray
                                    .single()
                                    .jsonObject["planStatus"]!!
                                    .jsonPrimitive.content
                        }
                    }
                versions.toMap() shouldBe
                    mapOf("sheet:HL-1001:en" to "PLAN_COMPLETE", "reviews:HL-1001:2026-09" to "PLAN_COMPLETE")
                cli("plan", sheet.planId) shouldContain "\"planId\": \"${sheet.planId}\""
                val split = h.step(review.planId, "split").runId!!
                cli("run", split) shouldContain "\"runId\": \"$split\""
                cli("lineage", sheet.id) shouldContain "\"assetId\": \"${sheet.id}\""
            } finally {
                server.stop(0, 0)
            }
        }
    })
