// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.writer

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import kotlinx.serialization.json.*
import org.tatrman.automation.apply.ApplyPlanner
import org.tatrman.automation.apply.ApplyRow
import org.tatrman.automation.apply.PlanSource
import org.tatrman.automation.apply.PreviewPlan
import org.tatrman.automation.bundle.ManifestVerdictSchema
import java.time.Clock
import java.util.UUID

/** review-303 F2 (a current pair settles as a unit) and F4 (the digest keeps a number apart from a string). */
class RowIdentitySpec :
    StringSpec({
        val key = buildJsonObject { put("order_number", "4711") }
        val current = "er.entity.release_order_verdict_current"

        "review-303 F4: the digest tells the number 100 from the string \"100\"; numbers compare by value" {
            fun digest(text: String) = RowIdentity.digest(Json.parseToJsonElement(text))
            digest("""{"a":100}""") shouldNotBe digest("""{"a":"100"}""")
            digest("""{"a":100}""") shouldBe digest("""{"a":1.00E2}""")
            digest("""{"a":100}""") shouldBe digest("""{"a":100.0}""")
            digest("""{"a":true}""") shouldNotBe digest("""{"a":"true"}""")
        }

        "review-303 F2: a change of one route's current row changes the identity of the delete and of every insert" {
            val planner = ApplyPlanner(Clock.systemUTC())
            val source =
                PlanSource(
                    ManifestVerdictSchema(
                        "release_order_verdict",
                        detail = "release_order_verdict_detail",
                        current = "release_order_verdict_current",
                    ),
                    emptyMap(),
                    "automation_db",
                )

            fun plan(holdReason: String): List<ApplyRow> {
                fun verdict(
                    seq: Int,
                    route: String,
                    reason: String,
                ) = ApplyRow(
                    seq,
                    "er.entity.release_order_verdict",
                    "insert",
                    key,
                    row =
                        JsonObject(
                            key +
                                mapOf(
                                    "run" to JsonPrimitive(UUID.randomUUID().toString()),
                                    "route" to JsonPrimitive(route),
                                    "verdict_reason" to JsonPrimitive(reason),
                                ),
                        ),
                )
                return planner
                    .plan(
                        PreviewPlan(
                            "b",
                            "r",
                            listOf(verdict(1, "hold_sales", holdReason), verdict(2, "release", "R")),
                            emptyList(),
                            source = source,
                            candidateKeys = listOf(key),
                        ),
                    ).rows
                    .filter { it.entity == current }
            }
            val before = plan("A")
            val after = plan("A2")
            before.map { it.op } shouldBe listOf("delete", "insert", "insert")
            // The run's own `run` is not counted: the same plan twice has the same identities.
            plan("A").map(RowIdentity::of) shouldBe before.map(RowIdentity::of)
            // The release row did not change, yet its identity did — it is resent with the delete that clears it.
            before.zip(after).forEach { (b, a) -> RowIdentity.of(a) shouldNotBe RowIdentity.of(b) }
            // Two inserts of one key keep apart by route.
            before.drop(1).map { it.settle!!.key["automation:route"] } shouldBe
                listOf(JsonPrimitive("hold_sales"), JsonPrimitive("release"))
        }
    })
