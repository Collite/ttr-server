// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.ints.shouldBeInRange
import io.kotest.matchers.shouldBe
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.tatrman.automation.bundle.Bundle
import org.tatrman.automation.bundle.Bundles
import org.tatrman.automation.bundle.HeldFiles
import org.tatrman.automation.bundle.WorkflowBundles
import org.tatrman.automation.bundle.WorkflowStep
import org.tatrman.automation.config.PreviewsConfig
import org.tatrman.automation.config.WorkflowConfig
import org.tatrman.automation.journal.Pause
import org.tatrman.automation.journal.query
import org.tatrman.automation.journal.readCommitted
import org.tatrman.automation.ledger.LedgerBundles
import org.tatrman.automation.runner.CallOutcome
import org.tatrman.automation.runner.Door
import org.tatrman.automation.runner.DoorCall
import org.tatrman.automation.runner.DoorQuery
import org.tatrman.automation.runner.ProcedureRoute
import org.tatrman.automation.runner.QueryAnswer
import org.tatrman.automation.staging.LocalStagingStore
import org.tatrman.automation.staging.StagingStore
import shared.libs.db.common.DatabaseConnection
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.time.Duration
import java.util.UUID
import javax.sql.DataSource

/** A process is killed while a compiled loop is under way, and another replica goes on. */
class KilledRoundsSpec :
    StringSpec({
        fun replica(
            dir: Path,
            block: (BundleReplica) -> Unit,
        ) {
            WorkflowRig.reset()
            val bundle = WorkflowBundles.compiledNow()
            try {
                asCaller {
                    val performers = Rounds(dir, null) { error("nothing is held here") }.performers
                    BundleReplica("replica-1", { WorkflowBundles.checkout(bundle) }, performers).use {
                        it.refresh()
                        block(it)
                    }
                }
            } finally {
                bundle.toFile().deleteRecursively()
            }
        }

        fun BundleReplica.ask(id: String): UUID =
            rig.runs
                .request(
                    WorkflowRig.CALLER,
                    """{"workflow": "release_each", "requestId": "$id", "key": {"order": 3}}""",
                ).id

        /** The run is as one that nobody disturbed: every round once, each path once, every write confirmed. */
        fun BundleReplica.isWhole(run: UUID) {
            val result = rig.sealed(run, Duration.ofSeconds(90))
            withClue("$result\n${rig.journal(run).joinToString("\n")}") {
                result.text("status") shouldBe "done"
                val rounds = result.getValue("rounds").jsonArray.map { it.jsonObject }
                rounds.map { "${it.text("step")} ${it.text("round")} ${it.text("outcome")}" } shouldContainExactly
                    (0..2).map { "per_block $it done" }
                val effects = result.getValue("effects").jsonArray.map { it.jsonObject }
                effects.map { it.text("step") to it.text("effect") } shouldContainExactly
                    (0..2).map { "per_block[$it]/freed" to "done_confirmed" }
                val ends = rig.protocol(run).filter { "outcome" in it }.map { it.text("step") }
                ends.groupingBy { it }.eachCount().filterValues { it > 1 } shouldBe emptyMap()
            }
        }

        for (hold in Rounds.Hold.entries) {
            "killed ${hold.where}, a loop comes to the same result" {
                val dir = Files.createTempDirectory("killed-rounds")
                replica(dir) { b ->
                    val run = b.ask("killed")
                    HeldProcess(dir, hold.name, KilledRounds::class.java).use { process ->
                        process.awaiting("the process is ${hold.where}") {
                            dir.resolve(Rounds.HELD).takeIf(Files::exists)
                        }
                        process.kill()
                    }
                    b.rig.engine.start()
                    b.isWhole(run)
                    // A write whose answer was lost leaves again with its own key; no other does.
                    HeldProcess.writes(dir) shouldContainExactly
                        (0..2).flatMap { n ->
                            List(if (n == 1 && hold == Rounds.Hold.WRITE) 2 else 1) { "$run/per_block[$n]/freed" }
                        }
                    b.rig.engineIsEmpty()
                }
            }
        }

        "of two replicas one is killed in its rounds: every run is whole, and no key is sent more than twice" {
            val dir = Files.createTempDirectory("killed-rounds-of-two")
            replica(dir) { b ->
                val runs = (1..20).map { b.ask("two-$it") }
                HeldProcess(dir, Rounds.Hold.WRITE.name, KilledRounds::class.java).use { other ->
                    other.awaiting("the other replica is in a round") {
                        dir.resolve(Rounds.HELD).takeIf(Files::exists)
                    }
                    b.rig.engine.start()
                    other.awaiting("this replica works too") { b.rig.lateness().firstOrNull() }
                    other.kill()
                }
                runs.forEach { b.isWhole(it) }
                val sends = HeldProcess.writes(dir).groupingBy { it }.eachCount()
                sends.keys shouldBe runs.flatMap { run -> (0..2).map { "$run/per_block[$it]/freed" } }.toSet()
                sends.forEach { (key, count) -> withClue(key) { count shouldBeInRange 1..2 } }
            }
        }
    })

/**
 * What the replicas of a spec share in [dir]: the staged sets, and a note of every write before it is made. One that has
 * a [hold] stays there, once it is there, and leaves the file [HELD].
 */
class Rounds(
    private val dir: Path,
    private val hold: Hold?,
    private val db: () -> DataSource,
) {
    enum class Hold(
        val where: String,
    ) {
        READ("in a read of a round"),
        WRITE("in the write of a round"),
        BETWEEN("between two rounds"),
        CLOSE("before the end of the loop"),
    }

    private fun stay(at: Hold) {
        if (at != hold) return
        Files.writeString(dir.resolve(HELD), "", StandardOpenOption.CREATE)
        Thread.sleep(Long.MAX_VALUE)
    }

    /** The first round has its end, and the second has not begun. */
    private fun between() =
        db()
            .readCommitted { c ->
                c.query(
                    "SELECT count(*) FILTER (WHERE state <> 'started'), count(*) FROM automation.effects " +
                        "WHERE kind = 'round'",
                ) { it.getInt(1) == 1 && it.getInt(2) == 1 }
            }.single()

    private val door =
        object : Door by RoundsDoor(rows = ::rows) {
            private val answers = RoundsDoor(rows = ::rows)

            override suspend fun query(query: DoorQuery): QueryAnswer {
                if (query.label == "per_block[1]/checked/said/block") stay(Hold.READ)
                return answers.query(query)
            }

            override suspend fun call(call: DoorCall): CallOutcome {
                Files.writeString(
                    dir.resolve("writes"),
                    "${call.correlationId}\n",
                    StandardOpenOption.CREATE,
                    StandardOpenOption.APPEND,
                )
                if (call.correlationId.endsWith("/per_block[1]/freed")) stay(Hold.WRITE)
                return CallOutcome.Returned(0, emptyMap())
            }
        }

    private fun rows(query: DoorQuery): List<List<Any?>> =
        if (query.label == "blocks") (1L..3L).map { listOf(it, "stock") } else listOf(listOf("stock", null))

    private val staging =
        object : StagingStore by LocalStagingStore(dir.resolve("staging")) {
            private val own = LocalStagingStore(dir.resolve("staging"))

            override fun get(path: String): ByteArray {
                if (hold == Hold.BETWEEN && "/blocks." in path && between()) stay(Hold.BETWEEN)
                return own.get(path)
            }
        }

    private inner class Held(
        private val own: Performers,
    ) : Performers by own {
        override fun within(bundle: Bundle) = Held(own.within(bundle))

        override fun of(kind: String): Performer =
            Performer { place, step, call ->
                if (kind == WorkflowStep.FOR_EACH) stay(Hold.CLOSE)
                own.of(kind).perform(place, step, call)
            }
    }

    val performers: Performers =
        Held(
            ServicePerformers(
                QueryCall(door, setOf("hero/erp"), staging, 5_000),
                CallDefaults(),
                procedures =
                    ProcedureCall(door, mapOf("hero/hartland_erp" to ProcedureRoute("erp-write", "erp-main"))),
            ),
        )

    companion object {
        const val HELD = "held"
    }
}

/** The process that is killed; its last argument names the [Rounds.Hold] it stays in. It has every bundle from the ledger. */
object KilledRounds {
    @JvmStatic
    fun main(args: Array<String>) {
        val (host, port, dir, hold) = args
        val db = HeldProcess.database(host, port)
        val service = DatabaseConnection(db).also { it.init() }.getDataSource()
        lateinit var engine: WorkflowEngine
        val bundles =
            Bundles(
                "master",
                PreviewsConfig(emptyList(), 24),
                { error("it reads no git") },
                WorkflowBundles.loader(held = listOf(LedgerBundles(), HeldFiles { _, key -> engine.held(key) })),
                LedgerBundles(),
                deploy = {},
            )
        val performers = Rounds(Path.of(dir), Rounds.Hold.valueOf(hold)) { service }.performers
        engine =
            WorkflowEngine(
                db,
                service,
                ServedWorkflows(bundles, performers),
                WorkflowConfig("replica-0"),
                Pause(service),
            )
        engine.start()
        Thread.sleep(Long.MAX_VALUE)
    }
}
