// SPDX-License-Identifier: Apache-2.0
package org.tatrman.proto

import com.google.protobuf.DescriptorProtos.DescriptorProto
import com.google.protobuf.DescriptorProtos.EnumDescriptorProto
import com.google.protobuf.DescriptorProtos.FieldDescriptorProto
import com.google.protobuf.DescriptorProtos.FileDescriptorProto
import com.google.protobuf.DescriptorProtos.FileDescriptorSet
import java.io.File

// The engine of the wire-compatibility gate: `ProtoCompatSpec` runs it against the committed baseline on every
// build, and `ProtoBreaksMain` runs it against the baseline of the last published tag (`just docs-check`).
// Moved here unchanged from the spec so both call one copy; the rules are documented on `ProtoCompatSpec`.

/**
 * In-repo protos only. Everything under `google/` is upstream, and the `plan`, `transdsl` and
 * `dfdsl` trees are owned by the `ttr-plan-proto` artifact (the same exclusion
 * `noTransferredProtoClasses` makes) — they arrive through `includeImports`, not ours to guard.
 */
private val FOREIGN = listOf("google/", "org/tatrman/plan/", "org/tatrman/transdsl/", "org/tatrman/dfdsl/")

/** Everything about `current` that is not purely additive on `baseline`, in report order. */
fun breaksBetween(
    baseline: Map<String, FileDescriptorProto>,
    current: Map<String, FileDescriptorProto>,
): List<String> {
    val breaks = mutableListOf<String>()
    for ((file, old) in baseline) {
        val new = current[file]
        if (new == null) {
            breaks += "$file: the whole file is gone"
            continue
        }
        val newMessages = messages(new)
        for ((name, oldMessage) in messages(old)) {
            val newMessage = newMessages[name]
            if (newMessage == null) {
                breaks += "$file: message $name was removed"
                continue
            }
            breaks += fieldBreaks(file, name, oldMessage, newMessage)
        }
        val newEnums = enums(new)
        for ((name, oldEnum) in enums(old)) {
            val newEnum = newEnums[name]
            if (newEnum == null) {
                breaks += "$file: enum $name was removed"
                continue
            }
            val values = newEnum.valueList.associate { it.name to it.number }
            for (value in oldEnum.valueList) {
                when (values[value.name]) {
                    null -> breaks += "$file: enum $name lost value ${value.name}"
                    value.number -> Unit
                    else ->
                        breaks +=
                            "$file: enum $name value ${value.name} moved " +
                            "${value.number} -> ${values[value.name]}"
                }
            }
        }
        breaks += serviceBreaks(file, old, new)
    }
    return breaks
}

/**
 * The CALLS, not just their payloads. A gRPC method is addressed by `/package.Service/Method`,
 * so removing or renaming either end of that path breaks every client at connect time — and a
 * changed request/response type or streaming mode breaks it one step later, at decode. None of
 * it shows up in the message walk above, because the messages themselves are still there.
 */
private fun serviceBreaks(
    file: String,
    old: FileDescriptorProto,
    new: FileDescriptorProto,
): List<String> {
    val breaks = mutableListOf<String>()
    val newServices = new.serviceList.associateBy { it.name }
    for (service in old.serviceList) {
        val current = newServices[service.name]
        if (current == null) {
            breaks += "$file: service ${service.name} was removed"
            continue
        }
        val methods = current.methodList.associateBy { it.name }
        for (method in service.methodList) {
            val now = methods[method.name]
            val path = "${service.name}.${method.name}"
            if (now == null) {
                breaks += "$file: rpc $path was removed"
                continue
            }
            if (now.inputType != method.inputType || now.outputType != method.outputType) {
                breaks +=
                    "$file: rpc $path changed signature " +
                    "(${method.inputType} -> ${method.outputType}) to " +
                    "(${now.inputType} -> ${now.outputType})"
            }
            if (now.clientStreaming != method.clientStreaming || now.serverStreaming != method.serverStreaming) {
                breaks +=
                    "$file: rpc $path changed streaming " +
                    "(client=${method.clientStreaming}, server=${method.serverStreaming}) to " +
                    "(client=${now.clientStreaming}, server=${now.serverStreaming})"
            }
        }
    }
    return breaks
}

internal fun loadDescriptorSet(path: String?): Map<String, FileDescriptorProto> {
    requireNotNull(path) { "descriptor set path not set — see :shared:proto test config" }
    val file = File(path)
    require(file.isFile) { "descriptor set $path does not exist" }
    return FileDescriptorSet
        .parseFrom(file.readBytes())
        .fileList
        .filterNot { descriptor -> FOREIGN.any { descriptor.name.startsWith(it) } }
        .associateBy { it.name }
}

/** Every message in a file, nested ones included, keyed by their dotted path. */
private fun messages(file: FileDescriptorProto): Map<String, DescriptorProto> {
    val out = LinkedHashMap<String, DescriptorProto>()

    fun walk(
        prefix: String,
        message: DescriptorProto,
    ) {
        val name = if (prefix.isEmpty()) message.name else "$prefix.${message.name}"
        out[name] = message
        message.nestedTypeList.forEach { walk(name, it) }
    }
    file.messageTypeList.forEach { walk("", it) }
    return out
}

private fun enums(file: FileDescriptorProto): Map<String, EnumDescriptorProto> {
    val out = LinkedHashMap<String, EnumDescriptorProto>()
    file.enumTypeList.forEach { out[it.name] = it }
    messages(file).forEach { (prefix, message) ->
        message.enumTypeList.forEach { out["$prefix.${it.name}"] = it }
    }
    return out
}

private fun fieldBreaks(
    file: String,
    message: String,
    old: DescriptorProto,
    new: DescriptorProto,
): List<String> {
    val breaks = mutableListOf<String>()
    val byNumber = new.fieldList.associateBy { it.number }
    val byName = new.fieldList.associateBy { it.name }
    for (field in old.fieldList) {
        val sameNumber = byNumber[field.number]
        if (sameNumber == null) {
            breaks += "$file: $message.${field.name} (#${field.number}) was removed"
            continue
        }
        if (sameNumber.name != field.name) {
            // proto3 JSON is keyed by name, so a rename breaks the MCP/REST surface even
            // though the binary encoding would survive it.
            breaks += "$file: $message #${field.number} renamed ${field.name} -> ${sameNumber.name}"
        }
        if (sameNumber.type != field.type || sameNumber.typeName != field.typeName) {
            breaks +=
                "$file: $message.${field.name} changed type " +
                "${typeOf(field)} -> ${typeOf(sameNumber)}"
        }
        if (sameNumber.label != field.label) {
            breaks += "$file: $message.${field.name} changed label ${field.label} -> ${sameNumber.label}"
        }
        val sameName = byName[field.name]
        if (sameName != null && sameName.number != field.number) {
            breaks += "$file: $message.${field.name} moved to #${sameName.number}"
        }
    }
    return breaks
}

private fun typeOf(field: FieldDescriptorProto): String = field.typeName.ifBlank { field.type.name }
