// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.pipeline.http

import com.google.protobuf.Descriptors.Descriptor
import com.google.protobuf.Descriptors.FieldDescriptor
import com.google.protobuf.Message
import com.google.protobuf.util.JsonFormat
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * The operator REST's JSON: the proto shapes as proto JSON — camelCase, defaults absent — with **int64
 * as numbers**, the DX rule (the proto3 printer quotes them). The descriptor decides which fields are
 * 64-bit integers, so a string that only looks numeric (a version "1") stays a string. Bodies are read with the
 * tolerant proto parser, which takes an int64 as a number or a string.
 */
object ProtoJson {
    private val printer: JsonFormat.Printer = JsonFormat.printer().omittingInsignificantWhitespace()
    val parser: JsonFormat.Parser = JsonFormat.parser().ignoringUnknownFields()

    fun print(m: Message): String = numbers(Json.parseToJsonElement(printer.print(m)), m.descriptorForType).toString()

    private fun numbers(
        e: JsonElement,
        d: Descriptor,
    ): JsonElement {
        if (e !is JsonObject) return e
        val byName = d.fields.associateBy { it.jsonName }
        return JsonObject(
            e.mapValues { (k, v) ->
                val f = byName[k] ?: return@mapValues v
                when {
                    f.isMapField -> {
                        val value = f.messageType.findFieldByName("value")
                        JsonObject((v as JsonObject).mapValues { (_, x) -> scalar(x, value) })
                    }
                    f.isRepeated -> JsonArray((v as JsonArray).map { scalar(it, f) })
                    else -> scalar(v, f)
                }
            },
        )
    }

    private fun scalar(
        v: JsonElement,
        f: FieldDescriptor,
    ): JsonElement =
        when {
            f.javaType == FieldDescriptor.JavaType.LONG && v is JsonPrimitive && v.isString ->
                JsonPrimitive(
                    v.content.toLong(),
                )
            f.javaType == FieldDescriptor.JavaType.MESSAGE -> numbers(v, f.messageType)
            else -> v
        }
}
