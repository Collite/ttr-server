// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.concepts

import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import org.tatrman.ttr.lexicon.compile.LexiconBuild
import org.tatrman.ttr.metadata.LoadIssue
import org.tatrman.ttr.metadata.MetadataLoader
import org.tatrman.ttr.metadata.source.BuiltinStockSource
import org.tatrman.ttr.metadata.source.FileBasedSource
import org.tatrman.ttr.metadata.source.LocalFsStorage
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.writeBytes
import kotlin.io.path.writeText

/** A lexicon archive v6 packed by the REAL producer from the `hartland-mini` pack's `model/`. */
object MiniArchive {
    /**
     * The pack's `model/` plus concept terms in both locales (the archive's only label source: the compiler writes a
     * concept's entries from `def term … { for: cn.X }`, never from the cn `label:`), [edit]ed, loaded as the CLI
     * loads an estate and packed into an archive file.
     */
    fun pack(
        pack: Path,
        edit: (Path) -> Unit = {},
    ): Path {
        val root = Files.createTempDirectory("mini-estate")
        val model = Files.createDirectories(root.resolve("model"))
        Files.list(pack.resolve("model")).use { files ->
            files.forEach { Files.copy(it, model.resolve(it.fileName)) }
        }
        model.resolve("lexicon-cs.ttrm").writeText(
            """
            model lexicon locale cs

            def term review_cs { for: cn.Review, forms: ["Recenze produktu"] }
            def term negative_review_cs { for: cn.NegativeReview, forms: ["Negativní recenze"] }
            """.trimIndent(),
        )
        model.resolve("lexicon-en.ttrm").writeText(
            """
            model lexicon locale en

            def term review_en { for: cn.Review, forms: ["Product review"] }
            def term negative_review_en { for: cn.NegativeReview, forms: ["Negative review"] }
            """.trimIndent(),
        )
        edit(model)
        val loaded =
            MetadataLoader(
                listOf(
                    BuiltinStockSource(),
                    FileBasedSource(
                        sourceId = "repo",
                        priority = 100,
                        storage = LocalFsStorage(id = "repo", rootPath = model),
                    ),
                ),
            ).load()
        val fatal = loaded.errors.filter { it.category != LoadIssue.Category.PACKAGE_MISMATCH }
        withClue(fatal.joinToString("\n") { "${it.file}:${it.line} ${it.message}" }) { fatal.shouldBeEmpty() }
        val outcome =
            LexiconBuild.run(
                root,
                loaded.model!!,
                "sha256:" + "0".repeat(64),
                "2026-10-30T00:00:00Z",
                "docwh-store/concept-mirror-spec",
                includeStdlib = false,
            )
        outcome.violations.shouldBeEmpty()
        return Files.createTempFile("lexicon", ".tar.zst").also { it.writeBytes(outcome.packed.bytes) }
    }
}
