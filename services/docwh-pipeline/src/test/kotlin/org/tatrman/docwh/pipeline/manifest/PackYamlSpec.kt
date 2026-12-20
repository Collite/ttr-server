// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.pipeline.manifest

import org.tatrman.dx.protocol.PackYaml

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import kotlinx.serialization.json.Json

/**
 * Authored YAML is typed as docproc's PyYAML `safe_load` types it (YAML 1.1), so both hosts validate one
 * document; what PyYAML would turn into something that is not JSON, or keep by accident, is refused here.
 */
class PackYamlSpec :
    StringSpec({
        fun json(yaml: String) = PackYaml.read(yaml)

        fun expect(
            yaml: String,
            asJson: String,
        ) = json(yaml) shouldBe Json.parseToJsonElement(asJson)

        "scalars take PyYAML's types: a float needs a dot and a signed exponent" {
            expect("a: 1e3", """{"a":"1e3"}""")
            expect("a: 1.5e+3", """{"a":1500.0}""")
            expect("a: 1.0", """{"a":1.0}""")
            expect("a: .5", """{"a":0.5}""")
            expect("a: 1_000", """{"a":1000}""")
        }

        "YAML 1.1 booleans, octal and hex, as PyYAML reads them" {
            expect("a: on\nb: Off\nc: yes\nd: NO", """{"a":true,"b":false,"c":true,"d":false}""")
            expect("a: 010\nb: 0x1F\nc: 0b101", """{"a":8,"b":31,"c":5}""")
            expect("a: 1:30", """{"a":90}""")
        }

        "quoting keeps a string, ~ and an empty value are null, an alias is its value" {
            expect("a: \"1\"\nb: 'true'\nc: ~\nd:", """{"a":"1","b":"true","c":null,"d":null}""")
            expect("a: &x [1, 2]\nb: *x", """{"a":[1,2],"b":[1,2]}""")
        }

        "what is not JSON, or a duplicate key, is refused" {
            shouldThrow<PackYaml.YamlReadException> { json("a: 1\na: 2") }.message!! shouldContain "duplicate"
            shouldThrow<PackYaml.YamlReadException> { json("a: 2026-10-31") }.message!! shouldContain "date"
            shouldThrow<PackYaml.YamlReadException> { json("a: .nan") }
            shouldThrow<PackYaml.YamlReadException> { json("a: .inf") }
            shouldThrow<PackYaml.YamlReadException> { json("1: x") }.message!! shouldContain "not a string"
            shouldThrow<PackYaml.YamlReadException> { json("a: !!set {x: null}") }
            shouldThrow<PackYaml.YamlReadException> { json("a: [") }
            shouldThrow<PackYaml.YamlReadException> { json("a: 1\n---\nb: 2") }
        }

        "an !!omap tag is refused — SnakeYAML would read an object where PyYAML reads a list of pairs" {
            shouldThrow<PackYaml.YamlReadException> { json("a: !!omap [ {x: 1} ]") }.message!! shouldContain
                "!!omap is not JSON"
        }

        // Holds the snakeyaml pin: PyYAML refuses this, and so does SnakeYAML 2.5.
        // SnakeYAML 2.6 and later read it as a list.
        "a tab inside a flow list is refused, as PyYAML refuses it" {
            shouldThrow<PackYaml.YamlReadException> { json("a: [1,\t2]") }.message!! shouldContain "TAB"
        }
    })
