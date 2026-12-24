// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import com.typesafe.config.Config
import com.typesafe.config.ConfigValueFactory
import com.zaxxer.hikari.HikariDataSource
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import kotlinx.serialization.json.jsonObject
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import org.tatrman.automation.LedgerTestDb
import org.tatrman.automation.SilentProxy
import org.tatrman.automation.config.WorkflowConfig
import org.tatrman.automation.config.boundedBy
import shared.libs.db.common.DatabaseConnection
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger

/** The network drops the service's database connections and tells nobody; new ones work. */
class SilentConnectionSpec :
    StringSpec({
        fun silentRig(
            workflows: Workflows,
            config: WorkflowConfig,
            block: (WorkflowRig, SilentProxy) -> Unit,
        ) {
            WorkflowRig.reset()
            val real = LedgerTestDb.config
            SilentProxy(real.getString("host"), real.getInt("port")).use { proxy ->
                fun Config.with(
                    key: String,
                    value: Any,
                ) = withValue(key, ConfigValueFactory.fromAnyRef(value))
                val db = real.with("host", "127.0.0.1").with("port", proxy.localPort).boundedBy(config)
                // The service's own pool, as the service makes it; Exposed goes on with the specs' database.
                val default = TransactionManager.primaryDatabase
                val service = DatabaseConnection(db).also { it.init() }
                TransactionManager.defaultDatabase = default
                try {
                    WorkflowRig(workflows, config, engineDb = db, service = service.getDataSource()).use {
                        it.engine.start()
                        block(it, proxy)
                    }
                } finally {
                    service.close()
                }
            }
        }

        "how long each pool waits for a silent database, read back from its connections" {
            silentRig(StandIns(linkedMapOf("a" to read())), WorkflowConfig("replica-0")) { rig, _ ->
                val pools =
                    WorkflowEngine::class.java.declaredFields
                        .onEach { it.isAccessible = true }
                        .mapNotNull { it.get(rig.engine) as? HikariDataSource }
                        .associate { pool -> pool.poolName to pool.connection.use { it.networkTimeout / 1000 } }
                // The longest step and 30 s; for the locks the time between two renewals.
                pools shouldBe mapOf("engine" to 150, "engine-locks" to 10)
                rig.service.connection.use { it.networkTimeout / 1000 } shouldBe 150
            }
        }

        "both deadline threads are sealing when all connections go silent: these runs and the others are sealed" {
            val gate = CountDownLatch(1)
            val held =
                StandIns(
                    linkedMapOf(
                        "a" to
                            write {
                                gate.await()
                                StepAnswer.Done()
                            },
                    ),
                    Duration.ofMinutes(5),
                )
            silentRig(held, WorkflowConfig("replica-0", databaseSilence = Duration.ofSeconds(8))) { rig, proxy ->
                try {
                    val runs = (1..10).map { rig.request("r$it") }
                    await("10 calls are in flight") {
                        rig.journal(runs.last()).takeIf { _ -> runs.all { run -> rig.journal(run).isNotEmpty() } }
                    }
                    rig.holding(runs[0]) { _, releaseFirst ->
                        rig.holding(runs[1]) { _, releaseSecond ->
                            await("both threads wait for their run's row") {
                                rig
                                    .rows("SELECT count(*) FROM pg_stat_activity WHERE wait_event_type = 'Lock'") {
                                        it.getInt(1)
                                    }.single()
                                    .takeIf { it == 2 }
                            }
                            proxy.silence()
                            releaseSecond()
                        }
                        releaseFirst()
                    }
                    rig.due(*runs.drop(2).toTypedArray())
                    runs.forEach { run ->
                        val result = rig.sealed(run, Duration.ofSeconds(75))
                        result.getValue("failure").jsonObject.text("kind") shouldBe "deadline"
                    }
                } finally {
                    gate.countDown()
                }
            }
        }

        "a call that takes longer than the database may be silent is made once, and its run ends well" {
            val calls = AtomicInteger()
            val slow =
                StandIns(
                    linkedMapOf(
                        "a" to
                            write {
                                calls.incrementAndGet()
                                Thread.sleep(9000)
                                StepAnswer.Done()
                            },
                        "b" to read(),
                    ),
                )
            silentRig(slow, WorkflowConfig("replica-0", databaseSilence = Duration.ofSeconds(3))) { rig, _ ->
                val run = rig.request("r")
                rig.sealed(run).text("status") shouldBe "done"
                rig.journal(run) shouldContainExactly
                    listOf("a finished ok done_confirmed 1", "b finished ok - 1")
                calls.get() shouldBe 1
            }
        }
    })
