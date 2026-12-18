// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.pipeline.stage

import io.grpc.Status
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import org.tatrman.docwh.pipeline.catalog.AssetRefusedException
import software.amazon.awssdk.core.ResponseBytes
import software.amazon.awssdk.core.ResponseInputStream
import software.amazon.awssdk.core.sync.RequestBody
import software.amazon.awssdk.http.AbortableInputStream
import software.amazon.awssdk.services.s3.S3Client
import software.amazon.awssdk.services.s3.model.GetObjectRequest
import software.amazon.awssdk.services.s3.model.GetObjectResponse
import software.amazon.awssdk.services.s3.model.NoSuchKeyException
import software.amazon.awssdk.services.s3.model.PutObjectRequest
import software.amazon.awssdk.services.s3.model.PutObjectResponse

/**
 * The Seaweed stage against a MOCKED S3 client (no live
 * Seaweed; planning-conventions §4). Asserts the put + the content-addressed key
 * scheme `{feed}/{assetId}-{sha256[0:12]}-{originalName}`. The live round-trip is integration.
 */
class SeaweedAssetStoreSpec :
    StringSpec({
        "put stages to the bucket under the content-addressed feed-partitioned key" {
            val s3 = mockk<S3Client>()
            val reqSlot = slot<PutObjectRequest>()
            every { s3.putObject(capture(reqSlot), any<RequestBody>()) } returns PutObjectResponse.builder().build()

            val store = SeaweedAssetStore(s3, "docwh-stage")
            val ref = store.put("erp", "a1", "doc.txt", "text/plain", "hello".toByteArray())

            ref shouldBe "erp/a1-2cf24dba5fb0-doc.txt"
            reqSlot.captured.bucket() shouldBe "docwh-stage"
            reqSlot.captured.key() shouldBe "erp/a1-2cf24dba5fb0-doc.txt"
            reqSlot.captured.contentType() shouldBe "text/plain"
            verify(exactly = 1) { s3.putObject(any<PutObjectRequest>(), any<RequestBody>()) }
        }

        "keyFor trims a leading slash on the feed" {
            val store = SeaweedAssetStore(mockk(), "docwh-stage")
            store.keyFor("/sharepoint", "x", "hello".toByteArray(), "a.md") shouldBe "sharepoint/x-2cf24dba5fb0-a.md"
        }

        "two registrations of one version with other bytes stage on two keys — the later put overwrites nothing" {
            val objects = java.util.concurrent.ConcurrentHashMap<String, ByteArray>()
            val s3 = mockk<S3Client>()
            every { s3.putObject(any<PutObjectRequest>(), any<RequestBody>()) } answers {
                objects[firstArg<PutObjectRequest>().key()] =
                    secondArg<RequestBody>().contentStreamProvider().newStream().readAllBytes()
                PutObjectResponse.builder().build()
            }
            every { s3.getObjectAsBytes(any<GetObjectRequest>()) } answers {
                ResponseBytes.fromByteArray(
                    GetObjectResponse.builder().build(),
                    objects.getValue(firstArg<GetObjectRequest>().key()),
                )
            }
            val store = SeaweedAssetStore(s3, "docwh-stage")
            // the catalogue's winner put first, the loser's put landed last
            val winner = store.put("erp", "a1", "doc.txt", "text/plain", "hello".toByteArray())
            val loser = store.put("erp", "a1", "doc.txt", "text/plain", "other".toByteArray())
            (winner == loser) shouldBe false
            String(store.get(winner)) shouldBe "hello"
            String(store.get(loser)) shouldBe "other"
        }

        "SC K-1 T2: open streams the object with its length and the stage's tag; no such key is null" {
            val s3 = mockk<S3Client>()
            val body = AbortableInputStream.create("hello".toByteArray().inputStream())
            every { s3.getObject(match<GetObjectRequest> { it.key() == "erp/a1" }) } returns
                ResponseInputStream(
                    GetObjectResponse
                        .builder()
                        .contentLength(5)
                        .eTag("\"5d41402abc4b2a76b9719d911017c592\"")
                        .build(),
                    body,
                )
            every { s3.getObject(match<GetObjectRequest> { it.key() == "erp/gone" }) } throws
                NoSuchKeyException.builder().build()
            val store = SeaweedAssetStore(s3, "docwh-stage")

            store.open("erp/a1")!!.use { o ->
                o.length shouldBe 5L
                o.etag shouldBe "\"5d41402abc4b2a76b9719d911017c592\""
                String(o.stream.readAllBytes()) shouldBe "hello"
            }
            store.open("erp/gone") shouldBe null
            // the existing whole-object read is untouched by the stream
            verify(exactly = 0) { s3.getObjectAsBytes(any<GetObjectRequest>()) }
        }

        "SC K-1 T2: a strong tag — the stage's quoted, a bare or weak one quoted, none made from the key" {
            SeaweedAssetStore.strongTag("\"abc\"", "k") shouldBe "\"abc\""
            SeaweedAssetStore.strongTag("abc", "k") shouldBe "\"abc\""
            SeaweedAssetStore.strongTag("W/\"abc\"", "k") shouldBe "\"abc\""
            val made = SeaweedAssetStore.strongTag(null, "erp/a1-2cf24dba5fb0-doc.txt")
            made shouldBe SeaweedAssetStore.strongTag("", "erp/a1-2cf24dba5fb0-doc.txt")
            (made.length == 34 && made.startsWith('"') && made.endsWith('"')) shouldBe true
        }

        "SC K-1 T2: an object dropped unread is aborted, not drained" {
            var aborted = false
            val o = StageObject("x".toByteArray().inputStream(), 1, "\"t\"") { aborted = true }
            o.abort()
            aborted shouldBe true
        }

        "SC K-1 T2: the stage with no S3 client refuses open as it refuses get" {
            val stage = UnavailableStage("one Seaweed key without the other")
            val e = shouldThrow<AssetRefusedException> { stage.open("erp/a1") }
            e.slug shouldBe UnavailableStage.SLUG
            e.status shouldBe Status.Code.UNAVAILABLE
        }
    })
