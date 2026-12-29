// SPDX-License-Identifier: Apache-2.0
package shared.logging

import com.google.protobuf.ByteString
import com.google.protobuf.Descriptors.EnumValueDescriptor
import com.google.protobuf.Descriptors.FieldDescriptor
import com.google.protobuf.Descriptors.FieldDescriptor.JavaType
import com.google.protobuf.MessageOrBuilder
import com.google.protobuf.TextFormat
import com.google.protobuf.UnknownFieldSet

/**
 * One message as one line of protobuf text, at most [cap] characters of it.
 *
 * What must not be shown is masked while it is written, never by a search afterwards: the rendering stops at the cap,
 * and a search does not recognise a secret whose end was cut off. So nothing past the cap is rendered at all.
 *
 * Always masked: a text or bytes field with the name of a secret ([SECRET_FIELD_NAMES]) and a `ttrk-` key inside any
 * text. Masked unless [showValues]:
 * - the value of a `plan.v1` `Value` or `Literal`, wherever it stands; its kind, its type and a null stay readable;
 * - `source`, unless the `source_language` beside it is SQL: in the other languages it is a plan or a tree, with its
 *   literals inside. A statement's text stays readable, and so does a literal somebody wrote into it;
 * - what a translator wrote: its `output`, which is a plan or a statement with the plan's literals in it, the same
 *   statement in a receipt, and the plan in text of a stage;
 * - the SQL text of a grounding result, its `sql_preview`;
 * - the content of a bytes field, of which the length is shown;
 * - a field this library's wire does not have, of which only the number is known.
 *
 * The types are known by their full names, so a consumer without them needs no dependency.
 */
internal class PayloadRenderer(
    private val showValues: Boolean,
    private val cap: Int,
) {
    private val out = StringBuilder()
    private var cut = false

    /** The text, and whether something of the message is missing at its end. */
    fun render(message: MessageOrBuilder): Pair<String, Boolean> {
        fields(message)
        val text = out.trimEnd()
        return if (cut || text.length > cap) text.take(cap).toString() to true else text.toString() to false
    }

    /** One more character than the cap is let through: without it a line that just fits would look cut. */
    private fun full(): Boolean = cut || out.length - 1 > cap

    private fun fields(message: MessageOrBuilder) {
        for ((field, value) in message.allFields) {
            if (full()) return
            val hidden = !showValues && isValue(message, field)
            if (field.isRepeated) {
                for (one in value as List<*>) {
                    if (full()) return
                    field(field, one!!, hidden)
                }
            } else {
                field(field, value, hidden)
            }
        }
        unknown(message.unknownFields)
    }

    private fun field(
        field: FieldDescriptor,
        value: Any,
        hidden: Boolean,
    ) {
        out.append(field.name)
        if (field.javaType == JavaType.MESSAGE && !hidden) {
            out.append(" { ")
            fields(value as MessageOrBuilder)
            out.append("} ")
            return
        }
        out.append(": ")
        when {
            hidden -> out.append(MASKED)
            field.javaType == JavaType.STRING -> text(field, value as String)
            field.javaType == JavaType.BYTE_STRING -> bytes(field, value as ByteString)
            else -> PRINTER.printFieldValue(field, value, out)
        }
        out.append(' ')
    }

    private fun text(
        field: FieldDescriptor,
        value: String,
    ) {
        if (isSecret(field)) {
            out.append(REDACTED)
            return
        }
        val room = room()
        if (value.length > room) cut = true
        quoted(field, value.take(room))
    }

    private fun bytes(
        field: FieldDescriptor,
        value: ByteString,
    ) {
        if (isSecret(field)) {
            out.append(REDACTED)
            return
        }
        if (!showValues) {
            out.append("<${value.size()} bytes>")
            return
        }
        val room = room()
        if (value.size() > room) cut = true
        quoted(field, value.substring(0, minOf(room, value.size())))
    }

    /** How many characters of a text can still be seen; escaping only makes it longer. */
    private fun room(): Int = (cap.toLong() + 1 - out.length).coerceIn(0, Int.MAX_VALUE.toLong()).toInt()

    private fun quoted(
        field: FieldDescriptor,
        value: Any,
    ) {
        val escaped = StringBuilder()
        PRINTER.printFieldValue(field, value, escaped)
        out.append(maskVirtualKeys(escaped))
    }

    private fun unknown(fields: UnknownFieldSet) {
        for ((number, field) in fields.asMap()) {
            if (full()) return
            if (showValues) {
                val one = UnknownFieldSet.newBuilder().addField(number, field).build()
                out.append(redactSecrets(PRINTER.printToString(one).trim())).append(' ')
            } else {
                out
                    .append(number)
                    .append(": ")
                    .append(MASKED)
                    .append(' ')
            }
        }
    }

    private fun isSecret(field: FieldDescriptor): Boolean =
        SECRET_FIELD_NAMES.any {
            it.equals(field.name, ignoreCase = true)
        }

    private fun isValue(
        message: MessageOrBuilder,
        field: FieldDescriptor,
    ): Boolean {
        val name = field.name
        return when (message.descriptorForType.fullName) {
            // by what is not a value, so that a kind of value added later is masked from the start
            "org.tatrman.plan.v1.Value", "org.tatrman.plan.v1.Literal" ->
                name != "is_null" && name != "type"
            "org.tatrman.translate.v1.StageArtifact" -> name == "canonical_form"
            "org.tatrman.translate.v1.UnparseResponse", "org.tatrman.translate.v1.TranslateResponse" ->
                name == "output"
            "org.tatrman.worker.v1.ExecutionReceipt" -> name == "statement"
            "org.tatrman.grounding.v1.GroundingResult" -> name == "sql_preview"
            else -> name == "source" && isNoStatement(message)
        }
    }

    private fun isNoStatement(message: MessageOrBuilder): Boolean {
        val language = message.descriptorForType.findFieldByName("source_language") ?: return false
        return (message.getField(language) as? EnumValueDescriptor)?.name != "SQL"
    }

    private companion object {
        const val MASKED = "<masked>"
        const val REDACTED = "\"<redacted>\""
        val PRINTER: TextFormat.Printer = TextFormat.printer().emittingSingleLine(true)
    }
}
