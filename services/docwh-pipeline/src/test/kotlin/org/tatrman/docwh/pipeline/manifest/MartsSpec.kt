// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.pipeline.manifest

import org.tatrman.dx.protocol.PackYaml

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import kotlinx.serialization.json.JsonObject
import org.tatrman.docwh.pipeline.manifest.TestPack.edit

/**
 * `marts.yaml` is read strictly: what the pipeline creates in the warehouse is what it says.
 * a profile the store would refuse, and a `chunking` no embed step embeds, are refused at pack load;
 * only an embed family that writes live vectors counts; N11 — a null is absent, the hint quotes the value.
 */
class MartsSpec :
    StringSpec({
        val fed =
            TestPack.pack.feeds.values
                .flatMap { g -> g.processors.map { it.family } }
                .toSet()

        fun marts(yaml: String) = Marts.of(PackYaml.read(yaml) as JsonObject, TestPack.pack.processors, fed)

        fun refusal(yaml: String) =
            shouldThrow<PackRefusedException> { marts(yaml) }.also {
                it.slug shouldBe
                    "marts/invalid"
            }

        "a mart without roles or a profile is owner-only with the store's defaults" {
            marts("version: 1\nmarts:\n  m1: {description: d}\n").single().let {
                it.visibilityRoles shouldBe emptyList()
                it.profile.chunking shouldBe ""
                it.profile.hasK() shouldBe false
            }
        }

        "an unknown key, a profile key the proto lacks, a bad id, a blank role and version 2 are refused" {
            refusal("marts:\n  m1: {roles: [x]}\n").detail shouldContain "unknown key 'roles'"
            refusal("marts:\n  m1: {retrieval_profile: {top_k: 8}}\n").detail shouldContain "m1: retrieval_profile"
            refusal("marts:\n  Hartland_Public: {}\n").detail shouldContain "lowercase words"
            refusal("marts:\n  m1: {visibility_roles: ['']}\n").detail shouldContain "blank entry"
            refusal("version: 2\nmarts: {}\n").detail shouldContain "version must be 1"
        }

        "chunking must be a chunk family an embed step embeds; absent is the store's chunk-recursive" {
            fun chunking(family: String) = "marts:\n  m1: {retrieval_profile: {chunking: $family}}\n"
            refusal(chunking("chunk-nope")).detail shouldContain "chunking chunk-nope is not a chunk family of the pack"
            refusal(chunking("chunk-sentence")).detail shouldContain
                "m1: chunking chunk-sentence has no embed step (embed families embed: chunk-recursive; a retired"
            refusal(chunking("embed-chunks")).detail shouldContain "is not a chunk family"
            marts(chunking("chunk-recursive")).single().profile.chunking shouldBe "chunk-recursive"
            marts("marts:\n  m1: {}\n").single().profile.chunking shouldBe ""
        }

        "only a planned, fed, live embed family reading chunks counts; no producer reads them all" {
            fun load(edit: (java.nio.file.Path) -> java.nio.file.Path) = PackLoader.load(edit(TestPack.copy()))

            fun refused(edit: (java.nio.file.Path) -> java.nio.file.Path) =
                shouldThrow<PackRefusedException> { load(edit) }.also {
                    it.slug shouldBe "marts/invalid"
                    it.detail shouldContain "hartland-public: chunking chunk-recursive has no embed step"
                }
            val embed = "processors/embed-chunks.yaml"
            refused { it.edit(embed) { y -> y.replace("role: primary", "role: retired") } }
            refused { it.edit(embed) { y -> y.replace("role: primary", "role: mentor") } }
            refused { it.edit(embed) { y -> y.replace("role: primary", "role: auditor") } }
            refused { it.edit(embed) { y -> y.replace("what: [chunks, pages]", "what: [pages]") } }
            // named by no feed (both feeds drop it)
            refused {
                it.edit(
                    "pack.yaml",
                ) { y -> y.replace(", embed-chunks]", "]").replace("    - embed-chunks\n", "") }
            }
            // what: [chunks] with no chunks block embeds every producer's chunks: it reads chunk-recursive's
            load { it.edit(embed) { y -> y.replace("  chunks: { producer: chunk-recursive }\n", "") } }
                .marts
                .map { it.id } shouldBe listOf("hartland-public", "hartland-claims")
        }

        "what the store's profile PUT refuses is refused here — unquoted off, k, graph_hops, mmr λ" {
            fun profile(body: String) = "marts:\n  m1: {retrieval_profile: {$body}}\n"
            refusal(profile("mmr: off")).detail shouldContain
                "m1: retrieval_profile.mmr must be a string, was false: YAML reads an unquoted off, on, yes or no as " +
                "a boolean: quote it (\"off\")"
            refusal(profile("rerank: off")).detail shouldContain "retrieval_profile.rerank must be a string"
            // The hint quotes the value given; a YAML null is absent
            refusal(profile("mmr: 0.5")).detail shouldContain
                "retrieval_profile.mmr must be a string, was 0.5: quote it: \"0.5\""
            refusal(profile("chunking: 123")).detail shouldContain
                "chunking must be a string, was 123: quote it: \"123\""
            marts(profile("mmr: ~, rerank: null, chunking: ~")).single().profile.let {
                it.mmr shouldBe ""
                it.rerank shouldBe ""
                it.chunking shouldBe ""
            }
            refusal(profile("k: 0")).detail shouldContain "retrieval_profile.k must be in 1..50, was 0"
            refusal(profile("k: 51")).detail shouldContain "k must be in 1..50"
            refusal(profile("graph_hops: 4")).detail shouldContain "retrieval_profile.graph_hops must be in 0..3, was 4"
            refusal(profile("mmr: '1.5'")).detail shouldContain "mmr λ must be in [0, 1], was 1.5"
            refusal(profile("mmr: 'some'")).detail shouldContain "mmr must be \"off\" or a number in [0, 1]"
            refusal(profile("weights: {graph: -0.1}")).detail shouldContain "weights must be ≥ 0"
            marts(profile("mmr: 'off', rerank: 'off', k: 50, graph_hops: 0")).single().profile.let {
                it.mmr shouldBe "off"
                it.k shouldBe 50
            }
            marts(profile("mmr: '0.5'")).single().profile.mmr shouldBe "0.5"
            // the pack's own marts.yaml still loads
            TestPack.pack.marts.map { it.id } shouldBe listOf("hartland-public", "hartland-claims")
        }
    })
