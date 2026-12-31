// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.checks

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.tatrman.automation.bundle.Bundle
import org.tatrman.automation.bundle.ManifestColumn
import org.tatrman.automation.bundle.ManifestPart
import org.tatrman.automation.bundle.WorkflowStep
import org.tatrman.automation.runner.CallOutcome
import org.tatrman.automation.runner.Door
import org.tatrman.automation.runner.DoorCall
import org.tatrman.automation.runner.DoorQuery
import org.tatrman.automation.runner.DoorRead
import org.tatrman.automation.runner.NamedType
import org.tatrman.automation.runner.QueryAnswer
import org.tatrman.automation.runner.ReadResult
import org.tatrman.automation.runner.Table
import org.tatrman.automation.workflow.FailureCode
import org.tatrman.automation.workflow.Outputs
import org.tatrman.automation.workflow.StepAnswer
import org.tatrman.automation.workflow.Typed
import org.tatrman.automation.workflow.TypingAsk
import org.tatrman.automation.workflow.TypingSession
import org.tatrman.automation.workflow.Typists
import org.tatrman.automation.workflow.UNREAD
import org.tatrman.automation.workflow.ValueException
import org.tatrman.automation.workflow.ValueType
import org.tatrman.automation.workflow.operation
import org.tatrman.automation.workflow.saying
import org.tatrman.automation.workflow.tag
import org.tatrman.automation.workflow.wholeFor
import org.tatrman.ttr.metadata.model.OperationReturn
import org.tatrman.ttrp.cases.CaseValue
import org.tatrman.ttrp.cases.RunCase
import java.math.BigDecimal
import java.time.Duration
import java.time.LocalDate
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * What a golden case answers the step at [path] of its run: in the place of the door for a read, a query and a write,
 * and in that of an LLM. Nobody else is asked. What the case does not have fails the step, and the case with it,
 * whatever result it expects.
 */
internal class CaseAnswers(
    private val case: RunCase,
    private val bundle: Bundle,
    private val step: WorkflowStep,
    private val path: String,
    /** Whether the workflow's manifest tells a float from a decimal. */
    private val floats: Boolean,
) : Typists(),
    Door {
    /** The parts of a decision are read at the same time. */
    private val lacks = ConcurrentLinkedQueue<String>()
    private val byColumns = ConcurrentLinkedQueue<JsonObject>()

    /**
     * [answer], whose entry in the protocol also has what the case lacked for it: one transaction writes both. An output
     * that did not fit its column is a null in the run, as for any procedure, and here it is the case that is wrong.
     */
    fun told(answer: StepAnswer): StepAnswer {
        (answer.evaluation?.get(UNREAD) as? JsonObject)?.keys?.forEach {
            // What the entry says of it has the value.
            lacks += "line ${outs()?.lineOf(it)}: the output `$it` of the step $path has more digits than its column"
        }
        val said =
            buildJsonObject {
                lacks.peek()?.let { put(LACKS, it) }
                if (byColumns.isNotEmpty()) put(BY_COLUMNS, JsonArray(byColumns.toList()))
            }
        return if (said.isEmpty()) answer else answer.saying(CASE, said)
    }

    // Reads.

    override suspend fun query(query: DoorQuery): QueryAnswer {
        val rows = rows(answer().fields["rows"] ?: unanswered("it has no `rows:`"))
        val columns = Outputs.columns(step).map { (name, schema) -> ManifestColumn(name, type(name, schema)) }
        return QueryAnswer(table(rows, columns), truncated = false, warnings = emptySet(), query.world)
    }

    override suspend fun read(read: DoorRead): ReadResult {
        val name = read.island.substringAfterLast('/')
        val reads = answer().fields["reads"] as? CaseValue.Fields ?: unanswered("it has no `reads:`")
        val said = reads.fields[name] ?: reads.fields.getValue(moved(name, read.columns, reads))
        return ReadResult(table(rows(said), read.columns))
    }

    /**
     * A read has a name by its statement, so a changed one has another. The case's read with the same columns is taken
     * when it is the only one of them that no read of today names, and [name] the only one of today that the case lacks.
     */
    private fun moved(
        name: String,
        columns: List<ManifestColumn>,
        reads: CaseValue.Fields,
    ): String {
        val today = parts().associate { part -> part.name to part.columns.map { it.name }.toSet() }
        val wanted = columns.map { it.name }.toSet()
        val left = reads.fields.keys - today.keys
        val old = left.filter { columnsOf(reads.fields.getValue(it)) == wanted }
        val missing = today.filter { (part, of) -> part !in reads.fields && of == wanted }.keys
        if (old.size == 1 && missing == setOf(name)) {
            byColumns +=
                buildJsonObject {
                    put("step", path)
                    put("read", name)
                    put("from", old.single())
                }
            return old.single()
        }
        val others = if (left.isEmpty()) "" else ", and nothing says that ${left.joinToString { "`$it`" }} is meant"
        unanswered("it has no read `$name`$others")
    }

    /** What the recipe of a decision reads through the door. */
    private fun parts(): List<ManifestPart> =
        bundle.pieces[step.recipe?.name]
            ?.recipe
            ?.decision
            ?.let { it.parts + it.beside }
            .orEmpty()

    private fun columnsOf(said: CaseValue): Set<String> =
        (said as? CaseValue.Items)
            ?.items
            .orEmpty()
            .flatMap { (it as? CaseValue.Fields)?.fields?.keys.orEmpty() }
            .toSet()

    // What an LLM answered.

    override fun session(
        asker: String,
        path: String,
        run: UUID,
        holds: (List<Any?>) -> Unit,
        left: () -> Duration,
    ): TypingSession =
        object : TypingSession {
            override suspend fun type(of: List<TypingAsk>): List<Typed> {
                of.wholeFor(asker)
                return of.map { answered(it) }
            }

            /** Nobody was asked. */
            override fun record() = JsonArray(emptyList())
        }

    private fun answered(ask: TypingAsk): Typed {
        val name = ask.call.island
        val said =
            if (step.kind == WorkflowStep.DECIDE) {
                val answers = answer().fields["answers"] as? CaseValue.Fields ?: unanswered("it has no `answers:`")
                answers.fields[name] as? CaseValue.Fields ?: unanswered("its `answers:` have no `$name`")
            } else {
                answer()
            }
        val table = table(rows(said.fields["rows"] ?: unanswered("it has no `rows:`")), ask.columns)
        return ask.typed(table)
            ?: unanswered("${table.rows.size} rows are no answer about ${ask.rows.rows.size} texts of `$name`")
    }

    // The outcome of a write.

    /** The user is asked first, and refuses when the case says so. Every other outcome is that of the write itself. */
    override suspend fun call(call: DoorCall): CallOutcome {
        val said =
            try {
                outcome(call.outs)
            } catch (e: ValueException) {
                return CallOutcome.NotSent(e.message.orEmpty(), again = false)
            }
        val passes = call.checkOnly && !(said is CallOutcome.Refused && said.by == USER)
        return if (passes) CallOutcome.Returned(null, emptyMap()) else said
    }

    private fun outcome(outs: List<NamedType>): CallOutcome {
        val said = case.responses.fields[path] as? CaseValue.Fields ?: unanswered()
        // Of a dry run the service writes a null there: nobody knows what would have become of the write.
        return when (val name = said.text("outcome") ?: unanswered()) {
            "Returned" -> returned(said, outs)
            "Refused" -> CallOutcome.Refused(said.needs("by"), said.needs("reason"), said.text("code"))
            "NotSent" -> {
                val again = value(said.fields["again"] ?: said.missing("again"), "bool", "`again:`")
                CallOutcome.NotSent(said.needs("reason"), again == true, said.text("code"))
            }
            "NoAnswer" -> CallOutcome.NoAnswer(said.needs("reason"))
            "TargetError" -> CallOutcome.TargetError(said.text("code"), said.needs("message"))
            else -> lacking("line ${said.lineOf("outcome")}: `$name` is no outcome of the step $path")
        }
    }

    /**
     * An output that is left out, misspelled or none of its type would be a null without a word. So each name has to be one
     * that is asked for, each value one of the type that the manifest has, which the door is not told of a decimal and a
     * date, and a write that was done says each output.
     */
    private fun returned(
        said: CaseValue.Fields,
        outs: List<NamedType>,
    ): CallOutcome {
        val code = value(said.fields["code"] ?: said.missing("code"), "int", "`code:`") as Long?
        val given = outs() ?: said.missing("outs")
        val columns = Outputs.columns(step)
        val names = outs.map { it.name }
        (given.fields.keys - names.toSet()).firstOrNull()?.let {
            val why = if (it in columns) "is the code, which stands at `code:`" else "is none of its operation"
            lacking("line ${given.lineOf(it)}: the output `$it` of the step $path $why")
        }
        val done = bundle.operation(step.operation)?.returns?.get(code?.toString()) == OperationReturn.Done
        val values =
            names.associateWith { name ->
                val output = given.fields[name]
                if (done && output == null) {
                    val how = "write `$name: null` where it has none"
                    lacking("line ${said.line}: the outcome of the step $path has no output `$name`; $how")
                }
                output?.let { handedOn(value(it, type(name, columns[name]), "`$name`")) }
            }
        val number = code?.toInt()
        if (number?.toLong() != code) lacking("line ${said.lineOf("code")}: `code:` is no code of a procedure")
        return CallOutcome.Returned(number, values)
    }

    /** The outputs that the case has for this write. */
    private fun outs(): CaseValue.Fields? =
        (case.responses.fields[path] as? CaseValue.Fields)?.fields?.get("outs") as? CaseValue.Fields

    /** A decimal and a date come from the door as text. */
    private fun handedOn(value: Any?): Any? =
        when (value) {
            is BigDecimal -> value.toPlainString()
            is LocalDate -> "$value"
            else -> value
        }

    private fun CaseValue.Fields.text(name: String): String? = (fields[name] as? CaseValue.Text)?.text

    private fun CaseValue.Fields.needs(name: String): String = text(name) ?: missing(name)

    private fun CaseValue.Fields.missing(name: String): Nothing =
        lacking("line $line: the outcome of the step $path has no `$name:`")

    // Values.

    private fun answer(): CaseValue.Fields = case.responses.fields[path] as? CaseValue.Fields ?: unanswered()

    private fun rows(said: CaseValue): List<CaseValue.Fields> {
        val rows = said as? CaseValue.Items ?: lacking("line ${said.line}: the rows for the step $path are a list")
        return rows.items.map {
            it as? CaseValue.Fields ?: lacking("line ${it.line}: a row for the step $path is a mapping")
        }
    }

    private fun table(
        rows: List<CaseValue.Fields>,
        columns: List<ManifestColumn>,
    ): Table = reading { CaseValues.table(rows, columns) }

    private fun value(
        said: CaseValue,
        type: String,
        what: String,
    ): Any? = reading { CaseValues.of(said, type, what) }

    /** The type of the step's column [name] by its [schema] in the manifest. */
    private fun type(
        name: String,
        schema: JsonElement?,
    ): String =
        ValueType.of(schema, floats)?.tag ?: lacking("the manifest has no type for `$name` of the step $path")

    private fun <T> reading(read: () -> T): T =
        try {
            read()
        } catch (e: CaseValueException) {
            lacking("the answer for the step $path: ${e.message}")
        }

    private fun unanswered(why: String? = null): Nothing =
        lacking("the case has no answer for the step $path" + why?.let { ": $it" }.orEmpty())

    /** The step fails by these words, which have names and lines of the case, and none of its values. */
    private fun lacking(why: String): Nothing {
        lacks += why
        throw ValueException(why, FailureCode.OWN)
    }

    companion object {
        /** What a step's entry of the protocol has of it. */
        const val CASE = "case"
        const val LACKS = "lacks"
        const val BY_COLUMNS = "readsByColumns"
        private const val USER = "user"
    }
}
