// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.concepts

import com.github.tomakehurst.wiremock.WireMockServer
import com.github.tomakehurst.wiremock.client.WireMock.absent
import com.github.tomakehurst.wiremock.client.WireMock.aResponse
import com.github.tomakehurst.wiremock.client.WireMock.equalTo
import com.github.tomakehurst.wiremock.client.WireMock.get
import com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo
import com.github.tomakehurst.wiremock.core.WireMockConfiguration
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import org.tatrman.docwh.store.corpus.ConceptStatus

/**
 * The metadata concept source against metadata's `GET /v1/cn/concepts` as the concept source contract spells it (the endpoint
 * does not exist yet, so a WireMock stands in): paged by `next_page`, the first page naming the snapshot and every
 * later page pinned to it, candidates as `CONCEPT_CANDIDATE`, `is_a`/`involves` carried.
 */
class MetadataConceptSourceSpec :
    FunSpec({
        val wm = WireMockServer(WireMockConfiguration.options().bindAddress("127.0.0.1").dynamicPort())
        beforeSpec { wm.start() }
        afterSpec { wm.stop() }
        beforeTest { wm.resetAll() }

        fun source() = MetadataConceptSource(HttpClient(CIO), "http://localhost:${wm.port()}/")

        fun page(
            snapshot: String?,
            page: String?,
            body: String,
            status: Int = 200,
        ) {
            wm.stubFor(
                get(urlPathEqualTo("/v1/cn/concepts"))
                    .withQueryParam("snapshot", snapshot?.let(::equalTo) ?: absent())
                    .withQueryParam("page", page?.let(::equalTo) ?: absent())
                    .willReturn(
                        aResponse().withStatus(status).withHeader("Content-Type", "application/json").withBody(body),
                    ),
            )
        }

        test("two pages, the second pinned to the snapshot the first named") {
            page(
                null,
                null,
                """{"snapshot_id":"snap-7","concepts":[{"qname":"cn.Review","kind":"event",
                   "labels":{"cs":"Recenze produktu","en":"Product review"},"status":"promoted",
                   "involves":["cn.Customer","cn.Item"]}],"next_page":"p2"}""",
            )
            page(
                "snap-7",
                "p2",
                """{"snapshot_id":"snap-7","concepts":[{"qname":"cn.NegativeReview","kind":"phase",
                   "labels":{"en":"Negative review"},"status":"promoted","is_a":["cn.Review"]},
                   {"qname":"candidate:41","kind":"phase","labels":{"cs":"Zpožděná recenze"},"status":"candidate"}]}""",
            )
            val snap = source().snapshot()
            snap.snapshotId shouldBe "snap-7"
            snap.concepts.map { it.qname } shouldBe listOf("cn.Review", "cn.NegativeReview", "candidate:41")
            snap.concepts[0].labels shouldBe mapOf("cs" to "Recenze produktu", "en" to "Product review")
            snap.concepts[0].involves shouldBe listOf("cn.Customer", "cn.Item")
            snap.concepts[1].isA shouldBe listOf("cn.Review")
            snap.concepts[2].status shouldBe ConceptStatus.CANDIDATE
        }

        test("an asked snapshot is requested by id; serving another one is refused") {
            page("snap-9", null, """{"snapshot_id":"snap-9","concepts":[]}""")
            source().snapshot("snap-9").snapshotId shouldBe "snap-9"
            page("snap-8", null, """{"snapshot_id":"snap-9","concepts":[]}""")
            shouldThrow<ConceptSourceException> { source().snapshot("snap-8") }.message shouldContain "not snap-8"
        }

        test("an error status and an undecodable page are ConceptSourceException") {
            page(null, null, """{"error":"nope"}""", status = 503)
            shouldThrow<ConceptSourceException> { source().snapshot() }.message shouldContain "503"
            wm.resetAll()
            page(null, null, """not json""")
            shouldThrow<ConceptSourceException> { source().snapshot() }.message shouldContain "does not decode"
        }
    })
