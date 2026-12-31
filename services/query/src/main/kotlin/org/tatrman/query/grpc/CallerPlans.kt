// SPDX-License-Identifier: Apache-2.0
package org.tatrman.query.grpc

import com.google.protobuf.Descriptors.FieldDescriptor
import com.google.protobuf.InvalidProtocolBufferException
import com.google.protobuf.Message
import org.tatrman.plan.v1.PlanNode
import org.tatrman.plan.v1.ProjectNode
import org.tatrman.query.v1.RunRequest
import org.tatrman.translate.v1.Language

private val MARK = ProjectNode.getDescriptor().findFieldByNumber(ProjectNode.EXPANDED_FROM_FIELD_NUMBER)

/**
 * This request with the marks taken off its plan. Translate marks where it puts in the plan of a stored query
 * (`ProjectNode.expanded_from`), and validate goes by the mark: it is translate's own to set, and a caller's plan has
 * none. A source that is no plan, or has no mark, goes on as it was written.
 */
internal fun RunRequest.withoutMarks(): RunRequest {
    if (sourceLanguage != Language.REL_NODE) return this
    val plan =
        try {
            PlanNode.parseFrom(source.toByteArray(Charsets.ISO_8859_1))
        } catch (_: InvalidProtocolBufferException) {
            return this // The ordinary translator path owns malformed input.
        }
    val unmarked = withoutMarks(plan)
    if (unmarked === plan) return this
    return toBuilder().setSource(String(unmarked.toByteArray(), Charsets.ISO_8859_1)).build()
}

/** Every field of every message is read, not a list of node kinds: a new kind needs nothing here. */
private fun withoutMarks(message: Message): Message {
    var changed: Message.Builder? = null

    fun change(): Message.Builder = changed ?: message.toBuilder().also { changed = it }
    for ((field, value) in message.allFields) {
        if (field.javaType != FieldDescriptor.JavaType.MESSAGE || field.isMapField) continue
        if (field.isRepeated) {
            (value as List<*>).forEachIndexed { index, item ->
                val now = withoutMarks(item as Message)
                if (now !== item) change().setRepeatedField(field, index, now)
            }
        } else {
            val now = withoutMarks(value as Message)
            if (now !== value) change().setField(field, now)
        }
    }
    if (message is ProjectNode && message.hasExpandedFrom()) change().clearField(MARK)
    return changed?.build() ?: message
}
