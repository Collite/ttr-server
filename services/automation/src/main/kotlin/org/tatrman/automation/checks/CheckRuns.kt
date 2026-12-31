// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.checks

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.tatrman.automation.EndOfMemory
import org.tatrman.automation.bundle.Bundles
import org.tatrman.automation.databaseError
import org.tatrman.automation.journal.exec
import org.tatrman.automation.journal.query
import org.tatrman.automation.journal.readCommitted
import org.tatrman.automation.workflow.WorkflowEngine
import org.tatrman.ttrp.cases.CaseFile
import java.sql.Connection
import java.sql.ResultSet
import java.time.Duration
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import javax.sql.DataSource

/**
 * Starts the cases of the checks that run, a few at once, judges those that have ended, and ends a check with its last
 * case. Every replica does it for every check, each piece of work in a transaction that takes its row: nothing here is of
 * one replica, so a check goes on when one is gone.
 */
internal class CheckRuns(
    private val db: DataSource,
    private val bundles: Bundles,
    private val engine: WorkflowEngine,
    private val performers: CasePerformers,
    private val config: ChecksConfig,
    /** Null without an LLM gateway. */
    golden: GoldenScore?,
    private val version: String,
) : AutoCloseable {
    private val more = Semaphore(0)

    @Volatile
    private var closed = false
    private var blind = false
    private val scores = ScoreRuns(db, bundles, golden, ::wake)
    private val thread = Thread(::work, "checks").apply { isDaemon = true }

    fun start() = thread.start()

    /** There is something new to do. */
    fun wake() = more.release()

    override fun close() {
        closed = true
        wake()
        thread.join(CLOSE.toMillis())
        scores.close()
    }

    private fun work() {
        while (!closed) {
            val wait =
                try {
                    turn().also {
                        if (blind) log.info("the checks go on")
                        blind = false
                    }
                } catch (e: Throwable) {
                    EndOfMemory.tell(e)
                    if (!blind) log.warn("the checks stand still; trying again{}", e.databaseError(), e)
                    blind = true
                    AFTER_FAILURE
                }
            more.tryAcquire(wait.toMillis(), TimeUnit.MILLISECONDS)
            more.drainPermits()
        }
    }

    /** How long to wait for the next one. */
    private fun turn(): Duration {
        if (!db.readCommitted(::isOpen)) return IDLE
        var failed = false
        for (case in db.readCommitted(::ended)) {
            if (!tried(case, "judged") { judge(case) }) failed = true
        }
        while (!closed) {
            val case = db.readCommitted(::next) ?: break
            var started = false
            if (!tried(case, "started") { started = start(case) }) failed = true
            // Another replica has it, or has filled the last place. The next turn sees what is so.
            if (!started) break
        }
        if (!closed) scores.turn()
        db.readCommitted(::whole).forEach { check -> db.readCommitted { end(it, check) } }
        return if (failed) AFTER_FAILURE else BUSY
    }

    private class Case(
        val check: UUID,
        val seq: Int,
        val state: String,
        val piece: PieceName,
        val fingerprint: String,
        val place: CasePlace,
        val run: UUID?,
    )

    private fun case(row: ResultSet) =
        Case(
            row.getObject(1, UUID::class.java),
            row.getInt(2),
            row.getString(3),
            PieceName(row.getString(4), row.getString(5)),
            row.getString(6),
            CasePlace(row.getString(7), row.getString(8), row.getString(9), row.getString(10)),
            row.getObject(11, UUID::class.java),
        )

    private fun isOpen(c: Connection): Boolean =
        c
            .query("SELECT EXISTS (SELECT 1 FROM automation.checks WHERE state = 'running')") { it.getBoolean(1) }
            .single()

    /** The cases whose run has its result. */
    private fun ended(c: Connection): List<Case> =
        c.query(
            "$CASES JOIN automation.runs r ON r.id = i.run_id " +
                "WHERE i.state = 'running' AND r.sealed_at IS NOT NULL ORDER BY i.check_id, i.seq",
            read = ::case,
        )

    /** The case to be started next; null when there is none, or no place for one. */
    private fun next(c: Connection): Case? =
        c
            .query(
                "$CASES WHERE i.state = 'waiting' AND i.kind = 'case' AND ($UNDER_WAY) < ? " +
                    "ORDER BY k.started_at, k.id, i.seq LIMIT 1",
                config.parallel,
                read = ::case,
            ).singleOrNull()

    /**
     * False when the [work] failed. A case with which that happens again and again has an end without a verdict, or its slot
     * could never be checked again.
     */
    private fun tried(
        case: Case,
        what: String,
        work: () -> Unit,
    ): Boolean {
        try {
            work()
            return true
        } catch (e: Throwable) {
            EndOfMemory.tell(e)
            log.warn("the case {} of the check {} could not be {}{}", case.seq, case.check, what, e.databaseError(), e)
        }
        db.readCommitted { c ->
            c.exec(
                "UPDATE automation.check_items SET attempts = attempts + 1, " +
                    "state = CASE WHEN attempts + 1 < $TRIES THEN state ELSE 'done' END, " +
                    "reason = CASE WHEN attempts + 1 < $TRIES THEN NULL ELSE ? END " +
                    "WHERE check_id = ? AND seq = ? AND state = ?",
                "the service failed $TRIES times: the case could not be $what",
                case.check,
                case.seq,
                case.state,
            )
        }
        return false
    }

    /**
     * The case and its run are one transaction, with the instance of the engine. Who starts one holds the lock of all who do,
     * so there are never more under way than allowed. False when another replica has been first.
     */
    private fun start(case: Case): Boolean {
        val bundle = checkNotNull(bundles.bundle(case.place.bundle)) { "the bundle ${case.place.bundle} has no files" }
        val golden = db.readCommitted { performers.files.of(it, case.place) }
        val asked = CaseRun.of(bundle, case.piece, golden, performers)
        val deadline = minOf(asked.deadline ?: config.caseTimeout, config.caseTimeout)
        val run = UUID.randomUUID()
        return engine.start(asked.workflow, run, deadline) { c ->
            c.query("SELECT pg_advisory_xact_lock(hashtext('automation/checks'))") {}
            val taken =
                c.exec(
                    "UPDATE automation.check_items SET state = 'running' " +
                        "WHERE check_id = ? AND seq = ? AND state = 'waiting' AND ($UNDER_WAY) < ?",
                    case.check,
                    case.seq,
                    config.parallel,
                ) == 1
            if (taken) {
                c.exec(
                    "INSERT INTO automation.runs (id, kind, recipe, workflow, workflow_fp, bundle_id, status, key, " +
                        "mode, dry_run, caller_principal, caller_roles, user_principal, user_roles, " +
                        "user_gates_writes, service_version, world, as_of, started_at, deadline) " +
                        "SELECT ?, 'check', ?, ?, ?, k.bundle_id, 'running', ?::jsonb, 'caller', " +
                        // The one who asked is the user too: a case may say that the user's own right refused a write.
                        "true, k.caller_principal, k.caller_roles, k.caller_principal, k.caller_roles, true, " +
                        "?, ?, ?, t.at, t.at + ? * interval '1 millisecond' " +
                        "FROM automation.checks k, (SELECT clock_timestamp() AS at) t WHERE k.id = ?",
                    run,
                    case.piece.name,
                    asked.workflow.name,
                    case.fingerprint,
                    asked.key.toString(),
                    version,
                    CasePerformers.WORLD,
                    golden.asOf.atOffset(ZoneOffset.UTC),
                    deadline.toMillis(),
                    case.check,
                )
                c.exec(
                    "UPDATE automation.check_items SET run_id = ? WHERE check_id = ? AND seq = ?",
                    run,
                    case.check,
                    case.seq,
                )
            }
            taken
        }
    }

    private fun judge(case: Case) =
        db.readCommitted { c ->
            val golden = performers.files.of(c, case.place)
            val mine =
                c.query(
                    "SELECT 1 FROM automation.check_items WHERE check_id = ? AND seq = ? AND state = 'running' " +
                        "FOR UPDATE SKIP LOCKED",
                    case.check,
                    case.seq,
                ) {}
            if (mine.isEmpty()) return@readCommitted
            val verdict = CaseVerdict.of(c, checkNotNull(case.run), golden)
            c.exec(
                "UPDATE automation.check_items SET state = 'done', passed = ?::boolean, reason = ?, " +
                    "outcome = ?::jsonb, detail = ?::jsonb WHERE check_id = ? AND seq = ?",
                verdict.passed,
                verdict.reason,
                verdict.readsByColumns
                    .takeIf { it.isNotEmpty() }
                    ?.let { JsonObject(mapOf(CaseAnswers.BY_COLUMNS to JsonArray(it))).toString() },
                verdict.diff.takeIf { it.isNotEmpty() }?.toString(),
                case.check,
                case.seq,
            )
        }

    /** The checks that have nothing left to do. */
    private fun whole(c: Connection): List<UUID> =
        c.query(
            "SELECT id FROM automation.checks k WHERE state = 'running' AND NOT EXISTS " +
                "(SELECT 1 FROM automation.check_items i WHERE i.check_id = k.id AND i.state <> 'done')",
        ) { it.getObject(1, UUID::class.java) }

    private class Judged(
        val piece: String,
        val passed: Boolean?,
    )

    private class Piece(
        val name: PieceName,
        val fingerprint: String,
        val hasCases: Boolean,
        val usedBy: List<String>,
    )

    /** Writes what the check says of each of its pieces, for the approvals to come, and that it is done. */
    private fun end(
        c: Connection,
        check: UUID,
    ) {
        c
            .query(
                "SELECT 1 FROM automation.checks WHERE id = ? AND state = 'running' FOR UPDATE SKIP LOCKED",
                check,
            ) {}
            .ifEmpty { return }
        val pieces =
            c.query(
                "SELECT kind, name, fingerprint, has_cases, used_by::text FROM automation.check_pieces " +
                    "WHERE check_id = ?",
                check,
            ) { row ->
                Piece(
                    PieceName(row.getString(1), row.getString(2)),
                    row.getString(3),
                    row.getBoolean(4),
                    Json.parseToJsonElement(row.getString(5)).jsonArray.map { it.jsonPrimitive.content },
                )
            }
        val cases =
            c.query(
                "SELECT piece_kind, piece, passed::text FROM automation.check_items " +
                    "WHERE check_id = ? AND kind = 'case'",
                check,
            ) { Judged("${PieceName(it.getString(1), it.getString(2))}", it.getString(3)?.toBooleanStrict()) }
        val sets =
            c.query(
                "SELECT piece, fingerprint, passed IS TRUE FROM automation.check_items " +
                    "WHERE check_id = ? AND kind = 'golden_set'",
                check,
            ) { (it.getString(1) to it.getString(2)) to it.getBoolean(3) }
        val names = pieces.map { "${it.name}" }.toSet()
        for (piece in pieces) {
            // A call passes by its measurement, not by the cases of who uses it: when every one of its sets has a score.
            val passed =
                if (piece.name.kind == CaseFile.LLM_CALL) {
                    val own = sets.filter { it.first == piece.name.name to piece.fingerprint }
                    true.takeIf { own.isNotEmpty() && own.all { it.second } }
                } else {
                    passed(piece, cases, names)
                }
            c.exec(
                "UPDATE automation.check_pieces SET passed = ?::boolean " +
                    "WHERE check_id = ? AND kind = ? AND name = ? AND fingerprint = ?",
                passed,
                check,
                piece.name.kind,
                piece.name.name,
                piece.fingerprint,
            )
        }
        c.exec("UPDATE automation.checks SET state = 'done', ended_at = clock_timestamp() WHERE id = ?", check)
    }

    /** By its own cases and those of the pieces that use it. Null when they do not decide it. */
    private fun passed(
        piece: Piece,
        cases: List<Judged>,
        checked: Set<String>,
    ): Boolean? {
        val counted = piece.usedBy + "${piece.name}"
        val own = cases.filter { it.piece in counted }
        return when {
            own.any { it.passed == false } -> false
            !piece.hasCases || !checked.containsAll(piece.usedBy) || own.any { it.passed == null } -> null
            else -> true
        }
    }

    private companion object {
        const val CASES =
            "SELECT i.check_id, i.seq, i.state, i.piece_kind, i.piece, i.fingerprint, k.bundle_id, i.file, i.sha256, " +
                "i.case_name, i.run_id FROM automation.check_items i JOIN automation.checks k ON k.id = i.check_id"

        /** How many cases the engine has. One that has ended takes no place while it waits to be judged. */
        const val UNDER_WAY =
            "SELECT count(*) FROM automation.check_items u JOIN automation.runs w ON w.id = u.run_id " +
                "WHERE u.state = 'running' AND w.sealed_at IS NULL"

        /** How often the service may fail with a case before it gives it up. */
        const val TRIES = 3
        val BUSY: Duration = Duration.ofMillis(250)
        val IDLE: Duration = Duration.ofSeconds(2)
        val AFTER_FAILURE: Duration = Duration.ofSeconds(1)
        val CLOSE: Duration = Duration.ofSeconds(10)
        val log: Logger = LoggerFactory.getLogger(CheckRuns::class.java)
    }
}
