// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.tatrman.automation.api.AutomationException
import org.tatrman.automation.api.ErrorCode
import org.tatrman.automation.bundle.ManifestColumn
import org.tatrman.automation.bundle.WorkflowBundles
import org.tatrman.automation.identity.Caller
import org.tatrman.automation.identity.RunAsRef
import org.tatrman.automation.identity.RunIdentity
import org.tatrman.automation.identity.TokenKind
import org.tatrman.automation.runner.ArrowTables
import org.tatrman.automation.runner.BoundValue
import org.tatrman.automation.runner.Door
import org.tatrman.automation.runner.DoorQuery
import org.tatrman.automation.runner.DoorRead
import org.tatrman.automation.runner.QueryAnswer
import org.tatrman.automation.runner.ReadResult
import org.tatrman.automation.runner.Table
import org.tatrman.automation.staging.BoundedStagingStore
import org.tatrman.automation.staging.LocalStagingStore
import java.math.BigDecimal
import java.nio.file.Files
import java.time.Duration
import java.util.UUID

/** One send of a call that reads, with a query of the compiled model, up to the staged set. */
class QueryCallSpec :
    StringSpec({
        val bundle = WorkflowBundles.load(WorkflowBundles.compiled())
        val operation = checkNotNull(bundle.operation("read_blocks_of_order"))
        val step =
            bundle.pieces
                .getValue("release_order")
                .steps
                .first { it.name == "blocks" }
        val run = UUID.randomUUID()
        val caller = Caller("svc", "svc", emptySet(), TokenKind.SERVICE, "")
        val scope = CallScope(run, "hero", RunIdentity(caller, RunAsRef.Caller, "svc", credential = null))
        val order = mapOf("order_number" to BoundValue("int", 44442L))
        val columns = listOf(ManifestColumn("block_type", "text"), ManifestColumn("block_id", "int"))
        val blocks = Table(columns, listOf(listOf("payment", 1L), listOf("stock", 2L)))
        val local = LocalStagingStore(Files.createTempDirectory("query-call"))

        fun send(
            door: Asked,
            attempt: Int = 1,
            routes: Set<String> = setOf("hero/erp", "hero/automation", "other/erp"),
            maxBytes: Long = 1_000_000,
            inputs: Map<String, BoundValue> = order,
        ) = QueryCall(door, routes, BoundedStagingStore(local, maxBytes), 100)
            .send(bundle, operation, step, scope, inputs, attempt, Duration.ofSeconds(7))

        fun Sent.message() = ((this as Sent.Final).answer as StepAnswer.Failed).message

        "the query of the operation goes to the door with the step's values, as the run's identity" {
            val door = Asked { answer(blocks) }
            send(door)
            val asked = door.asked.single()
            asked.sql shouldBe
                "select block_id, block_type from erp.order_block where order_number = {order_number} and state = 'active'"
            asked.bindings shouldBe order
            listOf(asked.run, asked.label, asked.world, asked.storage) shouldBe listOf(run, "blocks", "hero", "erp")
            asked.identity shouldBe scope.identity
            asked.modelFp shouldBe bundle.modelFp
            asked.limit to asked.timeout shouldBe (100 to Duration.ofSeconds(7))
        }

        "the set is staged with the declared columns, and the answer has its reference and its count" {
            val answer = (send(Asked { answer(blocks) }, attempt = 2) as Sent.Final).answer as StepAnswer.Done
            val output = answer.output!!
            output.text("ref") shouldBe "runs/$run/steps/blocks.2.arrow"
            output.text("rows") shouldBe "2"
            ArrowTables.decode(listOf(local.get(output.text("ref")))) shouldBe
                Table(columns.reversed(), listOf(listOf(1L, "payment"), listOf(2L, "stock")))
        }

        "an empty set is a set, and a later send may read other rows" {
            for ((attempt, rows) in listOf(3 to emptyList(), 4 to blocks.rows)) {
                val answer = (send(Asked { answer(Table(columns, rows)) }, attempt) as Sent.Final).answer
                (answer as StepAnswer.Done).output!!.text("rows") shouldBe "${rows.size}"
            }
        }

        "a set that was cut, or is larger than staging takes, fails the step by its name" {
            send(Asked { answer(blocks, cut = true) }).message() shouldBe
                "the step blocks: its answer was cut: a set of more than 100 rows (query.maxLimit) cannot be read"
            val large = send(Asked { answer(blocks) }, attempt = 5, maxBytes = 10).message()
            large.replace(Regex("has [0-9]+ bytes"), "has n bytes") shouldBe
                "the answer of the step blocks cannot be staged: it has n bytes, and at most 10 are allowed"
        }

        "a column that is missing or of another type fails the step by its name" {
            val other = Table(listOf(columns[0], ManifestColumn("block_id", "text")), emptyList())
            send(Asked { answer(Table(columns.take(1), emptyList())) }).message() shouldBe
                "the step blocks: its answer has no column block_id"
            send(Asked { answer(other) }).message() shouldBe
                "the step blocks: its answer has the column block_id as text, which is not what is declared"
        }

        "only what may pass is worth another send" {
            for ((code, again) in listOf(
                "UNAVAILABLE" to true,
                "ABORTED" to true,
                "deadline-exceeded" to true,
                "PERMISSION_DENIED" to false,
                "identity-unmapped" to false,
                "invalid-result" to false,
            )) {
                val answer = StepAnswer.Failed("the step blocks was not answered: $code: no")
                withClue(code) {
                    send(Asked { refuse(code) }) shouldBe if (again) Sent.Again(answer) else Sent.Final(answer)
                }
            }
        }

        "a world with no storage of its own, or with two, is no guess" {
            for (routes in listOf(setOf("hero/automation", "other/erp"), setOf("hero/erp", "hero/dwh"))) {
                val door = Asked { answer(blocks) }
                val names = routes.filter { it.startsWith("hero/") }.map { it.substringAfter('/') }.sorted()
                send(door, routes = routes).message() shouldBe
                    "the step blocks: which storage to read is not clear: the world hero routes $names"
                door.asked shouldBe emptyList()
            }
        }

        "a decimal that the door would change is not sent" {
            val door = Asked { answer(blocks) }
            send(door, 6, inputs = mapOf("order_number" to BoundValue("decimal", BigDecimal("1234567.89"))))
            door.asked.size shouldBe 1
            val long = mapOf("order_number" to BoundValue("decimal", BigDecimal("12345678901234567.89")))
            send(door, 7, inputs = long).message() shouldBe
                "the step blocks: the argument order_number, 12345678901234567.89, has more digits than a query can be given"
            door.asked.size shouldBe 1
        }
    })

private class Asked(
    private val answer: () -> QueryAnswer,
) : Door {
    val asked = mutableListOf<DoorQuery>()

    override suspend fun read(read: DoorRead): ReadResult = error("not asked")

    override suspend fun query(query: DoorQuery): QueryAnswer {
        asked += query
        return answer()
    }
}

private fun answer(
    table: Table,
    cut: Boolean = false,
) = QueryAnswer(table, cut, emptySet(), "hero_world")

private fun refuse(code: String): Nothing =
    throw AutomationException(ErrorCode.DOOR_REFUSED, "no", buildJsonObject { put("code", code) })

private fun kotlinx.serialization.json.JsonObject.text(name: String) = (getValue(name) as JsonPrimitive).content
