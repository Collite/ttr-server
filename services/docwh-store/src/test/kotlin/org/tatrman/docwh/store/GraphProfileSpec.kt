// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store

import com.typesafe.config.ConfigFactory
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.tatrman.docwh.store.adapters.age.AgeGraphAdapter
import org.tatrman.docwh.store.adapters.age.AgeSession
import org.tatrman.docwh.store.adapters.exposed.ExposedGraphAdapter
import org.tatrman.docwh.store.bench.GraphArm

/**
 * `docwh.store.storage.graph = age | adjacency` picks the postgres-profile graph plane,
 * and with it the pool's per-connection preamble.
 */
class GraphProfileSpec :
    StringSpec({
        "absent key → adjacency" {
            CorpusStores.graphOf(ConfigFactory.empty()).shouldBeInstanceOf<ExposedGraphAdapter>()
        }
        "the shipped application.conf stays on adjacency" {
            CorpusStores.graphOf(ConfigFactory.load()).shouldBeInstanceOf<ExposedGraphAdapter>()
        }
        "age → the AGE adapter" {
            CorpusStores
                .graphOf(ConfigFactory.parseString("docwh.store.storage.graph = age"))
                .shouldBeInstanceOf<AgeGraphAdapter>()
        }
        "age without a load-library key → the pool sets the search path and JIT off" {
            CorpusStores.connectionInitSqlOf(ConfigFactory.parseString("docwh.store.storage.graph = age")) shouldBe
                "${AgeSession.SEARCH_PATH}; SET jit = off"
        }
        "age with load-library = true → LOAD 'age' ahead of the search path, one per-connection preamble" {
            CorpusStores.connectionInitSqlOf(
                ConfigFactory.parseString(
                    "docwh.store.storage.graph = age\ndocwh.store.storage.age.load-library = true",
                ),
            ) shouldBe "LOAD 'age'; ${AgeSession.SEARCH_PATH}; SET jit = off"
        }
        "adjacency → no per-connection preamble (the shipped application.conf included)" {
            CorpusStores.connectionInitSqlOf(ConfigFactory.empty()) shouldBe null
            CorpusStores.connectionInitSqlOf(ConfigFactory.load()) shouldBe null
            ConfigFactory.load().getBoolean("docwh.store.storage.age.load-library") shouldBe false
        }
        "the wired arm is reported as it is (a benchmark report names it)" {
            CorpusStores.memory(ConfigFactory.empty()).graphArm shouldBe GraphArm.MEMORY
        }
        "anything else is refused" {
            shouldThrow<IllegalArgumentException> {
                CorpusStores.graphOf(ConfigFactory.parseString("docwh.store.storage.graph = neo4j"))
            }
            shouldThrow<IllegalArgumentException> {
                CorpusStores.connectionInitSqlOf(ConfigFactory.parseString("docwh.store.storage.graph = neo4j"))
            }
        }
    })
