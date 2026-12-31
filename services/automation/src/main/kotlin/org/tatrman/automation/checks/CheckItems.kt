// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.checks

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.tatrman.automation.api.AutomationException
import org.tatrman.automation.bundle.Bundle
import org.tatrman.automation.bundle.BundleLoader
import org.tatrman.automation.bundle.LoadedPiece
import org.tatrman.automation.bundle.PieceManifest
import org.tatrman.automation.journal.query
import org.tatrman.automation.workflow.Performers
import org.tatrman.automation.workflow.RequestKey
import org.tatrman.automation.workflow.RunRequest
import org.tatrman.automation.workflow.SingleRecipe
import org.tatrman.automation.workflow.Workflow
import org.tatrman.automation.workflow.WorkflowPieces
import org.tatrman.automation.workflow.workflow
import org.tatrman.ttrp.cases.CaseFile
import org.tatrman.ttrp.cases.CaseFileException
import org.tatrman.ttrp.cases.CaseValue
import org.tatrman.ttrp.cases.RunCase
import java.sql.Connection
import java.time.Duration

/** One golden case of a check, or a file whose cases cannot be known. */
internal class CheckItem(
    val piece: CheckedPiece,
    /** The path in the bundle. */
    val file: String,
    val sha256: String,
    /** Null for a file that cannot be read. */
    val case: String?,
    /** Why it has failed without a run; null for a case that is to be run. */
    val problem: String?,
)

/** The case cannot be run as it is written; the message is for whoever reads the check, and has no value of the case. */
internal class CaseRefused(
    message: String,
) : RuntimeException(message)

/** What the pieces of a bundle have in their `tests/`. The build has read these files too, by the rules of its own version. */
internal class CheckItems(
    private val pieces: CheckedPieces,
    private val config: ChecksConfig,
    private val performers: Performers,
) {
    private val bundle = pieces.bundle

    /**
     * Every case of the bundle, in the order of the pieces. It belongs to the piece that the top of its file names, whoever
     * holds the file. The same file in two folders counts once.
     */
    fun all(c: Connection): List<CheckItem> =
        tests()
            .map { held(c, it) }
            .distinctBy { it.sha256 }
            .flatMap(::items)
            .sortedWith(compareBy({ it.piece.name }, { it.file }))

    /**
     * The pieces whose cases or golden sets [main] does not have so, by the checksums of the files. A file that is gone is a
     * change too, and one that only lies in another folder is none.
     */
    fun changedAgainst(
        main: CheckItems,
        c: Connection,
    ): Set<CheckedPiece> {
        val now = sums(c)
        val before = main.sums(c)

        fun CheckItems.onlyIn(
            here: Map<Test, String>,
            there: Map<Test, String>,
        ) = here.filterValues { it !in there.values }.keys.flatMap { owners(held(c, it)) }
        return (onlyIn(now, before) + main.onlyIn(before, now).flatMap { pieces.named(it.name) }).toSet()
    }

    /** Whose cases or golden set the [file] has; nobody's when they are of a rule set. */
    private fun owners(file: Held): List<CheckedPiece> {
        val read = items(file).map { it.piece }.distinct()
        if (read.isNotEmpty() || file.size > config.maxFileBytes) return read
        val set = CaseFile.parse(file.text)?.piece ?: return emptyList()
        // Of a call that the bundle does not have nothing would be said: the piece that holds the file stands for it.
        return pieces.named(PieceName(set.kind, set.name)).ifEmpty { listOf(file.holder) }
    }

    /** A file in the `tests/` of the piece [holder]. */
    private data class Test(
        val holder: String,
        val path: String,
    )

    private fun tests(): List<Test> =
        bundle.pieces.values.flatMap { holder ->
            val folder = "${BundleLoader.AUTOMATION_DIR}/${holder.name}/${holder.name}.bundle"
            holder.manifest.tests.map { Test(holder.name, "$folder/$it") }
        }

    private fun sums(c: Connection): Map<Test, String> =
        tests().associateWith { test ->
            c
                .query(
                    "SELECT sha256 FROM automation.bundle_files WHERE bundle_id = ? AND path = ?",
                    bundle.id,
                    test.path,
                ) { it.getString(1) }
                .singleOrNull() ?: notStored(test)
        }

    private fun notStored(test: Test): Nothing = error("the bundle ${bundle.id} has no stored file ${test.path}")

    private class Held(
        val holder: CheckedPiece,
        val path: String,
        val sha256: String,
        val size: Long,
        /** Of a file over the bound its beginning. */
        val text: String,
    )

    private fun held(
        c: Connection,
        test: Test,
    ): Held =
        c
            .query(
                "SELECT sha256, octet_length(content), CASE WHEN octet_length(content) <= ? THEN content " +
                    "ELSE substring(content FROM 1 FOR $HEAD) END " +
                    "FROM automation.bundle_files WHERE bundle_id = ? AND path = ?",
                config.maxFileBytes,
                bundle.id,
                test.path,
            ) {
                val holder = bundle.pieces.getValue(test.holder)
                val piece = CheckedPiece(name(holder), holder.manifest.fingerprints.text)
                Held(piece, test.path, it.getString(1), it.getLong(2), it.getBytes(3).toString(Charsets.UTF_8))
            }.singleOrNull() ?: notStored(test)

    private fun items(file: Held): List<CheckItem> {
        fun unread(
            why: String,
            piece: CheckedPiece = file.holder,
        ) = listOf(CheckItem(piece, file.path, file.sha256, null, why))

        // A file of a rule set's cases is the compiler's. Of one over the bound only the beginning is known, and
        // `piece:` may stand behind it.
        val whole = file.size <= config.maxFileBytes
        val passedOver = if (whole) !CaseFile.isCase(file.text) else RULES.containsMatchIn(file.text)
        if (passedOver) return emptyList()
        if (!whole) {
            return unread("${file.path} has ${file.size} bytes, more than checks.maxFileBytes, ${config.maxFileBytes}")
        }
        val read =
            try {
                CaseFile.parse(file.text)
            } catch (e: CaseFileException) {
                val named = e.piece?.let { PieceName(it.kind, it.name) }
                val piece = named?.let { pieces.named(it).firstOrNull() } ?: file.holder
                return unread("${file.path}, line ${e.line}: ${e.detail}", piece)
            }
        // A golden set is measured, and is no case of the recipe that it travels with.
        if (read !is CaseFile.Runs) return emptyList()
        val named = PieceName(read.piece.kind, read.piece.name)
        val piece = pieces.named(named).singleOrNull()
        if (piece == null) {
            val lack = if ("$named" in bundle.unread) "which this version cannot read" else "and the bundle has none"
            return unread("${file.path} is for the ${named.kind} `${named.name}`, $lack")
        }
        return read.cases.map { CheckItem(piece, file.path, file.sha256, it.name, problem(piece, it)) }
    }

    private fun problem(
        piece: CheckedPiece,
        case: RunCase,
    ): String? =
        try {
            val size = listOf(case.request, case.responses, case.result).sumOf(::bytes)
            if (size > config.maxCaseBytes) {
                throw CaseRefused("the case has $size bytes, more than checks.maxCaseBytes, ${config.maxCaseBytes}")
            }
            CaseRun.of(bundle, piece.name, case, performers)
            null
        } catch (e: CaseRefused) {
            e.message
        }

    /** Of its texts and names, in UTF-8. The reader has a bound of its own for the bytes of the file. */
    private fun bytes(value: CaseValue): Long =
        when (value) {
            is CaseValue.Text -> bytes(value.text)
            is CaseValue.Null -> 0
            is CaseValue.Items -> value.items.sumOf(::bytes)
            is CaseValue.Fields -> value.fields.entries.sumOf { (name, of) -> bytes(name) + bytes(of) }
        }

    private fun bytes(text: String): Long = text.toByteArray().size.toLong()

    private companion object {
        /** Enough to see whose cases a file has. */
        const val HEAD = 65_536

        /** `rules:` at the head of the file, or as the first name in braces: the cases of a rule set. */
        val RULES =
            Regex(
                "^\\x{FEFF}?[\"']?rules[\"']?\\s*:|\\A\\x{FEFF}?(?:\\s|#.*\\R|---)*+\\{\\s*[\"']?rules[\"']?\\s*:",
                RegexOption.MULTILINE,
            )

        fun name(piece: LoadedPiece) = PieceName(piece.manifest.kind, piece.name)
    }
}

/** What a case is a run of: the piece at the top of its file, and the key that its request has. */
internal class CaseRun private constructor(
    val workflow: Workflow,
    val key: JsonObject,
    /** The shortest that a deployment of the piece gives it; null when none does. */
    val deadline: Duration?,
) {
    companion object {
        /** Throws [CaseRefused] for what no run of the piece can be started with. */
        fun of(
            bundle: Bundle,
            name: PieceName,
            case: RunCase,
            performers: Performers,
        ): CaseRun {
            val piece =
                bundle.pieces[name.name]?.takeIf { it.manifest.kind == name.kind }
                    ?: throw CaseRefused("the bundle has no ${name.kind} `${name.name}`")
            sameAs(name, case.request)
            val given =
                when (val key = case.request.fields["key"]) {
                    null -> emptyMap()
                    is CaseValue.Fields -> key.fields
                    else -> throw CaseRefused("line ${key.line}: `key:` is a mapping of the key's fields")
                }
            val single = name.kind == PieceManifest.RECIPE
            // As for a request: an empty key asks for every candidate that the recipe finds.
            val runs = if (single) SingleRecipe.of(piece, keyed = given.isNotEmpty()) else piece
            WorkflowPieces.unsupported(bundle, runs, performers)?.let { throw CaseRefused(it.message.orEmpty()) }
            val schema = checkNotNull(runs.manifest.workflow).request
            val key = key(given, schema)
            val problems = RequestKey.problems(schema, key)
            if (problems.isNotEmpty()) {
                throw CaseRefused("the case's key does not fit the ${name.kind}: ${problems.joinToString("; ")}")
            }
            storable(key)
            val workflow = if (single) SingleRecipe.workflow(bundle.id) else checkNotNull(piece.workflow(bundle.id))
            return CaseRun(workflow, key, deadline(bundle, name))
        }

        /** The piece at the top of the file runs. A request for another one would let one pass by the case of the other. */
        private fun sameAs(
            name: PieceName,
            request: CaseValue.Fields,
        ) {
            for (kind in listOf(PieceManifest.WORKFLOW, PieceManifest.RECIPE)) {
                val named = request.fields[kind] ?: continue
                val asked = (named as? CaseValue.Text)?.text
                if (kind == name.kind && asked == name.name) continue
                val other = asked?.let { "the $kind `$it`" } ?: "no $kind"
                val own = "the ${name.kind} `${name.name}`"
                throw CaseRefused("line ${named.line}: the request is for $other, and the file is for $own")
            }
        }

        /** The ledger has to hold it, as it has to hold a request's. */
        private fun storable(key: JsonObject) =
            try {
                RunRequest(workflow = SingleRecipe.WORKFLOW, key = key, requestId = "check").check()
            } catch (e: AutomationException) {
                throw CaseRefused("the case's key: ${e.message}")
            }

        /**
         * A value has the type that the piece declares, whatever it looks like. One that is none of its type stays a text,
         * and does not fit then.
         */
        private fun key(
            given: Map<String, CaseValue>,
            schema: JsonObject,
        ): JsonObject {
            val properties = schema["properties"] as? JsonObject
            return JsonObject(given.mapValues { (name, value) -> value(value, types(properties?.get(name))) })
        }

        private fun types(declared: JsonElement?): Set<String> =
            when (val type = (declared as? JsonObject)?.get("type")) {
                is JsonArray -> type.mapNotNull { (it as? JsonPrimitive)?.content }.toSet()
                is JsonPrimitive -> setOf(type.content)
                else -> emptySet()
            }

        private fun value(
            said: CaseValue,
            types: Set<String>,
        ): JsonElement =
            when (said) {
                is CaseValue.Null -> JsonNull
                is CaseValue.Text -> {
                    val number = if (types.any(NUMBERS::contains)) CaseValues.number(said) else null
                    val flag = if (BOOLEAN in types) CaseValues.flag(said) else null
                    number?.let { JsonPrimitive(it) } ?: flag?.let { JsonPrimitive(it) } ?: JsonPrimitive(said.text)
                }
                // No field of a key is one.
                is CaseValue.Items -> JsonArray(emptyList())
                is CaseValue.Fields -> JsonObject(emptyMap())
            }

        private fun deadline(
            bundle: Bundle,
            name: PieceName,
        ): Duration? =
            bundle.worlds.values
                .flatMap { it.workflowDeployments }
                .filter { it.enabled }
                .filter { (if (name.kind == PieceManifest.WORKFLOW) it.workflow else it.recipe) == name.name }
                .mapNotNull { it.deadline?.let(BundleLoader::duration) }
                .minOrNull()

        private const val BOOLEAN = "boolean"
        private val NUMBERS = setOf("integer", "number")
    }
}
