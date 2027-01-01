// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.ledger

import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.TextColumnType
import org.jetbrains.exposed.v1.core.statements.StatementType
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import org.jetbrains.exposed.v1.jdbc.upsert
import org.tatrman.automation.bundle.ApprovalBook
import org.tatrman.automation.bundle.ApprovalFps
import org.tatrman.automation.bundle.ApprovalReader
import org.tatrman.automation.bundle.ApprovalRecord
import org.tatrman.automation.bundle.Withdrawal
import org.jetbrains.exposed.v1.core.neq
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import java.sql.Connection
import java.util.UUID
import org.tatrman.automation.bundle.Bundle
import org.tatrman.automation.bundle.BundleBook
import org.tatrman.automation.bundle.BundleFile
import org.tatrman.automation.bundle.BundleInvalidException
import org.tatrman.automation.bundle.BundleKind
import org.tatrman.automation.bundle.BundleLoader
import org.tatrman.automation.bundle.BundleSlot
import org.tatrman.automation.bundle.GivenApproval
import org.tatrman.automation.bundle.HeldFiles
import org.tatrman.automation.bundle.SharedPreview
import org.tatrman.automation.bundle.StoredBundle
import org.tatrman.automation.bundle.problem
import org.jetbrains.exposed.v1.core.JoinType
import org.jetbrains.exposed.v1.core.IColumnType
import org.jetbrains.exposed.v1.core.Op
import org.jetbrains.exposed.v1.core.inSubQuery
import org.jetbrains.exposed.v1.core.lessEq
import org.jetbrains.exposed.v1.jdbc.batchInsert
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import org.tatrman.automation.ledger.BundleFiles as LedgerBundleFiles
import java.time.Instant
import java.time.ZoneOffset

/**
 * The ledger's side of the bundle registry: the `bundles` rows (one per loaded bundle — a reload of one commit
 * updates its row), the files and the slots all replicas share, and the `approvals` reads that make a deployment stale (D-60).
 */
class LedgerBundles :
    BundleBook,
    ApprovalReader,
    ApprovalBook {
    override fun served(): BundleSlot? = slots { ServedBundles.slot eq MAIN }.singleOrNull()

    override fun previews(): List<BundleSlot> = slots { ServedBundles.slot neq MAIN }

    private fun slots(which: () -> Op<Boolean>): List<BundleSlot> =
        transaction {
            ServedBundles
                .join(Bundles, JoinType.INNER, ServedBundles.bundleId, Bundles.id)
                .select(Bundles.id, Bundles.branch, Bundles.lastUsedAt, Bundles.loadedAt, ServedBundles.preview)
                .where(which())
                .map { row ->
                    BundleSlot(
                        branch = row[Bundles.branch].orEmpty(),
                        bundleId = row[Bundles.id],
                        lastUsedAt = (row[Bundles.lastUsedAt] ?: row[Bundles.loadedAt]).toInstant(),
                        preview =
                            row[ServedBundles.preview]?.let {
                                Json.decodeFromJsonElement(SharedPreview.serializer(), it)
                            },
                    )
                }
        }

    override fun publish(
        bundle: Bundle,
        files: List<BundleFile>,
        expected: String?,
    ): Boolean =
        storing(bundle) {
            val current =
                ServedBundles
                    .select(ServedBundles.bundleId)
                    .where { ServedBundles.slot eq MAIN }
                    .forUpdate()
                    .singleOrNull()
                    ?.get(ServedBundles.bundleId)
            // Two replicas that refresh to the same commit agree.
            if (current != expected && current != bundle.id) return@storing false
            // From here on nothing asks for the earlier one but the runs pinned to it.
            if (current != null && current != bundle.id) {
                Bundles.update({ Bundles.id eq current }) { it[lastUsedAt] = bundle.loadedAt.atOffset(ZoneOffset.UTC) }
            }
            store(bundle, files)
            point(MAIN, bundle, null)
            true
        }

    override fun publishPreview(
        bundle: Bundle,
        files: List<BundleFile>,
        preview: SharedPreview,
        at: Instant,
    ) = storing(bundle) {
        store(bundle, files, at)
        point(bundle.branch, bundle, preview)
    }

    /**
     * One bundle is stored at a time, by all replicas together, so that what is held under its keys is also what another
     * replica has just stored. A transaction that sees the database as it was at its first statement would not see it.
     */
    private fun <T> storing(
        bundle: Bundle,
        block: () -> T,
    ): T =
        transaction(transactionIsolation = Connection.TRANSACTION_READ_COMMITTED) {
            exec("SELECT pg_advisory_xact_lock(hashtext(?))", listOf(TextColumnType() to "automation/bundles")) {}
            val findings =
                bundle.pieces.values.mapNotNull { p -> problem(p)?.let { "bundle ${p.manifest.name}: $it" } }
            if (findings.isNotEmpty()) throw BundleInvalidException(findings)
            block()
        }

    /** Asked for in the files of the workflow's own bundles, whose name the key has. */
    override fun under(
        workflow: String,
        key: String,
    ): ByteArray? =
        transaction {
            val folder = "${BundleLoader.AUTOMATION_DIR}/$workflow/$workflow.bundle/"
            exec(
                """
                SELECT content FROM (
                    SELECT DISTINCT ON (f.sha256) f.content, b.loaded_at, b.id
                    FROM automation.bundle_files f JOIN automation.bundles b ON b.id = f.bundle_id
                    WHERE starts_with(f.path, ?) AND f.path <> ?
                    ORDER BY f.sha256, b.loaded_at, b.id
                ) held
                ORDER BY loaded_at, id
                """.trimIndent(),
                listOf(TextColumnType() to folder, TextColumnType() to "${folder}manifest.json"),
                StatementType.SELECT,
            ) { rows -> HeldFiles.first(key, generateSequence { if (rows.next()) rows.getBytes(1) else null }) }
        }

    private fun store(
        bundle: Bundle,
        files: List<BundleFile>,
        usedAt: Instant = bundle.loadedAt,
    ) {
        Bundles.upsert {
            it[id] = bundle.id
            it[kind] = bundle.kind.wire
            it[branch] = bundle.branch
            it[commit] = bundle.commit
            it[modelFp] = bundle.modelFp
            it[loadedAt] = bundle.loadedAt.atOffset(ZoneOffset.UTC)
            it[lastUsedAt] = usedAt.atOffset(ZoneOffset.UTC)
            it[author] = bundle.author
        }
        LedgerBundleFiles.batchInsert(files, ignore = true, shouldReturnGeneratedValues = false) {
            this[LedgerBundleFiles.bundleId] = bundle.id
            this[LedgerBundleFiles.path] = it.path
            this[LedgerBundleFiles.sha256] = it.sha256
            this[LedgerBundleFiles.content] = it.content
        }
    }

    private fun point(
        name: String,
        bundle: Bundle,
        shared: SharedPreview?,
    ) {
        ServedBundles.upsert {
            it[slot] = name
            it[bundleId] = bundle.id
            it[since] = bundle.loadedAt.atOffset(ZoneOffset.UTC)
            it[preview] = shared?.let { p -> Json.encodeToJsonElement(SharedPreview.serializer(), p) }
        }
    }

    override fun stored(id: String): StoredBundle? =
        transaction {
            val files =
                LedgerBundleFiles.selectAll().where { LedgerBundleFiles.bundleId eq id }.map {
                    BundleFile(
                        it[LedgerBundleFiles.path],
                        it[LedgerBundleFiles.sha256],
                        it[LedgerBundleFiles.content],
                    )
                }
            if (files.isEmpty()) return@transaction null
            val row = Bundles.selectAll().where { Bundles.id eq id }.single()
            StoredBundle(
                id,
                BundleKind.entries.single { it.wire == row[Bundles.kind] },
                row[Bundles.branch].orEmpty(),
                row[Bundles.commit],
                row[Bundles.author],
                files,
            )
        }

    /**
     * Deletes the stored files of every bundle that has not been served or used since [until], that no slot points to and no
     * unfinished run is pinned to; answers which. The bundle's row stays: finished runs name it.
     */
    fun deleteUnusedFiles(until: Instant): List<String> =
        transaction(transactionIsolation = Connection.TRANSACTION_READ_COMMITTED) {
            fun ids(
                sql: String,
                vararg args: Pair<IColumnType<*>, Any?>,
            ) = exec(sql.trimIndent(), args.toList(), StatementType.SELECT) { rows ->
                buildList { while (rows.next()) add(rows.getString(1)) }
            }.orEmpty()

            // A request that is being admitted holds its bundle's row; that bundle is left for the next time.
            val old =
                ids(
                    """
                    SELECT b.id FROM automation.bundles b
                    WHERE coalesce(b.last_used_at, b.loaded_at) <= ?::timestamptz
                      AND EXISTS (SELECT 1 FROM automation.bundle_files f WHERE f.bundle_id = b.id)
                    FOR UPDATE OF b SKIP LOCKED
                    """,
                    TextColumnType() to until.toString(),
                )
            // Only now, with the rows held, is it certain which runs are pinned to them.
            old.filter { id ->
                ids(
                    """
                    WITH gone AS (
                        DELETE FROM automation.bundle_files f USING automation.bundles b
                        WHERE b.id = ? AND f.bundle_id = b.id
                          AND NOT EXISTS (SELECT 1 FROM automation.served_bundles s WHERE s.bundle_id = b.id)
                          AND NOT EXISTS (SELECT 1 FROM automation.runs r WHERE r.bundle_id = b.id AND r.sealed_at IS NULL)
                          AND NOT EXISTS (SELECT 1 FROM automation.runs r WHERE r.bundle = b.id AND r.ended_at IS NULL)
                          AND NOT EXISTS (
                              SELECT 1 FROM automation.checks c WHERE c.bundle_id = b.id AND c.state = 'running'
                          )
                        RETURNING f.bundle_id
                    )
                    SELECT DISTINCT bundle_id FROM gone
                    """,
                    TextColumnType() to id,
                ).isNotEmpty()
            }
        }

    override fun evictPreviews(until: Instant) {
        transaction {
            val idle =
                Bundles.select(Bundles.id).where { Bundles.lastUsedAt lessEq until.atOffset(ZoneOffset.UTC) }
            ServedBundles.deleteWhere { (slot neq MAIN) and (bundleId inSubQuery idle) }
        }
    }

    override fun touch(
        id: String,
        at: Instant,
    ) {
        transaction { Bundles.update({ Bundles.id eq id }) { it[lastUsedAt] = at.atOffset(ZoneOffset.UTC) } }
    }

    override fun approved(
        kind: String,
        obj: String,
        fp: String,
    ): Boolean =
        transaction {
            Approvals
                .select(Approvals.id)
                .where {
                    (Approvals.kind eq kind) and (Approvals.obj eq obj) and (fpColumn(kind) eq fp) and
                        (Approvals.status eq "approved")
                }.limit(1)
                .any()
        }

    /** One query: every approved and every withdrawn row of [objects], each under the fingerprint its kind is judged by. */
    override fun snapshot(objects: Collection<String>): ApprovalReader {
        if (objects.isEmpty()) return ApprovalReader { _, _, _ -> false }
        val (rows, gone) =
            transaction {
                Approvals
                    .select(
                        Approvals.status,
                        Approvals.kind,
                        Approvals.obj,
                        Approvals.fpText,
                        Approvals.fpValues,
                        Approvals.fp,
                        Approvals.approver,
                        Approvals.at,
                        Approvals.toolchain,
                        Approvals.withdrawnBy,
                        Approvals.withdrawnAt,
                        Approvals.withdrawnNote,
                    ).where {
                        (Approvals.status inList listOf("approved", "withdrawn")) and
                            (Approvals.obj inList objects.distinct())
                    }.orderBy(Approvals.at to SortOrder.DESC, Approvals.id to SortOrder.DESC)
                    .mapNotNull { row ->
                        val kind = row[Approvals.kind]
                        row[fpColumn(kind)]?.let { Triple(kind, row[Approvals.obj], it) to row }
                    }.partition { it.second[Approvals.status] == "approved" }
            }
        val approved = rows.map { it.first }
        return object : ApprovalReader {
            override fun given(
                kind: String,
                obj: String,
                fp: String,
            ): GivenApproval? = rows.firstOrNull { it.first == Triple(kind, obj, fp) }?.let { given(it.second) }

            override fun latest(
                kind: String,
                obj: String,
            ): GivenApproval? =
                rows.firstOrNull { (of) -> of.first == kind && of.second == obj }?.let { given(it.second) }

            override fun withdrawn(
                kind: String,
                obj: String,
                fp: String,
            ): Withdrawal? =
                gone.firstOrNull { it.first == Triple(kind, obj, fp) }?.second?.let {
                    Withdrawal(
                        checkNotNull(it[Approvals.withdrawnBy]),
                        checkNotNull(it[Approvals.withdrawnAt]).toInstant(),
                        it[Approvals.withdrawnNote],
                    )
                }

            private fun given(row: ResultRow) =
                GivenApproval(row[Approvals.approver], row[Approvals.at].toInstant(), row[Approvals.toolchain])

            override fun approved(
                kind: String,
                obj: String,
                fp: String,
            ): Boolean = Triple(kind, obj, fp) in approved
        }
    }

    /**
     * S2.3 (D-60): one transaction, serialized per (kind, object) by an advisory lock. An `approved` row under the same
     * fingerprint is answered as is (`created = false`); otherwise the row is inserted. What is approved under another one
     * stays: `main` serves the earlier fingerprint while the next is approved ahead. No row is ever deleted.
     */
    override fun approve(record: ApprovalRecord): ApprovalRecord =
        transaction(transactionIsolation = Connection.TRANSACTION_READ_COMMITTED) {
            exec(
                "SELECT pg_advisory_xact_lock(hashtext(?))",
                listOf(
                    org.jetbrains.exposed.v1.core
                        .TextColumnType() to
                        approvalLock(record.kind, record.obj),
                ),
            ) {}
            val fp =
                requireNotNull(
                    when (record.kind) {
                        "recipe" -> record.fps.text
                        "values" -> record.fps.values
                        else -> record.fps.fp
                    },
                ) { "an approval names its fingerprint" }
            val column = fpColumn(record.kind)
            val existing =
                Approvals
                    .selectAll()
                    .where {
                        (Approvals.kind eq record.kind) and (Approvals.obj eq record.obj) and (column eq fp) and
                            (Approvals.status eq "approved")
                    }.orderBy(Approvals.at to SortOrder.ASC, Approvals.id to SortOrder.ASC)
                    .firstOrNull()
            if (existing != null) {
                return@transaction ApprovalRecord(
                    existing[Approvals.id].toString(),
                    existing[Approvals.objectKind],
                    existing[Approvals.obj],
                    existing[Approvals.kind],
                    ApprovalFps(existing[Approvals.fpText], existing[Approvals.fpValues], existing[Approvals.fp]),
                    existing[Approvals.approver],
                    existing[Approvals.at].toInstant().toString(),
                    existing[Approvals.note],
                    created = false,
                    toolchain = existing[Approvals.toolchain],
                    slot = existing[Approvals.slot],
                    checks = existing[Approvals.checks] as JsonArray,
                    scores = existing[Approvals.scores] as? JsonArray,
                )
            }
            Approvals.insert {
                it[id] = UUID.fromString(record.id)
                it[objectKind] = record.objectKind
                it[obj] = record.obj
                it[fpText] = record.fps.text
                it[fpValues] = record.fps.values
                it[Approvals.fp] = record.fps.fp
                it[kind] = record.kind
                it[approver] = record.approver
                it[at] = Instant.parse(record.at).atOffset(ZoneOffset.UTC)
                it[note] = record.note
                it[status] = "approved"
                it[toolchain] = record.toolchain
                it[slot] = record.slot
                it[slotIssuer] = record.person?.issuer
                it[slotSubject] = record.person?.subject
                it[checks] = record.checks
                it[scores] = record.scores
            }
            record
        }

    private companion object {
        const val MAIN = "main"
    }

    private fun fpColumn(kind: String) =
        when (kind) {
            "recipe" -> Approvals.fpText
            "values" -> Approvals.fpValues
            else -> Approvals.fp
        }
}

/** The lock under which the approvals of one object change, so that an approval and a withdrawal at once have an order. */
internal fun approvalLock(
    kind: String,
    obj: String,
) = "automation/approvals/$kind/$obj"
