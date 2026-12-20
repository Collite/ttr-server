// SPDX-License-Identifier: Apache-2.0
package org.tatrman.metadata.read

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe

private const val TAB = 9
private const val DEL = 127

/**
 * Holds the `snakeyaml-engine` pin. Served templates have to be read as ttr-report reads them; a newer engine
 * accepts each of these (3.1 the DEL cases and the tab-only line, 3.2 all five), and the server would then serve a
 * template the report reader refuses.
 */
class TemplateYamlEngineHoldSpec :
    StringSpec({
        val tab = TAB.toChar()
        val del = DEL.toChar()

        fun issues(yaml: String) =
            templateCatalog("source", 0, mapOf("model/forms/test.yaml" to yaml.toByteArray())).issues

        "the same documents without the odd character are read" {
            listOf("a: \"xy\"", "a: 'xy'", "a: b", "k:\n  - b", "a: 1\n\nb: 2").forEach {
                issues(it) shouldBe emptyList()
            }
        }

        listOf(
            "a DEL in double quotes" to "a: \"x${del}y\"",
            "a DEL in single quotes" to "a: 'x${del}y'",
            "a tab after a colon" to "a:${tab}b",
            "a tab after a dash" to "k:\n  -${tab}b",
            "a tab alone on a line" to "a: 1\n${tab}\nb: 2",
        ).forEach { (name, yaml) ->
            "the template reader refuses $name" {
                issues(yaml) shouldNotBe emptyList<String>()
            }
        }
    })
