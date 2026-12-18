// SPDX-License-Identifier: Apache-2.0
package org.tatrman.dx.protocol

import java.lang.reflect.Modifier

/**
 * Returns the dotted wire names of fields in [msg] holding an `*_UNSPECIFIED` enum value.
 * Like the Python worker's `unspecified_fields`, it walks properties in declaration order
 * and descends into nested DX messages such as `consume` and `usage`. It skips lists.
 *
 * [DxReadJson] decodes unknown enum values as `_UNSPECIFIED`. Consumers must validate the
 * decoded message and refuse unsupported values with a clear log. Pipeline checks
 * completion `status` and work-item `visibility` before acting on them.
 */
fun unspecifiedFields(msg: Any): List<String> = unspecifiedFields(msg, "")

private fun unspecifiedFields(
    msg: Any,
    prefix: String,
): List<String> =
    msg.javaClass.declaredFields
        .filter { !Modifier.isStatic(it.modifiers) && !it.isSynthetic }
        .flatMap { field ->
            field.isAccessible = true
            val value = field.get(msg)
            val wire = prefix + field.name
            when {
                value is Enum<*> && value.name.endsWith(UNSPECIFIED) -> listOf(wire)
                value != null && value.javaClass.packageName == DX_PACKAGE && !value.javaClass.isEnum ->
                    unspecifiedFields(value, "$wire.")
                else -> emptyList()
            }
        }

private const val UNSPECIFIED = "_UNSPECIFIED"
private val DX_PACKAGE: String = WorkItem::class.java.packageName
