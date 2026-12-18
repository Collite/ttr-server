// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh

import com.google.protobuf.DescriptorProtos.DescriptorProto
import com.google.protobuf.DescriptorProtos.EnumDescriptorProto
import com.google.protobuf.DescriptorProtos.FileDescriptorProto
import com.google.protobuf.DescriptorProtos.FileDescriptorSet
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import java.io.File

/**
 * The DocWH wire keeps the surface of the migrated schemas: every field number, name and type, every enum
 * value and every RPC. The expected surface in `docwh-public-surface.txt` differs from the frozen schemas
 * only in the type of field 99 (Server's common `ResponseMessage`) and in four declarations of the original
 * Pipeline schema that are not part of this module.
 */
class WireSpec :
    StringSpec({
        val files = FileDescriptorSet.parseFrom(File(System.getProperty("docwh.descriptor")).readBytes()).fileList
        val docwh = files.filter { it.`package`.startsWith("org.tatrman.docwh.") }

        "the public surface equals the frozen surface apart from field 99's type and the four omitted declarations" {
            val expected =
                checkNotNull(WireSpec::class.java.getResource("/docwh-public-surface.txt"))
                    .readText()
                    .lines()
                    .filter { it.isNotBlank() && !it.startsWith("#") }
            surface(docwh) shouldBe expected
        }

        "field 99 is Server's common ResponseMessage on all 32 lists, served by 20 RPCs" {
            docwh.map { it.name }.toSet() shouldBe
                setOf("org/tatrman/docwh/store/v1/store.proto", "org/tatrman/docwh/pipeline/v1/pipeline.proto")
            docwh.flatMap { it.dependencyList }.filterNot { it.startsWith("org/tatrman/docwh/") }.toSet() shouldBe
                setOf("org/tatrman/common/v1/response_message.proto")
            docwh.flatMap { it.serviceList }.sumOf { it.methodCount } shouldBe 20
            val lists = docwh.flatMap { it.messageTypeList }.flatMap { it.fieldList }.filter { it.number == 99 }
            lists.size shouldBe 32
            lists.map { it.typeName }.toSet() shouldBe setOf(".org.tatrman.common.v1.ResponseMessage")
        }
    })

private fun surface(files: List<FileDescriptorProto>): List<String> {
    val out = mutableListOf<String>()

    fun enum(
        e: EnumDescriptorProto,
        prefix: String,
    ) {
        out += "enum $prefix.${e.name}"
        e.valueList.forEach { out += "  value ${it.number} ${it.name}" }
    }

    fun message(
        m: DescriptorProto,
        prefix: String,
    ) {
        val full = "$prefix.${m.name}"
        out += "message $full"
        m.fieldList.forEach { f ->
            val label = lowerName(f.label.name, "LABEL_")
            val type = lowerName(f.type.name, "TYPE_")
            val oneof = if (f.hasOneofIndex()) " oneof=${m.getOneofDecl(f.oneofIndex).name}" else ""
            val optional = if (f.proto3Optional) " proto3_optional" else ""
            out += "  field ${f.number} ${f.name} $label $type ${f.typeName.ifEmpty { "-" }}$oneof$optional"
        }
        m.nestedTypeList.forEach { message(it, full) }
        m.enumTypeList.forEach { enum(it, full) }
    }
    files.forEach { f ->
        out += "file ${f.name} package ${f.`package`}"
        f.messageTypeList.forEach { message(it, ".${f.`package`}") }
        f.enumTypeList.forEach { enum(it, ".${f.`package`}") }
        f.serviceList.forEach { s ->
            out += "service .${f.`package`}.${s.name}"
            s.methodList.forEach { r ->
                out +=
                    "  rpc ${r.name} ${r.inputType} ${r.outputType} " +
                    "client_streaming=${r.clientStreaming} server_streaming=${r.serverStreaming}"
            }
        }
    }
    return out
}

private fun lowerName(
    name: String,
    prefix: String,
): String = name.removePrefix(prefix).lowercase()
