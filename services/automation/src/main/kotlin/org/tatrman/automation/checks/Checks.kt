// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.checks

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.tatrman.automation.EndOfMemory
import org.tatrman.automation.api.RequestErrorCode
import org.tatrman.automation.api.RequestRefused
import org.tatrman.automation.bundle.ApprovalReader
import org.tatrman.automation.bundle.Bundle
import org.tatrman.automation.bundle.BundleInvalidException
import org.tatrman.automation.bundle.Bundles
import org.tatrman.automation.bundle.PreviewPerson
import org.tatrman.automation.databaseError
import org.tatrman.automation.identity.Caller
import org.tatrman.automation.journal.exec
import org.tatrman.automation.journal.query
import org.tatrman.automation.journal.readCommitted
import org.tatrman.automation.workflow.RunRequest
import org.tatrman.automation.workflow.WorkflowEngine
import org.tatrman.automation.workflow.holdFiles
import org.tatrman.automation.workflow.workflows
import org.tatrman.ttrp.cases.CaseFile
import java.sql.Connection
import java.sql.ResultSet
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import javax.sql.DataSource

/** What the last check that decided a piece says of it. */
enum class CheckVerdict {
    PASSED,
    FAILED,

    /** No check has decided it. */
    MISSING,
}

/** The last check that decided a piece, which [verdict] is of; without an [id] when there is none. */
data class LastCheck(
    val verdict: CheckVerdict,
    val id: UUID? = null,
    val slot: String? = null,
)

/** An LLM call that a check is to measure, changed or not, and the model that its golden sets may be sent to. */
data class MeasuredCall(
    val llmCall: String,
    val model: String,
)

/**
 * The checks of golden cases: a check is of the pieces of one bundle, fixed when it is asked for. Every case is a run of
 * kind `check`, which [CheckRuns] starts and judges; the ledger has all of it, so any replica goes on with any check.
 */
class Checks(
    private val db: DataSource,
    private val bundles: Bundles,
    private val engine: WorkflowEngine,
    private val performers: CasePerformers,
    private val config: ChecksConfig,
    private val approvals: ApprovalReader,
    /** Null without an LLM gateway: no golden set is measured then. */
    private val golden: GoldenScore?,
    /** The release of this service. */
    version: String = "dev",
) : AutoCloseable {
    private val runs = CheckRuns(db, bundles, engine, performers, config, golden, version)

    /** What the finished checks have decided, for the approvals. */
    internal val verdicts = CheckVerdicts(db, performers, config)

    /** Begins to run the cases of all checks, of the other replicas' too. */
    fun start() = runs.start()

    /** The cases under way go on in the engine, and another replica judges them. */
    override fun close() = runs.close()

    /**
     * Starts a check of [pieces] in [slot], and without any named, of every piece that `main` does not have so, or whose cases
     * it does not have so. Beside these it has the calls of [measure]; what a finished check has measured of them is
     * not measured again. A slot has one check at a time: the same question again while it runs is answered with it.
     * Whether [caller] may ask is asked before.
     */
    fun ask(
        caller: Caller,
        slot: String,
        pieces: List<String>?,
        measure: List<MeasuredCall> = emptyList(),
    ): UUID {
        require(pieces == null || measure.isEmpty()) { "a check has pieces or measure" }
        val asks = Asks(pieces?.map(PieceName::of)?.distinct()?.sorted(), measure)
        val at = slotted(slot)
        val asked = asks.json()
        while (true) {
            running(slot)?.let { return it.same(at.bundle.id, asked) }
            insert(caller, slot, at, asks, asked)?.let {
                runs.wake()
                return it
            }
            // Another one was first. It is answered with, or has ended meanwhile.
        }
    }

    private fun slotted(slot: String): Bundles.Slotted {
        if (slot == RunRequest.MAIN) return Bundles.Slotted(main(), null)
        val preview =
            bundles.previewOf(slot)
                ?: throw RequestRefused(RequestErrorCode.SLOT_UNKNOWN, "there is no preview at this slot")
        // Without a main to compare with nobody knows what has changed, and an empty check would say that nothing has.
        main()
        return preview
    }

    private fun main(): Bundle =
        bundles.served
            ?: throw RequestRefused(RequestErrorCode.BUNDLE_NOT_LOADED, "this replica serves no bundle yet")

    /** What a check is asked for. */
    private class Asks(
        /** Null when it is to find the pieces itself. */
        val named: List<PieceName>?,
        measure: List<MeasuredCall>,
    ) {
        private val measure = measure.distinct().sortedWith(compareBy(MeasuredCall::llmCall, MeasuredCall::model))

        /** The models of [measure] by the name of the call. */
        val models: Map<String, Set<String>> =
            measure.groupBy({ it.llmCall }, { it.model }).mapValues { (_, models) -> models.toSet() }

        /** The same for the same question, in whatever order it names things. */
        fun json(): JsonElement? =
            when {
                named != null -> JsonArray(named.map { JsonPrimitive("$it") })
                measure.isEmpty() -> null
                else -> buildJsonObject { put("measure", JsonArray(measure.map(::entry))) }
            }

        private fun entry(call: MeasuredCall) =
            buildJsonObject {
                put("llmCall", call.llmCall)
                put("model", call.model)
            }
    }

    private class Running(
        val id: UUID,
        val bundle: String,
        val asked: JsonElement?,
    ) {
        fun same(
            bundle: String,
            asked: JsonElement?,
        ): UUID {
            if (bundle == this.bundle && asked == this.asked) return id
            throw RequestRefused(
                RequestErrorCode.CHECK_RUNNING,
                "another check of this slot runs; ask again when it is done",
                buildJsonObject { put("checkId", "$id") },
            )
        }
    }

    private fun running(slot: String): Running? =
        db.readCommitted { c ->
            c
                .query(
                    "SELECT id, bundle_id, asked::text FROM automation.checks WHERE slot = ? AND state = 'running'",
                    slot,
                ) { Running(it.getObject(1, UUID::class.java), it.getString(2), it.getString(3)?.let(::json)) }
                .singleOrNull()
        }

    /** Null when the slot has got another check first. */
    private fun insert(
        caller: Caller,
        slot: String,
        at: Bundles.Slotted,
        asks: Asks,
        asked: JsonElement?,
    ): UUID? {
        val main = main()
        val pieces = CheckedPieces(at.bundle)
        val files = CheckItems(pieces, config, performers, unmeasured(asks))
        // Read before the slot is taken: it can take a while, and a file that cannot be read is an item too.
        val (chosen, items) =
            db.readCommitted { c ->
                chosen(c, pieces, files, asks, main) to
                    files.all(c).map { item -> scored(c, item, asks)?.let(item::measured) ?: item }
            }
        val unread = if (asks.named == null) unread(at.bundle, main) else emptyList()
        give(at.bundle)
        val id = UUID.randomUUID()
        val inserted =
            db.readCommitted { c ->
                holdFiles(c, at.bundle.id)
                val first =
                    c.exec(
                        "INSERT INTO automation.checks (id, slot, slot_issuer, slot_subject, bundle_id, asked, " +
                            "unread, caller_principal, caller_roles) " +
                            "VALUES (?, ?, ?, ?, ?, ?::jsonb, ?::jsonb, ?, ?::jsonb) " +
                            "ON CONFLICT (slot) WHERE state = 'running' DO NOTHING",
                        id,
                        slot,
                        at.owner?.issuer,
                        at.owner?.subject,
                        at.bundle.id,
                        asked?.toString(),
                        JsonArray(unread.map(::JsonPrimitive)).toString(),
                        caller.principal,
                        JsonArray(caller.roles.sorted().map(::JsonPrimitive)).toString(),
                    ) == 1
                if (first) {
                    val withCases = items.map { it.piece }.toSet()
                    for (piece in chosen) {
                        val whole = checkNotNull(pieces.whole(piece))
                        val users = pieces.usersOf(piece).filter(withCases::contains)
                        insert(c, id, piece, whole, piece in withCases, users)
                    }
                    items.filter { it.piece in chosen }.forEachIndexed { seq, item -> insert(c, id, seq, item) }
                }
                first
            }
        return id.takeIf { inserted }
    }

    /** Why the golden set of a call is not measured; null when it is. */
    private fun unmeasured(asks: Asks): (AskedLlmCall) -> String? {
        if (golden == null) return { ScoreRuns.NO_GATEWAY }
        val models = bundles.served?.let { ScoredModels.of(it, approvals) }.orEmpty()
        val calls =
            asks.named
                .orEmpty()
                .filter { it.kind == CaseFile.LLM_CALL }
                .map { it.name }
        return { call ->
            ScoredModels.refusal(call, call.name in calls, models, asks.models[call.name].orEmpty())
        }
    }

    /**
     * The last score that a finished check has measured of the golden set [item] of a call that is to be measured: of
     * the same text, the same set and the same schema, in whatever slot. It has the id of that check. Which cases were
     * wrong is there alone, and goes with its protocols. Null without one, or when nobody asks for the call.
     */
    private fun scored(
        c: Connection,
        item: CheckItem,
        asks: Asks,
    ): JsonObject? {
        val form = item.set?.form ?: return null
        if (item.piece.name.name !in asks.models) return null
        return c
            .query(
                "SELECT i.check_id::text, i.outcome::text FROM automation.check_pieces p " +
                    "JOIN automation.checks k ON k.id = p.check_id " +
                    "JOIN automation.check_items i ON i.check_id = p.check_id AND i.piece_kind = p.kind " +
                    "AND i.piece = p.name AND i.fingerprint = p.fingerprint " +
                    "WHERE p.kind = ? AND p.name = ? AND p.fingerprint = ? AND k.state = 'done' " +
                    "AND i.kind = 'golden_set' AND i.sha256 = ? AND i.form = ? AND i.passed " +
                    // One that was itself taken over is older than its check. Sets are measured in the order in which
                    // their checks began, and a check can end late by its other cases.
                    "AND i.outcome -> '$MEASURED_BY' IS NULL ORDER BY k.started_at DESC, k.id LIMIT 1",
                CaseFile.LLM_CALL,
                item.piece.name.name,
                item.piece.fingerprint,
                item.sha256,
                form,
            ) { row ->
                JsonObject(json(row.getString(2)) as JsonObject + (MEASURED_BY to JsonPrimitive(row.getString(1))))
            }.singleOrNull()
    }

    private fun chosen(
        c: Connection,
        pieces: CheckedPieces,
        files: CheckItems,
        asks: Asks,
        main: Bundle,
    ): Set<CheckedPiece> {
        fun of(names: Collection<PieceName>): Set<CheckedPiece> =
            names
                .flatMap { name ->
                    pieces.named(name).ifEmpty {
                        val none = "the slot has no ${name.kind} ${name.name}"
                        throw RequestRefused(RequestErrorCode.PIECE_UNKNOWN, none)
                    }
                }.toSet()
        asks.named?.let { return of(it) }
        val measured = of(asks.models.keys.map { PieceName(CaseFile.LLM_CALL, it) })
        val before = CheckedPieces(main)
        return pieces.changedAgainst(before).toSet() +
            files.changedAgainst(CheckItems(before, config, performers), c) + measured
    }

    /**
     * What [bundle] has and [main] does not have so, and this service does not read. A check cannot look into it, and an empty
     * one would say that nothing has changed.
     */
    private fun unread(
        bundle: Bundle,
        main: Bundle,
    ): List<String> =
        bundle.unread
            .filter { (piece, sum) -> main.unread[piece] != sum }
            .keys
            .sorted()

    /** The engine has the workflows of what is served, and gets those of a preview here, as for a trial. */
    private fun give(bundle: Bundle) {
        if (bundle.id == bundles.served?.id) return
        try {
            bundle.workflows().forEach(engine::deploy)
        } catch (e: BundleInvalidException) {
            throw e.refusal(bundle.commit)
        }
    }

    private fun insert(
        c: Connection,
        check: UUID,
        piece: CheckedPiece,
        whole: String,
        hasCases: Boolean,
        users: List<CheckedPiece>,
    ) = c.exec(
        "INSERT INTO automation.check_pieces (check_id, kind, name, fingerprint, whole, has_cases, used_by) " +
            "VALUES (?, ?, ?, ?, ?, ?, ?::jsonb)",
        check,
        piece.name.kind,
        piece.name.name,
        piece.fingerprint,
        whole,
        hasCases,
        JsonArray(users.map { JsonPrimitive("${it.name}") }).toString(),
    )

    private fun insert(
        c: Connection,
        check: UUID,
        seq: Int,
        item: CheckItem,
    ) = c.exec(
        "INSERT INTO automation.check_items (check_id, seq, kind, piece_kind, piece, fingerprint, case_name, file, " +
            "sha256, form, state, passed, reason, outcome) " +
            "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?::boolean, ?, ?::jsonb)",
        check,
        seq,
        if (item.set == null) "case" else "golden_set",
        item.piece.name.kind,
        item.piece.name.name,
        item.piece.fingerprint,
        item.case,
        item.file,
        item.sha256,
        item.set?.form,
        if (item.problem == null && item.set?.score == null) "waiting" else "done",
        when {
            item.set?.score != null -> true
            // Without a score a call has neither passed nor failed.
            item.problem == null || item.set != null -> null
            else -> false
        },
        item.problem,
        item.set?.score?.toString()
            ?: item.set
                ?.cases
                ?.takeIf { item.problem != null }
                ?.let { "${ScoreRuns.cases(it)}" },
    )

    /** What the check [id] has come to; null when there is none. For whoever may read every check. */
    fun read(id: UUID): JsonObject? = read("SELECT id, bundle_id, state FROM automation.checks WHERE id = ?", id)

    /** The same for the [person] of a preview: a check of anything else is as unknown to them as one that nobody asked for. */
    fun readOwn(
        id: UUID,
        person: PreviewPerson,
    ): JsonObject? =
        read(
            "SELECT id, bundle_id, state FROM automation.checks WHERE id = ? AND slot_issuer = ? AND slot_subject = ?",
            id,
            person.issuer,
            person.subject,
        )

    private fun read(
        sql: String,
        vararg of: Any,
    ): JsonObject? =
        db.readCommitted { c ->
            c
                .query(sql, *of) { Triple(it.getObject(1, UUID::class.java), it.getString(2), it.getString(3)) }
                .singleOrNull()
                ?.let { (id, bundle, state) -> answer(c, id, bundle, state) }
        }

    private fun answer(
        c: Connection,
        id: UUID,
        bundle: String,
        state: String,
    ): JsonObject =
        buildJsonObject {
            put("state", state)
            put("bundleId", bundle)
            if (state != DONE) return@buildJsonObject
            put(
                "cases",
                JsonArray(
                    c.query(
                        "SELECT piece_kind, piece, fingerprint, case_name, passed::text, reason, detail::text, " +
                            "(outcome -> '${CaseAnswers.BY_COLUMNS}')::text, file " +
                            "FROM automation.check_items WHERE check_id = ? AND kind = 'case' ORDER BY seq",
                        id,
                        read = ::case,
                    ),
                ),
            )
            val without =
                c.query(
                    "SELECT kind, name FROM automation.check_pieces WHERE check_id = ? AND NOT has_cases",
                    id,
                ) { PieceName(it.getString(1), it.getString(2)) }
            val notRead =
                c.query(
                    "SELECT u.value FROM automation.checks k, jsonb_array_elements_text(k.unread) u WHERE k.id = ?",
                    id,
                ) { it.getString(1).run { PieceName(substringBefore(':'), substringAfter(':')) } }
            // In both: who knows the first alone must not take the check for a passed one.
            put("withoutCases", names(without + notRead))
            put("notRead", names(notRead))
            put(
                "scores",
                JsonArray(
                    c.query(
                        "SELECT piece, fingerprint, sha256, form, outcome::text, reason, detail::text " +
                            "FROM automation.check_items WHERE check_id = ? AND kind = 'golden_set' ORDER BY seq",
                        id,
                        read = ::score,
                    ),
                ),
            )
        }

    private fun names(pieces: List<PieceName>) = JsonArray(pieces.distinct().sorted().map { JsonPrimitive("$it") })

    private fun case(row: ResultSet): JsonObject =
        buildJsonObject {
            put("piece", "${PieceName(row.getString(1), row.getString(2))}")
            put("fingerprint", row.getString(3))
            // Of a file that cannot be read its path in the piece's folder.
            put("case", row.getString(4) ?: row.getString(9).substringAfter(".bundle/"))
            put("passed", row.getString(5)?.let { JsonPrimitive(it.toBooleanStrict()) } ?: JsonNull)
            row.getString(6)?.let { put("reason", it) }
            put("diff", row.getString(7)?.let(::json) ?: JsonObject(emptyMap()))
            row.getString(8)?.let { put(CaseAnswers.BY_COLUMNS, json(it)) }
        }

    /** How a call did on one golden set; without a score the reason why there is none. */
    private fun score(row: ResultSet): JsonObject {
        val head =
            mapOf(
                "llmCall" to row.getString(1),
                "fingerprint" to row.getString(2),
                "goldenSet" to row.getString(3),
                "form" to row.getString(4),
                "reason" to row.getString(6),
            ).filterValues { it != null }.mapValues { JsonPrimitive(it.value) }
        // The second is gone when the protocols are: which cases were wrong.
        val (kept, detail) = listOf(5, 7).map { at -> (row.getString(at)?.let(::json) as? JsonObject).orEmpty() }
        return JsonObject(head + ("score" to JsonNull) + kept + detail)
    }

    /**
     * What an approval in [slot] of a piece of [bundle] asks: whether the last finished check of the slot that decided the
     * piece passed every case of it and of every piece that uses it in the check's bundle, and which check that was. When the
     * slot has none, as `main` right after a merge, it is the last one of any slot.
     *
     * Only a check counts that had the piece as [bundle] has it, with all that it uses. The [fingerprint] is that of its text,
     * and does not move with a value, a sentence or a piece that it uses: a preview that failed by one of these would answer
     * for `main` too.
     */
    fun last(
        kind: String,
        name: String,
        fingerprint: String,
        bundle: Bundle,
        slot: String,
    ): LastCheck {
        val piece = CheckedPiece(PieceName(kind, name), fingerprint)
        val whole = CheckedPieces(bundle).whole(piece)
        return whole?.let { verdicts.last(piece, it, slot) } ?: LastCheck(CheckVerdict.MISSING)
    }

    /**
     * Deletes the runs and the differences of the checks that are as old as a protocol that goes; they have rows of the
     * cases. Each transaction is one of [whenItStands], which says from which time on, and calls nobody while nothing may
     * go. A check stays with its pieces and its verdicts, for an approval points to it. A run that cannot be deleted stays
     * for the next pass, and holds up no other. How many went is answered.
     */
    fun forget(whenItStands: (delete: (Connection, Instant) -> Int) -> Int): Int {
        var old = emptyList<UUID>()
        whenItStands { c, until ->
            old =
                c.query(
                    "SELECT i.run_id FROM automation.check_items i JOIN automation.checks k ON k.id = i.check_id " +
                        "WHERE k.state = 'done' AND k.ended_at < ? AND i.run_id IS NOT NULL " +
                        "ORDER BY k.ended_at, i.seq LIMIT $FORGOTTEN_AT_ONCE",
                    until.atOffset(ZoneOffset.UTC),
                ) { it.getObject(1, UUID::class.java) }
            0
        }
        val gone =
            old.count { run ->
                try {
                    whenItStands { c, _ -> if (forget(c, run)) 1 else 0 } == 1
                } catch (e: Exception) {
                    EndOfMemory.tell(e)
                    log.warn("the run {} of a check stays until the next pass{}", run, e.databaseError(), e)
                    false
                }
            }
        whenItStands { c, until ->
            c.exec(
                "UPDATE automation.check_items i SET detail = NULL, " +
                    // A measured set has its number, and needs no reason.
                    "reason = CASE i.kind WHEN 'case' THEN coalesce(i.reason, ?) ELSE i.reason END " +
                    "FROM automation.checks k " +
                    "WHERE k.id = i.check_id AND k.state = 'done' AND k.ended_at < ? AND i.detail IS NOT NULL",
                "it came out differently, and the differences were deleted after retention.protocolDays",
                until.atOffset(ZoneOffset.UTC),
            )
        }
        return gone
    }

    /** False when another replica has it in hand. */
    private fun forget(
        c: Connection,
        run: UUID,
    ): Boolean {
        val released =
            c
                .query(
                    "SELECT staging_released_at IS NOT NULL FROM automation.runs WHERE id = ? FOR UPDATE SKIP LOCKED",
                    run,
                ) { it.getBoolean(1) }
                .singleOrNull() ?: return false
        // Without the run's row nobody would find its staged sets any more.
        if (!released) performers.sets.deleteRun(run)
        // The protocol's own guard lets nobody delete who does not say so.
        c.exec("SET LOCAL automation.retention = 'on'")
        c.exec("DELETE FROM automation.run_protocol WHERE run = ?", run)
        c.exec("DELETE FROM automation.run_outputs WHERE run = ?", run)
        c.exec("DELETE FROM automation.verdict_rows WHERE run_id = ?", run)
        c.exec("DELETE FROM automation.effects WHERE run_id = ?", run)
        c.exec("DELETE FROM automation.runs WHERE id = ?", run)
        return true
    }

    private companion object {
        const val DONE = "done"

        /** Beside a score that another check has measured: which one. */
        const val MEASURED_BY = "checkId"
        const val FORGOTTEN_AT_ONCE = 1_000
        val log: Logger = LoggerFactory.getLogger(Checks::class.java)

        fun json(text: String): JsonElement = Json.parseToJsonElement(text)
    }
}
