// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.pipeline.manifest

import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path

/**
 * What the boot made of `docwh.pipeline.pack.path`. [None] — no path set: nothing is planned (the v1
 * pipelines are gone; RegisterAsset refuses `asset/no-pack`) and `/ready` stays 200. [Loaded] — the pack
 * and its graphs. [Refused] — the path is set and the pack does not load: the process stays up, `/ready` is 503 with
 * the refusal, and nothing of the pack is served (nothing is half-loaded).
 */
sealed interface PackState {
    data object None : PackState

    data class Loaded(
        val pack: Pack,
    ) : PackState

    data class Refused(
        val path: String,
        val refusal: PackRefusedException,
    ) : PackState

    companion object {
        private val log = LoggerFactory.getLogger(PackState::class.java)

        /** Load the pack at [path] ("" = none); [codeVersions] by host (`docwh.pipeline.hosts.<host>.code-version`). */
        fun boot(
            path: String,
            codeVersions: Map<String, String>,
        ): PackState {
            if (path.isBlank()) return None
            val root = Path.of(path)
            if (!Files.isDirectory(root)) {
                return Refused(
                    path,
                    PackRefusedException("pack/invalid", null, "docwh.pipeline.pack.path $path is not a directory"),
                ).also {
                    log.error("pack refused: {}", it.refusal.message)
                }
            }
            return try {
                val pack = PackLoader.load(root, codeVersions)
                log.info(
                    "pack {} v{} loaded from {}: feeds {}, {} processors, registry {}",
                    pack.name,
                    pack.version,
                    path,
                    pack.feeds.keys,
                    pack.processors.size,
                    pack.registry.version,
                )
                pack.warnings.forEach { log.warn("pack {}: {}: {}", it.code, it.file, it.message) }
                KindHosts.HOSTS.filter { codeVersions[it].isNullOrBlank() }.takeIf { it.isNotEmpty() }?.let {
                    log.warn(
                        "no code version for host(s) {}: an image bump of those hosts will not change " +
                            "their families' version hashes (docwh.pipeline.hosts.<host>.code-version)",
                        it,
                    )
                }
                Loaded(pack)
            } catch (e: PackRefusedException) {
                log.error("pack refused: {}", e.message)
                Refused(path, e)
            } catch (e: Exception) {
                // An unreadable file or a loader bug is a refusal too: the process stays up, /ready says why.
                log.error("pack refused: unreadable", e)
                Refused(path, PackRefusedException("pack/unreadable", null, "${e.javaClass.simpleName}: ${e.message}"))
            }
        }
    }
}
