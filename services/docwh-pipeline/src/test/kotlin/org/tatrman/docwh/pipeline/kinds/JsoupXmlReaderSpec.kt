// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.pipeline.kinds

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import java.io.File

/**
 * This module never reaches jsoup's XML reader, which CVE-2026-75140 is about. images/docwh-pipeline/trivyignore.yaml
 * and the README of doc-parser say so to scanners and consumers; this spec keeps it true.
 *
 * It reads the names in the module's own compiled classes, so no import style hides a call. Loading from an address
 * counts too: jsoup chooses the XML reader by itself when the server answers with XML.
 */
class JsoupXmlReaderSpec :
    StringSpec({
        val waysToTheXmlReader =
            mapOf(
                "org/jsoup/parser/XmlTreeBuilder" to "the XML reader itself",
                "xmlParser" to "Parser.xmlParser()",
                "parseXmlFragment" to "Parser.parseXmlFragment()",
                "org/jsoup/Connection" to "Jsoup.connect() or Jsoup.newSession()",
                "org/jsoup/helper/HttpConnection" to "the connection behind Jsoup.connect()",
                "(Ljava/net/URL;I)Lorg/jsoup/nodes/Document;" to "Jsoup.parse(URL, Int)",
            )

        "no class of this module reaches jsoup's XML reader" {
            val compiled =
                File(
                    SectionCutter::class.java.protectionDomain.codeSource.location
                        .toURI(),
                )
            val classes =
                compiled
                    .walk()
                    .filter { it.extension == "class" }
                    .associate { it.name to it.readText(Charsets.ISO_8859_1) }

            withClue("no class in $compiled uses jsoup: this spec reads the wrong place") {
                classes.values.any { "org/jsoup/nodes/Element" in it } shouldBe true
            }
            withClue("CVE-2026-75140: jsoup 1.17.2 must not read XML here. Move jsoup to 1.23.2 or later first") {
                classes
                    .flatMap { (name, names) ->
                        waysToTheXmlReader.filterKeys { it in names }.values.map { "$name: $it" }
                    }.shouldBeEmpty()
            }
        }
    })
