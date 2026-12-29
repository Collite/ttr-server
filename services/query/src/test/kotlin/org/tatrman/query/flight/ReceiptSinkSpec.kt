// SPDX-License-Identifier: Apache-2.0
package org.tatrman.query.flight

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.classic.spi.ThrowableProxyUtil
import ch.qos.logback.core.read.ListAppender
import com.google.protobuf.ByteString
import com.typesafe.config.ConfigFactory
import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldEndWith
import io.kotest.matchers.string.shouldNotContain
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import io.mockk.every
import io.mockk.mockk
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.apache.arrow.flight.FlightRuntimeException
import org.apache.arrow.memory.RootAllocator
import org.slf4j.LoggerFactory
import org.tatrman.common.v1.ResponseMessage
import org.tatrman.common.v1.Severity
import org.tatrman.query.flight.FlightTestKit.RunningEdge
import org.tatrman.query.flight.FlightTestKit.ScriptedDoor
import org.tatrman.query.flight.FlightTestKit.dataBatch
import org.tatrman.query.flight.FlightTestKit.errorBatch
import org.tatrman.query.flight.FlightTestKit.ipc
import org.tatrman.query.flight.FlightTestKit.readAll
import org.tatrman.validate.v1.SecurityRuleApplied
import org.tatrman.worker.v1.ExecutionReceipt
import org.tatrman.worker.v1.Notice
import org.tatrman.worker.v1.ResultBatch
import java.sql.Connection
import java.sql.SQLException
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.CopyOnWriteArrayList
import javax.sql.DataSource

/**
 * BI (contracts C-6) — every edge statement leaves one receipt: who, which world, what the door ran and the row rules
 * it applied, how it ended. Written after the stream and best effort — a store that fails is logged, and the
 * statement it would have recorded completes anyway. `GET /receipts` reads them back for `query-platform-admin` only.
 */
class ReceiptSinkSpec :
    StringSpec({
        val allocator = RootAllocator()
        afterSpec { allocator.close() }
        val now = Instant.parse("2026-10-21T10:15:30Z")
        val clock = Clock.fixed(now, ZoneOffset.UTC)

        /** Receipts in memory; the first [failures] inserts fail, as a database that is down does. */
        class MemoryReceipts(
            private var failures: Int = 0,
        ) : ReceiptStore {
            val rows = CopyOnWriteArrayList<Receipt>()

            @Synchronized
            override fun insert(receipt: Receipt) {
                if (failures > 0) {
                    failures--
                    error("database is down")
                }
                rows += receipt
            }

            override fun find(query: ReceiptQuery): List<Receipt> =
                rows
                    .filter { query.correlationId == null || it.correlationId == query.correlationId }
                    .filter { query.userId == null || it.userId == query.userId }
                    .filter { query.since == null || !it.ts.isBefore(query.since) }
                    .take(query.limit)
        }

        val rule =
            SecurityRuleApplied
                .newBuilder()
                .setRuleId("dc_scope")
                .setPredicateSummary("WHERE warehouse IN (your DCs)")
                .setTable("db.dbo.warehouse")
                .build()

        val dropped =
            ResponseMessage
                .newBuilder()
                .setSeverity(Severity.WARNING)
                .setCode("blob_too_large")
                .setHumanMessage("Row dropped: a value exceeds max-blob-bytes-per-cell.")
                .build()

        fun governedDoor() =
            ScriptedDoor {
                listOf(
                    // A worker's warning on the data batch it concerns (R7): the receipt keeps it too.
                    dataBatch(0, ipc(allocator, listOf(5 to "Brno DC")), 1).toBuilder().addMessages(dropped).build(),
                    ResultBatch
                        .newBuilder()
                        .setBatchIndex(1)
                        .setIsLast(true)
                        .setArrowIpc(ByteString.EMPTY)
                        .setReceipt(
                            ExecutionReceipt
                                .newBuilder()
                                .setConnectionId("pg-hartland-cz")
                                .setStatement("SELECT \"sk\", \"warehouse_name\" FROM \"dbo\".\"warehouse\" WHERE …")
                                .setRowsTotal(1)
                                .addSecurityApplied(rule),
                        ).addMessages(
                            ResponseMessage
                                .newBuilder()
                                .setSeverity(Severity.WARNING)
                                .setCode("top_n_applied")
                                .setHumanMessage("Answer limited to 1 row."),
                        ).addNotices(
                            Notice
                                .newBuilder()
                                .setCode("top_n_applied")
                                .setRequested(0)
                                .setApplied(1),
                        ).build(),
                )
            }

        val expectedNotices =
            buildJsonArray {
                add(
                    buildJsonObject {
                        put("code", "blob_too_large")
                        put("severity", "WARNING")
                        put("message", "Row dropped: a value exceeds max-blob-bytes-per-cell.")
                    },
                )
                add(
                    buildJsonObject {
                        put("code", "top_n_applied")
                        put("severity", "WARNING")
                        put("message", "Answer limited to 1 row.")
                        put("requested", 0)
                        put("applied", 1)
                    },
                )
            }

        val session =
            FlightTestKit.SESSION.copy(world = "hartland_cz", client = EdgeSession.CLIENT_JDBC)

        "completed streams release Arrow buffers before a slow receipt listener finishes" {
            val entered = java.util.concurrent.CountDownLatch(1)
            val release = java.util.concurrent.CountDownLatch(1)
            RunningEdge(
                governedDoor(),
                session = session,
                listener =
                    StatementListener {
                        entered.countDown()
                        check(release.await(5, java.util.concurrent.TimeUnit.SECONDS))
                    },
            ).use { edge ->
                try {
                    val info = edge.sql.execute("SELECT sk, warehouse_name FROM er.entity.warehouse")
                    edge.sql.getStream(info.endpoints.single().ticket).use { it.readAll() }
                    entered.await(5, java.util.concurrent.TimeUnit.SECONDS) shouldBe true
                    edge.allocator.allocatedMemory shouldBe 0L
                } finally {
                    release.countDown()
                }
            }
        }

        "one row per statement, every C-6 column filled from the session, the stream and the door's ES receipt" {
            val store = MemoryReceipts()
            val sink = ReceiptSink(store, clock = clock)
            RunningEdge(governedDoor(), session = session, listener = sink).use { edge ->
                val info = edge.sql.execute("SELECT sk, warehouse_name FROM er.entity.warehouse")
                edge.sql.getStream(info.endpoints.single().ticket).use { it.readAll() }
            }
            sink.close()
            val receipt = store.rows.single()
            receipt.correlationId.isNotBlank() shouldBe true
            receipt.ts shouldBe now
            receipt.userId shouldBe "petr"
            receipt.roles shouldContainExactly listOf("kantheon-area-hartland", "kantheon-scope-dc-5")
            receipt.world shouldBe "hartland_cz"
            receipt.connectionId shouldBe "pg-hartland-cz"
            receipt.client shouldBe "jdbc"
            receipt.statement shouldBe "SELECT sk, warehouse_name FROM er.entity.warehouse"
            receipt.executedSql shouldBe "SELECT \"sk\", \"warehouse_name\" FROM \"dbo\".\"warehouse\" WHERE …"
            receipt.securityApplied shouldBe
                buildJsonArray {
                    add(
                        buildJsonObject {
                            put("rule_id", "dc_scope")
                            put("predicate_summary", "WHERE warehouse IN (your DCs)")
                            put("table", "db.dbo.warehouse")
                        },
                    )
                }
            receipt.rowsTotal shouldBe 1
            receipt.topNApplied shouldBe true
            receipt.status shouldBe "ok"
            receipt.errorCode shouldBe ""
            // The notices as the closing metadata carried them: every batch's, with the typed one's numbers.
            receipt.notices shouldBe expectedNotices
        }

        "a refused statement is a receipt too: status refused, its code, nothing executed" {
            val store = MemoryReceipts()
            val sink = ReceiptSink(store, clock = clock)
            val door = ScriptedDoor { listOf(errorBatch("translator_rejected", "Unknown table 'warehous'.")) }
            RunningEdge(door, session = session, listener = sink).use { edge ->
                shouldThrow<FlightRuntimeException> { edge.sql.execute("SELECT * FROM er.entity.warehous") }
            }
            sink.close()
            val receipt = store.rows.single()
            receipt.status shouldBe "refused"
            receipt.errorCode shouldBe "translator_rejected"
            receipt.executedSql shouldBe ""
            receipt.rowsTotal shouldBe 0
        }

        "a store that fails is logged, never felt: the stream completes, and the sink keeps going" {
            val store = MemoryReceipts(failures = 1)
            val sink = ReceiptSink(store, clock = clock)
            RunningEdge(governedDoor(), session = session, listener = sink).use { edge ->
                val info = edge.sql.execute("SELECT 1")
                edge.sql
                    .getStream(info.endpoints.single().ticket)
                    .use { it.readAll() }
                    .rows shouldBe
                    listOf(5 to "Brno DC")
                edge.awaitOutcomes().single().status shouldBe StatementOutcome.Status.OK
                // The database comes back: the next statement's receipt is written.
                val again = edge.sql.execute("SELECT 2")
                edge.sql.getStream(again.endpoints.single().ticket).use { it.readAll() }
            }
            sink.close()
            store.rows.map { it.statement } shouldContainExactly listOf("SELECT 2")
        }

        /** Every line that the process logs, whatever its logger, while [store] is given one receipt. */
        fun logOfOneReceipt(
            store: ReceiptStore,
            level: Level,
            correlationId: String = "run-7",
        ): List<ILoggingEvent> {
            val root = LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME) as Logger
            val logger = LoggerFactory.getLogger(ReceiptSink::class.java) as Logger
            val before = logger.level
            val lines = ListAppender<ILoggingEvent>().apply { start() }
            root.addAppender(lines)
            logger.level = level
            try {
                val sink = ReceiptSink(store, clock = clock)
                sink.onStatementDone(
                    StatementOutcome(
                        correlationId = correlationId,
                        session = session,
                        statement = "SELECT 1",
                        status = StatementOutcome.Status.OK,
                    ),
                )
                sink.close()
            } finally {
                logger.level = before
                root.detachAppender(lines)
            }
            return lines.list.toList()
        }

        fun logOfFailure(
            failure: Exception,
            level: Level,
            correlationId: String = "run-7",
        ): List<ILoggingEvent> {
            val store =
                object : ReceiptStore {
                    override fun insert(receipt: Receipt) = throw failure

                    override fun find(query: ReceiptQuery): List<Receipt> = emptyList()
                }
            return logOfOneReceipt(store, level, correlationId)
        }

        val mark = "Zanzibar"
        val databaseError =
            SQLException("Failing row contains ($mark).", "23514", IllegalStateException("row was ($mark)"))

        "a receipt that is not written is one warning with the run, the error's class and the database's code" {
            val event = logOfFailure(databaseError, Level.INFO).single()
            event.level shouldBe Level.WARN
            event.formattedMessage shouldBe
                "BI receipts: receipt not written correlation_id=run-7 : java.sql.SQLException sqlstate=23514"
            event.throwableProxy shouldBe null
        }

        "a receipt that is not written has the error's message and the exception at DEBUG" {
            val events = logOfFailure(databaseError, Level.DEBUG)
            val warning = events.single { it.level == Level.WARN }
            warning.formattedMessage shouldNotContain mark
            warning.throwableProxy shouldBe null
            val detail = events.single { it.level == Level.DEBUG }
            detail.formattedMessage shouldContain "correlation_id=run-7"
            detail.formattedMessage shouldContain databaseError.message!!
            ThrowableProxyUtil.asString(detail.throwableProxy) shouldContain databaseError.cause!!.message!!
        }

        "the code of a wrapped database error is found along the causes; a missing one and an empty id are said" {
            val wrapped = IllegalStateException("wrapped $mark", SQLException("no code $mark", databaseError))
            logOfFailure(wrapped, Level.INFO).single().formattedMessage shouldBe
                "BI receipts: receipt not written correlation_id=run-7 : java.lang.IllegalStateException sqlstate=23514"

            val round = IllegalStateException("first $mark")
            round.initCause(IllegalArgumentException("second $mark", round))
            logOfFailure(round, Level.INFO, correlationId = "").single().formattedMessage shouldBe
                "BI receipts: receipt not written correlation_id=(empty) : " +
                "java.lang.IllegalStateException sqlstate=(none)"
        }

        "an error that breaks a pooled connection is the sink's one warning, with its code" {
            val connection = mockk<Connection>(relaxed = true)
            every { connection.isValid(any()) } returns true
            every { connection.metaData } throws SQLException("connection lost at ($mark)", "08006")
            val driver = mockk<DataSource>(relaxed = true)
            every { driver.connection } returns connection
            val pool =
                HikariDataSource(
                    HikariConfig().apply {
                        dataSource = driver
                        maximumPoolSize = 1
                    },
                )
            pool.use {
                val lines = logOfOneReceipt(PostgresReceiptStore(it), Level.INFO)
                lines.filter { e -> mark in e.formattedMessage || e.throwableProxy != null }.shouldBeEmpty()
                lines.single { e -> e.level == Level.WARN }.formattedMessage shouldEndWith "sqlstate=08006"
            }
        }

        // review-123 R4 — the chart reads the password from an OPTIONAL Secret, so a missing one reaches the service as
        // no password: receipts off, said at start-up, the door up. A pool with an empty password would fail each receipt.
        "receipts are off without a host, and off with a host but no password; on with both" {
            fun receipts(vararg pairs: Pair<String, String>) =
                ConfigFactory
                    .parseMap(pairs.associate { (k, v) -> "flight.receipts.db.$k" to v })
                    .withFallback(ConfigFactory.load())
            val noHost = receipts()
            PostgresReceiptStore.offReason(noHost) shouldBe PostgresReceiptStore.OFF_NO_HOST
            PostgresReceiptStore.fromConfig(noHost) shouldBe null
            val noPassword = receipts("host" to "postgres-rw")
            PostgresReceiptStore.offReason(noPassword) shouldBe "no QUERY_RECEIPTS_DB_PASSWORD (is its Secret missing?)"
            PostgresReceiptStore.fromConfig(noPassword) shouldBe null
            val both = receipts("host" to "postgres-rw", "password" to "s3cret")
            PostgresReceiptStore.offReason(both) shouldBe null
            // The pool connects on the first receipt, so a store builds without a database.
            PostgresReceiptStore.fromConfig(both).shouldNotBeNull().close()
        }

        "GET /receipts: the row for query-platform-admin; 403 anyone else, 401 without a bearer, 400 without a key" {
            val store = MemoryReceipts()
            val sink = ReceiptSink(store, clock = clock)
            RunningEdge(governedDoor(), session = session, listener = sink).use { edge ->
                val info = edge.sql.execute("SELECT 1")
                edge.sql.getStream(info.endpoints.single().ticket).use { it.readAll() }
            }
            sink.close()
            val id = store.rows.single().correlationId
            val admin = AuthTestKit.token(user = "ops", roles = listOf("query-platform-admin"))
            val petr = AuthTestKit.token()
            testApplication {
                install(ContentNegotiation) { json() }
                routing { receiptRoutes(store, AuthTestKit.verifier) }
                val ok =
                    client.get(
                        "/receipts?correlation_id=$id",
                    ) { header(HttpHeaders.Authorization, "Bearer $admin") }
                ok.status shouldBe HttpStatusCode.OK
                val row =
                    Json
                        .parseToJsonElement(
                            ok.bodyAsText(),
                        ).jsonObject["receipts"]!!
                        .jsonArray
                        .single()
                        .jsonObject
                row["correlation_id"]!!.jsonPrimitive.content shouldBe id
                row["world"]!!.jsonPrimitive.content shouldBe "hartland_cz"
                row["security_applied"]!!
                    .jsonArray
                    .single()
                    .jsonObject["rule_id"]!!
                    .jsonPrimitive.content shouldBe
                    "dc_scope"
                row["notices"]!!.jsonArray shouldBe expectedNotices
                row["ts"]!!.jsonPrimitive.content shouldBe "2026-10-21T10:15:30Z"
                client
                    .get("/receipts?user_id=petr&since=2026-10-21T00:00:00Z") {
                        header(HttpHeaders.Authorization, "Bearer $admin")
                    }.let {
                        Json
                            .parseToJsonElement(it.bodyAsText())
                            .jsonObject["receipts"]!!
                            .jsonArray.size
                    } shouldBe
                    1
                client
                    .get("/receipts?correlation_id=$id") { header(HttpHeaders.Authorization, "Bearer $petr") }
                    .status shouldBe HttpStatusCode.Forbidden
                client.get("/receipts?correlation_id=$id").status shouldBe HttpStatusCode.Unauthorized
                val forged = AuthTestKit.token(roles = listOf("query-platform-admin"), pair = AuthTestKit.otherRealm)
                client
                    .get("/receipts?correlation_id=$id") { header(HttpHeaders.Authorization, "Bearer $forged") }
                    .status shouldBe HttpStatusCode.Unauthorized
                client
                    .get("/receipts") { header(HttpHeaders.Authorization, "Bearer $admin") }
                    .status shouldBe HttpStatusCode.BadRequest
                client
                    .get(
                        "/receipts?user_id=petr&since=yesterday",
                    ) { header(HttpHeaders.Authorization, "Bearer $admin") }
                    .status shouldBe HttpStatusCode.BadRequest
            }
        }
    })
