// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.checks

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.tatrman.automation.bundle.Bundles
import org.tatrman.automation.bundle.HeldFiles
import org.tatrman.automation.bundle.WorkflowBundles
import org.tatrman.automation.config.PreviewsConfig
import org.tatrman.automation.config.WorkflowConfig
import org.tatrman.automation.journal.Pause
import org.tatrman.automation.ledger.LedgerBundles
import org.tatrman.automation.runner.PartsDoor
import org.tatrman.automation.staging.LocalStagingStore
import org.tatrman.automation.staging.StagingStore
import org.tatrman.automation.workflow.CallDefaults
import org.tatrman.automation.workflow.HeldProcess
import org.tatrman.automation.workflow.NotBuilt
import org.tatrman.automation.workflow.ServedWorkflows
import org.tatrman.automation.workflow.WorkflowEngine
import org.tatrman.automation.workflow.WorkflowRig
import org.tatrman.automation.workflow.asCaller
import org.tatrman.automation.workflow.await
import org.tatrman.automation.workflow.text
import shared.libs.db.common.DatabaseConnection
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.UUID

/** The cases of a check on two replicas, of which one is killed, and beside a live run. */
class KilledCheckSpec :
    StringSpec({
        lateinit var model: Path
        lateinit var shared: Path
        beforeEach {
            WorkflowRig.reset()
            model = WorkflowBundles.compiledNow()
            shared = Files.createTempDirectory("killed-check")
        }
        afterEach { listOf(model, shared).forEach { it.toFile().deleteRecursively() } }

        val each = listOf("workflow:release_each")

        fun rig(start: Boolean = true) = CheckRig(model, staging = SharedStore(shared, holds = false), start = start)

        fun withCases(count: Int) =
            model.withCases("workflow", "release_each", *Array(count) { credit("case ${it + 1}") })

        /** Every case has passed, by one run each. */
        fun CheckRig.isWhole(
            check: UUID,
            count: Int,
        ) {
            val answer =
                await("the check is done", Duration.ofSeconds(120)) {
                    read(check).takeIf { it.text("state") == "done" }
                }
            withClue("$answer") {
                answer.passed() shouldBe (1..count).associate { "case $it" to JsonPrimitive(true) }
            }
            runs().size shouldBe count
            replica.rig.engineIsEmpty()
        }

        /** How many cases have been under way at one moment, at most. */
        fun CheckRig.atOnce(): Int =
            replica.rig
                .rows(
                    "SELECT max((SELECT count(*) FROM automation.runs o WHERE o.kind = 'check' " +
                        "AND o.started_at <= r.started_at AND o.sealed_at > r.started_at)) " +
                        "FROM automation.runs r WHERE r.kind = 'check'",
                ) { it.getInt(1) }
                .single()

        "a replica is killed in the middle of a case: another one goes on, and the case is run and judged once" {
            withCases(2)
            rig(start = false).use { rig ->
                val check = rig.checks.ask(WorkflowRig.CALLER, "main", each)
                HeldProcess(shared, HOLDS, CheckingReplica::class.java).use { other ->
                    other.awaiting("the other replica is in a case") {
                        shared.resolve(SharedStore.ENTERED).takeIf(Files::exists)
                    }
                    other.kill()
                }
                rig.read(check).text("state") shouldBe "running"
                rig.replica.rig.engine
                    .start()
                rig.checks.start()
                rig.isWhole(check, 2)
            }
        }

        "of twenty cases on two replicas never more than two are under way" {
            withCases(20)
            rig(start = false).use { rig ->
                val check = rig.checks.ask(WorkflowRig.CALLER, "main", each)
                HeldProcess(shared, "", CheckingReplica::class.java).use { other ->
                    other.awaiting("the other replica works") {
                        shared.resolve(SharedStore.ENTERED).takeIf(Files::exists)
                    }
                    rig.replica.rig.engine
                        .start()
                    rig.checks.start()
                    // Whoever looks first has the next case, and that can be the same one each time. So the other one
                    // leaves when half of them have begun, and both have worked.
                    await("half of the cases have begun") { rig.runs().takeIf { it.size >= 10 } }
                    Files.write(shared.resolve(SharedStore.LEAVES), ByteArray(0))
                    rig.isWhole(check, 20)
                }
                rig.atOnce() shouldBe 2
                withClue("both performed steps") {
                    rig.replica.rig
                        .rows("SELECT DISTINCT replica FROM automation.effects") { it.getString(1) }
                        .size shouldBe 2
                }
            }
        }

        "a live run beside twenty cases does not wait for them" {
            withCases(20)
            rig().use { rig ->
                asCaller {
                    val check = rig.checks.ask(WorkflowRig.CALLER, "main", each)
                    await("a case is under way") { rig.runs().firstOrNull() }
                    val door =
                        PartsDoor(listOf("block_id", "order_number", "state") to listOf(listOf(7L, 10L, "active")))
                    val live = rig.live("live", "decide_twice", """{"block": 7}""", door)
                    (live.getValue("result") as JsonObject).text("status") shouldBe "done"
                    // It has ended, and most of the cases have not begun.
                    rig.read(check).text("state") shouldBe "running"
                    rig.isWhole(check, 20)
                }
                rig.atOnce() shouldBe 2
                rig.outside.met.shouldBeEmpty()
            }
        }
    }) {
    private companion object {
        const val HOLDS = "holds"
    }
}

/** One order with a block that this workflow may not release: the loop's only round fails by its text. */
private fun credit(name: String): JsonObject =
    goldenCase(
        name,
        """{"workflow": "release_each", "key": {"order": 3}}""",
        """{"blocks": {"rows": [{"block_id": 5, "block_type": "credit"}]}}""",
        """{"status": "failed", "rounds": [{"step": "per_block", "round": 0, "outcome": "failed"}]}""",
    )

/**
 * What the replicas of a spec stage in, below [dir]. It takes its time, so that cases overlap; and one that [holds] stays
 * in its first set. The process that is not the spec's own notes that it was there.
 */
private class SharedStore(
    private val dir: Path,
    private val holds: Boolean,
    private val notes: Boolean = false,
    private val own: StagingStore = LocalStagingStore(dir.resolve("staging")),
) : StagingStore by own {
    override fun putIfAbsent(
        path: String,
        bytes: ByteArray,
    ): Boolean {
        if (notes) Files.write(dir.resolve(ENTERED), ByteArray(0))
        Thread.sleep(if (holds) Long.MAX_VALUE else SLOW)
        return own.putIfAbsent(path, bytes)
    }

    companion object {
        const val ENTERED = "entered"
        const val LEAVES = "leaves"
        private const val SLOW = 300L
    }
}

/**
 * A replica that runs checks, in a process of its own, until it is told to leave. It has every bundle from the ledger,
 * and performs no live run.
 */
object CheckingReplica {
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
        val config = ChecksConfig()
        val store = SharedStore(Path.of(dir), holds = hold.isNotEmpty(), notes = true)
        val performers = CasePerformers(store, CallDefaults(), config)
        engine =
            WorkflowEngine(
                db,
                service,
                ServedWorkflows(bundles, NotBuilt, performers),
                WorkflowConfig("replica-0"),
                Pause(service),
            )
        val checks = Checks(service, bundles, engine, performers, config)
        engine.start()
        checks.start()
        while (!Files.exists(Path.of(dir).resolve(SharedStore.LEAVES))) Thread.sleep(20)
        checks.close()
        engine.close()
        Thread.sleep(Long.MAX_VALUE)
    }
}
