// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.AppenderBase
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.longs.shouldBeLessThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import kotlinx.serialization.json.jsonObject
import org.cibseven.bpm.engine.OptimisticLockingException
import org.slf4j.LoggerFactory
import org.tatrman.automation.Logged
import org.tatrman.automation.config.WorkflowConfig
import org.tatrman.automation.journal.Pause
import org.tatrman.automation.journal.query
import org.tatrman.automation.journal.readCommitted
import org.tatrman.automation.workflow.WorkflowRig.Companion.replicas
import org.tatrman.automation.workflow.WorkflowRig.Companion.rig
import shared.libs.db.common.DatabaseConnection
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.exists
import kotlin.io.path.readLines

/** Large decisions wait for each other in the engine, on its own tables. It fails when an upgrade changes how a job goes back. */
class LargeDecisionsSpec :
    StringSpec({
        val begun = CopyOnWriteArrayList<UUID>()
        val now = AtomicInteger()
        val most = AtomicInteger()
        val gates = CopyOnWriteArrayList<CountDownLatch>()

        fun gate() = CountDownLatch(1).also(gates::add)
        beforeEach {
            begun.clear()
            gates.clear()
            now.set(0)
            most.set(0)
        }

        fun decision(
            recipe: String = "demo.orders.lines",
            work: (StepCall) -> StepAnswer,
        ) = Step("decide", write = false, evaluates = evaluated(recipe)) {
            most.accumulateAndGet(now.incrementAndGet(), ::maxOf)
            begun += it.run
            try {
                work(it)
            } finally {
                now.decrementAndGet()
            }
        }

        /** Workflows of one decision each, and `let`, which has none. */
        fun served(vararg decisions: Pair<String, Step>) =
            Served(
                *decisions
                    .mapIndexed { i, (name, step) ->
                        StandIns(linkedMapOf("pick" to step), Duration.ofMinutes(5), name, "wf_demo_${i}_000000000000")
                    }.toTypedArray(),
                StandIns(linkedMapOf("a" to read()), Duration.ofMinutes(5), "let", "wf_demo_let_000000000000"),
            )

        fun WorkflowRig.waiting(): Int =
            rows(
                "SELECT count(*) FROM engine.act_ru_job " +
                    "WHERE type_ = 'message' AND lock_owner_ IS NULL AND duedate_ IS NOT NULL",
            ) { it.getInt(1) }.single()

        /** The jobs of runs whose decision has not begun, and that nobody else can take: `run seconds`. */
        fun WorkflowRig.locked(): List<String> =
            rows(
                "SELECT e.business_key_, extract(epoch FROM j.lock_exp_time_ - now())::int FROM engine.act_ru_job j " +
                    "JOIN engine.act_ru_execution e ON e.id_ = j.process_instance_id_ " +
                    "WHERE j.type_ = 'message' AND j.lock_owner_ IS NOT NULL",
            ) { it.getString(1) to it.getInt(2) }
                .filter { (run, _) -> begun.none { "$it" == run } }
                .map { (run, seconds) -> "$run $seconds" }

        /** Says at once why the jobs do not wait: they are being made, or they are left locked. */
        fun WorkflowRig.waits(
            jobs: Int,
            atOnce: Int = 1,
        ) {
            var since = System.nanoTime()
            await("$jobs job(s) wait") {
                check(most.get() <= atOnce) { "${most.get()} decisions are made at once" }
                val locked = locked()
                if (locked.isEmpty()) since = System.nanoTime()
                check(System.nanoTime() - since < 4_000_000_000) { "still locked, for so many s: $locked" }
                waiting().takeIf { it == jobs }
            }
        }

        /** Soon enough that it was offered when the place came free, and not only after its pause. */
        fun WorkflowRig.wokenAt(
            run: UUID,
            from: Long,
        ) {
            sealed(run).text("status") shouldBe "done"
            withClue("the next one was not offered when the place came free, ms") {
                Duration.ofNanos(System.nanoTime() - from).toMillis() shouldBeLessThan 3_000
            }
        }

        /** Whatever comes of [block], what was made to stand goes on: the engine waits for it when it closes. */
        fun large(
            workflows: Workflows,
            block: (WorkflowRig) -> Unit,
        ) = rig(workflows) {
            try {
                block(it)
            } finally {
                gates.forEach(CountDownLatch::countDown)
            }
        }

        /** With a lock that lapses soon: a job that ends with an error of its own is taken again only after that. */
        fun short(
            workflows: Workflows,
            block: (WorkflowRig) -> Unit,
        ) {
            WorkflowRig.reset()
            WorkflowRig(workflows, LargeProcess.SHORT).use {
                it.engine.start()
                block(it)
            }
        }

        fun CountDownLatch.held() = check(await(60, TimeUnit.SECONDS)) { "the spec never opened the gate" }

        "two at once run one after the other, and the second has no row before it begins" {
            val gate = gate()
            val lines = decision { if (begun.size == 1) gate.held().let { StepAnswer.Done() } else StepAnswer.Done() }
            large(served("lines" to lines)) {
                val first = it.request("r1", workflow = "lines")
                await("the first is made") { begun.firstOrNull() }
                val second = it.request("r2", workflow = "lines")
                it.waits(1)
                it.journal(second).shouldBeEmpty()
                it.journal(first) shouldContainExactly listOf("pick started - 1")
                gate.countDown()
                // Offered at once, long before its pause is over.
                it.wokenAt(second, System.nanoTime())
                it.sealed(first).text("status") shouldBe "done"
                it.journal(second) shouldContainExactly listOf("pick finished ok - 1")
                begun shouldContainExactly listOf(first, second)
                most.get() shouldBe 1
                it.engineIsEmpty()
            }
        }

        "one in a called workflow waits like any other, and the run goes on where it stopped" {
            val gate = gate()
            val lines = decision { if (begun.size == 1) gate.held().let { StepAnswer.Done() } else StepAnswer.Done() }
            val inner =
                StandIns(
                    linkedMapOf("a" to read(), "pick" to lines),
                    name = "inner",
                    key = "wf_demo_inner_000000000000",
                )
            val outer =
                StandIns(
                    linkedMapOf("before" to read(), "inner" to StandIns.DO, "after" to read()),
                    name = "outer",
                    key = "wf_demo_outer_000000000000",
                )
            val plain = StandIns(linkedMapOf("pick" to lines), name = "lines", key = "wf_demo_lines_000000000000")
            large(Served(plain, inner, outer, called = { inner.workflow.processKey })) {
                val first = it.request("r1", workflow = "lines")
                await("the first is made") { begun.firstOrNull() }
                val second = it.request("r2", workflow = "outer")
                it.waits(1)
                it.journal(second).map { row -> row.substringBefore(' ') } shouldContainExactly
                    listOf("before", "inner", "inner/a")
                gate.countDown()
                it.wokenAt(second, System.nanoTime())
                it.sealed(first).text("status") shouldBe "done"
                it.journal(second).map { row -> row.substringBefore(' ') } shouldContainExactly
                    listOf("before", "inner", "inner/a", "inner/pick", "after")
                begun shouldContainExactly listOf(first, second)
                most.get() shouldBe 1
            }
        }

        "one that waits is not taken again and again" {
            val gate = gate()
            val lines = decision { if (begun.size == 1) gate.held().let { StepAnswer.Done() } else StepAnswer.Done() }
            val served = served("lines" to lines)
            val taken = CopyOnWriteArrayList<UUID>()
            val counted =
                object : Workflows by served {
                    override fun step(
                        run: UUID,
                        processKey: String,
                        activity: String,
                    ) = served.step(run, processKey, activity).also { taken += run }
                }
            large(counted) {
                it.request("r1", workflow = "lines")
                await("the first is made") { begun.firstOrNull() }
                val from = System.nanoTime()
                // More than the engine asks for at once: with fewer it looks less and less often by itself.
                val others = (2..5).map { n -> it.request("r$n", workflow = "lines") }
                it.waits(others.size)
                Thread.sleep(4_000)
                val times = others.map { run -> taken.count { it == run } }
                // Once when it came, and once more for each pause of 5 s since.
                val allowed = 1 + (System.nanoTime() - from) / 5_000_000_000
                withClue("so often was each taken: $times") { times.all { n -> n <= allowed } shouldBe true }
                gate.countDown()
                others.forEach { run -> it.sealed(run).text("status") shouldBe "done" }
            }
        }

        "twelve at once all end, one at a time, and a run without a decision passes them" {
            val lines =
                decision {
                    Thread.sleep(400)
                    StepAnswer.Done()
                }
            large(served("lines" to lines)) {
                Logged().use { logged ->
                    val runs = (1..12).map { n -> it.request("r$n", workflow = "lines") }
                    await("the first is made") { begun.firstOrNull() }
                    val from = System.nanoTime()
                    it.sealed(it.request("let", workflow = "let")).text("status") shouldBe "done"
                    Duration.ofNanos(System.nanoTime() - from).toMillis() shouldBeLessThan 3_000
                    runs.forEach { run -> it.sealed(run, Duration.ofSeconds(60)).text("status") shouldBe "done" }
                    most.get() shouldBe 1
                    begun shouldHaveSize 12
                    it.rows("SELECT max(attempt) FROM automation.effects") { r -> r.getInt(1) } shouldBe listOf(1)
                    // Not one warning for the many times that a job went back.
                    logged.of(ENGINE_LOG).shouldBeEmpty()
                    it.engineIsEmpty()
                }
            }
        }

        "another conflict over a job is still in the log" {
            val conflict = AtomicInteger()
            val steps =
                read {
                    if (conflict.incrementAndGet() == 1) throw OptimisticLockingException("somebody else was first")
                    StepAnswer.Done()
                }
            short(StandIns(linkedMapOf("a" to steps))) {
                Logged().use { logged ->
                    it.sealed(it.request("r"), Duration.ofSeconds(60)).text("status") shouldBe "done"
                    logged.of(ENGINE_LOG).joinToString() shouldContain "OptimisticLockingException"
                }
            }
        }

        "a lack of memory on a thread of the engine is still in the log" {
            val steps = StandIns(linkedMapOf("a" to read()))
            val times = AtomicInteger()
            val scarce =
                object : Workflows by steps {
                    override fun step(
                        run: UUID,
                        processKey: String,
                        activity: String,
                    ): Step? {
                        // Before the step has begun, so that nothing of the step's own takes it.
                        if (times.incrementAndGet() == 1) throw OutOfMemoryError("Java heap space")
                        return steps.step(run, processKey, activity)
                    }
                }
            short(scarce) {
                Logged().use { logged ->
                    it.sealed(it.request("r"), Duration.ofSeconds(60)).text("status") shouldBe "done"
                    logged.thrown(ENGINE_LOG) shouldContain "java.lang.OutOfMemoryError"
                }
            }
        }

        "one seen small is made beside a large one, and gives the place back while it still works" {
            val large = gate()
            val small = gate()
            val alone = CopyOnWriteArrayList<Boolean>()
            val lines =
                decision("demo.orders.lines") {
                    alone += it.large
                    it.sized(1_000, true)
                    small.held()
                    StepAnswer.Done()
                }
            val orders =
                decision("demo.orders.all") {
                    alone += it.large
                    it.sized(30_000_000, true)
                    large.held()
                    StepAnswer.Done()
                }
            large(served("lines" to lines, "orders" to orders)) {
                val a = it.request("a", workflow = "lines")
                await("the small one is made") { begun.takeIf { it.size == 1 } }
                val b = it.request("b", workflow = "orders")
                await("the large one is made beside it") { begun.takeIf { it.size == 2 } }
                val c = it.request("c", workflow = "lines")
                await("another small one too") { begun.takeIf { it.size == 3 } }
                val d = it.request("d", workflow = "orders")
                it.waits(1, atOnce = 3)
                begun shouldContainExactly listOf(a, b, c)
                // Only one that is known as small goes past the place, and may read its parts together.
                alone shouldContainExactly listOf(true, true, false)
                small.countDown()
                large.countDown()
                listOf(a, b, c, d).forEach { run -> it.sealed(run).text("status") shouldBe "done" }
            }
        }

        "a large one that waits for something slow keeps the place, and the log names it to the one that waits" {
            val slow = gate()
            val orders =
                decision("demo.orders.all") {
                    it.sized(30_000_000, true)
                    if (begun.size == 1) slow.held()
                    StepAnswer.Done()
                }
            large(served("orders" to orders)) {
                Logged(Level.INFO).use { logged ->
                    val first = it.request("r1", workflow = "orders")
                    await("the first is made") { begun.firstOrNull() }
                    val second = it.request("r2", workflow = "orders")
                    it.waits(1)
                    // Longer than a pause: it has asked again, and has gone back again.
                    Thread.sleep(8_000)
                    begun shouldContainExactly listOf(first)
                    logged.of("org.tatrman.automation.workflow.LargePlace").single() shouldContain
                        "in the run $second waits for the large one of the recipe demo.orders.all in the run $first"
                    slow.countDown()
                    it.sealed(second).text("status") shouldBe "done"
                }
            }
        }

        val ends =
            mapOf<String, () -> StepAnswer>(
                "done" to { StepAnswer.Done() },
                "failed" to { StepAnswer.Failed("no", FailureCode.OWN) },
                "out of memory" to { throw OutOfMemoryError("Java heap space") },
                "broken" to { error("the ledger is away") },
            )
        for ((end, answer) in ends) {
            "the place is free after one that ends as: $end" {
                val gate = gate()
                val lines =
                    decision {
                        if (begun.size > 1) return@decision StepAnswer.Done()
                        gate.held()
                        answer()
                    }
                large(served("lines" to lines)) {
                    it.request("r1", workflow = "lines")
                    await("the first is made") { begun.firstOrNull() }
                    val second = it.request("r2", workflow = "lines")
                    it.waits(1)
                    gate.countDown()
                    it.sealed(second).text("status") shouldBe "done"
                    most.get() shouldBe 1
                }
            }
        }

        "a run whose deadline passes while its job waits ends by it, and holds up nobody" {
            val gate = gate()
            val lines = decision { if (begun.size == 1) gate.held().let { StepAnswer.Done() } else StepAnswer.Done() }
            large(served("lines" to lines)) {
                it.request("r1", workflow = "lines")
                await("the first is made") { begun.firstOrNull() }
                val late = it.request("r2", workflow = "lines")
                it.waits(1)
                val next = it.request("r3", workflow = "lines")
                it.waits(2)
                it.due(late)
                it
                    .sealed(late, Duration.ofSeconds(10))
                    .getValue("failure")
                    .jsonObject
                    .text("kind") shouldBe "deadline"
                gate.countDown()
                it.wokenAt(next, System.nanoTime())
                (late in begun) shouldBe false
            }
        }

        "the first that waits is cancelled, and the next is still offered at once" {
            val gate = gate()
            val lines = decision { if (begun.size == 1) gate.held().let { StepAnswer.Done() } else StepAnswer.Done() }
            large(served("lines" to lines)) {
                val held = it.request("r1", workflow = "lines")
                await("the first is made") { begun.firstOrNull() }
                val gone = it.request("r2", workflow = "lines")
                it.waits(1)
                val next = it.request("r3", workflow = "lines")
                it.waits(2)
                it.cancel(gone)
                it
                    .sealed(gone)
                    .getValue("failure")
                    .jsonObject
                    .text("kind") shouldBe "cancelled"
                gate.countDown()
                it.wokenAt(next, System.nanoTime())
                begun shouldContainExactly listOf(held, next)
            }
        }

        "the place comes free before the engine has finished with a job that goes back: it is offered at once" {
            val gate = gate()
            val goesBack = gate()
            val engine = gate()
            val lines = decision { if (begun.size == 1) gate.held().let { StepAnswer.Done() } else StepAnswer.Done() }
            // The place says that a job waits just before it throws: the thread stands there, with the job not yet back.
            val place = LoggerFactory.getLogger("org.tatrman.automation.workflow.LargePlace") as Logger
            val stop =
                object : AppenderBase<ILoggingEvent>() {
                    override fun append(event: ILoggingEvent) {
                        goesBack.countDown()
                        engine.held()
                    }
                }.apply { start() }
            large(served("lines" to lines)) {
                val first = it.request("r1", workflow = "lines")
                await("the first is made") { begun.firstOrNull() }
                place.addAppender(stop)
                try {
                    val second = it.request("r2", workflow = "lines")
                    goesBack.held()
                    gate.countDown()
                    it.sealed(first).text("status") shouldBe "done"
                    engine.countDown()
                    it.wokenAt(second, System.nanoTime())
                    most.get() shouldBe 1
                } finally {
                    engine.countDown()
                    place.detachAppender(stop)
                }
            }
        }

        "the place comes free while a job is being freed: it is offered at once" {
            val gate = gate()
            val lines = decision { if (begun.size == 1) gate.held().let { StepAnswer.Done() } else StepAnswer.Done() }
            large(served("lines" to lines)) {
                val first = it.request("r1", workflow = "lines")
                await("the first is made") { begun.firstOrNull() }
                it.execute(
                    "CREATE FUNCTION engine.stop_here() RETURNS trigger LANGUAGE plpgsql AS " +
                        "'BEGIN PERFORM pg_advisory_xact_lock(312); RETURN NEW; END'",
                )
                it.execute(
                    "CREATE TRIGGER stop_here BEFORE UPDATE ON engine.act_ru_job FOR EACH ROW WHEN " +
                        "(OLD.lock_owner_ IS NOT NULL AND NEW.lock_owner_ IS NULL AND NEW.duedate_ IS NOT NULL) " +
                        "EXECUTE FUNCTION engine.stop_here()",
                )
                try {
                    val second =
                        it.db.readCommitted { c ->
                            c.query("SELECT pg_advisory_xact_lock(312)") {}
                            val second = it.request("r2", workflow = "lines")
                            await("the job is being freed") {
                                it
                                    .rows(
                                        "SELECT count(*) FROM pg_locks WHERE locktype = 'advisory' AND NOT granted",
                                    ) { r ->
                                        r.getInt(1)
                                    }.single()
                                    .takeIf { n -> n == 1 }
                            }
                            gate.countDown()
                            it.sealed(first).text("status") shouldBe "done"
                            second
                        }
                    it.wokenAt(second, System.nanoTime())
                    most.get() shouldBe 1
                } finally {
                    it.execute("DROP TRIGGER stop_here ON engine.act_ru_job")
                    it.execute("DROP FUNCTION engine.stop_here()")
                }
            }
        }

        /** What happened to a run while its decision waited, and what is seen of its end without a turn. */
        val overs =
            mapOf<String, Pair<(WorkflowRig, UUID) -> Unit, (WorkflowRig, UUID) -> Any?>>(
                "cancelled" to
                    Pair({ rig, run -> rig.cancel(run) }) { rig, run ->
                        rig.result(run)?.takeIf { it.getValue("failure").jsonObject.text("kind") == "cancelled" }
                    },
                "sealed" to
                    Pair(
                        { rig, run ->
                            rig.execute("UPDATE automation.runs SET sealed_at = now(), result = '{}' WHERE id = ?", run)
                        },
                    ) { rig, run ->
                        rig
                            .rows("SELECT 1 FROM engine.act_ru_execution WHERE business_key_ = ?", "$run") {}
                            .takeIf { it.isEmpty() }
                    },
                "answered" to
                    Pair(
                        { rig, run ->
                            rig.execute(
                                "INSERT INTO automation.effects (run_id, step_path, kind, write, retryable, state, " +
                                    "outcome, replica) VALUES (?, 'pick', 'decide', false, true, 'finished', 'ok', 'gone')",
                                run,
                            )
                        },
                    ) { rig, run -> rig.result(run)?.takeIf { it.text("status") == "done" } },
            )
        for ((over, how) in overs) {
            "one that is $over while it waits goes on without a turn, and evaluates nothing" {
                val gate = gate()
                val lines =
                    decision {
                        if (begun.size ==
                            1
                        ) {
                            gate.held().let { StepAnswer.Done() }
                        } else {
                            StepAnswer.Done()
                        }
                    }
                large(served("lines" to lines)) {
                    val first = it.request("r1", workflow = "lines")
                    await("the first is made") { begun.firstOrNull() }
                    val second = it.request("r2", workflow = "lines")
                    it.waits(1)
                    how.first(it, second)
                    // The first still has the place.
                    val from = System.nanoTime()
                    await("the second goes on") { how.second(it, second) }
                    println("$over while it waited: it went on after ${(System.nanoTime() - from) / 1_000_000} ms")
                    begun shouldContainExactly listOf(first)
                    gate.countDown()
                    it.sealed(first).text("status") shouldBe "done"
                }
            }
        }

        "a job taken again while its decision is being made goes back, and stays locked for the one that works" {
            val gate = gate()
            val lines = decision { gate.held().let { StepAnswer.Done() } }
            short(served("lines" to lines)) {
                try {
                    Logged(Level.INFO).use { logged ->
                        val run = it.request("r1", workflow = "lines")
                        await("it is made") { begun.firstOrNull() }
                        // What is left of a lock that lapsed while the database was silent.
                        it.execute(
                            "UPDATE engine.act_ru_job SET lock_owner_ = NULL, lock_exp_time_ = NULL " +
                                "WHERE type_ = 'message'",
                        ) shouldBe 1
                        await("the second entry finds the place taken") {
                            logged.of("org.tatrman.automation.workflow.LargePlace").firstOrNull()
                        } shouldContain
                            "in the run $run waits for the large one of the recipe demo.orders.lines in the run $run"
                        // Longer than the way back, and shorter than the pause after it.
                        Thread.sleep(2_000)
                        it.rows(
                            "SELECT lock_owner_, lock_exp_time_ > now() FROM engine.act_ru_job WHERE type_ = 'message'",
                        ) { r ->
                            r.getString(1) to r.getBoolean(2)
                        } shouldBe listOf("replica-0" to true)
                        gate.countDown()
                        it.sealed(run).text("status") shouldBe "done"
                        begun shouldContainExactly listOf(run)
                        it.journal(run) shouldContainExactly listOf("pick finished ok - 1")
                    }
                } finally {
                    gate.countDown()
                }
            }
        }

        "a replica stops while several wait: another one makes them, each once" {
            val gate = gate()
            val lines = decision { if (begun.size == 1) gate.held().let { StepAnswer.Done() } else StepAnswer.Done() }
            replicas(served("lines" to lines), start = false) { a, b ->
                a.engine.start()
                val held = a.request("r1", workflow = "lines")
                await("the first is made") { begun.firstOrNull() }
                val runs = (2..5).map { a.request("r$it", workflow = "lines") }
                a.waits(4)
                val stopping = Thread { a.engine.drain() }.apply { start() }
                b.engine.start()
                // The first replica still holds its place; the second has one of its own.
                runs.forEach { b.sealed(it).text("status") shouldBe "done" }
                a.result(held) shouldBe null
                gate.countDown()
                stopping.join(20_000)
                b.sealed(held).text("status") shouldBe "done"
                a.rows("SELECT max(attempt) FROM automation.effects") { it.getInt(1) } shouldBe listOf(1)
                a.rows("SELECT DISTINCT replica FROM automation.effects WHERE run_id <> ?", held) {
                    it.getString(1)
                } shouldBe listOf("replica-1")
            }
        }

        "a process dies with the place: another one makes those that waited, and the one it had" {
            WorkflowRig.reset()
            val dir = tempdir().toPath()
            WorkflowRig(LargeProcess.workflows(dir, hold = false), WorkflowConfig("replica-1")).use { rig ->
                rig.engine.deploy(rig.workflows.all().single())
                HeldProcess(dir, main = LargeProcess::class.java).use { process ->
                    val runs = (1..3).map { rig.request("r$it") }
                    process.awaiting("one is made and two wait") {
                        (LargeProcess.begun(dir).size == 1 && rig.waiting() == 2).takeIf { it }
                    }
                    process.kill()
                    rig.engine.start()
                    runs.forEach { rig.sealed(it, Duration.ofSeconds(60)).text("status") shouldBe "done" }
                    val had = LargeProcess.begun(dir).first()
                    LargeProcess.begun(dir).sorted() shouldContainExactly (runs.map { "$it" } + had).sorted()
                    rig
                        .rows("SELECT run_id::text, attempt FROM automation.effects ORDER BY attempt DESC") {
                            it.getString(1) to it.getInt(2)
                        }.map { (run, attempt) -> if (run == had) attempt == 2 else attempt == 1 } shouldBe
                        listOf(true, true, true)
                }
            }
        }

        "the next one cannot be offered, because the database refuses: its pause brings it" {
            val gate = gate()
            val lines = decision { if (begun.size == 1) gate.held().let { StepAnswer.Done() } else StepAnswer.Done() }
            large(served("lines" to lines)) {
                it.request("r1", workflow = "lines")
                await("the first is made") { begun.firstOrNull() }
                val second = it.request("r2", workflow = "lines")
                it.waits(1)
                // Refuses only what offers a job earlier than it was to be offered.
                it.execute(
                    "CREATE FUNCTION engine.no_wake() RETURNS trigger LANGUAGE plpgsql AS " +
                        "'BEGIN RAISE EXCEPTION ''away''; END'",
                )
                it.execute(
                    "CREATE TRIGGER no_wake BEFORE UPDATE ON engine.act_ru_job FOR EACH ROW " +
                        "WHEN (NEW.duedate_ < OLD.duedate_) EXECUTE FUNCTION engine.no_wake()",
                )
                try {
                    Logged().use { logged ->
                        gate.countDown()
                        it.sealed(second, Duration.ofSeconds(20)).text("status") shouldBe "done"
                        logged.of("org.tatrman.automation.workflow.EngineInternals").single() shouldContain
                            "could not be offered again"
                    }
                } finally {
                    it.execute("DROP TRIGGER no_wake ON engine.act_ru_job")
                    it.execute("DROP FUNCTION engine.no_wake()")
                }
            }
        }
    }) {
    private companion object {
        const val ENGINE_LOG = "org.cibseven.bpm.engine.jobexecutor"
    }
}

private fun evaluated(recipe: String) =
    Evaluated(recipe, listOf("f"), keyed = false, Evaluated.Reader("hero", "svc-orders"))

/** A replica whose one large decision never ends, for a spec that kills it. */
object LargeProcess {
    val SHORT = WorkflowConfig("replica-0", lockTime = Duration.ofSeconds(5), lockRenew = Duration.ofSeconds(1))

    fun workflows(
        dir: Path,
        hold: Boolean,
    ) = StandIns(
        linkedMapOf(
            "pick" to
                Step("decide", write = false, evaluates = evaluated("demo.orders.lines")) {
                    Files.writeString(
                        dir.resolve("begun"),
                        "${it.run}\n",
                        StandardOpenOption.CREATE,
                        StandardOpenOption.APPEND,
                    )
                    if (hold) Thread.sleep(Long.MAX_VALUE)
                    StepAnswer.Done()
                },
        ),
        Duration.ofMinutes(5),
    )

    /** The runs whose decision was begun, one for each time. */
    fun begun(dir: Path): List<String> = dir.resolve("begun").let { if (it.exists()) it.readLines() else emptyList() }

    @JvmStatic
    fun main(args: Array<String>) {
        val (host, port, dir) = args
        val db = HeldProcess.database(host, port)
        val service = DatabaseConnection(db).also { it.init() }.getDataSource()
        WorkflowEngine(db, service, workflows(Path.of(dir), hold = true), SHORT, Pause(service)).start()
        Thread.sleep(Long.MAX_VALUE)
    }
}
