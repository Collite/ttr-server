// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.staging

import java.nio.file.NoSuchFileException
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID

/** Blob storage seam: local development now; the configured Charon/object-store adapter plugs in here. */
interface StagingStore : AutoCloseable {
    override fun close() {}

    fun putIfAbsent(
        path: String,
        bytes: ByteArray,
    ): Boolean

    /** A [NoSuchFileException] when the store answers that there is nothing; anything else is a failure of the store. */
    fun get(path: String): ByteArray

    fun delete(path: String)

    /** Delete every blob (including unjournalled temporary files) under exactly runs/{id}/. */
    fun deleteRun(id: UUID): Unit =
        throw UnsupportedOperationException("this staging adapter does not implement per-run retention")
}

class LocalStagingStore(
    root: Path,
) : StagingStore {
    private val root =
        root
            .toAbsolutePath()
            .normalize()
            .also { Files.createDirectories(it) }
            .toRealPath()

    private fun file(path: String): Path =
        root.resolve(path).normalize().also {
            require(!Path.of(path).isAbsolute && it.startsWith(root) && it != root) { "staging path escapes its root" }
            var component = root
            root.relativize(it).forEach { part ->
                component = component.resolve(part)
                require(!Files.isSymbolicLink(component)) { "staging path contains a symbolic link" }
            }
        }

    override fun putIfAbsent(
        path: String,
        bytes: ByteArray,
    ): Boolean {
        val target = file(path)
        Files.createDirectories(target.parent)
        val tmp = Files.createTempFile(target.parent, ".stage-", ".tmp")
        try {
            Files.write(tmp, bytes)
            try {
                Files.createLink(target, tmp) // Atomic CREATE_NEW: never replace a previously journalled output.
                return true
            } catch (e: java.nio.file.FileAlreadyExistsException) {
                check(
                    Files.readAllBytes(target).contentEquals(bytes),
                ) { "a staged output cannot change within one pinned run" }
                return false
            }
        } finally {
            Files.deleteIfExists(tmp)
        }
    }

    override fun get(path: String): ByteArray = Files.readAllBytes(file(path))

    override fun delete(path: String) {
        Files.deleteIfExists(file(path))
    }

    override fun deleteRun(id: UUID) {
        val directory = file("runs/$id")
        if (!Files.exists(directory, java.nio.file.LinkOption.NOFOLLOW_LINKS)) return
        // walkFileTree does not follow symlinks. Links inside this run are removed, never traversed.
        Files.walkFileTree(
            directory,
            object : java.nio.file.SimpleFileVisitor<Path>() {
                override fun visitFile(
                    path: Path,
                    attrs: java.nio.file.attribute.BasicFileAttributes,
                ): java.nio.file.FileVisitResult {
                    Files.deleteIfExists(path)
                    return java.nio.file.FileVisitResult.CONTINUE
                }

                override fun postVisitDirectory(
                    path: Path,
                    failure: java.io.IOException?,
                ): java.nio.file.FileVisitResult {
                    if (failure != null) throw failure
                    Files.deleteIfExists(path)
                    return java.nio.file.FileVisitResult.CONTINUE
                }
            },
        )
    }
}
