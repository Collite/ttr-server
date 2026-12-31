// SPDX-License-Identifier: Apache-2.0
package org.tatrman.translate.model

import io.grpc.Status
import io.grpc.StatusRuntimeException
import io.kotest.assertions.nondeterministic.eventually
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import org.tatrman.meta.v1.DbTableDetail
import org.tatrman.meta.v1.GetSnapshotResponse
import org.tatrman.meta.v1.GetStatusResponse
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

/** Each call takes the model that Metadata has now, and none when Metadata does not say which one that is. */
class ModelPerCallSpec :
    StringSpec({

        /** A model as Metadata has it: [pending] stored queries are not parsed yet. */
        data class Model(
            val version: String,
            val pending: Int = 0,
            val loadedAt: String = "2027-01-01T00:00:00Z",
            val dbSchema: String = "",
        ) {
            val etag get() = "$version.q$pending.$loadedAt"
        }

        fun table(dbSchema: String) =
            ObjectEntry
                .newBuilder()
                .setObjectDescriptor(
                    ObjectDescriptor.newBuilder().setLocalName("note").setQualifiedName(
                        QualifiedName
                            .newBuilder()
                            .setSchemaCode(SchemaCode.DB)
                            .setNamespace("dbo")
                            .setName("note"),
                    ),
                ).setTable(DbTableDetail.newBuilder().setDbSchema(dbSchema))

        fun query(n: Int) =
            ObjectEntry
                .newBuilder()
                .setObjectDescriptor(
                    ObjectDescriptor.newBuilder().setKind("query").setQualifiedName(
                        QualifiedName
                            .newBuilder()
                            .setSchemaCode(SchemaCode.ER)
                            .setNamespace("query")
                            .setName("q$n"),
                    ),
                ).setQuery(QueryDetail.newBuilder().setParseStatus(ParseStatus.PARSE_STATUS_PENDING))

        class Metadata(
            var model: Model,
            callLimitMs: Long = 5_000,
            unparsedLimitMs: Long = 120_000,
        ) {
            /** Every request answers with this instead. */
            var fails: StatusRuntimeException? = null

            /** Every request waits for this; null = no wait. */
            var gate: CompletableDeferred<Unit>? = null
            val snapshots = AtomicInteger()
            val whole = AtomicInteger()
            val statuses = AtomicInteger()

            val provider =
                MetadataServiceModelHandleProvider(
                    getSnapshot = { request ->
                        snapshots.incrementAndGet()
                        // What Metadata has when the request comes, also when its answer takes long.
                        val now = model
                        gate?.await()
                        fails?.let { throw it }
                        if (request.ifNoneMatch == now.etag) {
                            GetSnapshotResponse
                                .newBuilder()
                                .setNotModified(true)
                                .setEtag(now.etag)
                                .build()
                        } else {
                            whole.incrementAndGet()
                            GetSnapshotResponse
                                .newBuilder()
                                .setEtag(now.etag)
                                .setSnapshot(
                                    ModelSnapshot
                                        .newBuilder()
                                        .setModel(
                                            ModelDescriptor
                                                .newBuilder()
                                                .setVersion(now.version)
                                                .setVersionSwappedAt(now.loadedAt),
                                        ).addObjects(table(now.dbSchema))
                                        .apply { repeat(now.pending) { addObjects(query(it)) } },
                                ).build()
                        }
                    },
                    getStatus = {
                        statuses.incrementAndGet()
                        val now = model
                        gate?.await()
                        fails?.let { throw it }
                        GetStatusResponse
                            .newBuilder()
                            .setModelLoaded(true)
                            .setModelVersion(now.version)
                            .setModelLoadedAt(now.loadedAt)
                            .setQueriesPending(now.pending)
                            .build()
                    },
                    unparsedLimitMs = unparsedLimitMs,
                    callLimitMs = callLimitMs,
                )

            suspend fun version() = provider.forCall().handle.currentVersion()
        }

        val away = StatusRuntimeException(Status.UNAVAILABLE.withDescription("connection refused"))

        fun StatusRuntimeException.says(vararg words: String) {
            status.code shouldBe Status.Code.UNAVAILABLE
            for (word in words) status.description!! shouldContain word
        }

        "a new model is there with the next call; an unchanged one is not sent again" {
            val m = Metadata(Model("v1"))
            m.version() shouldBe "v1"
            repeat(5) { m.version() shouldBe "v1" }
            m.whole.get() shouldBe 1
            m.model = Model("v2")
            m.version() shouldBe "v2"
            m.whole.get() shouldBe 2
        }

        "ten callers who come while Metadata is being asked share one request, and it began after they came" {
            val m = Metadata(Model("v1"))
            m.version() shouldBe "v1"
            m.gate = CompletableDeferred()
            coroutineScope {
                val first = async(start = CoroutineStart.UNDISPATCHED) { m.version() }
                eventually(5.seconds) { m.snapshots.get() shouldBe 2 }
                // The first request has been answered from v1 already. These callers must not get that answer.
                m.model = Model("v2")
                val others = List(10) { async(start = CoroutineStart.UNDISPATCHED) { m.version() } }
                m.gate!!.complete(Unit)
                first.await()
                others.awaitAll().toSet() shouldBe setOf("v2")
            }
            m.snapshots.get() shouldBe 3
            m.whole.get() shouldBe 2
        }

        "Metadata refuses: so does every caller who waits for that answer, and the next one asks again" {
            val m = Metadata(Model("v1"))
            m.version() shouldBe "v1"
            m.fails = away
            coroutineScope {
                List(3) {
                    async {
                        shouldThrow<StatusRuntimeException> { m.provider.forCall() }
                            .says("did not say which model", "connection refused", "may come again")
                    }
                }.awaitAll()
            }
            // The model held so far is still there, and no call has got it.
            m.provider.current().currentVersion() shouldBe "v1"
            m.fails = null
            m.version() shouldBe "v1"
        }

        "an answer without a model is no answer" {
            val provider =
                MetadataServiceModelHandleProvider(getSnapshot = { GetSnapshotResponse.getDefaultInstance() })
            shouldThrow<StatusRuntimeException> { provider.forCall() }.says("holds no model")
        }

        "a caller who runs out of time is refused; the request goes on, and the next caller has its model" {
            val m = Metadata(Model("v1"), callLimitMs = 200)
            m.provider.refreshOnce() shouldBe Outcome.TAKEN
            m.model = Model("v2")
            m.gate = CompletableDeferred()
            shouldThrow<StatusRuntimeException> { m.provider.forCall() }.says("no answer within 200 ms")
            val asked = m.whole.get()
            m.gate!!.complete(Unit)
            m.gate = null
            eventually(5.seconds) { m.provider.current().currentVersion() shouldBe "v2" }
            m.provider.refreshOnce() shouldBe Outcome.UNCHANGED
            m.whole.get() shouldBe asked + 1
        }

        "a caller who goes away does not end the request for the others" {
            val m = Metadata(Model("v1"))
            m.gate = CompletableDeferred()
            coroutineScope {
                val first = async(start = CoroutineStart.UNDISPATCHED) { m.version() }
                eventually(5.seconds) { m.snapshots.get() shouldBe 1 }
                // These two share the request that comes after the first one's.
                val leaving = async(start = CoroutineStart.UNDISPATCHED) { m.provider.forCall() }
                val staying = async(start = CoroutineStart.UNDISPATCHED) { m.version() }
                leaving.cancel()
                delay(50)
                m.gate!!.complete(Unit)
                first.await() shouldBe "v1"
                staying.await() shouldBe "v1"
                m.snapshots.get() shouldBe 2
            }
        }

        "before the first model a call loads it, or is refused: it is never answered from the built-in one" {
            Metadata(Model("v1")).version() shouldBe "v1"
            val silent = Metadata(Model("v1")).apply { fails = away }
            shouldThrow<StatusRuntimeException> { silent.provider.forCall() }.says("connection refused")
            val unfinished = Metadata(Model("v1", pending = 1))
            shouldThrow<StatusRuntimeException> { unfinished.provider.forCall() }.says("a new model is being taken in")
            unfinished.model = Model("v1")
            unfinished.version() shouldBe "v1"
        }

        "a new model is unfinished: the held one goes on, and the new one is fetched once however many calls come" {
            val m = Metadata(Model("v1"))
            m.version() shouldBe "v1"
            m.model = Model("v2", pending = 5)
            val served = m.provider.forCall()
            served.handle.currentVersion() shouldBe "v1"
            served.offered!!.currentVersion() shouldBe "v2"
            val whole = m.whole.get()
            for (pending in 4 downTo 1) {
                m.model = Model("v2", pending)
                repeat(3) { m.version() shouldBe "v1" }
            }
            m.whole.get() shouldBe whole
            m.statuses.get() shouldBe 12
            m.model = Model("v2")
            m.provider.forCall().let {
                it.handle.currentVersion() shouldBe "v2"
                it.offered shouldBe null
            }
        }

        "a model was taken unfinished: its identity moves with the loop, not with each query and call" {
            val m = Metadata(Model("v2", pending = 6), unparsedLimitMs = 0)
            val taken = m.provider.forCall()
            taken.handle.currentVersion() shouldBe "v2"
            m.provider.unparsedQueries().size shouldBe 6
            val whole = m.whole.get()
            for (pending in 5 downTo 2) {
                m.model = Model("v2", pending)
                repeat(3) { m.provider.forCall().identity shouldBe taken.identity }
            }
            m.whole.get() shouldBe whole
            m.statuses.get() shouldBe 12

            // The loop's look brings the progress.
            m.provider.refreshOnce() shouldBe Outcome.TAKEN
            m.provider.unparsedQueries().size shouldBe 2
            m.provider.forCall().identity shouldBe m.model.etag

            // With nothing left to parse the next call has the finished model.
            m.model = Model("v2")
            m.provider.forCall().identity shouldBe m.model.etag
            m.provider.unparsedQueries().size shouldBe 0
        }

        "a model was taken unfinished: another one, or the same version loaded again, is there with the next call" {
            for (next in listOf(
                Model("v3", pending = 3, dbSchema = "x"),
                Model("v2", pending = 3, loadedAt = "2027-01-01T00:05:00Z", dbSchema = "x"),
            )) {
                val m = Metadata(Model("v2", pending = 3), unparsedLimitMs = 0)
                m.version() shouldBe "v2"
                m.model = next
                m.provider.forCall().identity shouldBe next.etag
            }
        }

        "the offered model is loaded again under the same version: it is looked at anew" {
            val m = Metadata(Model("v1"))
            m.version() shouldBe "v1"
            m.model = Model("v2", pending = 1)
            val before = m.provider.forCall().offered!!
            // Metadata has started again with another setting. The version does not show it.
            m.model = Model("v2", pending = 1, loadedAt = "2027-01-01T00:05:00Z", dbSchema = "archive")
            val after = m.provider.forCall().offered!!
            val note =
                QualifiedName
                    .newBuilder()
                    .setSchemaCode(SchemaCode.DB)
                    .setNamespace("dbo")
                    .setName("note")
                    .build()
            before.leadsOf(note).single().boundTo shouldBe null
            after.leadsOf(note).single().boundTo shouldBe "archive"
        }

        "Metadata goes back to the held model: nothing is offered any more" {
            val m = Metadata(Model("v1"))
            m.version() shouldBe "v1"
            m.model = Model("v2", pending = 1)
            m.provider.forCall().offered shouldNotBe null
            m.model = Model("v1")
            m.provider.forCall().offered shouldBe null
        }

        "a call for the model already held asks nobody" {
            val m = Metadata(Model("v1"))
            val name = m.provider.forCall().name
            val asked = m.snapshots.get()
            m.fails = away
            repeat(100) {
                val served = m.provider.forCall(name)
                served.handle.currentVersion() shouldBe "v1"
            }
            m.snapshots.get() shouldBe asked
            m.statuses.get() shouldBe 0
        }

        "a call for a model that is not the current one: asked once, then refused" {
            val m = Metadata(Model("v1"))
            val name = m.provider.forCall().name
            m.model = Model("v2")
            m.version() shouldBe "v2"
            val asked = m.snapshots.get()
            shouldThrow<StatusRuntimeException> { m.provider.forCall(name) }
                .says("a new model is being taken in", "the call may come again")
            m.snapshots.get() shouldBe asked + 1
        }

        "a call for a model that this server does not hold yet gets it" {
            val m = Metadata(Model("v1"))
            m.version() shouldBe "v1"
            m.model = Model("v2")
            val name = Metadata(Model("v2")).provider.forCall().name
            val served = m.provider.forCall(name)
            served.handle.currentVersion() shouldBe "v2"
        }

        "a call for the offered, unfinished model goes on with the held one, which the plan decides about" {
            val m = Metadata(Model("v1"))
            m.version() shouldBe "v1"
            m.model = Model("v2", pending = 1)
            val name = Metadata(Model("v2")).provider.forCall().name
            m.provider.forCall(name).let {
                it.handle.currentVersion() shouldBe "v1"
                it.offered!!.currentVersion() shouldBe "v2"
            }
        }

        "the name is the same after a new start of Metadata, and another one for another schema" {
            suspend fun Model.name() = Metadata(this).provider.forCall().name
            val first = Model("v1", dbSchema = "x").name()
            Model("v1", dbSchema = "x", loadedAt = "2027-01-02T00:00:00Z").name() shouldBe first
            Model("v1", dbSchema = "y").name() shouldNotBe first
        }

        "only a failure of Metadata starts the wait for an unfinished model anew, not a caller out of time" {
            var clock = 0L
            var gate: CompletableDeferred<Unit>? = null
            var version = "v1"
            var pending = 0
            val provider =
                MetadataServiceModelHandleProvider(
                    getSnapshot = {
                        gate?.await()
                        GetSnapshotResponse
                            .newBuilder()
                            .setEtag("$version.$pending")
                            .setSnapshot(
                                ModelSnapshot
                                    .newBuilder()
                                    .setModel(ModelDescriptor.newBuilder().setVersion(version))
                                    .apply { repeat(pending) { addObjects(query(it)) } },
                            ).build()
                    },
                    unparsedLimitMs = 120_000,
                    callLimitMs = 100,
                    nowMs = { clock },
                )
            provider.refreshOnce() shouldBe Outcome.TAKEN
            version = "v2"
            pending = 1
            provider.refreshOnce() shouldBe Outcome.WAITING
            clock = 119_000
            val closed = CompletableDeferred<Unit>()
            gate = closed
            shouldThrow<StatusRuntimeException> { provider.forCall() }.says("no answer within")
            closed.complete(Unit)
            gate = null
            clock = 120_000
            provider.refreshOnce() shouldBe Outcome.TAKEN
            provider.current().currentVersion() shouldBe "v2"
        }
    })
