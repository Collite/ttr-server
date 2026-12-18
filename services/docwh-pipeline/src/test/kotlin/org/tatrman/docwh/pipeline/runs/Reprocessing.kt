// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.pipeline.runs

import io.kotest.matchers.shouldBe
import org.tatrman.docwh.pipeline.Harness
import org.tatrman.docwh.pipeline.Registrations
import org.tatrman.docwh.pipeline.manifest.Pack
import org.tatrman.docwh.pipeline.manifest.PackLoader
import org.tatrman.docwh.pipeline.manifest.TestPack
import org.tatrman.docwh.pipeline.manifest.TestPack.edit
import org.tatrman.docwh.pipeline.v1.Asset
import org.tatrman.docwh.pipeline.v1.PlanStatus
import java.nio.file.Path

/** The reprocessing scenarios over the PX pack: a pack reload is a second [Harness] on the first one's state. */
object Reprocessing {
    /** The PX pack with `chunk-recursive` at version 2, and a cost bound so the estimate has a number to sum. */
    val chunkV2: Pack by lazy { PackLoader.load(chunkV2Root()) }

    /** A copy of the PX pack with [chunkV2]'s edit, to edit further. */
    fun chunkV2Root(): Path =
        TestPack.copy().edit("processors/chunk-recursive.yaml") {
            it
                .replace("version: 1", "version: 2")
                .replace(
                    "budget: { timeout_s: 30, retries: 2 }",
                    "budget: { max_cost_per_run_usd: 0.01, timeout_s: 30, retries: 2 }",
                )
        }

    /** The PX pack with [family] at version 2. */
    fun bumped(family: String): Pack =
        PackLoader.load(TestPack.copy().edit("processors/$family.yaml") { it.replace("version: 1", "version: 2") })

    /** sheet-001 and sheet-002 (mini-rag) and, with [third], sheet-001's bytes as a third document — run to the end. */
    fun sheets(
        h: Harness,
        third: Boolean = false,
    ): List<Asset> {
        val assets =
            listOfNotNull(
                h.register(Registrations.of("sheet-001.en")),
                h.register(Registrations.of("sheet-002.cs")),
                if (third) {
                    h.register(
                        Registrations.of("sheet-001.en") {
                            document = document.toBuilder().setDocumentId("sheet:HL-1001:de").build()
                        },
                    )
                } else {
                    null
                },
            )
        h.runToEnd()
        assets.forEach { h.plan(it.planId).status shouldBe PlanStatus.PLAN_COMPLETE }
        return assets
    }
}
