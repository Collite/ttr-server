// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docparser

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import org.jsoup.nodes.Element
import java.nio.file.Files
import java.nio.file.Path

/**
 * The whole tree of five documents: every node's type, place, title and text. A consumer stores what this parser returns
 * and cuts sections from it, so a parser upgrade that reads a document differently must show up here.
 *
 * `REGENERATE_SNAPSHOTS=1 ./gradlew :shared:libs:kotlin:doc-parser:test` writes the trees instead of checking them.
 */
class HtmlTreeGoldenSpec :
    StringSpec({
        val config = IngestionConfig(splitterParagraphMinLen = 1, splitterParagraphMaxLen = 200)

        listOf("nested-lists", "table", "entities", "broken-markup", "czech").forEach { name ->
            "the tree of $name.html" {
                val tree = dump(parseHtmlToTree(resource("html-golden/$name.html"), config, "$name.html"))
                if (System.getenv("REGENERATE_SNAPSHOTS") == "1") {
                    Files.writeString(Path.of("src/test/resources/html-golden/$name.tree.txt"), tree)
                } else {
                    tree shouldBe resource("html-golden/$name.tree.txt")
                }
            }
        }
    })

private fun resource(path: String): String =
    HtmlTreeGoldenSpec::class.java.classLoader
        .getResourceAsStream(path)
        .use { checkNotNull(it) { "test resource missing: $path" }.readAllBytes().decodeToString() }

/** One line per value. A character that is neither printable ASCII nor a Latin letter is shown as `<U+A0>`. */
private fun dump(root: DocNode): String =
    buildString {
        fun walk(node: DocNode) {
            val pad = "  ".repeat(node.level)
            appendLine("$pad${node.type} level=${node.level} index=${node.parentIndex} html=${tagOf(node)}")
            appendLine("$pad  title   ${visible(node.title)}")
            appendLine("$pad  ownText ${visible(node.ownText)}")
            appendLine("$pad  text    ${visible(node.text)}")
            (node.theHtml as? Element)?.takeIf { it.tagName() == "table" }?.select("tr")?.forEach { row ->
                appendLine("$pad  row     ${visible(row.text())}")
            }
            node.children.forEach(::walk)
        }
        walk(root)
    }

private fun tagOf(node: DocNode): String = (node.theHtml as? Element)?.tagName() ?: node.theHtml?.nodeName() ?: "-"

internal fun visible(value: String?): String =
    value
        ?.codePoints()
        ?.toArray()
        ?.joinToString("", prefix = "[", postfix = "]") { c ->
            if (c in 0x20..0x7E || (c < 0x250 && Character.isLetter(c))) Character.toString(c) else "<U+%X>".format(c)
        } ?: "null"
