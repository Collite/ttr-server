// SPDX-License-Identifier: Apache-2.0
package org.tatrman.validate.client

import io.grpc.Server
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import org.tatrman.meta.v1.GetSnapshotRequest
import org.tatrman.meta.v1.GetSnapshotResponse
import org.tatrman.meta.v1.GetStatusRequest
import org.tatrman.meta.v1.GetStatusResponse
import org.tatrman.meta.v1.MetadataServiceGrpcKt
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger

/**
 * GH #112 — the version `validate` checks a plan against is `GetStatus.model_version`, not the
 * GetSnapshot ETag.
 *
 * The ETag is a cache validator: while Metadata parses queries it is `<version>.q<n>`, so reading it
 * as the version would report every plan as compiled against a different model. The old read was
 * also an unconditional GetSnapshot — the whole model over the wire per Validate for one string.
 */
class GrpcMetadataClientVersionSpec :
    StringSpec({

        val snapshotCalls = AtomicInteger()
        val metadata =
            object : MetadataServiceGrpcKt.MetadataServiceCoroutineImplBase() {
                override suspend fun getStatus(request: GetStatusRequest): GetStatusResponse =
                    GetStatusResponse
                        .newBuilder()
                        .setModelLoaded(true)
                        .setModelVersion("v7")
                        .build()

                override suspend fun getSnapshot(request: GetSnapshotRequest): GetSnapshotResponse {
                    snapshotCalls.incrementAndGet()
                    return GetSnapshotResponse.newBuilder().setEtag("v7.q3").build()
                }
            }
        lateinit var server: Server

        beforeSpec {
            server =
                NettyServerBuilder
                    .forAddress(InetSocketAddress("127.0.0.1", 0))
                    .addService(metadata)
                    .build()
                    .start()
        }
        afterSpec { server.shutdownNow() }

        "currentVersion is the model version from GetStatus, and fetches no snapshot" {
            GrpcMetadataClient("127.0.0.1", server.port).use { client ->
                client.currentVersion() shouldBe "v7"
            }
            snapshotCalls.get() shouldBe 0
        }
    })
