// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.compat

import com.google.protobuf.Descriptors.FieldDescriptor
import com.google.protobuf.Message
import org.tatrman.common.v1.ResponseMessage
import org.tatrman.docwh.pipeline.v1.Plan
import org.tatrman.docwh.store.v1.ContextResponse

/**
 * The JSON projection of the DocWH warning lists: before a DocWH response is printed as JSON, the warnings
 * in its field-99 lists lose `line` and `column`, so JSON clients keep the four keys of the original
 * message (`severity`, `code`, `humanMessage`, `sourceFile`). Only the repeated `messages = 99` lists of
 * the generated Store and Pipeline schemas are touched; any other Server `ResponseMessage` (a Transfer
 * result, say) keeps its position. The transport message itself is unchanged: binary consumers still see
 * every field. Unchanged objects are returned as they are.
 */
object LegacyWarningJson {
    private val pipeline = Plan.getDescriptor().file
    private val store = ContextResponse.getDescriptor().file
    private val line = ResponseMessage.getDescriptor().findFieldByNumber(ResponseMessage.LINE_FIELD_NUMBER)
    private val column = ResponseMessage.getDescriptor().findFieldByNumber(ResponseMessage.COLUMN_FIELD_NUMBER)

    @JvmStatic
    fun project(message: Message): Message {
        var builder: Message.Builder? = null
        for ((field, value) in message.allFields) {
            if (field.javaType != FieldDescriptor.JavaType.MESSAGE) continue
            val warnings = isDocwhWarningList(field)
            val count = if (field.isRepeated) message.getRepeatedFieldCount(field) else 1
            for (index in 0 until count) {
                val item = (if (field.isRepeated) message.getRepeatedField(field, index) else value) as Message
                val projected = if (warnings) withoutPositions(item) else project(item)
                if (projected === item) continue
                val target = builder ?: message.toBuilder().also { builder = it }
                if (field.isRepeated) {
                    target.setRepeatedField(
                        field,
                        index,
                        projected,
                    )
                } else {
                    target.setField(field, projected)
                }
            }
        }
        return builder?.build() ?: message
    }

    private fun isDocwhWarningList(field: FieldDescriptor): Boolean {
        val file = field.containingType.file
        return (file == pipeline || file == store) &&
            field.number == 99 &&
            field.name == "messages" &&
            field.isRepeated &&
            field.messageType == ResponseMessage.getDescriptor()
    }

    private fun withoutPositions(warning: Message): Message =
        if (!warning.hasField(line) && !warning.hasField(column)) {
            warning
        } else {
            warning
                .toBuilder()
                .clearField(line)
                .clearField(column)
                .build()
        }
}
