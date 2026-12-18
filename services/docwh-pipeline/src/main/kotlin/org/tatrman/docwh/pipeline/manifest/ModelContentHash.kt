// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.pipeline.manifest

import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.Arrays

/**
 * The content hash of a pack's TTR-M model: what `types/generated/index.json` pins as
 * `snapshotHash`. A mirror of ttr-core's `org.tatrman.concept.cli.ModelContentHash.of`
 * (`packages/kotlin/ttr-concept/src/main/kotlin/org/tatrman/concept/cli/ModelContentHash.kt`) and docproc's
 * `model_content_hash` — **keep the three in step**. docwh-pipeline does not link `ttr-concept`: it checks
 * the rendered types by this hash and each file's sha256, never by rendering them again.
 *
 * `"sha256:"` + lowercase hex SHA-256 over every regular `.ttr`/`.ttrm` file under [root], recursively, sorted by its
 * `/`-separated path relative to [root] in code-point order, feeding `utf8(path) ‖ 0x00 ‖ bytes ‖ 0x00` per file. It
 * depends on the bytes only: the same model at another path or after a `touch` hashes the same.
 *
 * A symlinked model file, or one whose real path leaves [root], is refused (`registry/model-outside-pack`, as docproc's
 * `model_hash.py` refuses it) — the safe side against both twins. A file named exactly `.ttr` is model
 * and hashed, as ttr-core hashes it and ttr-metadata's load reads it; docproc's `Path.suffix` skips it. That
 * disagreement is ttr-core's to define (ttr-core#343); follow its rule when it lands.
 */
object ModelContentHash {
    /** The extensions a model load reads as model (ttr-metadata's `MODEL_EXTENSIONS`, via ttr-core). */
    val EXTENSIONS: List<String> = listOf("ttr", "ttrm")

    private val CODE_POINT_ORDER: Comparator<String> =
        Comparator { a, b -> Arrays.compare(a.codePoints().toArray(), b.codePoints().toArray()) }

    fun of(root: Path): String {
        val base = root.toAbsolutePath().normalize()
        val realBase = base.toRealPath()
        val files =
            Files.walk(base).use { s ->
                s
                    .filter {
                        Files.isRegularFile(it) &&
                            it.fileName.toString().substringAfterLast('.', "") in EXTENSIONS
                    }.map { base.relativize(it).joinToString("/") to it }
                    .toList()
            }
        for ((relative, file) in files) {
            if (Files.isSymbolicLink(file) || !file.toRealPath().startsWith(realBase)) {
                throw PackRefusedException(
                    "registry/model-outside-pack",
                    "model/$relative",
                    "a model file is a symlink or leaves the pack's model/ (docproc refuses it too)",
                )
            }
        }
        val digest = MessageDigest.getInstance("SHA-256")
        for ((relative, file) in files.sortedWith(compareBy(CODE_POINT_ORDER) { it.first })) {
            digest.update(relative.toByteArray(Charsets.UTF_8))
            digest.update(0)
            digest.update(Files.readAllBytes(file))
            digest.update(0)
        }
        return "sha256:" + hex(digest.digest())
    }

    internal fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }

    /** The lowercase hex SHA-256 of [bytes] (what `index.json` lists per generated file). */
    fun sha256(bytes: ByteArray): String = hex(MessageDigest.getInstance("SHA-256").digest(bytes))
}
