// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import org.tatrman.automation.EndOfMemory
import org.cibseven.bpm.engine.OptimisticLockingException
import org.cibseven.bpm.engine.ProcessEngineException
import org.cibseven.bpm.engine.ProcessEngineServices
import org.cibseven.bpm.engine.impl.ProcessEngineImpl
import org.cibseven.bpm.engine.impl.cfg.StandaloneProcessEngineConfiguration
import org.cibseven.bpm.engine.impl.cfg.TransactionState
import org.cibseven.bpm.engine.impl.context.Context
import org.cibseven.bpm.engine.impl.jobexecutor.DefaultJobExecutor
import org.cibseven.bpm.engine.impl.interceptor.CommandExecutor
import org.cibseven.bpm.engine.impl.jobexecutor.ExecuteJobHelper
import org.cibseven.bpm.engine.impl.jobexecutor.ExecuteJobsRunnable
import org.cibseven.bpm.engine.impl.jobexecutor.JobFailureCollector
import org.cibseven.bpm.engine.impl.persistence.deploy.Deployer
import org.cibseven.bpm.engine.impl.persistence.deploy.cache.BpmnModelInstanceCache
import org.cibseven.bpm.engine.impl.persistence.deploy.cache.CacheFactory
import org.cibseven.bpm.engine.impl.persistence.deploy.cache.DeploymentCache
import org.cibseven.bpm.engine.impl.persistence.deploy.cache.ProcessDefinitionCache
import org.cibseven.bpm.engine.impl.persistence.entity.DeploymentEntity
import org.cibseven.bpm.engine.impl.persistence.entity.ProcessDefinitionEntity
import org.cibseven.bpm.impl.juel.ExpressionAccessPolicy
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.tatrman.automation.bundle.HeldFiles
import org.tatrman.automation.bundle.WorkflowFileCheck
import org.tatrman.automation.journal.exec
import org.tatrman.automation.journal.query
import org.tatrman.automation.sqlState
import java.sql.Connection
import java.sql.Timestamp
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.sql.DataSource

/**
 * Everything that reaches past the engine's public API. Check each place at every engine upgrade:
 * 1. the locks of its jobs, by SQL on `act_ru_job`: renewed while a step runs, released at start;
 * 2. [connection], the connection of its running transaction with a rollback of our own;
 * 3. the unique index on `act_ru_execution` (V19): one instance per run;
 * 4. the drain: [DrainingJobExecutor] and [handBack];
 * 5. [WholeDefinitions]: a process definition is used only when it is loaded to the end;
 * 6. [WrittenDefinitions]: and only when its file is one the compiler writes, wherever it comes from;
 * 7. [held]: the file that a process key stands for, from the engine's own tables;
 * 8. a job that waits for the place of a large evaluation: [waits] and [wake], by SQL on `act_ru_job`, [HandBacks], and
 *    that the engine has finished with a job when [ExecuteJobsRunnable.executeJob] returns.
 *
 * [locks] is a small pool of its own. A step's thread already holds a connection of the engine's pool; were it to wait
 * there for a second one, enough such threads would stop each other for good.
 */
internal class EngineInternals(
    private val locks: DataSource,
    private val replica: String,
    private val lockTime: Duration,
    private val renewEvery: Duration,
    /** Tells the engine that there is a job to take. */
    private val jobAdded: () -> Unit = {},
) : WaitingJobs,
    AutoCloseable {
    private val log = LoggerFactory.getLogger(EngineInternals::class.java)

    /** How many calls run under each job's lock: more than one when a step came back here while its first call went on. */
    private val inFlight = ConcurrentHashMap<String, Int>()
    private val lost: MutableSet<String> = ConcurrentHashMap.newKeySet()

    @Volatile private var draining = false
    private val timer =
        Executors.newSingleThreadScheduledExecutor { Thread(it, "engine-locks").apply { isDaemon = true } }

    fun start() {
        val every = renewEvery.toMillis()
        timer.scheduleAtFixedRate(::renewAll, every, every, TimeUnit.MILLISECONDS)
    }

    /** Lets nothing through: a task that throws is not run again. */
    private fun renewAll() {
        try {
            inFlight.keys.forEach(::renewQuietly)
        } catch (e: Throwable) {
            EndOfMemory.tell(e)
            // Only the report of a failed renewal can end here, when there is no memory for it. The next pass renews.
        }
    }

    /** A dead predecessor's locks are ours by name: no other live process can be running those jobs. */
    fun releaseOwnLocks(): Int =
        locks.connection.use { c ->
            c.autoCommit = true
            c.exec("UPDATE act_ru_job SET lock_owner_ = NULL, lock_exp_time_ = NULL WHERE lock_owner_ = ?", replica)
        }

    /**
     * From now on no step begins here, and the jobs this process holds and has not started are free for the others at
     * once. The steps in flight keep their locks, which are renewed until they end.
     */
    fun handBack(): Int {
        draining = true
        return locks.connection.use { c ->
            c.autoCommit = true
            c.exec(
                "UPDATE act_ru_job SET lock_owner_ = NULL, lock_exp_time_ = NULL WHERE lock_owner_ = ? AND id_ <> ALL (?)",
                replica,
                c.createArrayOf("text", inFlight.keys.toTypedArray()),
            )
        }
    }

    /**
     * Runs a step under its job's lock and renews the lock until the step ends. Only the jobs of steps in flight are
     * renewed: renewing all of this process's jobs would keep a failed one locked for ever.
     *
     * [begun]: the block is a part of what the job does after its step. As long as the lock is ours it goes on, also in a
     * process that is stopping.
     */
    fun <T> hold(
        job: String?,
        begun: Boolean = false,
        block: () -> T,
    ): T {
        if (job == null) return block()
        // The engine hands a job back without counting a try when it sees this exception.
        if (!renew(job, if (begun) Duration.ZERO else lockTime.dividedBy(10))) {
            val how = if (begun) "while it went on" else "before its step began"
            throw OptimisticLockingException("the lock of job $job was lost $how")
        }
        inFlight.merge(job, 1, Int::plus)
        try {
            // Asked after the job is in flight: [handBack] either sees it there, or stops it here.
            if (draining && !begun) {
                throw OptimisticLockingException("job $job is not begun, because this replica is stopping")
            }
            return block()
        } finally {
            if (inFlight.computeIfPresent(job) { _, calls -> (calls - 1).takeIf { it > 0 } } == null) lost -= job
        }
    }

    /**
     * The exception that hands the job back is not enough: [hold] has renewed the lock, by which the engine takes the job
     * for another's and leaves it locked until the lock lapses. That is also what is left when the database is away. It is
     * freed together with the time from which it is due: one that is due at once would be taken again at once.
     *
     * Not while an earlier entry into the same step still works here: the lock is that one's, and without it another
     * replica would begin the step beside it.
     */
    override fun waits(
        job: String,
        pause: Duration,
    ) {
        if (inFlight.containsKey(job)) return
        quietly(job, "freed") { c ->
            c.exec(
                "UPDATE act_ru_job SET lock_owner_ = NULL, lock_exp_time_ = NULL, duedate_ = ? " +
                    "WHERE id_ = ? AND lock_owner_ = ?",
                Timestamp(System.currentTimeMillis() + pause.toMillis()),
                job,
                replica,
            )
        }
    }

    override fun wake(job: String): Woken =
        quietly(job, "offered again") { c ->
            // One that the engine offers to nobody any more has gone too.
            val woken =
                c.exec(
                    "UPDATE act_ru_job SET duedate_ = ? WHERE id_ = ? AND lock_owner_ IS NULL AND retries_ > 0",
                    Timestamp(System.currentTimeMillis()),
                    job,
                )
            val owner = "SELECT 1 FROM act_ru_job WHERE id_ = ? AND lock_owner_ = ?"
            when {
                woken == 1 -> Woken.YES.also { jobAdded() }
                c.query(owner, job, replica) { }.isNotEmpty() -> Woken.OURS
                else -> Woken.GONE
            }
        } ?: Woken.UNKNOWN

    private fun <T> quietly(
        job: String,
        what: String,
        work: (Connection) -> T,
    ): T? =
        try {
            locks.connection.use { c ->
                c.autoCommit = true
                work(c)
            }
        } catch (e: Throwable) {
            EndOfMemory.tell(e)
            // An Error too: it would stand in the way of the step's own end.
            log.warn("the job {} could not be {}: {}{}", job, what, e.javaClass.simpleName, e.code())
            null
        }

    private fun renewQuietly(job: String) {
        try {
            if (renew(job, Duration.ZERO)) {
                lost -= job
            } else if (inFlight.containsKey(job) && lost.add(job)) {
                log.warn("the lock of job {} is no longer ours", job)
            }
        } catch (e: Throwable) {
            EndOfMemory.tell(e)
            // An Error too: the locks of the other steps are renewed all the same.
            log.warn("the lock of job {} could not be renewed: {}{}", job, e.javaClass.simpleName, e.code())
        }
    }

    private fun Throwable.code() = sqlState()?.let { " sqlstate=$it" }.orEmpty()

    /** False when the lock is another's, or has less than [margin] left. */
    private fun renew(
        job: String,
        margin: Duration,
    ): Boolean =
        locks.connection.use { c ->
            c.autoCommit = true
            val now = System.currentTimeMillis()
            c.exec(
                "UPDATE act_ru_job SET lock_exp_time_ = ? WHERE id_ = ? AND lock_owner_ = ? AND lock_exp_time_ > ?",
                Timestamp(now + lockTime.toMillis()),
                job,
                replica,
                Timestamp(now + margin.toMillis()),
            ) == 1
        }

    override fun close() {
        timer.shutdownNow()
    }

    companion object {
        /**
         * The connection of the engine's running transaction, for a row that must commit or roll back with it. The
         * engine rolls back only what it wrote itself, and closing its session then commits the rest; the listener
         * makes its rollback ours too.
         */
        fun connection(): Connection {
            val context = Context.getCommandContext()
            val connection = context.dbSqlSession.sqlSession.connection
            context.transactionContext.addTransactionListener(TransactionState.ROLLINGBACK) { connection.rollback() }
            return connection
        }

        /** The file that is held under the process [key]: asked within a command of the engine. */
        fun held(key: String): ByteArray? {
            val context = Context.getCommandContext()
            val versions = context.processDefinitionManager.findProcessDefinitionsByKey(key).sortedBy { it.version }
            return HeldFiles.first(
                key,
                versions.asSequence().mapNotNull {
                    context.resourceManager
                        .findResourceByDeploymentIdAndResourceName(it.deploymentId, it.resourceName)
                        ?.bytes
                },
            )
        }

        /** [connection], when no job is being executed: the engine is then starting a run. Null outside the engine. */
        fun starting(): Connection? =
            Context.getCommandContext()?.let { if (it.currentJob == null) connection() else null }
    }
}

/**
 * The engine's own stop goes on with the runs it has: it executes the jobs already queued, and a thread that ends a step
 * enters the run's next one. This one lets the steps in flight end and nothing else.
 */
internal class DrainingJobExecutor(
    /** The engine has finished with a job, its handling of a failure included. It throws nothing. */
    private val left: (String) -> Unit = {},
) : DefaultJobExecutor() {
    /** From the end of the start to the beginning of the stop. */
    @Volatile
    private var acquiring = false
    private val reported = AtomicBoolean()

    override fun start() {
        super.start()
        acquiring = true
    }

    override fun getExecuteJobsRunnable(
        jobIds: List<String>,
        processEngine: ProcessEngineImpl,
    ): Runnable =
        object : ExecuteJobsRunnable(jobIds, processEngine) {
            override fun executeJob(
                nextJobId: String,
                commandExecutor: CommandExecutor,
                jobFailureCollector: JobFailureCollector,
            ) {
                try {
                    super.executeJob(nextJobId, commandExecutor, jobFailureCollector)
                } finally {
                    left(nextJobId)
                }
            }
        }

    /**
     * False when no job is acquired any more though it should be: an Error ends the engine's one thread for it, and the
     * engine starts no other. It is logged once.
     */
    fun acquires(): Boolean {
        if (!acquiring || jobAcquisitionThread?.isAlive == true || !acquiring) return true
        if (reported.compareAndSet(false, true)) {
            log.error(
                "the workflow engine takes up no job any more: its thread for it has ended; " +
                    "the service has to be started again",
            )
        }
        return false
    }

    /** No job is acquired after this, and none that waits for a thread is executed. */
    fun stopAcquiring() {
        if (!isActive) return
        acquiring = false
        // First of all: an active executor locks the job of the run's next step for itself.
        isActive = false
        try {
            acquireJobsRunnable.stop()
            stopJobAcquisitionThread()
        } finally {
            // Without it no wait for the steps would ever end.
            threadPoolExecutor.queue.clear()
            threadPoolExecutor.shutdown()
        }
    }

    /** False when a step is still in flight after [grace]. */
    fun awaitSteps(grace: Duration): Boolean =
        threadPoolExecutor?.awaitTermination(grace.toMillis(), TimeUnit.MILLISECONDS) ?: true

    private companion object {
        val log: Logger = LoggerFactory.getLogger(DrainingJobExecutor::class.java)
    }
}

/**
 * The engine warns of every job that ends with an exception. One that waits for its turn comes back many times, and the
 * place has said so once; every other conflict over a job is still told.
 */
internal class HandBacks(
    private val engine: ExecuteJobHelper.ExceptionLoggingHandler,
) : ExecuteJobHelper.ExceptionLoggingHandler {
    override fun exceptionWhileExecutingJob(
        job: String?,
        exception: Throwable?,
    ) {
        // Here is every error of a job that no step has taken: of its entry, of an end of a run, of the engine's own commit.
        exception?.let(EndOfMemory::tell)
        if (generateSequence(exception) { it.cause }.take(10).none { it is PlaceTaken }) {
            engine.exceptionWhileExecutingJob(job, exception)
        }
    }

    companion object {
        /** The engine has one for the whole process. */
        @Synchronized
        fun keepOutOfTheLog() {
            val now = ExecuteJobHelper.LOGGING_HANDLER
            if (now !is HandBacks) ExecuteJobHelper.LOGGING_HANDLER = HandBacks(now)
        }
    }
}

/**
 * The engine puts a definition into its cache before it has given the definition's jobs their ids. A second thread that
 * takes it from there in between fails: a request is refused, a job waits until its lock lapses. The engine loads under
 * the cache's own monitor, so a look-up under the same monitor waits until the definition is whole.
 */
private class WholeDefinitions(
    factory: CacheFactory,
    capacity: Int,
) : DeploymentCache(factory, capacity) {
    init {
        processDefinitionEntityCache =
            object : ProcessDefinitionCache(factory, capacity, cacheDeployer) {
                override fun resolveDefinition(definition: ProcessDefinitionEntity): ProcessDefinitionEntity =
                    synchronized(this) { super.resolveDefinition(definition) }
            }
        bpmnModelInstanceCache = BpmnModelInstanceCache(factory, capacity, processDefinitionEntityCache)
    }
}

/** The engine does not use the file of a definition. */
internal class DefinitionRefused(
    message: String,
) : ProcessEngineException(message)

/**
 * The engine passes every definition through here when it is deployed, and again when it is read from the engine's tables.
 * What is asked is what the loader asks for the file of a bundle. The engine deploys one after the other, all replicas
 * together, so what is held is also what another replica has just deployed.
 */
private object WrittenDefinitions : Deployer {
    override fun deploy(deployment: DeploymentEntity) {
        for (file in deployment.resources.values) {
            val problem =
                try {
                    val text = file.bytes.decodeToString(throwOnInvalidSequence = true)
                    keyProblem(text, file.bytes) ?: WorkflowFileCheck.problem(text, file.name)
                } catch (_: CharacterCodingException) {
                    "${file.name} is not UTF-8"
                }
            if (problem != null) throw DefinitionRefused(problem)
        }
    }

    /** The service's own processes change with its version and keep their keys. */
    private fun keyProblem(
        text: String,
        file: ByteArray,
    ): String? {
        val key = WorkflowFileCheck.keyOf(text)?.takeIf { it !in WorkflowFileCheck.OWN_PROCESSES } ?: return null
        return HeldFiles.problem(key, file, EngineInternals.held(key))
    }
}

internal class AutomationEngineConfiguration : StandaloneProcessEngineConfiguration() {
    init {
        customPreDeployers = listOf(WrittenDefinitions)
        // An expression has the beans and the values of its run.
        deniedExpressionAccess =
            "${ExpressionAccessPolicy.DEFAULT_DENIED_EXPRESSION_ACCESS},${ProcessEngineServices::class.java.name}"
    }

    override fun initDeployers() {
        super.initDeployers()
        deploymentCache = WholeDefinitions(cacheFactory, cacheCapacity).also { it.setDeployers(deployers) }
    }
}
