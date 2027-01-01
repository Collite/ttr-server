// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.comparables.shouldBeLessThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import java.nio.file.Files
import java.sql.Connection
import java.sql.DriverManager
import java.sql.SQLException
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneOffset
import kotlin.io.path.readText
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.tatrman.automation.api.AutomationException
import org.tatrman.automation.byLackOfMemory
import org.tatrman.automation.runner.DuckDb
import org.tatrman.automation.api.ErrorCode
import org.tatrman.automation.bundle.ManifestColumn
import org.tatrman.automation.bundle.RecipeBlock
import org.tatrman.automation.bundle.RecipeBody
import org.tatrman.automation.bundle.RecipePiece
import org.tatrman.automation.bundle.WorkflowBundles
import org.tatrman.automation.identity.Caller
import org.tatrman.automation.identity.RunAsRef
import org.tatrman.automation.identity.RunIdentity
import org.tatrman.automation.identity.ServiceTokens
import org.tatrman.automation.identity.TokenKind
import org.tatrman.automation.runner.BoundValue
import org.tatrman.automation.runner.Door
import org.tatrman.automation.runner.DoorRead
import org.tatrman.automation.runner.JdbcTables
import org.tatrman.automation.runner.PartsDoor
import org.tatrman.automation.runner.QueryDoor
import org.tatrman.automation.runner.QueryRun
import org.tatrman.automation.runner.ReadResult
import org.tatrman.automation.runner.Table
import org.tatrman.query.v1.RunRequest
import java.math.BigDecimal
import java.net.InetAddress
import java.net.ServerSocket
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlin.system.measureTimeMillis

/** The decisions of compiled recipes, over rows a stand-in door gives. */
class DecisionsSpec :
    StringSpec({
        val bundle = WorkflowBundles.load(WorkflowBundles.compiledNow())
        val caller = Caller("svc", "svc", emptySet(), TokenKind.SERVICE, "")
        val identity = RunIdentity(caller, RunAsRef.Caller, "svc", credential = null)
        val start = Instant.parse("2026-01-02T03:04:05Z")

        fun decide(
            door: Door,
            recipe: String,
            key: Map<String, Any?>? = null,
            ceiling: Int = 1000,
            keep: Long = 1_000_000,
            timeout: Duration = AMPLE,
            identified: RunIdentity = identity,
            statement: String? = null,
            performed: RecipePiece? = null,
            now: () -> Long = System::nanoTime,
            most: Long = Long.MAX_VALUE,
            large: Boolean = false,
            settings: List<String> = DuckDb.CLOSED,
            sized: (Long, Boolean) -> Unit = { _, _ -> },
            chance: () -> Double = Waits.AT_RANDOM,
            pause: suspend (Duration) -> Unit = { delay(it.toMillis()) },
            change: (RecipeBlock) -> RecipeBlock = { it },
        ): Decided {
            val piece = bundle.pieces.getValue(recipe).recipe!!
            val asked = performed ?: piece.with(piece.body.copy(recipe = change(piece.recipe)), statement)
            val run = CallScope(UUID.randomUUID(), "hero", identified)
            val by = key?.mapValues { BoundValue("INTEGER", it.value) }
            val ask =
                DecisionAsk(recipe, "sha256:f", asked, run, "verdict", bundle.modelFp, by, start, timeout)
            return Decisions(door, ceiling, keep, most, now, settings = settings, chance = chance, pause = pause)
                .decide(ask, large, sized)
        }

        fun Decided.said() = verdicts.rows.map { "${it.candidate.values.single()} ${it.route}: ${it.because}" }

        fun Decided.refused() =
            verdicts.rows.mapNotNull { row ->
                row.refused?.let { "${row.candidate.values.single()} ${it.reason} ${it.names}" }
            }

        fun failure(block: () -> Unit) = shouldThrow<NotDecided> { block() }

        "a key asks for its candidate only, in every part, and the statements stay as they were compiled" {
            val door =
                PartsDoor(
                    PAYMENT_BLOCKS to listOf(listOf(1L, 10L, "active", 7L), listOf(2L, 20L, "active", 8L)),
                    INVOICES to
                        listOf(
                            listOf(1L, 7L, 100L, "90.00".toBigDecimal()),
                            listOf(1L, 7L, 101L, "20.50".toBigDecimal()),
                        ),
                )
            val decided = decide(door, "release_payment_block", mapOf("block_id" to 1L))
            decided.said() shouldBe listOf("1 keep: 2 overdue invoices, 110.50 owed")
            decided.verdicts.rows
                .single()
                .values shouldBe Json.parseToJsonElement("""{"amount_owed": 110.50}""")
            val recipe = bundle.pieces.getValue("release_payment_block").recipe!!
            door.asked.size shouldBe 2
            for (read in door.asked) {
                val part = recipe.recipe.parts.first { it.name == read.island.substringAfterLast('/') }
                read.sql shouldBe
                    "SELECT * FROM (${recipe.statement(part.file).trimEnd()}) AS _au_candidates " +
                    "WHERE \"block_id\" IN (:_au_port_0_0)"
                read.bindings shouldBe mapOf("_au_port_0_0" to BoundValue("int", 1L))
                read.storage shouldBe "erp_db"
                read.objectsRead shouldBe recipe.recipe.objectsRead.toSet()
            }
        }

        "without a key every part is read whole, once, and every candidate is decided" {
            val door =
                PartsDoor(
                    PAYMENT_BLOCKS to
                        listOf(
                            listOf(1L, 10L, "active", 7L),
                            listOf(2L, 20L, "active", 8L),
                            listOf(3L, 30L, "active", 9L),
                        ),
                    INVOICES to
                        listOf(listOf(2L, 8L, 100L, "20.00".toBigDecimal()), listOf(3L, 9L, 101L, null)),
                )
            decide(door, "release_payment_block").said() shouldBe
                listOf(
                    "1 release: no overdue invoice",
                    "2 release: owed 20.00 is under the tolerance",
                    "3 keep: 1 overdue invoices, one of them without an amount",
                )
            val recipe = bundle.pieces.getValue("release_payment_block").recipe!!
            door.asked.map { it.sql } shouldContainExactlyInAnyOrder
                recipe.recipe.parts.map { recipe.statement(it.file) }
        }

        "an exclusive table refuses a candidate by each of its reasons, and names what it is about" {
            val lines = listOf(1L, 2L, 3L, 4L, 5L, 6L).map { listOf(it, 5L * it, it) }
            val limits =
                listOf(
                    listOf(1L, 6L, 9L),
                    listOf(2L, 1L, 9L),
                    listOf(3L, 1L, 90L),
                    listOf(4L, 90L, 1L),
                    listOf(5L, 1L, 2L),
                    listOf(5L, 1L, 3L),
                )
            val door = PartsDoor(LINES to lines, LIMITS to limits)
            val decided = decide(door, "line_fits")
            // The island's text holds a word that reads like a parameter, inside a quoted text.
            decided.said().take(2) shouldBe listOf("1 short: 5 is under 6 :true", "2 over: 10 is over 9")
            decided.refused() shouldBe
                listOf(
                    "3 no_row [line_band]",
                    "4 two_rows [line_band]",
                    "5 two_rows [low, high]",
                    "6 missing_input [low, high]",
                )
            decided.verdicts.allRefused shouldBe false
            decided.table.rows.size shouldBe 2
            decided.verdicts.counts() shouldBe
                Json.parseToJsonElement(
                    """{"candidates": 6, "routes": {"short": 1, "over": 1},
                        "refused": {"no_row": 1, "two_rows": 2, "missing_input": 1}}""",
                )
        }

        "a table in which every matching row counts gives a verdict for each, in its own order" {
            val door =
                PartsDoor(
                    BLOCKS to
                        listOf(
                            listOf(1L, 95000L, "active"),
                            listOf(2L, 5L, "removed"),
                            listOf(3L, 0L, "removed"),
                        ),
                )
            val all = decide(door, "notify_block")
            all.verdicts.rows.map { "${it.candidate.values.single()}/${it.ordinal} ${it.route}" } shouldBe
                listOf("1/0 desk", "1/1 warehouse", "1/2 export", "2/0 desk", "3/0 null")
            // A candidate that no row matches is found, gets no route and is not refused; another key names nobody.
            val none = decide(door, "notify_block", mapOf("block_id" to 3L))
            none.found shouldBe true
            none.verdicts.allRefused shouldBe false
            none.verdicts.summary() shouldBe Json.parseToJsonElement("""{"decisions": [], "refused": []}""")
            decide(door, "notify_block", mapOf("block_id" to 4L)).found shouldBe false
        }

        "the one verdict is given by the names a step declares, and lacks none of them" {
            val door =
                PartsDoor(
                    LINES to listOf(listOf(1L, 12L, 1L), listOf(2L, 5L, 2L)),
                    LIMITS to
                        listOf(listOf(1L, 6L, 9L), listOf(2L, 6L, 9L)),
                )
            val over = decide(door, "line_fits", mapOf("line_id" to 1L)).verdicts
            over.only(setOf("route", "too_many")) shouldBe
                Json.parseToJsonElement("""{"route": "over", "too_many": 3}""")
            shouldThrow<ValueException> { over.only(setOf("route", "gone")) }.message shouldBe
                "the recipe line_fits answers no gone"
            // A value that the row did not set is there, and null.
            decide(door, "line_fits", mapOf("line_id" to 2L)).verdicts.only(setOf("too_many")) shouldBe
                Json.parseToJsonElement("""{"too_many": null}""")
            shouldThrow<ValueException> { decide(door, "line_fits").verdicts.only(setOf("route")) }.message shouldBe
                "the recipe line_fits gave 2 verdicts where one is meant"
        }

        "a float that a rule sets keeps every digit, for the verdict and for the step that reads it" {
            val file = "automation/line_fits/line_fits.bundle/islands/verdict.verdict.duckdb.sql"
            val text = WorkflowBundles.compiledNow().resolve(file).readText()
            val exact = "CAST(CAST(p.c1 - p.c9 AS BIGINT) AS BIGINT)"
            text shouldContain exact
            val door =
                PartsDoor(LINES to listOf(listOf(1L, 12L, 1L)), LIMITS to listOf(listOf(1L, 6L, 9L)))
            val decided =
                decide(
                    door,
                    "line_fits",
                    mapOf("line_id" to 1L),
                    statement = text.replace(exact, "(p.c1 - p.c9) / 7.0::DOUBLE"),
                )
            val said = decided.verdicts.only(setOf("too_many")).getValue("too_many")
            said shouldBe JsonPrimitive(3.0 / 7.0)
            val declared = Json.parseToJsonElement("""{"type": ["number", "null"]}""")
            ValueType.of(declared, floats = true)!!.bound(said) shouldBe 3.0 / 7.0
        }

        "a key that names no candidate finds nobody" {
            val door = PartsDoor(BLOCKS to listOf(listOf(1L, 10L, "active")))
            decide(door, "still_blocked", mapOf("block_id" to 2L)).found shouldBe false
            decide(door, "still_blocked", mapOf("block_id" to 1L)).found shouldBe true
        }

        "a key gets its own candidate's verdict only, also when no part can be read by it" {
            val block = { id: Long, state: String -> listOf(id, 10L, "t", state) }
            val both =
                PartsDoor(WHOLE_BLOCKS to listOf(block(1, "active"), block(2, "removed")), EARLIER to emptyList())
            decide(both, "block_before").said() shouldBe
                listOf("1 active: the block is active", "2 not_active: the block is already removed")
            for ((key, said) in mapOf(
                1L to "1 active: the block is active",
                2L to "2 not_active: the block is already removed",
            )) {
                val decided = decide(both, "block_before", mapOf("block_id" to key))
                decided.said() shouldBe listOf(said)
                decided.table.rows.size shouldBe 1
                decided.record
                    .getValue("explain")
                    .jsonArray.size shouldBe 1
            }
            both.asked.none { "_au_candidates" in it.sql } shouldBe true
            decide(both, "block_before", mapOf("block_id" to 9L)).found shouldBe false
        }

        "a text and a date are given to the decision as the compiler writes them" {
            val door = PartsDoor(BLOCKS to listOf(listOf(1L, 10L, "active")))
            val decided = decide(door, "clerk_block", mapOf("block_id" to 1L))
            decided.said() shouldBe listOf("1 active: a:b 'c' since 2026-01-31")
            decided.record.getValue("parameters") shouldBe
                Json.parseToJsonElement("""{"clerk": "a:b 'c'", "decided_from": "2026-01-31"}""")
        }

        "a parameter that cannot be read fails the decision by its name, without its value" {
            val door = PartsDoor(BLOCKS to emptyList())
            for ((type, value) in listOf(
                "timestamp" to "S3CRET",
                "int" to "S3CRET",
                "colour" to "S3CRET",
                "int" to null,
            )) {
                val failed =
                    failure {
                        decide(door, "clerk_block") { recipe ->
                            val wrong = recipe.parameters.map { it.copy(type = type, value = value) }.take(1)
                            recipe.copy(parameters = wrong)
                        }
                    }
                failed.message shouldBe "the recipe clerk_block: the parameter clerk cannot be read as $type"
                failed.record.toString() shouldNotContain "S3CRET"
            }
            door.asked.size shouldBe 0
        }

        "a manifest the decision cannot be performed by fails it too" {
            val door = PartsDoor(BLOCKS to listOf(listOf(1L, 10L, "active")))
            // The statement asks for the parameters, and there are none.
            val failed = failure { decide(door, "clerk_block") { it.copy(parameters = emptyList()) } }
            failed.message shouldBe "the recipe clerk_block cannot be performed as its manifest has it"
        }

        "a decision that computes too long is stopped, and gives no verdict" {
            // Its statement goes through every pair of an hour's work before it answers.
            val slow =
                "SELECT count(*) AS n FROM range(100000000) a, range(100000000) b WHERE (a.range * b.range) % 7 = 3"
            val door = PartsDoor(BLOCKS to listOf(listOf(1L, 10L, "active")))
            val took =
                measureTimeMillis {
                    failure {
                        decide(door, "still_blocked", timeout = Duration.ofMillis(500), statement = slow)
                    }.message shouldBe "the recipe still_blocked was not decided within 500 ms"
                }
            took shouldBeLessThan 5_000
        }

        "a decision that ends after its time does not count, also when nothing had to be stopped" {
            // The caller's thread asks the clock twice: when the time begins and when all is decided. The read, the
            // load and what stops them ask on threads of their own, and never see the time end here.
            val asked = AtomicInteger()

            fun clock(late: Boolean): () -> Long {
                val caller = Thread.currentThread()
                return {
                    val last = Thread.currentThread() === caller && asked.incrementAndGet() == 2
                    if (last && late) Long.MAX_VALUE / 2 else 0L
                }
            }
            val door = PartsDoor(BLOCKS to listOf(listOf(1L, 10L, "active")))
            decide(door, "still_blocked", now = clock(late = false)).said() shouldBe
                listOf("1 active: the block is active")
            asked.getAndSet(0) shouldBe 2
            val late = failure { decide(door, "still_blocked", now = clock(late = true), timeout = TIME) }
            late.message shouldBe "the recipe still_blocked was not decided within 20000 ms"
            late.code shouldBe FailureCode.OWN
        }

        "what the parts of a decision hold is counted over all of them, and too much of it fails with its own words" {
            val blocks = List(100) { listOf(it + 1L, 10L, "active", 7L) }
            val invoices = List(100) { listOf(it + 1L, 7L, 100L, "90.00".toBigDecimal()) }
            // Three small whole numbers and a short text; three small ones and a decimal one.
            val first = 100L * (3 * 5 + 53)
            val second = 100L * (3 * 5 + 109)

            val told = mutableListOf<Pair<Long, Boolean>>()

            fun over(most: Long): Decided {
                told.clear()
                val door = PartsDoor(PAYMENT_BLOCKS to blocks, INVOICES to invoices)
                return decide(door, "release_payment_block", most = most, sized = {
                    bytes,
                    all,
                    ->
                    told += bytes to all
                })
            }
            over(first + second).verdicts.rows.size shouldBe 100
            told shouldBe listOf(first + second to true)
            val failed = failure { over(first + second - 1) }
            failed.message shouldBe
                "the recipe release_payment_block reads more than one decision may hold in memory: " +
                "1 MB when it was stopped, and 1 MB is the most"
            failed.code shouldBe FailureCode.OWN
            failed.record.text("recipe") shouldBe "release_payment_block"
            // Also the one that is refused tells its size: it may have been small the last time.
            told shouldBe listOf(first + second to false)
        }

        "a decision that has read much and then fails is known as large, by whatever it fails" {
            val nobody =
                object : WaitingJobs {
                    override fun waits(
                        job: String,
                        pause: Duration,
                    ) = error("no job waits")

                    override fun wake(job: String) = error("no job waits")
                }
            val reader = Evaluated.Reader("hero", "svc")
            val what = Evaluated("release_payment_block", listOf("f", "m"), keyed = true, reader)
            val ends =
                mapOf<String, suspend () -> Unit>(
                    "refused" to { throw ValueException("the second part is refused", FailureCode.OWN) },
                    "out of time" to { delay(60_000) },
                    "out of memory" to { throw OutOfMemoryError("Java heap space") },
                )
            for ((name, fails) in ends) {
                val place = LargePlace(nobody, smallBytes = 1_000)
                // Either of the two may be the first, so both have many rows.
                val blocks = List(100) { listOf(it + 1L, 10L, "active", 7L) }
                val invoices = List(100) { listOf(it + 1L, 7L, 100L, "90.00".toBigDecimal()) }
                val door = PartsDoor(PAYMENT_BLOCKS to blocks, INVOICES to invoices)
                door.onRead = { if (door.asked.size == 2) fails() }
                val first = place.enter("a", UUID.randomUUID(), what)
                shouldThrow<Throwable> {
                    val time = Duration.ofSeconds(5)
                    decide(door, "release_payment_block", timeout = time, large = true, sized = first::sized)
                }
                door.asked.size shouldBe 2
                first.end()
                // Another key, with few rows.
                place.enter("b", UUID.randomUUID(), what).run {
                    sized(10)
                    end()
                }
                withClue(name) { place.enter("c", UUID.randomUUID(), what).large shouldBe true }
            }
        }

        "a statement that finds no memory is no fault of the recipe" {
            val full =
                shouldThrow<SQLException> {
                    decide(
                        PartsDoor(BLOCKS to listOf(listOf(1L, 10L, "active"))),
                        "still_blocked",
                        statement = "SELECT max(t) FROM (SELECT DISTINCT md5(range::VARCHAR) AS t FROM range(3000000))",
                        settings = listOf("SET memory_limit = '8MB'", "SET temp_directory = ''"),
                    )
                }
            withClue("$full") { full.byLackOfMemory() shouldBe true }
        }

        "a decision reads nothing but its parts" {
            val file = Files.createTempFile("decision", ".csv").also { Files.writeString(it, "a\n1\n") }
            val door = PartsDoor(BLOCKS to emptyList())
            for (text in listOf("SELECT * FROM read_csv('$file')", "SELECT * FROM '$file'")) {
                val failed = failure { decide(door, "still_blocked", statement = text) }
                failed.message shouldBe "the decision of the recipe still_blocked cannot be computed"
                failed.record.text("cause") shouldContain "disabled"
            }
        }

        /** Rows for every recipe that a step can ask by a key. */
        fun doors(): Map<String, PartsDoor> {
            val blocks = listOf(listOf(1L, 10L, "active"), listOf(2L, 10L, "removed"), listOf(3L, 30L, null))
            // Block 2 was decided before, and is of the order of block 1.
            val earlier = listOf(listOf("r1", 2L, 10L, "keep"))
            return mapOf(
                "still_blocked" to PartsDoor(BLOCKS to blocks),
                "clerk_block" to PartsDoor(BLOCKS to blocks),
                "notify_block" to PartsDoor(BLOCKS to blocks),
                "order_seen_before" to PartsDoor(BLOCKS to blocks, EARLIER to earlier),
                "block_before" to
                    PartsDoor(WHOLE_BLOCKS to blocks.map { it.take(2) + "t" + it[2] }, EARLIER to earlier),
                "release_payment_block" to
                    PartsDoor(
                        PAYMENT_BLOCKS to blocks.map { it + 7L },
                        INVOICES to
                            listOf(
                                listOf(1L, 7L, 100L, "90.00".toBigDecimal()),
                                listOf(2L, 7L, 101L, null),
                            ),
                    ),
                "release_stock_block" to
                    PartsDoor(
                        STOCK_BLOCKS to listOf(blocks[0] + false, blocks[1] + null, blocks[2] + true),
                        MISSING to listOf(listOf(1L, 5L, 2L), listOf(1L, 6L, 1L), listOf(2L, 7L, 3L)),
                    ),
                "line_fits" to
                    PartsDoor(
                        LINES to listOf(listOf(1L, 5L, 1L), listOf(2L, 9L, 2L), listOf(3L, 7L, 3L)),
                        LIMITS to listOf(listOf(1L, 6L, 9L), listOf(2L, 1L, 9L), listOf(3L, 1L, 2L)),
                    ),
            )
        }

        "a recipe over two databases decides as its statements do in one database that has every table" {
            val tables =
                mapOf(
                    "erp_db" to
                        """
                        CREATE TABLE order_block (block_id BIGINT, order_number BIGINT, block_type TEXT, state TEXT);
                        INSERT INTO order_block VALUES (1, 10, 't', 'active'), (2, 20, 't', 'removed'),
                          (3, 30, 't', NULL), (4, 40, 't', 'odd'), (5, NULL, 't', 'active'), (6, 10, 't', 'expired');
                        """,
                    "automation_db" to
                        """
                        CREATE TABLE earlier_verdict (run TEXT, block_id BIGINT, order_number BIGINT, route TEXT);
                        INSERT INTO earlier_verdict VALUES ('r1', 1, 10, 'removed'), ('r1', 2, 20, 'active'),
                          ('r2', 4, 10, 'waiting'), ('r2', 9, 90, 'active'), ('r3', NULL, NULL, 'active');
                        """,
                )
            val recipes =
                bundle.pieces.values
                    .filter { piece ->
                        piece.recipe
                            ?.recipe
                            ?.parts
                            .orEmpty()
                            .mapNotNull { it.storage }
                            .toSet()
                            .size > 1
                    }.associate { it.manifest.name to it.recipe!! }
            // A new recipe over two databases has to be read here, and its tables added.
            recipes.keys shouldBe setOf("block_before", "order_seen_before")
            for ((name, recipe) in recipes) {
                // The rules of the first read only the block's own state: here they read what the other database has.
                val statement =
                    recipe.statement(recipe.decision!!.combine.file).let {
                        if (name == "block_before") it.replace("r.\"state\"", "r.\"before\"") else it
                    }
                val apart = tables.mapValues { (_, sql) -> database(sql) }
                val together = database(tables.values.joinToString("\n"))
                try {
                    for (part in recipe.recipe.parts) {
                        together.createStatement().use {
                            it.execute("CREATE VIEW \"${part.name}\" AS ${recipe.statement(part.file)}")
                        }
                    }
                    val wanted =
                        JdbcTables.query(together, statement, emptyMap()).let { answer ->
                            fun List<Any?>.of(column: String) = this[answer.columns.indexOfFirst { it.name == column }]
                            answer.rows.map { row ->
                                val key = row.of("block_id")
                                val refused = row.of("ttr_refused")
                                key to
                                    if (refused == null) {
                                        "$key ${row.of("route")}: ${row.of("because")}"
                                    } else {
                                        "$key $refused [${row.of("ttr_refused_names")}]"
                                    }
                            }
                        }
                    val door =
                        Door { read ->
                            val source = apart.getValue(read.storage)
                            val rows = synchronized(source) { JdbcTables.query(source, read.sql, read.bindings).rows }
                            ReadResult(Table(read.columns, rows))
                        }

                    fun told(key: Map<String, Any?>?) =
                        decide(door, name, key, statement = statement).verdicts.rows.map { row ->
                            val id = row.candidate.values.single()
                            row.refused?.let { "$id ${it.reason} ${it.names}" } ?: "$id ${row.route}: ${row.because}"
                        }
                    withClue(name) {
                        wanted.map { it.first } shouldBe (1L..6L).toList()
                        // Rows that all say the same would not show that the second database was read.
                        wanted.map { it.second.substringAfter(' ') }.toSet().size shouldNotBe 1
                        told(null) shouldBe wanted.map { it.second }
                        for ((key, said) in wanted) told(mapOf("block_id" to key)) shouldBe listOf(said)
                    }
                } finally {
                    (apart.values + together).forEach { it.close() }
                }
            }
        }

        "a key decides for its candidate what the recipe without a key decides for it" {
            val doors = doors()
            // Every recipe that a step can ask by a key: a new one has to be added here.
            doors.keys shouldBe
                bundle.pieces.values
                    .filter { piece -> piece.recipe?.let { it.decision != null && it.recipe.given.isEmpty() } == true }
                    .filter {
                        it.recipe!!
                            .recipe.llmCalls
                            .isEmpty()
                    }.map { it.manifest.name }
                    .toSet()
            for ((recipe, door) in doors) {
                val name =
                    bundle.pieces
                        .getValue(recipe)
                        .recipe!!
                        .recipe.keyColumns
                        .single()
                val all = decide(door, recipe).verdicts.rows
                for ((candidate, rows) in all.groupBy { it.candidate }) {
                    withClue("$recipe $candidate") {
                        val key =
                            candidate
                                .getValue(name)
                                .jsonPrimitive.content
                                .toLong()
                        decide(door, recipe, mapOf(name to key)).verdicts.rows shouldBe rows
                    }
                }
            }
        }

        /** What the protocol has of a decision, once the ledger has kept it. */
        fun Decided.kept() = Json.parseToJsonElement("$record").jsonObject

        "a decision made again from its record is the same, with the same explanation, and reads nothing" {
            for ((recipe, door) in doors()) {
                val piece = bundle.pieces.getValue(recipe).recipe!!
                val name = piece.recipe.keyColumns.single()
                for (key in 1L..3L) {
                    withClue("$recipe $key") {
                        val first = decide(door, recipe, mapOf(name to key))
                        val reads = door.asked.size
                        val again =
                            Decisions(door, 1000, 1_000_000, Long.MAX_VALUE)
                                .again(recipe, piece, first.kept(), AMPLE)!!
                        again.verdicts shouldBe first.verdicts
                        again.record.getValue("explain") shouldBe first.record.getValue("explain")
                        again.record.containsKey("inputs") shouldBe false
                        door.asked.size shouldBe reads
                    }
                }
            }
        }

        "a value of every type is the same when it is read from the record" {
            val typed =
                listOf(
                    "date",
                    "timestamp",
                    "timestamptz",
                    "float",
                    "decimal",
                    "bool",
                ).map { ManifestColumn("a_$it", it) }
            val whole =
                PartsDoor(
                    BLOCKS + typed.map { it.name } to
                        listOf(
                            listOf(
                                1L,
                                9_007_199_254_740_993L,
                                "active",
                                LocalDate.parse("2026-02-28"),
                                LocalDateTime.parse("2026-02-28T23:59:59.123456"),
                                OffsetDateTime.parse("2026-02-28T23:59:59+02:00"),
                                0.1,
                                "12345678901234567890.10".toBigDecimal(),
                                false,
                            ),
                            listOf(1L, null, null, null, null, null, Double.POSITIVE_INFINITY, null, null).let {
                                listOf(2L) + it.drop(1)
                            },
                        ),
                )

            fun RecipeBlock.typed() = copy(parts = parts.map { it.copy(columns = it.columns + typed) })
            val piece = bundle.pieces.getValue("still_blocked").recipe!!
            for (key in 1L..2L) {
                val first = decide(whole, "still_blocked", mapOf("block_id" to key)) { it.typed() }
                val changed = piece.with(piece.body.copy(recipe = piece.recipe.typed()), null)
                val again =
                    Decisions(
                        whole,
                        1000,
                        1_000_000,
                        Long.MAX_VALUE,
                    ).again("still_blocked", changed, first.kept(), TIME)!!
                again.verdicts shouldBe first.verdicts
                val (columns, rows) = RecordedDecision("still_blocked", changed, first.kept()).inputs!!.values.single()
                val read =
                    decide(
                        PartsDoor(columns.map { it.name } to rows),
                        "still_blocked",
                        mapOf("block_id" to key),
                    ) { it.typed() }
                read.record.getValue("inputs") shouldBe first.record.getValue("inputs")
            }
        }

        "a decision made again is as of the start of its run, and not of today" {
            val door = PartsDoor(BLOCKS to listOf(listOf(1L, 10L, "active")))
            val piece = bundle.pieces.getValue("still_blocked").recipe!!
            val text = piece.statement(piece.decision!!.combine.file).trim().removeSuffix(";")
            val timed = "SELECT * REPLACE ('at ' || CAST(epoch_ms(:as_of) AS VARCHAR) AS because) FROM ($text)"
            val first = decide(door, "still_blocked", mapOf("block_id" to 1L), statement = timed)
            first.said() shouldBe listOf("1 active: at ${start.toEpochMilli()}")
            val again =
                Decisions(door, 1000, 1_000_000, Long.MAX_VALUE)
                    .again("still_blocked", piece.with(piece.body, timed), first.kept(), TIME)!!
            again.verdicts shouldBe first.verdicts
            again.record.getValue("asOf") shouldBe first.record.getValue("asOf")
        }

        "the candidate as the result has it is the one that was decided, for a key of every type" {
            val piece = bundle.pieces.getValue("still_blocked").recipe!!

            fun List<ManifestColumn>.keyed(type: String) =
                map { if (it.name == "block_id") it.copy(type = type) else it }

            /** The type, the key as it is bound, and what the row of the candidate has. */
            val keys =
                listOf(
                    Triple("int", 1L, 1L),
                    Triple("varchar", "A", "A  "),
                    Triple("varchar", "A  ", "A"),
                    // Of a type with a length, which no list of types has.
                    Triple("char(3)", "A", "A  "),
                    Triple("decimal", "1.5".toBigDecimal(), "1.50".toBigDecimal()),
                    Triple("float", 0.1, 0.1),
                    Triple("bool", true, true),
                    Triple("date", LocalDate.parse("2026-02-28"), LocalDate.parse("2026-02-28")),
                    Triple(
                        "timestamp",
                        LocalDateTime.parse("2026-02-28T22:30"),
                        LocalDateTime.parse("2026-02-28T22:30"),
                    ),
                    Triple(
                        "timestamptz",
                        LocalDateTime.parse("2026-02-28T22:30"),
                        OffsetDateTime.parse("2026-03-01T00:30+02:00"),
                    ),
                )
            for ((type, asked, row) in keys) {
                withClue("$type $asked") {
                    // Read whole: the door of the specs does not pass over the blanks, as a database does.
                    val recipe =
                        piece.recipe.copy(
                            parts = piece.recipe.parts.map { it.copy(columns = it.columns.keyed(type), keyed = false) },
                        )
                    val islands =
                        piece.body.islands.map { island ->
                            island.copy(outputs = island.outputs.map { it.copy(columns = it.columns.keyed(type)) })
                        }
                    val typed = piece.with(piece.body.copy(islands = islands, recipe = recipe), null)
                    val door = PartsDoor(BLOCKS to listOf(listOf(row, 10L, "active")))
                    val first = decide(door, "still_blocked", mapOf("block_id" to asked), performed = typed)
                    val kept = RecordedDecision("still_blocked", typed, first.kept())
                    kept.isOf(
                        first.verdicts.rows
                            .single()
                            .candidate,
                    ) shouldBe true
                    kept.isOf(first.kept().getValue("key").jsonObject) shouldBe true
                    val again =
                        Decisions(
                            door,
                            1000,
                            1_000_000,
                            Long.MAX_VALUE,
                        ).again("still_blocked", typed, first.kept(), TIME)!!
                    again.verdicts shouldBe first.verdicts
                }
            }
        }

        "two candidates with one key, or one without a key, fail the decision, in every mode" {
            val twice = listOf(listOf(1L, 10L, "active"), listOf(1L, 11L, "active"), listOf(2L, 20L, "active"))
            val none = listOf(listOf(null, 10L, "active"), listOf(2L, 20L, "active"))
            for (recipe in listOf("still_blocked", "notify_block")) {
                failure { decide(PartsDoor(BLOCKS to twice), recipe) }.message shouldBe
                    "the recipe $recipe finds two candidates with one block_id (duplicate-key)"
                failure { decide(PartsDoor(BLOCKS to twice), recipe, mapOf("block_id" to 1L)) }.message shouldBe
                    "the recipe $recipe finds two candidates with one block_id (duplicate-key)"
                failure { decide(PartsDoor(BLOCKS to none), recipe) }.message shouldBe
                    "the recipe $recipe finds a candidate without a block_id (null-key)"
            }
            // Of two storages: the candidates come from a join, which gives the block once for each earlier verdict.
            val joined =
                PartsDoor(
                    WHOLE_BLOCKS to listOf(listOf(1L, 10L, "t", "active")),
                    EARLIER to listOf(listOf("r1", 1L, 10L, "keep"), listOf("r2", 1L, 10L, "keep")),
                )
            failure { decide(joined, "block_before") }.message.orEmpty() shouldContain "(duplicate-key)"
            // Without a customer no invoice is found, and nothing overdue would release the block.
            val nobody =
                PartsDoor(
                    PAYMENT_BLOCKS to listOf(listOf(null, 10L, "active", 7L)),
                    INVOICES to listOf(listOf(null, 7L, 100L, "9000.00".toBigDecimal())),
                )
            failure { decide(nobody, "release_payment_block") }.message.orEmpty() shouldContain "(null-key)"
        }

        "with a key, only the asked candidate's key is guarded: another's fault does not fail its step" {
            val twice =
                PartsDoor(
                    BLOCKS to listOf(listOf(1L, 10L, "active"), listOf(1L, 11L, "active"), listOf(2L, 20L, "active")),
                )
            val none = PartsDoor(BLOCKS to listOf(listOf(null, 10L, "active"), listOf(2L, 20L, "active")))

            /** The rows of the others come too: the part is read whole. */
            fun by(
                door: Door,
                block: Long?,
            ) = decide(door, "still_blocked", block?.let { mapOf("block_id" to it) }) { recipe ->
                recipe.copy(parts = recipe.parts.map { it.copy(keyed = false) })
            }
            failure { by(twice, null) }.message.orEmpty() shouldContain "(duplicate-key)"
            failure { by(twice, 1L) }.message.orEmpty() shouldContain "(duplicate-key)"
            failure { by(none, null) }.message.orEmpty() shouldContain "(null-key)"
            for (door in listOf(twice, none)) by(door, 2L).said() shouldBe listOf("2 active: the block is active")
        }

        "a key is compared by its value: trailing blanks and the way a number is written do not count" {
            fun table(vararg keys: Any?) = Table(listOf(ManifestColumn("k", "TEXT")), keys.map { listOf(it) })

            fun found(
                asked: Any?,
                vararg keys: Any?,
            ) = CandidateKeys.narrowed(table(*keys), mapOf("k" to BoundValue("TEXT", asked))).rows.map { it.single() }
            found("AB", "AB  ", "ab", " AB") shouldBe listOf("AB  ")
            found("AB  ", "AB") shouldBe listOf("AB")
            found(1L, BigDecimal("1.0"), 1, 1.0, 10L, "1") shouldBe listOf(BigDecimal("1.0"), 1, 1.0)
            // So two such rows are one candidate, twice.
            CandidateKeys.keysOf(table(1L, BigDecimal("1.0")), listOf("k")).distinct().size shouldBe 1
            CandidateKeys.keysOf(table("AB", "AB "), listOf("k")).distinct().size shouldBe 1
        }

        "candidates that the decision does not read cannot be found" {
            for (recipe in listOf("still_blocked", "block_before")) {
                val piece = bundle.pieces.getValue(recipe).recipe!!
                piece.decision!!.candidates shouldNotBe null
                val body = piece.body
                val without =
                    body.islands.map { island ->
                        if (island.name != body.recipe.roles.decision) return@map island
                        island.copy(
                            outputs = island.outputs.map { it.copy(combine = it.combine!!.copy(parts = emptyList())) },
                        )
                    }
                piece.with(body.copy(islands = without), null).decision!!.candidates shouldBe null
            }
        }

        "a part that is read by the key and lacks its column fails the decision, which names it" {
            val door = PartsDoor(BLOCKS to emptyList())
            val part =
                bundle.pieces
                    .getValue("still_blocked")
                    .recipe!!
                    .recipe.parts
                    .single()
            val failed =
                failure {
                    decide(door, "still_blocked", mapOf("block_id" to 1L)) {
                        it.copy(parts = listOf(part.copy(columns = part.columns.drop(1))))
                    }
                }
            failed.message shouldBe "the recipe still_blocked reads the part ${part.name} by [block_id], which it lacks"
            door.asked.size shouldBe 0
        }

        "a part that the compiler does not mark for the key is read whole" {
            val door = PartsDoor(BLOCKS to listOf(listOf(1L, 10L, "active"), listOf(2L, 20L, "removed")))
            val decided =
                decide(door, "still_blocked", mapOf("block_id" to 1L)) { recipe ->
                    recipe.copy(parts = recipe.parts.map { it.copy(keyed = false) })
                }
            door.asked.single().bindings shouldBe emptyMap()
            decided.said() shouldBe listOf("1 active: the block is active")
        }

        "at most four parts are read at once, and those of a large decision one after the other" {
            val open = AtomicInteger()
            val most = AtomicInteger()
            val door = PartsDoor(BLOCKS to listOf(listOf(1L, 10L, "active")))
            door.onRead = {
                most.accumulateAndGet(open.incrementAndGet(), ::maxOf)
                delay(100)
                open.decrementAndGet()
            }
            val recipe = bundle.pieces.getValue("still_blocked").recipe!!
            val part = recipe.recipe.parts.single()
            val names = listOf(part.name) + (1..7).map { "more_$it" }
            val body = recipe.body.copy(recipe = recipe.recipe.copy(parts = names.map { part.copy(name = it) }))
            val islands =
                body.islands.map { island ->
                    val outputs = island.outputs.map { it.copy(combine = it.combine?.copy(parts = names)) }
                    island.copy(outputs = outputs)
                }
            for ((large, together) in listOf(false to 4, true to 1)) {
                door.asked.clear()
                most.set(0)
                val performed = recipe.with(body.copy(islands = islands), null)
                decide(door, "still_blocked", performed = performed, large = large).said() shouldBe
                    listOf("1 active: the block is active")
                door.asked.size shouldBe 8
                most.get() shouldBe together
            }
        }

        "a statement is given the start of the run, and a parameter only as exactly as the door takes it" {
            val door =
                PartsDoor(PAYMENT_BLOCKS to listOf(listOf(1L, 10L, "active", 7L)), INVOICES to emptyList())

            fun asked(
                tolerance: String,
                vararg params: String,
            ) = decide(door, "release_payment_block") { recipe ->
                recipe.copy(
                    parameters = recipe.parameters.map { it.copy(value = tolerance) },
                    parts = recipe.parts.map { it.copy(params = params.toList()) },
                )
            }
            asked("50.00", "as_of")
            door.asked.map { it.bindings } shouldBe List(2) { mapOf("as_of" to BoundValue("datetime", start)) }
            failure { asked("12345678901234567.89", "invoice_tolerance") }.message shouldBe
                "the argument invoice_tolerance has more digits than a query can be given"
        }

        "a decision that answers other columns than it should is named by what lacks" {
            val door = PartsDoor(BLOCKS to emptyList())
            val text = "SELECT 1 AS block_id, 'a' AS route, 'b' AS because, NULL AS ttr_refused, NULL AS ttr_explain"
            failure { decide(door, "still_blocked", statement = text) }.message shouldBe
                "the decision of the recipe still_blocked answers no [ttr_refused_names]"
        }

        /** The statement of [recipe] as it was compiled, in the place of `t` in [text]. */
        fun around(
            recipe: String,
            text: String,
        ): String {
            val piece = bundle.pieces.getValue(recipe).recipe!!
            val compiled = piece.statement(piece.decision!!.combine.file).trim().removeSuffix(";")
            return "WITH t AS ($compiled) $text"
        }

        /** What is wrong with an answer, by its numbers: without a key, without a candidate, repeated, unanswered. */
        fun NotDecided.misfits() =
            record.getValue("misfits").jsonObject.let { all ->
                listOf("withoutKey", "withoutCandidate", "candidatesRepeated", "candidatesUnanswered")
                    .also { all.keys shouldBe it.toSet() }
                    .map { all.text(it).toInt() }
            }

        val twoBlocks = listOf(listOf(1L, 10L, "active"), listOf(2L, 20L, "active"))
        val whole = "SELECT * FROM t UNION ALL"
        val noKey = "$whole SELECT * REPLACE (NULL AS block_id) FROM t WHERE block_id = 1"
        val stranger = "$whole SELECT * REPLACE (block_id + 100 AS block_id) FROM t WHERE block_id = 1"
        val repeated = "$whole SELECT * FROM t WHERE block_id = 1"
        val unanswered = "SELECT * FROM t WHERE block_id <> 1"

        "an answer that does not fit its candidates is no decision: the record has the numbers, the message no key" {
            for ((text, numbers) in listOf(
                noKey to listOf(1, 0, 0, 0),
                stranger to listOf(0, 1, 0, 0),
                repeated to listOf(0, 0, 1, 0),
                unanswered to listOf(0, 0, 0, 1),
            )) {
                for (key in listOf(null, mapOf("block_id" to 1L))) {
                    withClue("$text $key") {
                        val door = PartsDoor(BLOCKS to twoBlocks)
                        val failed =
                            failure { decide(door, "still_blocked", key, statement = around("still_blocked", text)) }
                        failed.misfits() shouldBe numbers
                        val (none, other, more, without) = numbers
                        failed.message shouldBe
                            "the decision of the recipe still_blocked does not fit its candidates: $none rows " +
                            "without a key, $other rows about no candidate, $more candidates with too many rows and " +
                            "$without without any"
                        failed.code shouldBe FailureCode.OWN
                        door.asked.size shouldBe 1
                    }
                }
            }
        }

        "a fault about another candidate fails the decision of the one that was asked for too" {
            for ((text, numbers) in listOf(repeated to listOf(0, 0, 1, 0), unanswered to listOf(0, 0, 0, 1))) {
                failure {
                    decide(
                        PartsDoor(BLOCKS to twoBlocks),
                        "still_blocked",
                        mapOf("block_id" to 2L),
                        statement = around("still_blocked", text),
                    ) { recipe -> recipe.copy(parts = recipe.parts.map { it.copy(keyed = false) }) }
                }.misfits() shouldBe numbers
            }
        }

        "where every matching row counts, a candidate may have more rows than one, and has one at least" {
            val door = PartsDoor(BLOCKS to twoBlocks + listOf(listOf(3L, 0L, "removed")))

            fun by(text: String) = decide(door, "notify_block", statement = around("notify_block", text))
            // The first two have two rows each, and the third has one that says that nothing matched.
            by("SELECT * FROM t").verdicts.rows.size shouldBe 5
            by(repeated).verdicts.rows.size shouldBe 7
            failure { by(unanswered) }.misfits() shouldBe listOf(0, 0, 0, 1)
            failure { by("SELECT * FROM t WHERE route IS NOT NULL") }.misfits() shouldBe listOf(0, 0, 0, 1)
            failure { by(stranger) }.misfits() shouldBe listOf(0, 2, 0, 0)
            failure { by(noKey) }.misfits() shouldBe listOf(2, 0, 0, 0)
        }

        "in a first table a candidate that no row takes has its row, and so has one that is refused" {
            val otherwise =
                decide(
                    PartsDoor(PAYMENT_BLOCKS to listOf(listOf(1L, 10L, "active", 7L)), INVOICES to emptyList()),
                    "release_payment_block",
                )
            otherwise.verdicts.rows.size shouldBe 1
            val refused = decide(PartsDoor(LINES to listOf(listOf(1L, 5L, 1L)), LIMITS to emptyList()), "line_fits")
            refused.refused() shouldBe listOf("1 missing_input [low, high]")
        }

        "of a recipe whose manifest does not say the mode only the rows about nobody are known to be wrong" {
            fun by(text: String) =
                decide(PartsDoor(BLOCKS to twoBlocks), "still_blocked", statement = around("still_blocked", text)) {
                    it.copy(decision = it.decision.copy(mode = emptyMap()))
                }
            by(repeated).verdicts.rows.size shouldBe 3
            by(unanswered).verdicts.rows.size shouldBe 1
            failure { by(stranger) }.misfits() shouldBe listOf(0, 1, 0, 0)
            failure { by(noKey) }.misfits() shouldBe listOf(1, 0, 0, 0)
        }

        "without a candidate there is no row to have, and one that comes is about nobody" {
            val door = PartsDoor(BLOCKS to emptyList())
            decide(door, "still_blocked").let {
                it.verdicts.rows shouldBe emptyList()
                it.record.containsKey("misfits") shouldBe false
            }
            val made =
                "SELECT 7 AS block_id, 'a' AS route, 'b' AS because, NULL AS ttr_refused, NULL AS ttr_refused_names, " +
                    "NULL AS ttr_explain"
            failure { decide(door, "still_blocked", statement = made) }.misfits() shouldBe listOf(0, 1, 0, 0)
        }

        "a row is about its candidate also when the answer writes the key in another form" {
            val text = "SELECT * REPLACE (CAST(block_id AS DECIMAL(10, 2)) AS block_id) FROM t"
            for (key in listOf(null, mapOf("block_id" to 1L))) {
                val door = PartsDoor(BLOCKS to twoBlocks)
                val decided = decide(door, "still_blocked", key, statement = around("still_blocked", text))
                decided.verdicts.rows.size shouldBe (if (key == null) 2 else 1)
            }
        }

        "a key is its candidate's in every form that a source gives and the statement's database does not keep" {
            fun of(type: String): (RecipeBlock) -> RecipeBlock =
                { recipe ->
                    recipe.copy(
                        parts =
                            recipe.parts.map { part ->
                                part.copy(
                                    columns =
                                        part.columns.map { if (it.name == "block_id") it.copy(type = type) else it },
                                )
                            },
                    )
                }
            // Finer than a microsecond, which is as fine as that database is; it cuts toward 1970.
            val times =
                listOf(
                    "2026-01-02T03:04:05.1234567",
                    "1950-01-02T03:04:05.1234567",
                    "1969-12-31T23:59:59.9999999",
                    "1753-01-01T00:00:00.0000001",
                    "9999-12-31T23:59:59.9999999",
                ).map(LocalDateTime::parse)
            for ((type, keys) in listOf(
                "timestamp" to times,
                "timestamptz" to times.map { it.atOffset(ZoneOffset.UTC) },
                "timestamptz" to times.map { it.atOffset(ZoneOffset.ofHours(2)) },
                "decimal" to listOf("1.10", "2.125", "3").map(String::toBigDecimal),
                "text" to listOf("A1   ", "   ", " A1"),
                "float" to listOf(0.1, 1e300, -0.0),
                "date" to listOf("2026-01-02", "1969-12-31").map(LocalDate::parse),
                "bool" to listOf(true, false),
            )) {
                val door = PartsDoor(BLOCKS to keys.mapIndexed { i, key -> listOf(key, 10L + i, "active") })
                withClue("$type $keys") {
                    decide(door, "still_blocked", change = of(type)).verdicts.rows.size shouldBe keys.size
                    for (key in keys) {
                        val asked = mapOf("block_id" to key)
                        decide(door, "still_blocked", asked, change = of(type)).verdicts.rows.size shouldBe 1
                    }
                }
            }
            // A read cannot be asked for a key of so many digits, but one of all rows can have it.
            val long = listOf("1".repeat(38), "2").map { listOf(it.toBigDecimal(), 10L, "active") }
            decide(PartsDoor(BLOCKS to long), "still_blocked", change = of("decimal")).verdicts.rows.size shouldBe 2
            // The statement cannot tell these two apart, so they are one candidate twice.
            val close = listOf(times.first(), times.first().plusNanos(1)).map { listOf(it, 10L, "active") }
            failure {
                decide(PartsDoor(BLOCKS to close), "still_blocked", change = of("timestamp"))
            }.message shouldContain "(duplicate-key)"
        }

        "a decision made again is held against its candidates too, and one of an old record still stands" {
            val piece = bundle.pieces.getValue("still_blocked").recipe!!
            val part = piece.decision!!.parts.single()
            // As a run kept it before a stray row ended a decision: the source took another block's key for this one's.
            val record =
                Json
                    .parseToJsonElement(
                        """{"recipe": "still_blocked", "fingerprint": "sha256:f", "asOf": "2026-01-02T03:04:05Z",
                        "key": {"block_id": 1}, "parameters": {}, "reads": [], "inputs": {"${part.name}": {"columns": [
                          {"name": "block_id", "type": "int"}, {"name": "order_number", "type": "int"},
                          {"name": "state", "type": "text"}], "rows": [[1, 10, "active"], [2, 20, "removed"]]}}}""",
                    ).jsonObject

            fun by(text: String) =
                Decisions(PartsDoor(), 1000, 1_000_000, Long.MAX_VALUE)
                    .again("still_blocked", piece.with(piece.body, around("still_blocked", text)), record, AMPLE)!!
            by("SELECT * FROM t").said() shouldBe listOf("1 active: the block is active")
            failure { by(repeated) }.misfits() shouldBe listOf(0, 0, 1, 0)
        }

        "the record has the reads, the instant, the parameters and the rows; for a key the whole explanation" {
            val door =
                PartsDoor(
                    PAYMENT_BLOCKS to listOf(listOf(1L, 10L, "active", 7L)),
                    INVOICES to listOf(listOf(1L, 7L, 100L, "20.00".toBigDecimal())),
                )
            val record = decide(door, "release_payment_block", mapOf("block_id" to 1L)).record
            record.text("asOf") shouldBe "2026-01-02T03:04:05Z"
            record.getValue("key") shouldBe Json.parseToJsonElement("""{"block_id": 1}""")
            record.getValue("parameters") shouldBe Json.parseToJsonElement("""{"invoice_tolerance": 50.00}""")
            val parts =
                bundle.pieces
                    .getValue("release_payment_block")
                    .recipe!!
                    .recipe.parts
            record.getValue("reads").jsonArray shouldContainExactlyInAnyOrder
                parts.map { part ->
                    Json.parseToJsonElement(
                        """{"part": "${part.name}", "storage": "erp_db", "statement": "${part.file}",
                            "sha256": "${part.sha256}", "rows": 1,
                            "parameters": [{"name": "_au_port_0_0", "type": "int", "value": 1}]}""",
                    )
                }
            val inputs =
                record
                    .getValue("inputs")
                    .jsonObject.values
                    .map { it.jsonObject.getValue("rows") }
            inputs shouldContainExactlyInAnyOrder
                listOf(
                    Json.parseToJsonElement("""[[1, 10, "active", 7]]"""),
                    Json.parseToJsonElement("""[[1, 7, 100, 20.00]]"""),
                )
            // The table's three rows with tests; its `else` has none.
            rowsOf(record).size shouldBe 3

            val batch = decide(door, "release_payment_block").record
            batch.containsKey("inputs") shouldBe false
            rowsOf(batch).map { it.jsonObject.text("row") } shouldBe listOf("3")
        }

        "input rows that are too large are not kept, and the record says so; the decision stands" {
            val door = PartsDoor(BLOCKS to listOf(listOf(1L, 10L, "active")))
            val decided = decide(door, "still_blocked", mapOf("block_id" to 1L), keep = 20)
            decided.said() shouldBe listOf("1 active: the block is active")
            val inputs = decided.record.getValue("inputs").jsonObject
            decided.record
                .getValue("explain")
                .jsonObject
                .text("notKept") shouldBe "true"
            inputs.text("notKept") shouldBe "true"
            inputs.text("bytes").toInt() shouldBe
                decide(door, "still_blocked", mapOf("block_id" to 1L))
                    .record
                    .getValue("inputs")
                    .toString()
                    .length
        }

        "a view that row security narrows, and a read at its ceiling, give no decision" {
            val door = PartsDoor(BLOCKS to List(3) { listOf(it.toLong(), 10L, "active") })
            decide(door, "still_blocked", ceiling = 4).verdicts.candidates shouldBe 3
            failure { decide(door, "still_blocked", ceiling = 3) }.message shouldBe
                "a read of the recipe still_blocked may not be complete (candidates-truncated)"
            for ((warning, code) in mapOf(
                "security_predicate_applied" to "restricted-view",
                "top_n_applied" to "candidates-truncated",
            )) {
                door.warnings = setOf(warning)
                failure { decide(door, "still_blocked") }.message.orEmpty() shouldContain "($code)"
            }
        }

        "one read that is narrowed or cut gives no decision, whichever of the recipe's reads it is" {
            fun blocks(count: Long) = PAYMENT_BLOCKS to (1L..count).map { listOf(it, 10L * it, "active", 7L) }

            fun invoices(count: Long) =
                INVOICES to (1L..count).map { listOf(1L, 7L, 100L + it, "900.00".toBigDecimal()) }
            val recipe = "release_payment_block"
            val door = PartsDoor(blocks(2), invoices(2))
            decide(door, recipe).verdicts.candidates shouldBe 2
            for (read in listOf(PAYMENT_BLOCKS, INVOICES)) {
                door.warned = { asked -> asked.columns.map { it.name } == read }
                for (key in listOf(null, mapOf("block_id" to 1L))) {
                    for ((warning, code) in mapOf(
                        "security_predicate_applied" to "restricted-view",
                        "top_n_applied" to "candidates-truncated",
                    )) {
                        withClue("$warning of the read $read, for the key $key") {
                            door.warnings = setOf(warning)
                            failure { decide(door, recipe, key) }.message.orEmpty() shouldContain "($code)"
                        }
                    }
                }
            }
            // The ceiling is counted for each read, and here only one of them reaches it.
            decide(PartsDoor(blocks(2), invoices(2)), recipe, ceiling = 3).verdicts.candidates shouldBe 2
            for ((name, many) in mapOf(
                "the blocks" to PartsDoor(blocks(3), invoices(1)),
                "the invoices" to PartsDoor(blocks(1), invoices(3)),
            )) {
                withClue("$name are as many as the ceiling") {
                    failure { decide(many, recipe, ceiling = 3) }.message shouldBe
                        "a read of the recipe $recipe may not be complete (candidates-truncated)"
                }
            }
        }

        "a refused read is named by its code; what the door said is for the record only, and it is not repeated" {
            val door = PartsDoor(BLOCKS to emptyList())
            door.onRead = { refuse("PERMISSION_DENIED", "no rights on db7.internal") }
            val failed = failure { decide(door, "still_blocked") }
            failed.message shouldBe "a read of the recipe still_blocked was refused: PERMISSION_DENIED"
            failed.code shouldBe FailureCode.of("PERMISSION_DENIED")
            failed.record.text("cause") shouldBe "no rights on db7.internal"
            door.asked.size shouldBe 1
        }

        "a read that never left for want of a token is tried again" {
            val left = AtomicInteger(2)
            val door = PartsDoor(BLOCKS to listOf(listOf(1L, 10L, "active")))
            door.onRead = { if (left.getAndDecrement() > 0) refuse("identity-unavailable", "no") }
            decide(door, "still_blocked").verdicts.candidates shouldBe 1
            door.asked.size shouldBe 3
        }

        "without a token it is tried as long as there is time, with pauses that grow up to 5 s" {
            for ((chance, waits) in listOf(
                0.0 to listOf(200L, 400L, 800L, 1_600L, 3_200L, 5_000L, 5_000L, 5_000L, 5_000L),
                0.5 to listOf(250L, 500L, 1_000L, 2_000L, 4_000L, 6_250L, 6_250L, 6_250L),
            )) {
                withClue("chance $chance") {
                    var time = 0L
                    val pauses = mutableListOf<Long>()
                    val door = PartsDoor(BLOCKS to emptyList())
                    door.onRead = { refuse("identity-unavailable", "no") }
                    val failed =
                        failure {
                            decide(
                                door,
                                "still_blocked",
                                timeout = Duration.ofSeconds(30),
                                now = { time },
                                chance = { chance },
                                pause = {
                                    pauses += it.toMillis()
                                    time += it.toNanos()
                                },
                            )
                        }
                    failed.message shouldBe "a read of the recipe still_blocked was refused: identity-unavailable"
                    pauses shouldBe waits
                    door.asked.size shouldBe waits.size + 1
                }
            }
        }

        "the time is for the whole evaluation" {
            val door = PartsDoor(BLOCKS to emptyList())
            door.onRead = { delay(20_000) }
            val took =
                measureTimeMillis {
                    failure { decide(door, "still_blocked", timeout = Duration.ofMillis(500)) }.message shouldBe
                        "the recipe still_blocked was not decided within 500 ms"
                }
            took shouldBeLessThan 5_000
        }

        "a silent identity provider gets no more than the time of the evaluation" {
            val query =
                object : QueryRun {
                    override fun run(request: RunRequest) = error("not asked")

                    override suspend fun compile(request: RunRequest) = error("not asked")
                }
            // It takes the connection and never answers.
            ServerSocket(0, 5, InetAddress.getByName("127.0.0.1")).use { silent ->
                val url = "http://127.0.0.1:${silent.localPort}/token"
                val tokens = ServiceTokens.keycloak(mapOf("DECIDER" to "id:secret"), url)
                val door = QueryDoor(query, mapOf("hero/erp_db" to "hero_world"), tokens)
                val named = RunIdentity(caller, RunAsRef.Named("decider"), "decider", credential = "DECIDER")
                val took =
                    measureTimeMillis {
                        failure {
                            decide(door, "still_blocked", timeout = Duration.ofSeconds(1), identified = named)
                        }
                    }
                took shouldBeLessThan 5_000
            }
        }

        "the door itself gives a silent identity provider no more than the time of its read" {
            val query =
                object : QueryRun {
                    override fun run(request: RunRequest) = error("not asked")

                    override suspend fun compile(request: RunRequest) = error("not asked")
                }
            ServerSocket(0, 5, InetAddress.getByName("127.0.0.1")).use { silent ->
                val url = "http://127.0.0.1:${silent.localPort}/token"
                val tokens = ServiceTokens.keycloak(mapOf("DECIDER" to "id:secret"), url)
                val door = QueryDoor(query, mapOf("hero/erp_db" to "hero_world"), tokens)
                val read =
                    DoorRead(
                        run = UUID.randomUUID(),
                        island = "verdict/part",
                        world = "hero",
                        storage = "erp_db",
                        sql = "SELECT 1",
                        bindings = emptyMap(),
                        identity = RunIdentity(caller, RunAsRef.Named("decider"), "decider", credential = "DECIDER"),
                        modelFp = bundle.modelFp,
                        readCeiling = 10,
                        columns = emptyList(),
                        timeout = Duration.ofSeconds(1),
                        objectsRead = emptySet(),
                    )
                val took = measureTimeMillis { runCatching { runBlocking { door.read(read) } }.isFailure shouldBe true }
                took shouldBeLessThan 5_000
            }
        }

        "a read whose answer was refused for its size fails the decide at once, and the size is said" {
            val said = "a message of 4194305 bytes is over the limit of 4194304 bytes (grpc.max-message-size-bytes)"
            val door = PartsDoor()
            door.onRead = {
                throw AutomationException(
                    ErrorCode.DOOR_REFUSED,
                    said,
                    buildJsonObject { put("code", "message-too-large") },
                )
            }
            val failed = failure { decide(door, "still_blocked") }
            failed.message shouldBe "a read of the recipe still_blocked was refused: $said"
            failed.code shouldBe FailureCode.OWN
            door.asked.size shouldBe 1
        }

        "a decimal of 39 digits, as a parameter or as a value, gives no decision and is named" {
            val long = BigDecimal("1".repeat(37) + ".25")
            val door =
                PartsDoor(
                    PAYMENT_BLOCKS to listOf(listOf(1L, 10L, "active", 7L)),
                    INVOICES to listOf(listOf(1L, 7L, 100L, long)),
                )
            val message = failure { decide(door, "release_payment_block") }.message.orEmpty()
            message shouldContain "the column open_amount of p_"
            message shouldContain "needs numbers of more than 38 digits"
        }

        "above 500 candidates the result has counts" {
            fun verdicts(count: Long): JsonObject {
                val rows = (1..count).map { listOf(it, 5L, it) }
                // The first has no limits, and the second fits.
                val limits = (2..count).map { listOf(it, if (it == 2L) 1L else 6L, 9L) }
                return decide(PartsDoor(LINES to rows, LIMITS to limits), "line_fits").verdicts.summary()
            }
            verdicts(
                500,
            ).let { it.getValue("decisions").jsonArray.size to it.getValue("refused").jsonArray.size } shouldBe
                (498 to 2)
            verdicts(501) shouldBe
                Json.parseToJsonElement(
                    """{"decisions": [{"recipe": "line_fits", "candidates": 499, "routes": {"short": 499}}],
                        "refused": [{"recipe": "line_fits", "candidates": 2,
                                     "reasons": {"missing_input": 1, "no_row": 1}}]}""",
                )
        }

        "what is given to a caller names no server" {
            val door = PartsDoor(BLOCKS to emptyList())
            door.onRead = { throw AutomationException(ErrorCode.OUT_OF_SCOPE_READ, "er.entity.secret at db7") }
            val failed = failure { decide(door, "still_blocked") }
            withClue(failed.message) {
                failed.message.orEmpty() shouldContain "out-of-scope-read"
                failed.message.orEmpty() shouldNotContain "db7"
            }
        }
    })

private val TIME: Duration = Duration.ofSeconds(20)

/** For what shows no time: the first case of a process also loads the database, which takes a while on a busy machine. */
private val AMPLE: Duration = Duration.ofMinutes(2)
private val BLOCKS = listOf("block_id", "order_number", "state")
private val PAYMENT_BLOCKS = listOf("block_id", "order_number", "state", "customer")
private val INVOICES = listOf("block_id", "customer", "invoice_id", "open_amount")
private val WHOLE_BLOCKS = listOf("block_id", "order_number", "block_type", "state")
private val EARLIER = listOf("run", "block_id", "order_number", "route")
private val STOCK_BLOCKS = listOf("block_id", "order_number", "state", "substitute_agreed")
private val MISSING = listOf("block_id", "line_id", "short_quantity")
private val LINES = listOf("line_id", "quantity", "item")
private val LIMITS = listOf("line_id", "low", "high")

/** The rows of the table in the one explanation of a record. */
private fun rowsOf(record: JsonObject): JsonArray =
    record
        .getValue("explain")
        .jsonArray
        .single()
        .jsonObject
        .getValue("explain")
        .jsonObject
        .getValue("tables")
        .jsonArray
        .single()
        .jsonObject
        .getValue("rows")
        .jsonArray

private fun refuse(
    code: String,
    message: String,
): Nothing = throw AutomationException(ErrorCode.DOOR_REFUSED, message, buildJsonObject { put("code", code) })

private fun JsonObject.text(name: String): String = getValue(name).jsonPrimitive.content

private fun database(sql: String): Connection =
    DriverManager.getConnection("jdbc:duckdb:").also { made -> made.createStatement().use { it.execute(sql) } }

/** The same recipe with another manifest, and with another text of its decision. */
private fun RecipePiece.with(
    body: RecipeBody,
    decision: String?,
): RecipePiece {
    val texts = RecipePiece.files(this.body).associate { (file, _) -> file to statement(file) }
    return RecipePiece(body, texts + (decision?.let { mapOf(this.decision!!.combine.file to it) }.orEmpty()))
}
