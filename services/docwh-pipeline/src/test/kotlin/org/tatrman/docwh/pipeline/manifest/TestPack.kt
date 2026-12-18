// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.pipeline.manifest

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.readText
import kotlin.io.path.writeText

/**
 * The worker's `hartland-mini` pack, read in place (`dx.pack.dir`), and throwaway copies of it for the
 * refusal specs: each copies the pack, breaks one thing, and expects one slug.
 */
object TestPack {
    val dir: Path =
        Path.of(
            requireNotNull(System.getProperty("dx.pack.dir")) { "dx.pack.dir is set by build.gradle.kts" },
        )
    val fixtures: Path =
        Path.of(
            requireNotNull(System.getProperty("dx.fixtures")) {
                "dx.fixtures is set by build.gradle.kts"
            },
        )

    val registryFixtures: Path =
        Path.of(
            requireNotNull(
                System.getProperty("dx.registry.fixtures"),
            ) { "dx.registry.fixtures is set by build.gradle.kts" },
        )

    val pack: Pack by lazy { PackLoader.load(dir) }

    fun copy(): Path {
        val target = Files.createTempDirectory("hartland-mini-")
        Files.walk(dir).use { s ->
            s.forEach { src ->
                val dst = target.resolve(dir.relativize(src).toString())
                if (Files.isDirectory(src)) Files.createDirectories(dst) else Files.copy(src, dst)
            }
        }
        return target
    }

    /** A copy with [file] edited by [edit]. */
    fun with(
        file: String,
        edit: (String) -> String,
    ): Path =
        copy().also { root ->
            val f = root.resolve(file)
            f.writeText(edit(f.readText()))
        }

    /** A copy with [file] written as [text]. */
    fun withFile(
        file: String,
        text: String,
    ): Path =
        copy().also { root ->
            val f = root.resolve(file)
            Files.createDirectories(f.parent)
            f.writeText(text)
        }

    /** This pack copy with [file] edited by [edit]. */
    fun Path.edit(
        file: String,
        edit: (String) -> String,
    ): Path = also { resolve(file).writeText(edit(resolve(file).readText())) }

    /** This pack copy with [file] written as [text]. */
    fun Path.write(
        file: String,
        text: String,
    ): Path =
        also {
            Files.createDirectories(resolve(file).parent)
            resolve(file).writeText(text)
        }

    /** This pack copy with a second manifest, [to], made from [from]'s. */
    fun Path.cloneFamily(
        from: String,
        to: String,
    ): Path =
        write(
            "processors/$to.yaml",
            resolve("processors/$from.yaml").readText().replace("family: $from", "family: $to"),
        )

    /** Loading [root] is refused with [slug], naming [file] when given; returns the refusal. */
    fun refused(
        root: Path,
        slug: String,
        file: String? = null,
    ): PackRefusedException {
        val e = shouldThrow<PackRefusedException> { PackLoader.load(root) }
        e.slug shouldBe slug
        if (file != null) e.file shouldBe file
        return e
    }
}
