// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import com.typesafe.config.Config
import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import org.cibseven.bpm.engine.ParseException
import org.cibseven.bpm.engine.ProcessEngine
import org.cibseven.bpm.engine.ProcessEngineConfiguration
import org.cibseven.bpm.engine.ProcessEngineException
import org.cibseven.bpm.engine.impl.interceptor.Command
import org.cibseven.bpm.engine.impl.persistence.StrongUuidGenerator
import org.slf4j.LoggerFactory
import org.tatrman.automation.bundle.BundleInvalidException
import org.tatrman.automation.config.WorkflowConfig
import org.tatrman.automation.databaseError
import org.tatrman.automation.delivery.Sealing
import org.tatrman.automation.journal.CalledRows
import org.tatrman.automation.journal.Journal
import org.tatrman.automation.journal.Pause
import java.sql.Connection
import java.time.Duration
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import javax.sql.DataSource

/**
 * The embedded workflow engine. It keeps the order of a run's steps and its deadline timer; what a step did is in the
 * journal, and no business data is given to it. [db] is the ledger's database, [service] the service's own pool.
 */
class WorkflowEngine(
    db: Config,
    service: DataSource,
    private val workflows: Workflows,
    private val config: WorkflowConfig,
    pause: Pause,
    sessionSql: String = NO_TIMEOUTS,
) : AutoCloseable {
    private val log = LoggerFactory.getLogger(WorkflowEngine::class.java)

    // A step in flight holds one connection and one open transaction for as long as it runs.
    private val pool =
        pool(db, "engine", config.threads + config.deadlineThreads + 5, sessionSql, config.databaseSilence)

    // One thread renews every lock; it must be free again before they lapse.
    private val locks = pool(db, "engine-locks", 2, sessionSql, config.lockRenew)
    private val internals =
        EngineInternals(locks, config.replica, config.lockTime, config.lockRenew) { executor.jobWasAdded() }
    private val place: LargePlace = LargePlace(internals, config.smallBytes)
    private val sealing = Sealing(service, EngineInternals::starting)
    private val calledRows = CalledRows(service, config.replica, EngineInternals::starting)
    private val drained = AtomicBoolean()

    private val executor =
        DrainingJobExecutor { place.left(it) }.apply {
            corePoolSize = config.threads
            maxPoolSize = config.threads
            queueSize = 3
            lockOwner = config.replica
            lockTimeInMillis = config.lockTime.toMillis().toInt()
            waitTimeInMillis = config.acquireWait.toMillis().toInt()
            maxWait = config.acquireMaxWait.toMillis()
        }

    private val configuration =
        AutomationEngineConfiguration().apply {
            processEngineName = "automation"
            dataSource = pool
            // The tables are the migration's; the engine only checks that they are there.
            databaseSchema = SCHEMA
            databaseTablePrefix = "$SCHEMA."
            databaseSchemaUpdate = ProcessEngineConfiguration.DB_SCHEMA_UPDATE_FALSE
            history = ProcessEngineConfiguration.HISTORY_NONE
            historyTimeToLive = "P30D" // asked for at every deployment, without effect: no history is kept
            isHistoryCleanupEnabled = false
            // The default generator fetches blocks of ids over a second connection.
            idGenerator = StrongUuidGenerator()
            // For the engine's own failures. A step's failure is an answer and never gets here.
            failedJobRetryTimeCycle = "R20/PT5S"
            // A failed command reaches its caller, which knows whether it is an error; the engine would log each as one.
            isEnableCmdExceptionLogging = false
            isCmmnEnabled = false
            isDmnEnabled = false
            // The engine builds this part even with DMN off; the other value needs the Scala library.
            isDmnFeelEnableLegacyBehavior = true
            isDbMetricsReporterActivate = false
            isTaskMetricsEnabled = false
            jobExecutor = executor
            isJobExecutorActivate = false
            beans =
                mapOf<Any, Any>(
                    "ttrStep" to TtrStep(workflows, Journal(service, config.replica, pause), internals, place),
                    "ttrRuns" to TtrRuns(workflows, sealing, calledRows, internals),
                    "ttrRound" to TtrRound(workflows, sealing, calledRows, internals),
                    "ttrSets" to TtrSets(workflows),
                )
        }

    private val engine: ProcessEngine =
        try {
            configuration.buildProcessEngine()
        } catch (e: Throwable) {
            closePools()
            throw e
        }

    private val deadlines = DeadlineThreads(engine, sealing::sealed, config.deadlineThreads, config.deadlineEvery)

    /** Deploys what is served, takes over what a dead process of the same name left locked, and begins to work. */
    fun start() {
        HandBacks.keepOutOfTheLog()
        workflows.all().forEach(::deploy)
        val released = internals.releaseOwnLocks()
        internals.start()
        executor.start()
        deadlines.start()
        log.info("workflow engine started: {} workflow(s), {} lock(s) taken over", workflows.all().size, released)
    }

    /**
     * Under its process key as the deployment's name, with duplicate filtering: the same file deployed again, also by
     * another replica, makes no second version.
     */
    fun deploy(workflow: Workflow) {
        try {
            engine.repositoryService
                .createDeployment()
                .name(workflow.processKey)
                .enableDuplicateFiltering(true)
                .addString("${workflow.processKey}.bpmn", workflow.bpmn)
                .deploy()
        } catch (e: ProcessEngineException) {
            if (e !is ParseException && e !is DefinitionRefused) throw e
            throw BundleInvalidException(listOf("bundle ${workflow.name}: the engine refuses its BPMN: ${e.message}"))
        }
    }

    /** The file that the engine holds under a process [key]; null when there is none. */
    fun held(key: String): ByteArray? =
        configuration.commandExecutorTxRequired.execute(Command { _ -> EngineInternals.held(key) })

    /**
     * One transaction: [claim] writes the run's row on the engine's connection, then the instance is started with the
     * run's id as its business key. Nothing is started, and the answer is false, when [claim] is.
     */
    fun start(
        workflow: Workflow,
        run: UUID,
        deadline: Duration,
        claim: (Connection) -> Boolean,
    ): Boolean =
        configuration.commandExecutorTxRequired.execute(
            Command { _ ->
                val claimed = claim(EngineInternals.connection())
                if (claimed) {
                    engine.runtimeService.startProcessInstanceByKey(
                        workflow.processKey,
                        run.toString(),
                        mapOf<String, Any>("ttr_deadline" to deadline.toString()),
                    )
                }
                claimed
            },
        )

    /** The place of a large evaluation for [what] a request asks; null at once when it is not free. */
    fun tryLargePlace(what: String): AutoCloseable? = place.tryEnter(what)

    /** False when the engine has lost the thread that takes up jobs: only a new process has one again. */
    fun working(): Boolean = executor.acquires()

    /**
     * Ends this replica's part in the runs: it takes no job any more and gives back at once those it has not started; the
     * steps in flight end, and whatever comes after them is another replica's. Until [close] the deadlines are kept, as
     * a step in flight may outlast its run. False when a step takes longer than the longest one may.
     */
    fun drain(): Boolean {
        if (!drained.compareAndSet(false, true)) return true
        // Without memory each of the two can fail. The steps in flight are waited for all the same, or they would be cut.
        listOf(
            { executor.stopAcquiring() },
            { log.info("workflow engine is stopping: {} job(s) handed back", handBack()) },
        ).forEach {
            try {
                it()
            } catch (_: Throwable) {
                // The next one is begun, and the end of this process does not wait for a report.
            }
        }
        val ended = executor.awaitSteps(config.longestStep)
        // A job that a thread had taken from the queue just before, and did not begin.
        handBack()
        if (!ended) {
            log.warn(
                "steps are still in flight after {} s; they are left to the other replicas",
                config.longestStep.seconds,
            )
        }
        return ended
    }

    /** Without the database the jobs stay locked until their locks lapse; that must not cut the steps in flight. */
    private fun handBack(): Int =
        try {
            internals.handBack()
        } catch (e: Throwable) {
            log.warn(
                "the jobs not started could not be handed back; another replica takes them when their locks lapse{}",
                e.databaseError(),
                e,
            )
            0
        }

    override fun close() {
        try {
            drain()
            deadlines.close()
            engine.close()
        } finally {
            closePools()
        }
    }

    private fun closePools() {
        internals.close()
        locks.close()
        pool.close()
    }

    companion object {
        const val SCHEMA = "engine"

        /**
         * A step's transaction is idle for the length of its call, so the database must not end it, whatever the
         * database's or the user's default is. `transaction_timeout` exists from PostgreSQL 17 on.
         */
        internal val NO_TIMEOUTS =
            """
            DO 'BEGIN
                PERFORM set_config(''idle_in_transaction_session_timeout'', ''0'', false);
                IF current_setting(''server_version_num'')::int >= 170000 THEN
                    PERFORM set_config(''transaction_timeout'', ''0'', false);
                END IF;
            END'
            """.trimIndent()

        /** The engine refuses the service's shared pool, which is REPEATABLE READ. */
        private fun pool(
            db: Config,
            name: String,
            size: Int,
            sessionSql: String,
            silence: Duration,
        ): HikariDataSource {
            val config =
                HikariConfig().apply {
                    jdbcUrl =
                        "jdbc:postgresql://${db.getString("host")}:${db.getString("port")}/${db.getString("database")}"
                    username = db.getString("user")
                    password = db.getString("password")
                    schema = SCHEMA
                    poolName = name
                    maximumPoolSize = size
                    transactionIsolation = "TRANSACTION_READ_COMMITTED"
                    connectionInitSql = sessionSql
                    // It runs while a statement waits for its answer, not while a step's transaction is idle.
                    // Text, because the driver ignores a value of any other type.
                    addDataSourceProperty("socketTimeout", "${silence.toSeconds().coerceAtLeast(1)}")
                    addDataSourceProperty("tcpKeepAlive", "true")
                }
            return try {
                HikariDataSource(config)
            } catch (e: Exception) {
                throw IllegalStateException(
                    "automation cannot start: the workflow engine needs database sessions without idle and " +
                        "transaction time-outs, and the database refused such a session",
                    e,
                )
            }
        }
    }
}
