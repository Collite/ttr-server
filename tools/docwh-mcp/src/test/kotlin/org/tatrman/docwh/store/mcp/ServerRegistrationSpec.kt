// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.mcp

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import org.tatrman.capabilities.v1.Capability

class ServerRegistrationSpec :
    StringSpec({
        "the Server client receives each library tool once and advertises the configured endpoint" {
            val names =
                setOf(
                    "createNotebook",
                    "findSimilar",
                    "getAnnotation",
                    "getConcept",
                    "getContext",
                    "getPage",
                    "getSource",
                    "getUnit",
                    "listAnnotations",
                    "listNotebooks",
                    "listPages",
                    "listSources",
                    "search",
                    "traverse",
                )
            val address = "http://docwh-mcp.example.invalid:7262"
            val capabilities: List<Capability> = ManifestLoader(address).loadAll()
            capabilities.map { it.tool.capabilityId }.sorted() shouldBe names.map { "library.$it:v1" }.sorted()
            capabilities.forEach { it.tool.serviceEndpoint shouldBe address }
            ManifestLoader().loadAll().forEach { it.tool.serviceEndpoint shouldBe "http://docwh-mcp:7262" }
        }
    })
