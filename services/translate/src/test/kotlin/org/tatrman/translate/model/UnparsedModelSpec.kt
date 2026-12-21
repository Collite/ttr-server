// SPDX-License-Identifier: Apache-2.0
package org.tatrman.translate.model

import io.grpc.Status
import io.grpc.StatusRuntimeException
import io.kotest.assertions.nondeterministic.eventually
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import org.tatrman.meta.v1.GetSnapshotResponse
import org.tatrman.meta.v1.ModelDescriptor
import org.tatrman.meta.v1.ModelSnapshot
import org.tatrman.meta.v1.ObjectDescriptor
import org.tatrman.meta.v1.ObjectEntry
import org.tatrman.meta.v1.ParseStatus
import org.tatrman.meta.v1.QueryDetail
import org.tatrman.plan.v1.QualifiedName
import org.tatrman.plan.v1.SchemaCode
import org.tatrman.translate.model.MetadataServiceModelHandleProvider.Outcome
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.seconds

/**
 * Metadata serves a model before it has parsed the model's stored queries. Translate must not serve such a model for a
 * whole poll interval: every question about an entity over a stored query would be refused until the next poll.
 */
class UnparsedModelSpec :
    StringSpec({
        val pending = ParseStatus.PARSE_STATUS_PENDING
        val parsed = ParseStatus.PARSE_STATUS_PARSED

        /** The answer for model [version], whose stored queries q0, q1, … have [statuses]. */
        fun answer(
            version: String,
            vararg statuses: ParseStatus,
        ): GetSnapshotResponse =
            GetSnapshotResponse
                .newBuilder()
                .setEtag("$version.${statuses.joinToString(".") { it.name }}")
                .setSnapshot(
                    ModelSnapshot
                        .newBuilder()
                        .setModel(ModelDescriptor.newBuilder().setVersion(version))
                        .addAllObjects(
                            statuses.mapIndexed { i, status ->
                                ObjectEntry
                                    .newBuilder()
                                    .setObjectDescriptor(
                                        ObjectDescriptor.newBuilder().setKind("query").setQualifiedName(
                                            QualifiedName
                                                .newBuilder()
                                                .setSchemaCode(SchemaCode.ER)
                                                .setNamespace("query")
                                                .setName("q$i"),
                                        ),
                                    ).setQuery(QueryDetail.newBuilder().setParseStatus(status))
                                    .build()
                            },
                        ),
                ).build()

        class Estate(
            var answer: GetSnapshotResponse,
        ) {
            var away = false
            var clock = 0L
            val calls = AtomicInteger()
            val provider =
                MetadataServiceModelHandleProvider(
                    getSnapshot = { request ->
                        calls.incrementAndGet()
                        if (away) throw StatusRuntimeException(Status.UNAVAILABLE)
                        if (request.ifNoneMatch == answer.etag) {
                            GetSnapshotResponse
                                .newBuilder()
                                .setNotModified(true)
                                .setEtag(answer.etag)
                                .build()
                        } else {
                            answer
                        }
                    },
                    refreshIntervalMs = 600_000,
                    initialRetryIntervalMs = 20,
                    unparsedLimitMs = 120_000,
                    nowMs = { clock },
                )
            val version get() = provider.current().currentVersion()

            suspend fun looping(body: suspend () -> Unit) {
                val scope = CoroutineScope(Job() + Dispatchers.Default)
                try {
                    provider.start(scope)
                    body()
                } finally {
                    provider.stop()
                    scope.cancel()
                }
            }
        }

        "the first model is unparsed: not taken; the finished one follows at the short interval, not at the poll" {
            val e = Estate(answer("v1", pending, parsed))
            e.looping {
                eventually(5.seconds) { (e.calls.get() >= 3) shouldBe true }
                e.provider.lastSuccessfulRefreshTimestamp() shouldBe null
                e.provider.waitingForParse() shouldBe true
                e.version shouldBe "boot-fixture-v0"

                e.answer = answer("v1", parsed, parsed)
                eventually(5.seconds) { e.version shouldBe "v1" }
                e.provider.unparsedQueries().shouldBeEmpty()
                e.provider.waitingForParse() shouldBe false
            }
        }

        "a new model over a good one is unparsed: the good one stays until the new one is finished" {
            val e = Estate(answer("v1", parsed))
            e.provider.refreshOnce() shouldBe Outcome.TAKEN
            e.answer = answer("v2", pending)
            e.provider.refreshOnce() shouldBe Outcome.WAITING
            e.version shouldBe "v1"
            e.answer = answer("v2", parsed)
            e.provider.refreshOnce() shouldBe Outcome.TAKEN
            e.version shouldBe "v2"
        }

        "a refresh from outside finds an unparsed model: the loop follows it without waiting for its poll" {
            val e = Estate(answer("v1", parsed))
            e.looping {
                eventually(5.seconds) { e.version shouldBe "v1" }
                e.answer = answer("v2", pending)
                e.provider.refreshOnce() shouldBe Outcome.WAITING
                e.answer = answer("v2", parsed)
                eventually(5.seconds) { e.version shouldBe "v2" }
            }
        }

        "a finished model goes back to the long poll" {
            val e = Estate(answer("v1", parsed))
            e.looping {
                eventually(5.seconds) { e.version shouldBe "v1" }
                val calls = e.calls.get()
                kotlinx.coroutines.delay(300)
                e.calls.get() shouldBe calls
            }
        }

        "after the limit the model is taken as it is, says what is missing, and is still asked for" {
            val e = Estate(answer("v1", pending, parsed, pending))
            e.provider.refreshOnce() shouldBe Outcome.WAITING
            e.clock = 119_999
            e.provider.refreshOnce() shouldBe Outcome.WAITING
            e.clock = 120_000
            e.provider.refreshOnce() shouldBe Outcome.TAKEN
            e.version shouldBe "v1"
            e.provider.unparsedQueries() shouldContainExactly listOf("er.query.q0", "er.query.q2")

            // progress on the served model is taken at once
            e.answer = answer("v1", parsed, parsed, pending)
            e.provider.refreshOnce() shouldBe Outcome.TAKEN
            e.provider.unparsedQueries() shouldContainExactly listOf("er.query.q2")

            // another model waits again, with a limit of its own
            e.answer = answer("v2", pending)
            e.provider.refreshOnce() shouldBe Outcome.WAITING
            e.version shouldBe "v1"
            e.clock = 240_000
            e.provider.refreshOnce() shouldBe Outcome.TAKEN
            e.version shouldBe "v2"
        }

        "the limit starts anew after Metadata was away; it goes on over several versions" {
            val e = Estate(answer("v1", parsed))
            e.provider.refreshOnce() shouldBe Outcome.TAKEN
            e.answer = answer("v2", pending)
            e.provider.refreshOnce() shouldBe Outcome.WAITING
            e.away = true
            e.clock = 600_000
            shouldThrow<StatusRuntimeException> { e.provider.refreshOnce() }
            e.provider.waitingForParse() shouldBe false
            e.away = false
            e.answer = answer("v3", pending)
            e.provider.refreshOnce() shouldBe Outcome.WAITING
            e.version shouldBe "v1"
            e.clock = 719_999
            e.answer = answer("v4", pending)
            e.provider.refreshOnce() shouldBe Outcome.WAITING
            e.clock = 720_000
            e.provider.refreshOnce() shouldBe Outcome.TAKEN
            e.version shouldBe "v4"
        }

        "a model taken unparsed is asked for at the short interval" {
            val e = Estate(answer("v1", pending))
            e.provider.refreshOnce() shouldBe Outcome.WAITING
            e.clock = 120_000
            e.looping {
                eventually(5.seconds) { e.version shouldBe "v1" }
                val calls = e.calls.get()
                eventually(5.seconds) { (e.calls.get() >= calls + 3) shouldBe true }
                e.answer = answer("v1", parsed)
                eventually(5.seconds) { e.provider.unparsedQueries().shouldBeEmpty() }
            }
        }

        "a FAILED query does not hold the model back" {
            val e = Estate(answer("v1", ParseStatus.PARSE_STATUS_FAILED, parsed))
            e.provider.refreshOnce() shouldBe Outcome.TAKEN
            e.version shouldBe "v1"
            e.provider.lastSuccessfulRefreshTimestamp() shouldNotBe null
            e.provider.unparsedQueries().shouldBeEmpty()
        }
    })
