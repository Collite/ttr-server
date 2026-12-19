// SPDX-License-Identifier: Apache-2.0
package org.tatrman.charon.core

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.server.testing.testApplication
import io.micrometer.prometheusmetrics.PrometheusConfig
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry
import io.mockk.every
import io.mockk.mockk
import org.apache.arrow.memory.RootAllocator
import org.apache.arrow.vector.BigIntVector
import org.apache.arrow.vector.VectorSchemaRoot
import org.apache.arrow.vector.ipc.ArrowStreamWriter
import org.apache.arrow.vector.types.pojo.ArrowType
import org.apache.arrow.vector.types.pojo.Field
import org.apache.arrow.vector.types.pojo.Schema
import org.tatrman.charon.endpoints.RedisOps
import org.tatrman.charon.module
import org.tatrman.transfer.v1.Location
import org.tatrman.transfer.v1.MoveOptions
import org.tatrman.transfer.v1.SeaweedBlob
import software.amazon.awssdk.core.ResponseInputStream
import software.amazon.awssdk.services.s3.S3Client
import software.amazon.awssdk.services.s3.model.GetObjectRequest
import software.amazon.awssdk.services.s3.model.GetObjectResponse
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

/**
 * What `/metrics` serves after one good and one refused move: every metric name, type, help text and label. Dashboards and
 * alerts select on these, so a metrics library upgrade must not rename one unnoticed.
 */
class MetricsScrapeSpec :
    StringSpec({

        "/metrics names, types and labels" {
            val registry = PrometheusMeterRegistry(PrometheusConfig.DEFAULT)
            val s3 = mockk<S3Client>(relaxed = true)
            every { s3.getObject(any<GetObjectRequest>()) } answers
                { ResponseInputStream(GetObjectResponse.builder().build(), ByteArrayInputStream(oneRowStream())) }
            val executor = CharonMoveExecutor(s3, mockk<RedisOps>(relaxed = true), registry = registry)

            executor.copy(move(MoveOptions.getDefaultInstance())).isRight() shouldBe true
            executor
                .copy(move(MoveOptions.newBuilder().setExpectedSchemaFingerprint("other").build()))
                .isRight() shouldBe false

            testApplication {
                application { module(registry) }
                series(client.get("/metrics").bodyAsText()) shouldBe EXPECTED
            }
        }
    })

private val EXPECTED =
    """
    # HELP charon_fingerprint_mismatch_total
    # TYPE charon_fingerprint_mismatch_total counter
    charon_fingerprint_mismatch_total{source="seaweed",target="seaweed"}
    # HELP charon_move_duration_ms_seconds
    # TYPE charon_move_duration_ms_seconds histogram
    charon_move_duration_ms_seconds_bucket{rpc="copy",source="seaweed",target="seaweed",le=*} x69 0.001..+Inf
    charon_move_duration_ms_seconds_count{rpc="copy",source="seaweed",target="seaweed"}
    charon_move_duration_ms_seconds_sum{rpc="copy",source="seaweed",target="seaweed"}
    # HELP charon_move_duration_ms_seconds_max
    # TYPE charon_move_duration_ms_seconds_max gauge
    charon_move_duration_ms_seconds_max{rpc="copy",source="seaweed",target="seaweed"}
    # HELP charon_moves_total
    # TYPE charon_moves_total counter
    charon_moves_total{result="error",rpc="copy",source="seaweed",target="seaweed"}
    charon_moves_total{result="ok",rpc="copy",source="seaweed",target="seaweed"}
    """.trimIndent()

private fun Either<*, *>.isRight() = this is Either.Right

private fun move(options: MoveOptions) = Plan(MoveRpc.COPY, blob("src.arrow"), blob("tgt.arrow"), options)

private fun blob(key: String): Location =
    Location
        .newBuilder()
        .setSeaweed(
            SeaweedBlob
                .newBuilder()
                .setBucket("b")
                .setKey(key),
        ).build()

private fun oneRowStream(): ByteArray {
    val schema = Schema(listOf(Field.nullable("i", ArrowType.Int(64, true))))
    return RootAllocator().use { alloc ->
        VectorSchemaRoot.create(schema, alloc).use { root ->
            (root.getVector("i") as BigIntVector).setSafe(0, 1L)
            root.rowCount = 1
            val out = ByteArrayOutputStream()
            ArrowStreamWriter(root, null, out).use {
                it.start()
                it.writeBatch()
                it.end()
            }
            out.toByteArray()
        }
    }
}

/** The scrape without its values; the buckets of a histogram as one line with their count, first and last bound. */
private fun series(scrape: String): String {
    val lines =
        scrape
            .lines()
            .filter { it.isNotBlank() }
            .map { if (it.startsWith("#")) it.trimEnd() else it.substringBeforeLast(' ') }
    val bound = Regex("le=\"([^\"]*)\"")
    return lines
        .groupBy { it.replace(bound, "le=*") }
        .map { (line, group) ->
            val bounds = group.mapNotNull { bound.find(it)?.groupValues?.get(1) }
            if (bounds.isEmpty()) line else "$line x${bounds.size} ${bounds.first()}..${bounds.last()}"
        }.joinToString("\n")
}
