// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.staging

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldMatch
import io.lettuce.core.RedisCommandExecutionException
import io.lettuce.core.RedisCommandTimeoutException
import io.lettuce.core.RedisLoadingException
import org.tatrman.automation.bundle.ManifestColumn
import org.tatrman.automation.ledger.RunOutput
import org.tatrman.automation.runner.Table
import software.amazon.awssdk.core.exception.SdkClientException
import software.amazon.awssdk.services.s3.model.S3Exception
import java.io.IOException
import java.util.UUID

class BoundedStagingStoreSpec :
    StringSpec({
        class Stand(
            private val fault: Exception? = null,
        ) : StagingStore {
            val written = mutableMapOf<String, ByteArray>()

            override fun putIfAbsent(
                path: String,
                bytes: ByteArray,
            ): Boolean {
                fault?.let { throw it }
                return written.put(path, bytes) == null
            }

            override fun get(path: String) = written.getValue(path)

            override fun delete(path: String) = Unit
        }

        val table = Table(listOf(ManifestColumn("x", "text")), listOf(listOf("a".repeat(100))))

        "an output over the bound fails naming its step and its size, and nothing is written" {
            val store = Stand()
            val recorded = mutableListOf<RunOutput>()
            val refused =
                shouldThrow<StagingRefused> {
                    Staging(BoundedStagingStore(store, 100)) { recorded += it }
                        .put(UUID.randomUUID(), "blocks", "rows", table)
                }
            refused.message!! shouldMatch
                "the output of step blocks cannot be staged: it has [0-9]+ bytes, and at most 100 are allowed"
            store.written.size to recorded.size shouldBe (0 to 0)
        }

        "an output of exactly the bound is written" {
            val store = BoundedStagingStore(Stand(), 100)
            store.putIfAbsent("a", ByteArray(100)) shouldBe true
            shouldThrow<StagingRefused> { store.putIfAbsent("b", ByteArray(101)) }
        }

        "a write the store refuses fails the same way, and one it did not answer does not" {
            val full = RedisCommandExecutionException("OOM command not allowed when used memory > 'maxmemory'.")
            val denied =
                S3Exception
                    .builder()
                    .statusCode(507)
                    .message("no space")
                    .build()
            for (fault in listOf(full, denied, IOException("No space left on device"))) {
                val e =
                    shouldThrow<StagingRefused> {
                        BoundedStagingStore(
                            Stand(fault),
                            100,
                        ).putIfAbsent("a", ByteArray(9))
                    }
                e.message shouldBe "the store refuses its 9 bytes: ${fault.message}"
                e.cause shouldBe fault
            }
            for (fault in listOf(
                RedisCommandTimeoutException("no answer"),
                RedisLoadingException("LOADING"),
                SdkClientException.create("no connection"),
                IllegalStateException("a staged output cannot change within one pinned run"),
            )) {
                shouldThrow<Exception> {
                    BoundedStagingStore(
                        Stand(fault),
                        100,
                    ).putIfAbsent("a", ByteArray(9))
                } shouldBe
                    fault
            }
        }
    })
