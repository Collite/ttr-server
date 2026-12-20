// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.pipeline.kinds

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import org.jsoup.Jsoup
import java.io.File
import javax.tools.ToolProvider

/**
 * This module never reaches jsoup's XML reader, which CVE-2026-75140 is about. images/docwh-pipeline/trivyignore.yaml
 * and the README of doc-parser say so to scanners and consumers; this spec keeps it true.
 *
 * It reads the names in the module's own compiled classes, so no import style hides a call. Loading from an address
 * counts too: jsoup chooses the XML reader by itself when the server answers with XML. doc-parser and docwh-pipeline
 * each have a copy, because each can read its own classes only.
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

        /**
         * The main classes under Gradle's build/classes, each language's, by their path: two packages may hold classes
         * of one name. A class looked up by name is written with dots, so dots are read as slashes.
         */
        fun mainClasses(classes: File): Map<String, String> =
            classes
                .listFiles()
                .orEmpty()
                .flatMap { language -> language.resolve("main").walk().filter { it.extension == "class" } }
                .associate {
                    it.relativeTo(classes).invariantSeparatorsPath to
                        it.readText(Charsets.ISO_8859_1).replace('.', '/')
                }

        fun offenders(classes: Map<String, String>): Map<String, Collection<String>> =
            classes
                .mapValues { (_, names) -> waysToTheXmlReader.filterKeys { it in names }.values }
                .filterValues { it.isNotEmpty() }

        "no class of this module reaches jsoup's XML reader" {
            val kotlinMain =
                File(
                    SectionCutter::class.java.protectionDomain.codeSource.location
                        .toURI(),
                )
            val classes = mainClasses(kotlinMain.parentFile.parentFile)

            withClue("no class beside $kotlinMain uses jsoup: this spec reads the wrong place") {
                classes.values.any { "org/jsoup/nodes/Element" in it } shouldBe true
            }
            withClue(
                "CVE-2026-75140: jsoup before 1.23.2 must not read XML here. Move jsoup to 1.23.2 or later first",
            ) {
                offenders(classes).entries.shouldBeEmpty()
            }
        }

        "it sees same-named classes in two packages, a Java class and a class looked up by name" {
            val classes = tempdir()

            fun compile(
                into: String,
                name: String,
                expression: String,
            ) {
                val source = tempdir().resolve("${name.substringAfterLast('.')}.java")
                source.writeText(
                    "package ${name.substringBeforeLast('.')}; class ${name.substringAfterLast('.')} " +
                        "{ Object call() throws Exception { return $expression; } }",
                )
                val jsoup =
                    File(
                        Jsoup::class.java.protectionDomain.codeSource.location
                            .toURI(),
                    ).path
                val out = classes.resolve(into).apply { mkdirs() }.path
                ToolProvider.getSystemJavaCompiler().run(
                    null,
                    null,
                    null,
                    "-cp",
                    jsoup,
                    "-d",
                    out,
                    source.path,
                ) shouldBe
                    0
            }
            compile("kotlin/main", "one.Twin", "org.jsoup.parser.Parser.xmlParser()")
            compile("kotlin/main", "two.Twin", "org.jsoup.Jsoup.parse(new java.net.URL(\"http://localhost\"), 1)")
            compile("kotlin/main", "named.Lookup", "Class.forName(\"org.jsoup.parser.XmlTreeBuilder\")")
            compile("java/main", "plain.Caller", "org.jsoup.Jsoup.connect(\"http://localhost\")")
            // Neither of these two is an offence: HTML from a string, and a class that is not the module's main code.
            compile("kotlin/main", "html.Reader", "org.jsoup.Jsoup.parse(\"<p>text\")")
            compile("kotlin/test", "tests.Caller", "org.jsoup.parser.Parser.xmlParser()")

            offenders(mainClasses(classes)).keys shouldContainExactlyInAnyOrder
                listOf(
                    "kotlin/main/one/Twin.class",
                    "kotlin/main/two/Twin.class",
                    "kotlin/main/named/Lookup.class",
                    "java/main/plain/Caller.class",
                )
        }
    })
