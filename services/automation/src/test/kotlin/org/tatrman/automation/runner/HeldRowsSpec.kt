// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.runner

import com.google.protobuf.ByteString
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import org.tatrman.automation.bundle.ManifestColumn
import org.tatrman.automation.identity.Caller
import org.tatrman.automation.identity.RunAsRef
import org.tatrman.automation.identity.RunIdentity
import org.tatrman.automation.identity.ServiceTokens
import org.tatrman.automation.identity.TokenKind
import org.tatrman.plan.v1.PlanNode
import org.tatrman.query.v1.CompileResponse
import org.tatrman.query.v1.ErReadScope
import org.tatrman.query.v1.RunRequest
import org.tatrman.worker.v1.ResultBatch
import java.time.Duration
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.util.UUID

/** What rows hold is counted, and the shapes that were measured fall on their sides of the bound. */
class HeldRowsSpec :
    StringSpec({
        /** The default share of a heap of 595 MiB, which a pod of 1.5 GiB gives with 40 percent for the heap. */
        val most = 595L * 1024 * 1024 / 100 * 55

        /** Four parts of the most rows that one read may have; true when they were let through. */
        fun fits(row: List<Any?>): Boolean {
            val held = HeldRows(most)
            return runCatching { repeat(4 * 9_999) { held.add(row) } }.isSuccess
        }

        "texts of the size of four whole messages fit, with one byte a character and with two" {
            fits(listOf(1L, 2L, "active", "x".repeat(3_300))) shouldBe true
            fits(listOf(1L, 2L, "active", "ž" + "x".repeat(3_300))) shouldBe true
        }

        "as many bytes of numbers do not" {
            fits(List(406) { it + 1_000L }) shouldBe false
            // Half the numbers, twice the size of each.
            fits(List(200) { "$it.00".toBigDecimal() }) shouldBe false
            fits(List(100) { it + 1_000L }) shouldBe true
        }

        "each type has its weight" {
            val time = LocalDateTime.of(2026, 1, 2, 3, 4)
            val weights =
                listOf(
                    listOf(null, true, 127L, -128L) to 5L,
                    listOf(128L, 0.5, LocalDate.of(2026, 1, 2)) to 29L,
                    listOf(time) to 77L,
                    listOf(time.atOffset(ZoneOffset.UTC)) to 101L,
                    listOf("1.25".toBigDecimal()) to 109L,
                    listOf("x".repeat(10)) to 61L,
                    listOf("x".repeat(80), "ž" + "x".repeat(39)) to 125L,
                )
            for ((values, weight) in weights) values.map(HeldRows::weight) shouldBe values.map { weight }
        }

        "the rows are counted while they are read, and the read stops there" {
            val rows = List(100) { listOf<Any?>(it + 1_000L) }
            val stream = ArrowTables.encode(Table(listOf(ManifestColumn("a", "int")), rows))
            // The numbers of one byte are the same objects everywhere, so that they hold no more than their places.
            val held = HeldRows(100L * 29 + 50 * 29)
            ArrowTables.decode(listOf(stream), held = held).rows shouldBe rows
            // The second one shares the count, and stops at the first row over it.
            val stopped = shouldThrow<TooMuchHeld> { ArrowTables.decode(listOf(stream), held = held) }
            stopped.bytes shouldBe 151 * 29
        }

        "a read through the door ends by the count, and not as an answer that could not be read" {
            val columns = listOf(ManifestColumn("a", "int"))
            val rows = List(100) { listOf<Any?>(it + 1_000L) }
            val query =
                object : QueryRun {
                    override fun run(request: RunRequest): Flow<ResultBatch> =
                        flowOf(
                            ResultBatch
                                .newBuilder()
                                .setBatchRowCount(100)
                                .setArrowIpc(ByteString.copyFrom(ArrowTables.encode(Table(columns, rows))))
                                .build(),
                        )

                    override suspend fun compile(request: RunRequest): CompileResponse =
                        CompileResponse
                            .newBuilder()
                            .setPlan(PlanNode.getDefaultInstance())
                            .setErReads(ErReadScope.getDefaultInstance())
                            .build()
                }
            val door = QueryDoor(query, mapOf("demo/erp_db" to "r"), ServiceTokens(emptyMap(), { error("no token") }))
            val caller = Caller("s", "svc", emptySet(), TokenKind.SERVICE, "t")
            val identity = RunIdentity(caller, RunAsRef.Caller, "svc", credential = null)

            suspend fun read(held: HeldRows?) =
                door.read(
                    DoorRead(
                        UUID.randomUUID(),
                        "verdict/part",
                        "demo",
                        "erp_db",
                        "select 1",
                        emptyMap(),
                        identity,
                        "fp",
                        1_000,
                        columns,
                        Duration.ofSeconds(20),
                        held = held,
                    ),
                )
            val held = HeldRows(100L * 29)
            read(held).table.rows shouldBe rows
            held.bytes shouldBe 100L * 29
            shouldThrow<TooMuchHeld> { read(held) }.most shouldBe 100L * 29
        }
    })
