// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.pipeline.grpc

import com.google.protobuf.util.JsonFormat
import kotlinx.serialization.json.Json
import org.tatrman.docwh.pipeline.clients.AnnotationTypeBody
import org.tatrman.docwh.pipeline.clients.LoadTypesBody
import org.tatrman.docwh.pipeline.manifest.Edge
import org.tatrman.docwh.pipeline.manifest.Pack
import org.tatrman.docwh.pipeline.manifest.PackWarning
import org.tatrman.docwh.pipeline.manifest.ProcessingGraph
import org.tatrman.docwh.pipeline.manifest.ProcessorDef
import org.tatrman.docwh.pipeline.manifest.TypeRegistry
import org.tatrman.docwh.pipeline.v1.Graph
import org.tatrman.docwh.pipeline.v1.GraphEdge
import org.tatrman.docwh.pipeline.v1.Processor
import org.tatrman.docwh.pipeline.v1.ProcessorRole
import org.tatrman.common.v1.ResponseMessage
import org.tatrman.common.v1.Severity

/** The loaded pack as `docwh.pipeline.v1` messages. */
internal object PackProtos {
    fun processor(p: ProcessorDef): Processor {
        val m = p.manifest
        val b =
            Processor
                .newBuilder()
                .setFamily(m.family)
                .setVersion(m.version)
                .setVersionHash(p.versionHash)
                .setKind(m.kind)
                .setHost(m.host)
                .setRole(role(m.role))
                .setManifestYaml(m.yaml)
                .addAllConsumes(m.graph.consumes)
                .addAllProduces(m.graph.produces)
                .setUnit(m.graph.unit)
                .setWhen(m.graph.whenExpr)
        m.mirrorOf?.let { b.mirrorOf = it }
        return b.build()
    }

    /** [p]'s `Processor` as proto JSON — what `GET /v1/processors/{family}?versionHash=` answers. */
    fun processorJson(p: ProcessorDef): String = PRINTER.print(processor(p))

    /**
     * The whole registry — the engine set and the pack's — as `GET /v1/registry/{version}` answers it (docproc's
     * `registry.py` reads `{version, types: [{key, schemaJson, …}]}` and refuses a version or a schema that differ).
     */
    fun registryJson(registry: TypeRegistry): String =
        REGISTRY_JSON.encodeToString(
            LoadTypesBody.serializer(),
            LoadTypesBody(
                registry.version,
                registry.types.values.sortedBy { it.key }.map {
                    AnnotationTypeBody(
                        it.key,
                        it.tier.name,
                        it.schemaJson,
                        it.unitLevel,
                        it.feedsRecords,
                        registry.version,
                    )
                },
            ),
        )

    private val PRINTER: JsonFormat.Printer = JsonFormat.printer().omittingInsignificantWhitespace()
    private val REGISTRY_JSON = Json { encodeDefaults = false }

    fun graph(
        pack: Pack,
        g: ProcessingGraph,
    ): Graph =
        Graph
            .newBuilder()
            .setFeed(g.feed)
            .addAllProcessors(g.processors.map(::processor))
            .addAllEdges(g.edges.map(::edge))
            .setRenderPlan(g.renderPlan())
            .setRegistryVersion(g.registryVersion)
            .addAllMessages(messages(pack))
            .build()

    fun messages(pack: Pack): List<ResponseMessage> = pack.warnings.map(::message)

    private fun message(w: PackWarning): ResponseMessage =
        ResponseMessage
            .newBuilder()
            .setSeverity(Severity.WARNING)
            .setCode(w.code)
            .setHumanMessage(w.message)
            .setSourceFile(w.file)
            .build()

    private fun edge(e: Edge): GraphEdge =
        GraphEdge
            .newBuilder()
            .setFromFamily(e.from)
            .setToFamily(e.to)
            .setType(e.type)
            .build()

    private fun role(role: String): ProcessorRole =
        when (role) {
            "primary" -> ProcessorRole.ROLE_PRIMARY
            "mentor" -> ProcessorRole.ROLE_MENTOR
            "auditor" -> ProcessorRole.ROLE_AUDITOR
            "residual" -> ProcessorRole.ROLE_RESIDUAL
            "retired" -> ProcessorRole.ROLE_RETIRED
            else -> ProcessorRole.PROCESSOR_ROLE_UNSPECIFIED
        }
}
