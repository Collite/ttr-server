// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.bundle

import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile
import kotlin.io.path.readBytes
import kotlin.io.path.relativeTo
import kotlin.io.path.writeBytes

/** One file a bundle is loaded from; [path] is relative to the bundle's root, with `/`. */
class BundleFile(
    val path: String,
    val sha256: String,
    val content: ByteArray,
)

/** A bundle as the replicas share it: what its checkout was, and every file the loader reads. */
class StoredBundle(
    val id: String,
    val kind: BundleKind,
    val branch: String,
    val commit: String,
    val author: String?,
    val files: List<BundleFile>,
)

object BundleFiles {
    /** The directories [BundleLoader] reads. */
    private val roots = listOf(BundleLoader.MODEL_DIR, BundleLoader.AUTOMATION_DIR, DeployedProcesses.DIR)

    /** Of a bundle in [passedOver] only the manifest, by which every replica passes it over too. */
    fun read(
        root: Path,
        passedOver: Set<String> = emptySet(),
    ): List<BundleFile> =
        roots
            .map(root::resolve)
            .filter { it.isDirectory() }
            .flatMap { dir -> Files.walk(dir).use { files -> files.filter { it.isRegularFile() }.sorted().toList() } }
            .filter { file ->
                val at = file.relativeTo(root).map { it.toString() }
                at.size < 4 ||
                    at[0] != BundleLoader.AUTOMATION_DIR ||
                    at[1] !in passedOver ||
                    at[2] != "${at[1]}.bundle" ||
                    at.drop(3) == listOf("manifest.json")
            }.map { file ->
                val content = file.readBytes()
                BundleFile(file.relativeTo(root).joinToString("/"), Fingerprints.sha256(content), content)
            }

    /** The files in a directory of their own while [block] runs; a file that is not what was stored refuses them all. */
    fun <T> unpacked(
        files: List<BundleFile>,
        block: (Path) -> T,
    ): T {
        val dir = Files.createTempDirectory("automation-bundle-")
        try {
            for (file in files) {
                val target = dir.resolve(file.path).normalize()
                check(target.startsWith(dir)) { "the stored file ${file.path} is outside its bundle" }
                check(Fingerprints.sha256(file.content) == file.sha256) { "the stored file ${file.path} has changed" }
                target.parent.createDirectories()
                target.writeBytes(file.content)
            }
            return block(dir)
        } finally {
            dir.toFile().deleteRecursively()
        }
    }
}
