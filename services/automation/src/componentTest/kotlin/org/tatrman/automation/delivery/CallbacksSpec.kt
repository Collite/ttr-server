// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.delivery

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.doubles.plusOrMinus
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import java.net.InetAddress
import java.net.ServerSocket
import java.time.Duration
import java.util.Base64
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.slf4j.LoggerFactory
import org.tatrman.automation.bundle.WorkflowBundles
import org.tatrman.automation.config.CallbacksConfig
import org.tatrman.automation.workflow.FailureCode
import org.tatrman.automation.workflow.PROCESS_KEY
import org.tatrman.automation.workflow.Refusal
import org.tatrman.automation.workflow.RunRequest
import org.tatrman.automation.workflow.StandIns
import org.tatrman.automation.workflow.Step
import org.tatrman.automation.workflow.StepAnswer
import org.tatrman.automation.workflow.VerdictRow
import org.tatrman.automation.workflow.Verdicts
import org.tatrman.automation.workflow.WORKFLOW
import org.tatrman.automation.workflow.Workflow
import org.tatrman.automation.workflow.WorkflowRig
import org.tatrman.automation.workflow.Workflows
import org.tatrman.automation.workflow.await
import org.tatrman.automation.workflow.body
import org.tatrman.automation.workflow.read
import org.tatrman.automation.workflow.text
import org.tatrman.ttr.metadata.model.QualifiedName
import org.tatrman.ttr.metadata.model.WorldClient

/** The results that a client is sent, from the sealing to the receiver, on the real ledger and against a real receiver. */
class CallbacksSpec :
    StringSpec({
        "a run with a callback leaves one row, however it ends, and a run without one leaves none" {
            val refused =
                Verdicts(
                    "order_block",
                    listOf(verdict(1, "release", null), verdict(2, null, Refusal("no_row", listOf("block_state")))),
                )
            val ends =
                mapOf(
                    "done" to read(),
                    "partial" to read { StepAnswer.Done(verdicts = refused) },
                    "failed" to read { StepAnswer.Failed("it broke", FailureCode.OWN) },
                )
            for ((status, step) in ends) {
                WorkflowRig.rig(StandIns(linkedMapOf("look" to step))) { rig ->
                    val run = rig.asked("r")
                    rig.sealed(run).text("status") shouldBe status
                    val quiet = rig.request("without")
                    rig.sealed(quiet)
                    withClue(status) { rig.outbox() shouldContainExactly listOf("$run pending 0") }

                    // The end that comes second changes nothing.
                    Sealing(rig.db).seal(run, null, null)
                    rig.outbox() shouldHaveSize 1
                }
            }
        }

        "a cancelled run, one past its deadline, and one that ends while it starts leave their row too" {
            val gate = CountDownLatch(1)
            val slow =
                read {
                    gate.await()
                    StepAnswer.Done()
                }
            WorkflowRig.rig(StandIns(linkedMapOf("look" to slow, "tail" to read()))) { rig ->
                try {
                    val cancelled = rig.asked("cancelled")
                    rig.cancel(cancelled)
                    val late = rig.asked("late")
                    await("both are in their step") { rig.journal(late).firstOrNull() }
                    rig.due(late)
                    rig.sealed(late).kind() shouldBe "deadline"
                    gate.countDown()
                    rig.sealed(cancelled).kind() shouldBe "cancelled"
                    rig.outbox().sorted() shouldContainExactly
                        listOf("$cancelled pending 0", "$late pending 0").sorted()
                } finally {
                    gate.countDown()
                }
            }
            WorkflowRig.rig(NoStep) { rig ->
                val run = rig.asked("r")
                rig.result(run)?.text("status") shouldBe "done"
                rig.outbox() shouldContainExactly listOf("$run pending 0")
            }
        }

        "a webhook is sent the stored result, with the correlation, the run and the delivery" {
            delivering(webhook()) { rig, receiver ->
                val run = rig.asked("r", receiver.address, "order \"1\"")
                val stored = rig.sealed(run)
                rig.delivered(run)
                val sent = receiver.got.single()
                sent.method shouldBe "POST"
                sent.path shouldBe "/back"
                sent.headers["content-type"] shouldBe "application/json"
                sent.headers["x-ttr-run-id"] shouldBe "$run"
                sent.headers["authorization"] shouldBe null
                sent.delivery shouldBe
                    rig.rows("SELECT id::text FROM automation.outbox") { it.getString(1) }.single()
                sent.json() shouldBe JsonObject(stored + ("correlation" to JsonPrimitive("order \"1\"")))
                val text = rig.rows("SELECT result::text FROM automation.runs WHERE id = ?", run) { it.getString(1) }
                sent.body.endsWith(text.single().drop(1)) shouldBe true
                rig.protocol(run, "addendum") shouldContainExactly
                    listOf(
                        Json
                            .parseToJsonElement(
                                """{"what": "callback", "delivery": "${sent.delivery}", "attempt": 1,
                                    "format": "webhook", "state": "delivered", "status": 204}""",
                            ).jsonObject,
                    )
            }
        }

        "without a correlation a webhook is sent the stored text as it is, and a dry run says that it was one" {
            delivering(webhook()) { rig, receiver ->
                val run = rig.asked("r", receiver.address, correlation = null, dry = true)
                rig.sealed(run)
                rig.delivered(run)
                val sent = receiver.got.single()
                sent.body shouldBe
                    rig.rows("SELECT result::text FROM automation.runs") { it.getString(1) }.single()
                sent.json()["dryRun"] shouldBe JsonPrimitive(true)
            }
        }

        "a process is sent a message for the instance or the business key, with the result as text" {
            for ((by, field) in listOf(
                null to "processInstanceId",
                "process_instance" to "processInstanceId",
                "business_key" to "businessKey",
            )) {
                delivering(camunda(by)) { rig, receiver ->
                    receiver.answers(400, 200)
                    val run = rig.asked("r", receiver.address, "p-1")
                    val stored = rig.sealed(run)
                    rig.failedOnce(run) shouldBe "the receiver answered 400"
                    rig.dueNow()
                    rig.delivered(run)
                    receiver.got.map { it.path } shouldContainExactly listOf("/back/message", "/back/message")
                    val sent = receiver.got.last().json()
                    withClue("$by") {
                        sent.keys shouldBe setOf("messageName", field, "processVariables")
                        sent.text("messageName") shouldBe "ttr_result"
                        sent.text(field) shouldBe "p-1"
                    }
                    val variables = sent.getValue("processVariables").jsonObject
                    variables.keys shouldBe setOf("ttr_run_id", "ttr_status", "ttr_result")
                    variables.getValue("ttr_run_id") shouldBe variable("$run", "String")
                    variables.getValue("ttr_status") shouldBe variable("done", "String")
                    val result = variables.getValue("ttr_result").jsonObject
                    result.text("type") shouldBe "Json"
                    Json.parseToJsonElement(result.text("value")) shouldBe
                        JsonObject(stored + ("correlation" to JsonPrimitive("p-1")))
                }
            }
        }

        "whatever fails is tried again with the same delivery, and what came back is told in our own words" {
            val failures =
                mapOf(
                    400 to "the receiver answered 400",
                    500 to "the receiver answered 500",
                    302 to "the receiver answered 302; a redirect is not followed",
                    Receiver.SILENCE to "no answer within 1 s",
                )
            for ((status, why) in failures) {
                delivering(webhook()) { rig, receiver ->
                    receiver.answers(status, 200)
                    val run = rig.asked("r", receiver.address)
                    rig.sealed(run)
                    withClue(why) { rig.failedOnce(run) shouldBe why }
                    rig.dueNow()
                    rig.delivered(run)
                    // Neither the place of the redirect nor any other was asked.
                    receiver.got.map { it.path } shouldContainExactly listOf("/back", "/back")
                    receiver.got.map { it.delivery }.distinct() shouldHaveSize 1
                    rig.protocol(run, "addendum").map { it.text("state") } shouldContainExactly
                        listOf("pending", "delivered")
                    rig.everything() shouldNotContain Receiver.MARKED
                }
            }
        }

        "a receiver that is not there is tried again" {
            val free = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { it.localPort }
            delivering(webhook("http://127.0.0.1:$free")) { rig, _ ->
                val run = rig.asked("r", "http://127.0.0.1:$free/back")
                rig.sealed(run)
                rig.failedOnce(run) shouldBe "no answer: ConnectException"
            }
        }

        "the pauses double from 5 s to 15 minutes, and after the window the result is given up unsent" {
            delivering(webhook()) { rig, receiver ->
                receiver.answers(500)
                val run = rig.asked("r", receiver.address)
                rig.sealed(run)
                for ((attempt, pause) in listOf(5, 10, 20, 40, 80, 160, 320, 640, 900, 900).withIndex()) {
                    rig.attempted(run, attempt + 1)
                    val left =
                        rig.rows("SELECT extract(epoch FROM next_at - clock_timestamp()) FROM automation.outbox") {
                            it.getDouble(1)
                        }
                    withClue("after attempt ${attempt + 1}: $left") {
                        (left.single() in pause - 4.0..pause.toDouble()) shouldBe true
                    }
                    rig.dueNow()
                }
                rig.attempted(run, 11)
                val sends = receiver.got.size
                rig.sealedBefore(Duration.ofHours(24))
                rig.state(run, "undelivered") shouldBe "its time is over: the receiver answered 500"
                receiver.got.size shouldBe sends
                rig.protocol(run, "addendum").last().text("state") shouldBe "undelivered"
            }
        }

        "a result whose window ended while no replica ran has one attempt all the same" {
            for ((status, state) in listOf(204 to "delivered 1", 500 to "undelivered 1")) {
                delivering(webhook()) { rig, receiver ->
                    receiver.answers(status)
                    val before = clients
                    clients = null
                    val run = rig.asked("r", receiver.address)
                    rig.sealed(run)
                    rig.sealedBefore(Duration.ofHours(30))
                    delay(300)
                    rig.outbox() shouldContainExactly listOf("$run pending 0")
                    clients = before
                    await("it is $state") { rig.outbox().takeIf { it == listOf("$run $state") } }
                    receiver.got shouldHaveSize 1
                }
            }
        }

        "a result that ended its replica five times when it was sent alone is given up, though none is recorded" {
            val gone =
                "none of the 5 times that it was sent alone was recorded: its replica ended, or the ledger was away"
            for ((losses, state, why) in listOf(Triple(5, "delivered 10", ""), Triple(6, "undelivered 9", gone))) {
                delivering(webhook()) { rig, receiver ->
                    val before = clients
                    clients = null
                    val run = rig.asked("r", receiver.address)
                    rig.sealed(run)
                    rig.execute("UPDATE automation.outbox SET attempts = 9, losses = ?", losses)
                    clients = before
                    await("it is $state") { rig.outbox().takeIf { it == listOf("$run $state") } }
                    receiver.got shouldHaveSize 6 - losses
                    rig.lastError() shouldBe why
                }
            }
        }

        "a result whose sending uses up the memory is given up the fifth time in a row that it was sent alone" {
            delivering(webhook().map { it.copy(callbackCredential = "TTR_CONN_DESK") }) { rig, receiver ->
                connections["DESK"] = NO_MEMORY
                val run = rig.asked("r", receiver.address)
                rig.sealed(run)
                for (n in 1..5) {
                    val entry = rig.attempted(run, n)
                    entry.text("error") shouldBe "the memory ran out while it was sent"
                    entry.text("state") shouldBe "pending"
                    rig.losses(run) shouldBe n
                    told shouldHaveSize n
                    rig.dueIn() shouldBe (5.0 * (1 shl (n - 1)) - 2).plusOrMinus(2.0)
                    if (n == 5) connections.remove("DESK")
                    rig.dueNow()
                }
                // An attempt that is recorded otherwise sets the count back.
                rig.attempted(run, 6).text("error") shouldBe "the credential TTR_CONN_DESK is not set here"
                rig.losses(run) shouldBe 0
                connections["DESK"] = NO_MEMORY
                rig.dueNow()
                for (n in 7..11) {
                    rig.attempted(run, n).text("state") shouldBe "pending"
                    rig.dueNow()
                }
                rig.state(run, "undelivered") shouldBe "the memory ran out while it was sent"
                rig.outbox() shouldContainExactly listOf("$run undelivered 12")
                told shouldHaveSize 11
                receiver.got.shouldBeEmpty()
            }
        }

        "the results that a dead replica had out are sent one after the other, and the large one costs none beside it" {
            delivering(webhook()) { rig, receiver ->
                val calls = AtomicInteger()
                val most = AtomicInteger()
                receiver.before = {
                    most.accumulateAndGet(calls.incrementAndGet(), ::maxOf)
                    Thread.sleep(100)
                    calls.decrementAndGet()
                }
                val both =
                    clients.orEmpty().map { it.copy(callbackAddresses = listOf(receiver.address)) }.flatMap {
                        listOf(it, it.copy(keycloakClient = "large", callbackCredential = "TTR_CONN_DESK"))
                    }
                connections["DESK"] = NO_MEMORY
                clients = null
                val runs = (1..4).map { rig.asked("r$it", receiver.address) }.onEach { rig.sealed(it) }
                rig.execute("UPDATE automation.outbox SET attempts = 1, losses = 1")
                rig.execute("UPDATE automation.outbox SET client = 'large' WHERE run_id = ?", runs[1])
                clients = both
                await("the large one is given up") {
                    rig.dueNow()
                    rig.outbox().takeIf { rows -> rows.none { "pending" in it } }
                } shouldContainExactlyInAnyOrder
                    runs.map { if (it == runs[1]) "$it undelivered 6" else "$it delivered 2" }
                told shouldHaveSize 5
                receiver.got shouldHaveSize 3
                most.get() shouldBe 1
            }
        }

        "a result that was lost waits until its replica has nothing else out, and none is taken in its place" {
            val gate = CountDownLatch(1)
            delivering(webhook(), callTime = Duration.ofSeconds(20)) { rig, receiver ->
                receiver.before = { gate.await() }
                val before = clients
                clients = null
                val runs = (1..3).map { rig.asked("r$it", receiver.address) }.onEach { rig.sealed(it) }
                val due =
                    "UPDATE automation.outbox SET losses = ?, next_at = clock_timestamp() + ? * interval '1 second' " +
                        "WHERE run_id = ?"
                rig.execute(due, 1, 3600, runs[1])
                rig.execute(due, 0, 3600, runs[2])
                clients = before
                await("the first call is out") { receiver.got.firstOrNull() }
                // The lost one has been due the longest, and there is room for another call.
                rig.execute(due, 1, -2, runs[1])
                rig.execute(due, 0, -1, runs[2])
                delay(500)
                receiver.got shouldHaveSize 1
                gate.countDown()
                await("all are delivered") { rig.outbox().takeIf { rows -> rows.all { " delivered " in it } } }
                receiver.got.map { it.headers.getValue("x-ttr-run-id") } shouldContainExactly runs.map { "$it" }
            }
        }

        "a record that comes late changes nothing when it is a failure, and counts when it is a delivery" {
            // What the first replica is answered, late, and the second one before it: 503 leaves the row pending.
            for ((late, then) in listOf(500 to 204, 500 to 503, 204 to 500)) {
                val gate = CountDownLatch(1)
                delivering(webhook(), callTime = Duration.ofSeconds(20)) { rig, receiver ->
                    Receiver().use { other ->
                        val open = clients
                        receiver.before = { gate.await() }
                        receiver.answers(late)
                        val run = rig.asked("r", receiver.address)
                        rig.sealed(run)
                        await("the first call is out") { receiver.got.firstOrNull() }
                        // The second replica has the other receiver for the same address.
                        other.answers(then)
                        rig.execute("UPDATE automation.outbox SET address = ?", other.address)
                        val second =
                            Callbacks(
                                rig.db,
                                { open?.map { it.copy(callbackAddresses = listOf(other.address)) } },
                                emptyMap(),
                            )
                        val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
                        try {
                            second.start(scope) { delay(20) }
                            rig.dueNow()
                            rig.attempted(run, 2).text("state") shouldBe if (then == 204) "delivered" else "pending"
                            gate.countDown()
                            val state = if (then == 503) "pending" else "delivered"
                            rig.attempted(run, 1).text("state") shouldBe state
                            rig.outbox() shouldContainExactly listOf("$run $state 2")
                            rig.lastError() shouldBe if (then == 503) "the receiver answered 503" else ""
                        } finally {
                            second.stop()
                            scope.cancel()
                        }
                    }
                }
            }
        }

        "a result that was taken often without a record is held for its usual pause, and any for half a minute" {
            for ((attempts, seconds) in listOf(0 to 30.0, 2 to 30.0, 6 to 320.0, 30 to 900.0)) {
                delivering(webhook(), callTime = Duration.ofSeconds(4)) { rig, receiver ->
                    receiver.answers(Receiver.SILENCE)
                    val before = clients
                    clients = null
                    val run = rig.asked("r", receiver.address)
                    rig.sealed(run)
                    rig.execute("UPDATE automation.outbox SET attempts = ?", attempts)
                    clients = before
                    await("the call is out") { receiver.got.firstOrNull() }
                    rig.outbox() shouldContainExactly listOf("$run pending ${attempts + 1}")
                    rig.dueIn() shouldBe (seconds - 2).plusOrMinus(2.0)
                }
            }
        }

        "the last pause ends with the window" {
            delivering(webhook()) { rig, receiver ->
                receiver.answers(500)
                val run = rig.asked("r", receiver.address)
                rig.sealed(run)
                rig.attempted(run, 1)
                rig.sealedBefore(Duration.ofHours(24) - Duration.ofSeconds(4))
                rig.attempted(run, 2)
                // The second pause would be 10 s.
                rig.state(run, "undelivered")
                receiver.got shouldHaveSize 2
            }
        }

        "the client is read at each delivery: what it no longer allows is given up at once, with the reason" {
            val changes =
                mapOf<(WorldClient) -> WorldClient?, String>(
                    { _: WorldClient -> null } to "the model has no client demo-client any more",
                    { c: WorldClient -> c.copy(delivery = "poll") } to
                        "the client fetches its results now; it is sent none",
                    { c: WorldClient -> c.copy(callbackAddresses = listOf("https://other.example/")) } to
                        "the address is under none the client may use now",
                    { c: WorldClient -> c.copy(callbackAddresses = c.callbackAddresses.map { "$it?a=b" }) } to
                        "the address is under none the client may use now",
                    { c: WorldClient -> c.copy(callbackCredential = "TTR_CONN_LEDGER") } to
                        "the credential TTR_CONN_LEDGER is not in callbacks.credentials",
                    { c: WorldClient -> c.copy(callbackFormat = "fax") } to
                        "the client's callback_format is not known here",
                    { c: WorldClient -> c.copy(callbackFormat = "camunda7_message") } to
                        "the client's callback_message is missing",
                )
            for ((change, why) in changes) {
                delivering(webhook()) { rig, receiver ->
                    receiver.answers(500)
                    val run = rig.asked("r", receiver.address)
                    rig.sealed(run)
                    rig.attempted(run, 1)
                    clients = clients?.mapNotNull(change)
                    noneByTheOldClients()
                    val sent = receiver.got.size
                    rig.dueNow()
                    rig.state(run, "undelivered") shouldBe why
                    receiver.got shouldHaveSize sent
                }
            }
        }

        "a message to a process without a correlation would reach any that waits, and is not sent" {
            delivering(camunda(null)) { rig, receiver ->
                val run = rig.asked("r", receiver.address, correlation = null)
                rig.sealed(run)
                rig.state(run, "undelivered") shouldBe "the request had no correlation, which camunda7_message needs"
                receiver.got.shouldBeEmpty()
            }
        }

        "a run of an older version whose address has a query is not sent, and the reason says so" {
            delivering(webhook()) { rig, receiver ->
                val run = rig.asked("r", "${receiver.address}?a=b")
                rig.sealed(run)
                rig.state(run, "undelivered") shouldBe "the address has a query"
                receiver.got.shouldBeEmpty()
            }
        }

        "without a bundle nothing is taken, and it is sent when there is one" {
            delivering(webhook()) { rig, receiver ->
                val before = clients
                clients = null
                val run = rig.asked("r", receiver.address)
                rig.sealed(run)
                delay(500)
                rig.outbox() shouldContainExactly listOf("$run pending 0")
                clients = before
                rig.delivered(run)
            }
        }

        "a credential is sent as basic or as a bearer, one that is not set is waited for, and none is told anywhere" {
            val basic = "Basic ${Base64.getEncoder().encodeToString("desk:$SECRET".toByteArray())}"
            for ((value, header) in listOf(
                "desk:$SECRET" to basic,
                SECRET to "Bearer $SECRET",
                "Bearer a:$SECRET" to "Bearer a:$SECRET",
            )) {
                delivering(webhook().map { it.copy(callbackCredential = "TTR_CONN_DESK") }) { rig, receiver ->
                    val lines = logged()
                    val run = rig.asked("r", receiver.address)
                    rig.sealed(run)
                    rig.failedOnce(run) shouldBe "the credential TTR_CONN_DESK is not set here"
                    for ((i, unfit) in listOf("desk:$SECRET\n", "Bearer $SECRET\u017e").withIndex()) {
                        connections["DESK"] = unfit
                        rig.dueNow()
                        rig.attempted(run, i + 2).text("error") shouldBe
                            "the credential TTR_CONN_DESK has a character that cannot be sent"
                        receiver.got.shouldBeEmpty()
                    }
                    connections["DESK"] = value
                    receiver.answers(401, 204)
                    rig.dueNow()
                    rig.attempted(run, 4).text("error") shouldBe "the receiver answered 401"
                    rig.dueNow()
                    rig.delivered(run)
                    receiver.got.map { it.headers["authorization"] }.distinct() shouldContainExactly listOf(header)
                    for (told in listOf(rig.everything(), lines().joinToString("\n"))) {
                        told shouldNotContain SECRET
                        told shouldNotContain header.substringAfter(' ')
                        told shouldNotContain Receiver.MARKED
                    }
                }
            }
        }

        "a receiver that hangs has two calls at most, and another client's result goes on beside it" {
            Receiver().use { hangs ->
                hangs.answers(Receiver.SILENCE)
                delivering(webhook(), callTime = Duration.ofSeconds(5)) { rig, receiver ->
                    val both = clients.orEmpty() + webhook(hangs.address).map { it.copy(keycloakClient = "slow") }
                    // Nothing is taken until the rows are the slow client's.
                    clients = null
                    (1..4).map { rig.asked("s$it", hangs.address) }.forEach { rig.sealed(it) }
                    rig.execute("UPDATE automation.outbox SET client = 'slow'")
                    clients = both
                    await("two calls are out") { hangs.got.takeIf { it.size == 2 } }
                    val run = rig.asked("r", receiver.address)
                    rig.sealed(run)
                    rig.delivered(run, Duration.ofSeconds(3))
                    hangs.got shouldHaveSize 2
                }
            }
        }

        "a replica that stops lets the call under way end, and takes no other" {
            val gate = CountDownLatch(1)
            delivering(webhook(), callTime = Duration.ofSeconds(10)) { rig, receiver ->
                receiver.before = { gate.await() }
                val run = rig.asked("r", receiver.address)
                rig.sealed(run)
                await("the call is out") { receiver.got.firstOrNull() }
                running.stopTaking()
                val next = rig.asked("next", receiver.address)
                rig.sealed(next)
                val stopping = CompletableFuture.runAsync { runBlocking { running.stop() } }
                delay(500)
                stopping.isDone shouldBe false
                gate.countDown()
                stopping.get(5, TimeUnit.SECONDS)
                rig.outbox() shouldContainExactly listOf("$run delivered 1", "$next pending 0")
                receiver.got shouldHaveSize 1
            }
        }

        "one hundred results on two replicas are each delivered once" {
            Receiver().use { receiver ->
                val allowed = webhook(receiver.address)
                WorkflowRig.replicas(StandIns(linkedMapOf("look" to read()))) { a, b ->
                    val runs = (1..100).map { a.asked("r$it", receiver.address) }
                    runs.forEach { a.sealed(it) }
                    val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
                    val both = listOf(a, b).map { Callbacks(it.service, { allowed }, emptyMap()) }
                    both.forEach { it.start(scope) { delay(20) } }
                    await("all are delivered", Duration.ofSeconds(60)) {
                        both.first().open().takeIf { it == OpenCallbacks(0, 0) }
                    }
                    runBlocking { both.forEach { it.stop() } }
                    scope.cancel()
                    receiver.got.map { it.headers["x-ttr-run-id"] }.sortedBy { it } shouldContainExactly
                        runs.map { "$it" }.sorted()
                }
            }
        }
    }) {
    /** What a spec changes while the delivery runs. */
    class Setting(
        @Volatile var clients: List<WorldClient>?,
        val connections: MutableMap<String, String>,
    ) {
        lateinit var running: Callbacks

        /** The delivery's loop runs in it, and beside it each call that is under way. */
        val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

        /** How often the loop has ended a pass. */
        val passes = AtomicInteger()

        /** The errors by which the process would end. */
        val told = CopyOnWriteArrayList<Throwable>()
        private val events = ListAppender<ILoggingEvent>()

        fun logged(): () -> List<String> {
            events.start()
            logger.addAppender(events)
            return {
                synchronized(events) { events.list.toList() }
                    .map { "${it.formattedMessage} ${it.throwableProxy?.message}" }
            }
        }

        /**
         * Returns when no row is taken any more by the clients as they were before the last change. The delivery reads
         * them before it takes a row, so that whoever has just read the old ones would still send by them.
         */
        fun noneByTheOldClients() {
            val ended = passes.get()
            val all = scope.coroutineContext.job
            await("the clients are read anew") {
                (passes.get() > ended && all.children.count() == 1).takeIf { it }
            }
        }

        fun close() = logger.detachAppender(events)

        private val logger get() = LoggerFactory.getLogger(Callbacks::class.java) as Logger
    }

    private companion object {
        const val SECRET = "s3cret-of-the-desk"

        /** As the value of a credential: who reads it has no memory left. */
        const val NO_MEMORY = "no memory"

        class Connections : ConcurrentHashMap<String, String>() {
            override fun get(key: String): String? =
                super.get(key).also { if (it == NO_MEMORY) throw OutOfMemoryError("Java heap space") }
        }

        fun webhook(address: String? = null) =
            listOf(
                WorldClient(
                    "c",
                    QualifiedName(name = "demo"),
                    keycloakClient = "demo-client",
                    delivery = "callback",
                    callbackFormat = "webhook",
                    callbackAddresses = listOfNotNull(address),
                ),
            )

        fun camunda(by: String?) =
            webhook().map {
                it.copy(callbackFormat = "camunda7_message", callbackMessage = "ttr_result", correlateBy = by)
            }

        /** One replica that seals and delivers; the clients without an address may use the receiver's. */
        fun delivering(
            clients: List<WorldClient>,
            callTime: Duration = Duration.ofSeconds(1),
            block: suspend Setting.(WorkflowRig, Receiver) -> Unit,
        ) = Receiver().use { receiver ->
            WorkflowRig.rig(StandIns(linkedMapOf("look" to read()))) { rig ->
                val open =
                    clients.map {
                        if (it.callbackAddresses.isEmpty()) {
                            it.copy(
                                callbackAddresses = listOf(receiver.address),
                            )
                        } else {
                            it
                        }
                    }
                val setting = Setting(open, Connections())
                val config = CallbacksConfig(credentials = setOf("TTR_CONN_DESK"))
                setting.running =
                    Callbacks(
                        rig.db,
                        { setting.clients },
                        setting.connections,
                        config,
                        callTime,
                        setting.told::add,
                    )
                setting.running.start(setting.scope) {
                    setting.passes.incrementAndGet()
                    delay(20)
                }
                try {
                    runBlocking { setting.block(rig, receiver) }
                } finally {
                    runBlocking { setting.running.stop() }
                    setting.scope.cancel()
                    setting.close()
                }
            }
        }

        fun variable(
            value: String,
            type: String,
        ) = JsonObject(mapOf("value" to JsonPrimitive(value), "type" to JsonPrimitive(type)))

        fun verdict(
            order: Int,
            route: String?,
            refused: Refusal?,
        ) = VerdictRow(WorkflowRig.key(order), 0, route, null, JsonObject(emptyMap()), refused)

        fun JsonObject.kind() = getValue("failure").jsonObject.text("kind")

        fun WorkflowRig.asked(
            id: String,
            address: String = "https://nobody.example/back",
            correlation: String? = "c-1",
            dry: Boolean = false,
        ): UUID =
            runs
                .request(
                    WorkflowRig.CALLER,
                    RunRequest(
                        WORKFLOW,
                        key = WorkflowRig.key(1),
                        requestId = id,
                        callback = RunRequest.Callback(address, correlation),
                        dryRun = dry,
                    ).body(),
                ).id

        /** `run state attempts` per row, in the order of the runs' ends. */
        fun WorkflowRig.outbox(): List<String> =
            rows(
                "SELECT concat_ws(' ', run_id, state, attempts) FROM automation.outbox o " +
                    "JOIN automation.runs r ON r.id = o.run_id ORDER BY r.sealed_at",
            ) { it.getString(1) }

        fun WorkflowRig.lastError(): String =
            rows("SELECT coalesce(last_error, '') FROM automation.outbox") { it.getString(1) }.single()

        /** Waits for the state; its answer is the last error. */
        fun WorkflowRig.state(
            run: UUID,
            state: String,
            within: Duration = Duration.ofSeconds(20),
        ): String =
            await("the callback of $run is $state", within) {
                rows(
                    "SELECT coalesce(last_error, '') FROM automation.outbox WHERE run_id = ? AND state = ?",
                    run,
                    state,
                ) { it.getString(1) }.singleOrNull()
            }

        fun WorkflowRig.delivered(
            run: UUID,
            within: Duration = Duration.ofSeconds(20),
        ) = state(run, "delivered", within) shouldBe ""

        /** Waits until the attempt [number] has failed and is recorded. */
        fun WorkflowRig.attempted(
            run: UUID,
            number: Int,
        ) = await("attempt $number of $run is recorded") {
            protocol(run, "addendum").singleOrNull { it.text("attempt") == "$number" }
        }

        fun WorkflowRig.failedOnce(run: UUID): String {
            attempted(run, 1).text("state") shouldBe "pending"
            return lastError()
        }

        fun WorkflowRig.losses(run: UUID): Int =
            rows("SELECT losses FROM automation.outbox WHERE run_id = ?", run) { it.getInt(1) }.single()

        /** The seconds until the next attempt may begin. */
        fun WorkflowRig.dueIn(): Double =
            rows("SELECT extract(epoch FROM next_at - clock_timestamp()) FROM automation.outbox") {
                it.getDouble(1)
            }.single()

        /** The clock goes on to when the next attempt is due. */
        fun WorkflowRig.dueNow() =
            execute("UPDATE automation.outbox SET next_at = clock_timestamp() WHERE state = 'pending'")

        /** The run has ended [before] this moment. */
        fun WorkflowRig.sealedBefore(before: Duration) {
            execute(
                "UPDATE automation.runs SET sealed_at = clock_timestamp() - ? * interval '1 second'",
                before.seconds,
            )
            dueNow()
        }

        /** All that the ledger says of the callbacks but the addresses. */
        fun WorkflowRig.everything(): String =
            (
                rows("SELECT coalesce(last_error, '') FROM automation.outbox") { it.getString(1) } +
                    rows("SELECT payload::text FROM automation.run_protocol") { it.getString(1) } +
                    rows("SELECT result::text FROM automation.runs") { it.getString(1) }
            ).joinToString("\n")
    }

    /** A workflow that ends in the transaction that starts it. */
    private object NoStep : Workflows {
        private const val FILE =
            """<?xml version="1.0" encoding="UTF-8"?>
<definitions xmlns="http://www.omg.org/spec/BPMN/20100524/MODEL" xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
             xmlns:camunda="http://camunda.org/schema/1.0/bpmn" targetNamespace="http://tatrman.org/ttr-w">
  <process id="$PROCESS_KEY" isExecutable="true" camunda:historyTimeToLive="P30D">
    <startEvent id="ttr_begin"/>
    <sequenceFlow id="ttr_f_begin" sourceRef="ttr_begin" targetRef="ttr_steps"/>
    <subProcess id="ttr_steps">
      <startEvent id="ttr_start"/>
      <sequenceFlow id="ttr_f_start" sourceRef="ttr_start" targetRef="ttr_end"/>
      <endEvent id="ttr_end"><extensionElements><camunda:executionListener event="start" expression="${'$'}{ttrRuns.done(execution)}"/></extensionElements></endEvent>
    </subProcess>
    <sequenceFlow id="ttr_f_finish" sourceRef="ttr_steps" targetRef="ttr_finish"/>
    <endEvent id="ttr_finish"/>
    <boundaryEvent id="ttr_expired" attachedToRef="ttr_steps" cancelActivity="true">
      <timerEventDefinition id="ttr_timer" camunda:exclusive="false"><timeDuration xsi:type="tFormalExpression">${'$'}{ttr_deadline}</timeDuration></timerEventDefinition>
    </boundaryEvent>
    <sequenceFlow id="ttr_f_too_late" sourceRef="ttr_expired" targetRef="ttr_too_late"/>
    <endEvent id="ttr_too_late"><extensionElements><camunda:executionListener event="start" expression="${'$'}{ttrRuns.end(execution, 'deadline', '')}"/></extensionElements></endEvent>
  </process>
</definitions>
"""
        private val workflow =
            WorkflowBundles.keyOf(PROCESS_KEY, FILE).let { own ->
                Workflow(WORKFLOW, own, FILE.replace(PROCESS_KEY, own), Duration.ofMinutes(2))
            }

        override fun all() = listOf(workflow)

        override fun step(
            run: UUID,
            processKey: String,
            activity: String,
        ): Step? = null

        override fun called(
            run: UUID,
            processKey: String,
            activity: String,
        ): String? = null
    }
}
