// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docparser

import io.kotest.core.spec.style.FreeSpec
import io.kotest.matchers.shouldBe
import org.jsoup.nodes.Element

/**
 * How [parseHtmlToTree] reads pages that HTML parsers disagree about. The outline has one line per node: its type, its
 * tag, and the title of a heading or the text of the rest. A table's rows are divided by `/`.
 */
class HtmlReadingSpec :
    FreeSpec({
        val config = IngestionConfig(splitterParagraphMinLen = 1, splitterParagraphMaxLen = 200)

        "a table after a paragraph" - {
            listOf(
                Page(
                    "with a doctype, closed paragraphs",
                    """<!doctype html><title>T</title><h1>Prices</h1><p>Note important</p><p>Third</p><table>""" +
                        """<tr><td>Item</td><td>Price</td></tr><tr><td>Bolt</td><td>12</td></tr></table><p>After""" +
                        """</p>""",
                    """
                    DOC body [T]
                      H1 h1 [Prices]
                      PARA p [Note important]
                      PARA p [Third]
                      PARA table [Item Price / Bolt 12]
                      PARA p [After]
                    """,
                ),
                Page(
                    "with a doctype, open paragraphs",
                    """<!doctype html><title>T</title><h1>Prices</h1><p>Note important<p>Third<table><tr>""" +
                        """<td>Item</td><td>Price</td></tr><tr><td>Bolt</td><td>12</td></tr></table><p>After</p>""",
                    """
                    DOC body [T]
                      H1 h1 [Prices]
                      PARA p [Note important]
                      PARA p [Third]
                      PARA table [Item Price / Bolt 12]
                      PARA p [After]
                    """,
                ),
                Page(
                    "with a doctype, closed paragraphs, a bold left open",
                    """<!doctype html><title>T</title><h1>Prices</h1><p>Note <b>important</p><p>Third</p>""" +
                        """<table><tr><td>Item</td><td>Price</td></tr><tr><td>Bolt</td><td>12</td></tr></table>""" +
                        """<p>After</p>""",
                    """
                    DOC body [T]
                      H1 h1 [Prices]
                      PARA p [Note important]
                      Hx p [Third]
                        PARA table [Item Price / Bolt 12]
                      Hx p [After]
                    """,
                ),
                Page(
                    "with a doctype, open paragraphs, a bold left open",
                    """<!doctype html><title>T</title><h1>Prices</h1><p>Note <b>important<p>Third<table><tr>""" +
                        """<td>Item</td><td>Price</td></tr><tr><td>Bolt</td><td>12</td></tr></table><p>After</p>""",
                    """
                    DOC body [T]
                      H1 h1 [Prices]
                      PARA p [Note important]
                      Hx p [Third]
                        PARA table [Item Price / Bolt 12]
                      Hx p [After]
                    """,
                ),
                Page(
                    "without a doctype, closed paragraphs",
                    """<title>T</title><h1>Prices</h1><p>Note important</p><p>Third</p><table><tr><td>Item""" +
                        """</td><td>Price</td></tr><tr><td>Bolt</td><td>12</td></tr></table><p>After</p>""",
                    """
                    DOC body [T]
                      H1 h1 [Prices]
                      PARA p [Note important]
                      PARA p [Third]
                      PARA table [Item Price / Bolt 12]
                      PARA p [After]
                    """,
                ),
                Page(
                    "without a doctype, open paragraphs",
                    """<title>T</title><h1>Prices</h1><p>Note important<p>Third<table><tr><td>Item</td>""" +
                        """<td>Price</td></tr><tr><td>Bolt</td><td>12</td></tr></table><p>After</p>""",
                    """
                    DOC body [T]
                      H1 h1 [Prices]
                      PARA p [Note important]
                      PARA p [Third]
                      PARA table [Item Price / Bolt 12]
                      PARA p [After]
                    """,
                ),
                Page(
                    "without a doctype, closed paragraphs, a bold left open",
                    """<title>T</title><h1>Prices</h1><p>Note <b>important</p><p>Third</p><table><tr><td>Item""" +
                        """</td><td>Price</td></tr><tr><td>Bolt</td><td>12</td></tr></table><p>After</p>""",
                    """
                    DOC body [T]
                      H1 h1 [Prices]
                      PARA p [Note important]
                      Hx p [Third]
                        PARA table [Item Price / Bolt 12]
                      Hx p [After]
                    """,
                ),
                Page(
                    "without a doctype, open paragraphs, a bold left open",
                    """<title>T</title><h1>Prices</h1><p>Note <b>important<p>Third<table><tr><td>Item</td>""" +
                        """<td>Price</td></tr><tr><td>Bolt</td><td>12</td></tr></table><p>After</p>""",
                    """
                    DOC body [T]
                      H1 h1 [Prices]
                      PARA p [Note important]
                      Hx p [Third]
                        PARA table [Item Price / Bolt 12]
                      Hx p [After]
                    """,
                ),
                Page(
                    "with a doctype that is not HTML's, open paragraphs",
                    """<!doctype note><title>T</title><h1>Prices</h1><p>Note important<p>Third<table><tr>""" +
                        """<td>Item</td><td>Price</td></tr><tr><td>Bolt</td><td>12</td></tr></table><p>After</p>""",
                    """
                    DOC body [T]
                      H1 h1 [Prices]
                      PARA p [Note important]
                      PARA p [Third]
                      PARA table [Item Price / Bolt 12]
                      PARA p [After]
                    """,
                ),
            ).forEach { page ->
                page.name {
                    outline(parseHtmlToTree(page.html, config)) shouldBe page.outline.trimIndent()
                }
            }
        }

        "a tag that closes itself" - {
            listOf(
                Page(
                    "a paragraph",
                    """<!doctype html><h1>A</h1><p/><p>one</p><h2>B</h2><p>two</p>""",
                    """
                    DOC body [Untitled]
                      H1 h1 [A]
                      PARA p [one]
                      H2 h2 [B]
                      PARA p [two]
                    """,
                ),
                Page(
                    "a div",
                    """<!doctype html><h1>A</h1><div/><p>one</p><h2>B</h2><p>two</p>""",
                    """
                    DOC body [Untitled]
                      H1 h1 [A]
                      PARA p [one]
                      H2 h2 [B]
                      PARA p [two]
                    """,
                ),
                Page(
                    "an anchor",
                    """<!doctype html><h1>A</h1><a name="x"/><p>one</p><h2>B</h2><p>two</p>""",
                    """
                    DOC body [Untitled]
                      H1 h1 [A]
                      PARA p [one]
                      H2 h2 [B]
                      PARA p [two]
                    """,
                ),
                Page(
                    "a title",
                    """<!doctype html><head><title/></head><body><h1>A</h1><p>one</p></body>""",
                    """
                    DOC body [Untitled]
                      H1 h1 [A]
                      PARA p [one]
                    """,
                ),
                Page(
                    "a script",
                    """<!doctype html><head><script src="x"/></head><body><h1>A</h1><p>one</p></body>""",
                    """
                    DOC body [Untitled]
                      H1 h1 [A]
                      PARA p [one]
                    """,
                ),
                Page(
                    "an XHTML page without a doctype",
                    """<?xml version="1.0"?><html xmlns="http://www.w3.org/1999/xhtml"><head><title>T</title>""" +
                        """<script src="x"/></head><body><h1>A</h1><a id="x"/><p>Intro<table><tr><td>Item</td>""" +
                        """<td>Price</td></tr><tr><td>Bolt</td><td>12</td></tr></table><h2>B</h2><p>two</p>""" +
                        """</body></html>""",
                    """
                    DOC body [T]
                      H1 h1 [A]
                      PARA p [Intro]
                      PARA table [Item Price / Bolt 12]
                      H2 h2 [B]
                      PARA p [two]
                    """,
                ),
            ).forEach { page ->
                page.name {
                    outline(parseHtmlToTree(page.html, config)) shouldBe page.outline.trimIndent()
                }
            }
        }

        "text that a browser shows, and text that it does not" - {
            listOf(
                Page(
                    "code in an old manual",
                    """<!doctype html><h1>A</h1><xmp>if (a < b) <b>x</b></xmp><p>one</p>""",
                    """
                    DOC body [Untitled]
                      H1 h1 [A]
                      PARA xmp [if (a < b) <b>x</b>]
                      PARA p [one]
                    """,
                ),
                Page(
                    "the same without a doctype, inside a block",
                    """<h1>A</h1><div>Type <xmp><table></xmp> here</div><p>one</p>""",
                    """
                    DOC body [Untitled]
                      H1 h1 [A]
                      PARA div [Type <table>here]
                      PARA p [one]
                    """,
                ),
                Page(
                    "the CSS of a drawing",
                    """<!doctype html><h1>A</h1><p><svg><defs><style>.a{fill:red}</style></defs>""" +
                        """<text>label</text></svg></p>""",
                    """
                    DOC body [Untitled]
                      H1 h1 [A]
                      PARA p [label]
                    """,
                ),
                Page(
                    "the CSS of a formula",
                    """<!doctype html><h1>A</h1><p><math><style>.a{color:red}</style><mi>x</mi></math></p>""",
                    """
                    DOC body [Untitled]
                      H1 h1 [A]
                      PARA p [x]
                    """,
                ),
            ).forEach { page ->
                page.name {
                    outline(parseHtmlToTree(page.html, config)) shouldBe page.outline.trimIndent()
                }
            }
        }

        "markup that is broken or rare" - {
            listOf(
                Page(
                    "what an old browser shows in place of a frame or a plug-in",
                    """<!doctype html><h1>A</h1><iframe src="x">one</iframe><noembed>two</noembed>""" +
                        """<noframes>three</noframes><p>four</p>""",
                    """
                    DOC body [Untitled]
                      H1 h1 [A]
                      PARA p [four]
                    """,
                ),
                Page(
                    "entities without a semicolon",
                    """<!doctype html><h1>A</h1><p>&nbsp30 &notit; &copy 2026</p>""",
                    """
                    DOC body [Untitled]
                      H1 h1 [A]
                      PARA p [30 <U+AC>it; <U+A9> 2026]
                    """,
                ),
                Page(
                    "a null character, and one written as an entity",
                    """<!doctype html><h1>A</h1><p>a${NULL}b &#0; c</p>""",
                    """
                    DOC body [Untitled]
                      H1 h1 [A]
                      PARA p [ab <U+FFFD> c]
                    """,
                ),
                Page(
                    "a title that is never closed",
                    """<!doctype html><title>T<h1>A</h1><p>one</p>""",
                    """
                    DOC body [T<h1>A</h1><p>one</p>]
                    """,
                ),
                Page(
                    "a textarea that is never closed",
                    """<!doctype html><h1>A</h1><p>x</p><textarea>rest <p>of</p>""",
                    """
                    DOC body [Untitled]
                      H1 h1 [A]
                      PARA p [x]
                      PARA textarea [rest <p>of</p>]
                    """,
                ),
                Page(
                    "text in a table outside its cells",
                    """<!doctype html><h1>A</h1><table><tr><td>cell</td>stray<tr><td>next</table>""",
                    """
                    DOC body [Untitled]
                      H1 h1 [A]
                      PARA #text [stray]
                      PARA table [cell / next]
                    """,
                ),
                Page(
                    "CDATA in HTML",
                    """<!doctype html><h1>A</h1><p>a<![CDATA[x]]>b</p>""",
                    """
                    DOC body [Untitled]
                      H1 h1 [A]
                      PARA p [ab]
                    """,
                ),
                Page(
                    "an end tag without its bracket",
                    """<!doctype html><h1>A</h1><dl><dt><i>name</i</dt><dd>what</dd></dl> <h2>B</h2><table>""" +
                        """<tr><td>Item</td><td>Price</td></tr><tr><td>Bolt</td><td>12</td></tr></table>""",
                    """
                    DOC body [Untitled]
                      H1 h1 [A]
                      PARA dl [name  what]
                      PARA i [B    Item Price  Bolt 12]
                    """,
                ),
                Page(
                    "main in an open paragraph",
                    """<!doctype html><h1>A</h1><p>Intro<main><p>one</p></main>""",
                    """
                    DOC body [Untitled]
                      H1 h1 [A]
                      PARA p [Intro]
                      PARA main [one]
                    """,
                ),
            ).forEach { page ->
                page.name {
                    outline(parseHtmlToTree(page.html, config)) shouldBe page.outline.trimIndent()
                }
            }
        }
    })

private const val NULL = '\u0000'

private class Page(
    val name: String,
    val html: String,
    val outline: String,
)

private fun outline(root: DocNode): String =
    buildList {
        fun walk(
            node: DocNode,
            pad: String,
        ) {
            val html = node.theHtml
            val says =
                when {
                    node.type != DocNodeType.PARA -> node.title
                    html is Element && html.tagName() == "table" -> html.select("tr").joinToString(" / ") { it.text() }
                    else -> node.ownText
                }
            add("$pad${node.type} ${html?.nodeName()} ${visible(says)}")
            node.children.filter { it.theHtml?.parent() !== html || node === root }.forEach { walk(it, "$pad  ") }
        }
        walk(root, "")
    }.joinToString("\n")
