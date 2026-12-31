// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.api

import com.typesafe.config.ConfigFactory
import com.typesafe.config.ConfigRenderOptions
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.parseHeaderValue
import io.ktor.http.withCharset
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.tatrman.automation.config.OpsConfig
import org.tatrman.automation.identity.TokenKind
import org.tatrman.automation.identity.caller
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.Date
import java.util.zip.GZIPOutputStream

private val archiveType = ContentType.parse("application/x-tar+gzip")
internal const val OPS_PACKAGE_PATH = "/automation/ops/package.ttrm"

private class OpsArtefact(
    val bytes: ByteArray,
    val contentType: ContentType,
) {
    val etag = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("", "\"", "\"") { "%02x".format(it) }
}

fun Route.opsRoutes(
    config: OpsConfig,
    gate: RoleGate,
) {
    val files = opsFiles()
    val model = OpsArtefact(files.getValue(OPS_ENTITIES), ContentType.Text.Plain.withCharset(Charsets.UTF_8))
    val archive = OpsArtefact(opsArchive(files), archiveType)
    val policies =
        OpsArtefact(
            opsPolicies(config.roles, config.onlyByName).encodeToByteArray(),
            ContentType.Text.Plain.withCharset(Charsets.UTF_8),
        )
    get(OPS_PACKAGE_PATH) {
        gate.requireOpsReader(call, config)
        call.response.header(HttpHeaders.Vary, HttpHeaders.Accept)
        val accept = call.request.headers[HttpHeaders.Accept]
        val wantsArchive =
            parseHeaderValue(accept).any {
                it.value.equals(archiveType.toString(), ignoreCase = true) && it.quality > 0
            }
        call.respondArtefact(if (wantsArchive) archive else model)
    }
    get("/automation/ops/policies.conf") {
        gate.requireOpsReader(call, config)
        call.respondArtefact(policies)
    }
}

private suspend fun RoleGate.requireOpsReader(
    call: ApplicationCall,
    config: OpsConfig,
) {
    val caller = call.caller()
    // A service that the installation names reads them as itself, whomever it asks for.
    if (caller.kind == TokenKind.SERVICE && caller.sub in config.readerSubjects) return
    if (holder(call, config.roles) == null) {
        throw AutomationException(ErrorCode.IDENTITY, "ops artefacts are not available to this caller")
    }
}

private suspend fun ApplicationCall.respondArtefact(artefact: OpsArtefact) {
    response.header(HttpHeaders.ETag, artefact.etag)
    response.header(HttpHeaders.CacheControl, "private, no-cache")
    val requestedTags =
        request.headers
            .getAll(HttpHeaders.IfNoneMatch)
            .orEmpty()
            .flatMap { it.split(',') }
    if (requestedTags.any { it.trim().let { tag -> tag == "*" || tag.removePrefix("W/") == artefact.etag } }) {
        respond(HttpStatusCode.NotModified)
    } else {
        respondBytes(artefact.bytes, artefact.contentType)
    }
}

/** The entities, which are the whole answer for a caller that takes no archive. */
internal const val OPS_ENTITIES = "automation-ops.ttrm"

/** The package's files: a file of a model is about entities, tables or bindings alone. */
internal fun opsFiles(): Map<String, ByteArray> =
    listOf(OPS_ENTITIES, "automation-ops-tables.ttrm", "automation-ops-binding.ttrm").associateWith { name ->
        checkNotNull(OpsArtefact::class.java.getResourceAsStream("/ops/$name")) { name }.use { it.readBytes() }
    }

internal fun opsArchive(files: Map<String, ByteArray>): ByteArray =
    ByteArrayOutputStream()
        .apply {
            TarArchiveOutputStream(GZIPOutputStream(this)).use { tar ->
                for ((name, bytes) in files) {
                    val entry = TarArchiveEntry("automation/ops/$name")
                    entry.size = bytes.size.toLong()
                    entry.modTime = Date(0)
                    tar.putArchiveEntry(entry)
                    tar.write(bytes)
                    tar.closeArchiveEntry()
                }
            }
        }.toByteArray()

internal fun opsPolicies(
    roles: Set<String>,
    onlyByName: Boolean,
): String {
    val substitutions =
        ConfigFactory.parseMap(
            buildMap {
                if (roles.isNotEmpty()) put("automationOpsRoles", roles.sorted())
                if (onlyByName) put("automationOpsOnlyByName", true)
            },
        )
    val resolved =
        ConfigFactory
            .parseResources("ops/policies.conf")
            .resolveWith(
                substitutions,
                com.typesafe.config.ConfigResolveOptions
                    .noSystem(),
            )
    return resolved.root().render(ConfigRenderOptions.concise())
}
