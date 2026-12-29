// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.runner

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.shouldBe
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.install
import io.ktor.server.auth.Authentication
import io.ktor.server.auth.authenticate
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.*
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.tatrman.automation.LedgerTestDb
import org.tatrman.automation.api.AutomationException
import org.tatrman.automation.api.ErrorCode
import org.tatrman.automation.MutableClock
import org.tatrman.automation.api.DescriptorSources
import org.tatrman.automation.api.descriptorRoutes
import org.tatrman.automation.api.durableRunRoutes
import org.tatrman.automation.api.installAutomationErrors
import org.tatrman.automation.bundle.*
import org.tatrman.automation.config.PreviewsConfig
import org.tatrman.automation.identity.AUTOMATION_AUTH
import org.tatrman.automation.identity.AuthorMap
import org.tatrman.automation.identity.AutomationBearerProvider
import org.tatrman.automation.identity.CallerVerifier
import org.tatrman.automation.identity.ServiceTokens
import org.tatrman.automation.identity.TestRealm
import org.tatrman.automation.ledger.Approvals
import org.tatrman.automation.ledger.Batches
import org.tatrman.automation.ledger.LedgerBundles
import org.tatrman.automation.ledger.ProgramWindows
import org.tatrman.automation.ledger.ProtocolSection
import org.tatrman.automation.ledger.RunProtocol
import org.tatrman.automation.ledger.Runs
import org.tatrman.mcp.identity.HttpJwksKeySource
import org.tatrman.mcp.identity.JwksBearerVerifier
import java.time.Instant
import java.time.Duration
import java.util.UUID
import kotlin.io.path.readText
import kotlin.io.path.writeText

private const val DEPLOYMENT = "release_native_event"
private const val RECIPE = "release_order"
private const val CHANGE = "model/maya/1"
private const val OTHER_CHANGE = "model/maya/2"

class DraftValuesPreviewSpec :
    StringSpec({
        beforeEach { LedgerTestDb.reset() }

        "the authenticated Change dry run uses its draft value and closes without business effects" {
            val baseline = ApprovalFixture.copyTo(tempdir().toPath())
            val world = baseline.resolve("automation/programs.json")
            world.writeText(
                world.readText().replace(
                    "\"$DEPLOYMENT\": {",
                    "\"$DEPLOYMENT\": { \"debug\": true,",
                ),
            )
            val bundlePath = "automation/$RECIPE/$RECIPE.bundle"
            val servedDirectory = baseline.resolve(bundlePath)
            val manifestPath = servedDirectory.resolve("manifest.json")
            val manifest = RecipeManifest.parse(manifestPath.readText())
            val routeFile = "islands/verdict.release.sql"
            val sql = servedDirectory.resolve(routeFile).readText().trimEnd() + " WHERE :tolerance < 0.05\n"
            val hash = Fingerprints.sha256(sql)
            servedDirectory.resolve(routeFile).writeText(sql)
            val servedDecimal = "1e-16383"
            val draftDecimal = "1e-16384"

            fun valuesFingerprint(
                tolerance: String,
                unusedDecimal: String,
            ) = Fingerprints.sha256(
                "ttrp-recipe-values/1\nconfirmation_threshold\tdecimal\t50000\n" +
                    "tolerance\tdecimal\t$tolerance\nunused_decimal\tdecimal\t$unusedDecimal\n",
            )

            val baselineParameters = baseline.resolve("automation/automation.ttrm")
            val declaration = "\ndef parameter unused_decimal { type: decimal, value: $servedDecimal }\n"
            baselineParameters.writeText(
                baselineParameters.readText() + declaration,
            )
            val recipe = requireNotNull(manifest.recipe)
            val unused = ManifestParameter("unused_decimal", "decimal", servedDecimal)
            val servedManifest =
                manifest.copy(
                    islands =
                        manifest.islands.map { island ->
                            island.copy(
                                outputs =
                                    island.outputs.map { output ->
                                        if (output.file == routeFile) {
                                            output.copy(sha256 = hash, params = listOf("tolerance"))
                                        } else {
                                            output
                                        }
                                    },
                            )
                        },
                    files = manifest.files + (routeFile to hash),
                    recipe =
                        recipe.copy(
                            tests = listOf("tests/invented.yaml"),
                            parameters = recipe.parameters + unused,
                            fingerprints = recipe.fingerprints.copy(values = valuesFingerprint("0.01", servedDecimal)),
                        ),
                )
            manifestPath.writeText(RecipeManifest.JSON.encodeToString(servedManifest))
            val draft = tempdir().toPath()
            copyFixtureTree(baseline, draft)
            val draftValues = valuesFingerprint("0.10", draftDecimal)
            val servedRecipe = requireNotNull(servedManifest.recipe)
            val draftRecipe =
                servedRecipe.copy(
                    parameters =
                        servedRecipe.parameters.map {
                            when (it.name) {
                                "tolerance" -> it.copy(value = "0.10")
                                "unused_decimal" -> it.copy(value = draftDecimal)
                                else -> it
                            }
                        },
                    fingerprints = servedRecipe.fingerprints.copy(values = draftValues),
                )
            draft.resolve("$bundlePath/manifest.json").writeText(
                RecipeManifest.JSON.encodeToString(servedManifest.copy(recipe = draftRecipe)),
            )
            val parameters = draft.resolve("automation/automation.ttrm")
            parameters.writeText(
                parameters
                    .readText()
                    .replace("value: 0.01", "value: 0.10")
                    .replace(servedDecimal, draftDecimal),
            )

            val book = LedgerBundles()
            val registryClock = MutableClock(Instant.parse("2000-01-01T12:00:00Z"))
            var head = baseline
            var commit = "b".repeat(40)
            var revision = 1L
            var checkouts = 0
            var bookWrites = 0
            var moveAfterCheckout = false
            var open = true
            var checksUntilClose: Int? = null
            val fullRef = "refs/heads/$CHANGE"
            val bundles =
                Bundles(
                    "master",
                    PreviewsConfig(listOf("model/*"), 24, max = 1),
                    BundleSource { branch ->
                        check(branch == "master")
                        Checkout(baseline, branch, "a".repeat(40), "maya", "maya@example.org")
                    },
                    RecipeLoader(AuthorMap(mapOf("maya@example.org" to "maya"))),
                    object : BundleBook by book {
                        override fun publish(
                            bundle: Bundle,
                            files: List<BundleFile>,
                            expected: String?,
                        ): Boolean {
                            bookWrites++
                            return book.publish(bundle, files, expected)
                        }

                        override fun publishPreview(
                            bundle: Bundle,
                            files: List<BundleFile>,
                            preview: SharedPreview,
                            at: Instant,
                        ) {
                            bookWrites++
                            book.publishPreview(bundle, files, preview, at)
                        }

                        override fun touch(
                            id: String,
                            at: Instant,
                        ) {
                            bookWrites++
                            book.touch(id, at)
                        }
                    },
                    registryClock,
                    previewAuthority =
                        ChangePreviewAuthority { person, ref, expected ->
                            checksUntilClose = checksUntilClose?.minus(1)
                            if (checksUntilClose == 0) open = false
                            if (!open ||
                                person != PreviewPerson(TestRealm.ISSUER, "sub-maya") ||
                                (ref != fullRef && ref != "refs/heads/$OTHER_CHANGE")
                            ) {
                                throw AutomationException(ErrorCode.REFRESH_FORBIDDEN, "change denied")
                            }
                            val proof =
                                ChangePreviewProof(
                                    if (ref == fullRef) {
                                        "00000000-0000-0000-0000-000000000001"
                                    } else {
                                        "00000000-0000-0000-0000-000000000002"
                                    },
                                    "17",
                                    ref,
                                    commit,
                                    revision,
                                )
                            if (expected != null && expected != proof) {
                                throw AutomationException(ErrorCode.CHANGE_HEAD_CHANGED, "binding moved")
                            }
                            proof
                        },
                    previewSource =
                        PreviewBundleSource { branch, sha, load ->
                            checkouts++
                            val bundle = load(Checkout(head, branch, sha, "maya", "maya@example.org"))
                            if (moveAfterCheckout) revision++
                            bundle
                        },
                    refreshRoles = setOf("hartland-ops"),
                )
            val served = bundles.refresh().bundle
            val program = served.deployments.getValue(DEPLOYMENT).program
            val approver = Approver({ bundles.served }, book, Instant::now)
            val fps = ApprovalFps(text = servedRecipe.fingerprints.text, values = servedRecipe.fingerprints.values)
            approver.approve("recipe", RECIPE, fps, "recipe", "approver")
            approver.approve("recipe", RECIPE, fps, "values", "approver")
            book.approve(
                ApprovalRecord(
                    UUID.randomUUID().toString(),
                    "program",
                    program,
                    "program",
                    ApprovalFps(fp = served.programFps.getValue(program)),
                    "approver",
                    Instant.now().toString(),
                ),
            )
            approver.approve(
                "deployment",
                DEPLOYMENT,
                ApprovalFps(fp = served.deploymentFps.getValue(DEPLOYMENT)),
                "deployment",
                "approver",
            )
            served.recipes
                .getValue(RECIPE)
                .coverage.refusal shouldBe null
            val approvals =
                transaction { Approvals.selectAll().map { it[Approvals.id] to it[Approvals.status] }.toSet() }
            val fixture =
                DurableRuntimeFixture(
                    approvalReader = book,
                    transformBundle = { served },
                    runAsCaller = false,
                    writeRoutes = "demo/erp_db=us-erp,demo/automation_db=us-automation",
                    queryTable = { request ->
                        request.context.userId shouldBe "maya"
                        request.context.modelVersion shouldBe served.modelFp
                        request.context.authRolesList shouldBe listOf("hartland-ops")
                        request.allowedErReads.objectsList shouldBe listOf("er.entity.order")
                        if ("approved writer fixture" in request.source) {
                            val tolerance = request.context.parametersList.single { it.name == "tolerance" }
                            val matches = tolerance.value.floatValue < 0.05
                            Table(
                                listOf("order_number", "route", "verdict_reason").map { ManifestColumn(it, "text") },
                                if (matches) listOf(listOf("4711", "release", "invented comparison")) else emptyList(),
                            )
                        } else {
                            Table(listOf(ManifestColumn("order_number", "text")), listOf(listOf("4711")))
                        }
                    },
                )
            val runtime = fixture.start(bundles::previewAccess)
            try {
                TestRealm().use { realm ->
                    val role = "hartland-ops"
                    val owner = realm.person(roles = listOf(role))
                    val stranger = realm.person(roles = listOf(role), subject = "other-maya")
                    val operator = realm.person(username = "operator", roles = listOf("ops"))
                    testApplication {
                        application {
                            install(ContentNegotiation) { json() }
                            install(StatusPages) { installAutomationErrors() }
                            install(Authentication) {
                                AutomationBearerProvider.register(
                                    this,
                                    CallerVerifier(
                                        JwksBearerVerifier(
                                            HttpJwksKeySource(realm.jwksUrl),
                                            TestRealm.ISSUER,
                                            TestRealm.AUDIENCE,
                                        ),
                                    ),
                                )
                            }
                            routing {
                                authenticate(AUTOMATION_AUTH) {
                                    drivenRuns(runtime)
                                    durableRunRoutes(
                                        runtime.status,
                                        runtime.protocol,
                                        displayRows = 200,
                                        protocolRoles = setOf("ops"),
                                    )
                                    descriptorRoutes(
                                        DescriptorSources(
                                            bundles,
                                            Registry(ExecutorType.builtin()),
                                            book,
                                            ServiceTokens(
                                                emptyMap(),
                                                { error("a debug run must use the caller's bearer") },
                                            ),
                                            metadata = null,
                                            paused = { false },
                                            refreshRoles = setOf(role),
                                            defaultDeadline = Duration.ofMinutes(2),
                                        ),
                                    )
                                }
                            }
                        }

                        suspend fun open(
                            bundle: String? = null,
                            token: String = owner,
                            dry: Boolean = true,
                            expected: String? = null,
                            key: String = "try-4711",
                        ) = client.post("/automation/recipes/$RECIPE/runs") {
                            bearerAuth(token)
                            contentType(ContentType.Application.Json)
                            setBody(
                                Json.encodeToString(
                                    fixture.request.copy(
                                        asOf = "2000-01-01T12:00:00Z",
                                        bundle = bundle,
                                        dryRun = dry,
                                        idempotencyKey = key,
                                        recipeValuesFingerprint = expected,
                                    ),
                                ),
                            )
                        }

                        suspend fun decideAndClose(runId: String): EvaluationResult {
                            val base = "/automation/runs/$runId"
                            val evaluation = client.post("$base/evaluate") { bearerAuth(owner) }
                            val body = evaluation.bodyAsText()
                            withClue(body) { evaluation.status shouldBe HttpStatusCode.OK }
                            val close = client.post("$base/close") { bearerAuth(owner) }
                            val closed = close.bodyAsText()
                            withClue(closed) { close.status shouldBe HttpStatusCode.OK }
                            Json.parseToJsonElement(closed).jsonObject["status"] shouldBe JsonPrimitive("closed")
                            return Json.decodeFromString(body)
                        }

                        suspend fun refresh(branch: String = CHANGE): String {
                            val response = client.post("/automation/refresh?branch=$branch") { bearerAuth(owner) }
                            val body = response.bodyAsText()
                            withClue(body) { response.status shouldBe HttpStatusCode.OK }
                            return Json
                                .parseToJsonElement(body)
                                .jsonObject
                                .getValue("bundle")
                                .jsonPrimitive.content
                        }

                        val baselineOpen = open()
                        baselineOpen.status shouldBe HttpStatusCode.Created
                        val servedId = Json.decodeFromString<OpenResponse>(baselineOpen.bodyAsText()).runId
                        decideAndClose(servedId).verdict.none shouldBe 0L

                        val beforeFirstRefresh = bookWrites
                        val denied = client.post("/automation/refresh?branch=$CHANGE") { bearerAuth(stranger) }
                        denied.status shouldBe HttpStatusCode.Forbidden
                        checkouts shouldBe 0
                        bookWrites shouldBe beforeFirstRefresh
                        bundles.previews().size shouldBe 0

                        moveAfterCheckout = true
                        val stale = client.post("/automation/refresh?branch=$CHANGE") { bearerAuth(owner) }
                        stale.status shouldBe HttpStatusCode.Conflict
                        checkouts shouldBe 1
                        bookWrites shouldBe beforeFirstRefresh
                        bundles.previews().size shouldBe 0
                        moveAfterCheckout = false

                        val unchanged = refresh()
                        val unchangedOpen = open(unchanged)
                        withClue(unchangedOpen.bodyAsText()) { unchangedOpen.status shouldBe HttpStatusCode.Created }
                        val unchangedId = Json.decodeFromString<OpenResponse>(unchangedOpen.bodyAsText()).runId
                        decideAndClose(unchangedId).verdict.none shouldBe 0L

                        head = draft
                        commit = "c".repeat(40)
                        val bundleId = refresh()
                        val beforeFull = bookWrites to checkouts
                        val full = client.post("/automation/refresh?branch=$OTHER_CHANGE") { bearerAuth(owner) }
                        full.status shouldBe HttpStatusCode.TooManyRequests
                        val refusal =
                            Json
                                .parseToJsonElement(full.bodyAsText())
                                .jsonObject
                                .getValue("error")
                                .jsonObject
                        refusal["code"] shouldBe JsonPrimitive("previews-full")
                        refusal["message"] shouldBe JsonPrimitive("preview capacity reached")
                        refusal["detail"]?.let { it shouldBe JsonNull }
                        (bookWrites to checkouts) shouldBe beforeFull
                        open(unchanged).status shouldBe HttpStatusCode.NotFound
                        val opened = open(bundleId, expected = draftValues)
                        withClue(opened.bodyAsText()) { opened.status shouldBe HttpStatusCode.Created }
                        val result = Json.decodeFromString<OpenResponse>(opened.bodyAsText())
                        result.dryRun shouldBe true
                        decideAndClose(result.runId).verdict.none shouldBe 1L

                        suspend fun readProtocol(): JsonObject {
                            val response =
                                client.get(
                                    "/automation/runs/${result.runId}/protocol",
                                ) { bearerAuth(operator) }
                            response.status shouldBe HttpStatusCode.OK
                            return Json.parseToJsonElement(response.bodyAsText()).jsonObject
                        }

                        val protocolBeforeReplay = readProtocol()
                        val sections = protocolBeforeReplay.getValue("sections").jsonObject
                        val events = sections.getValue("automation").jsonArray
                        val openedEvent =
                            events
                                .map { it.jsonObject.getValue("payload").jsonObject }
                                .single { it["event"] == JsonPrimitive("opened") }
                        val effective = openedEvent.getValue("effectiveParameters").jsonObject
                        effective.keys shouldBe setOf("confirmation_threshold", "tolerance", "unused_decimal")
                        effective.getValue("confirmation_threshold").jsonObject shouldBe
                            buildJsonObject {
                                put("type", "decimal")
                                put("value", Json.parseToJsonElement("50000"))
                            }
                        effective.getValue("tolerance").jsonObject shouldBe
                            buildJsonObject {
                                put("type", "decimal")
                                put("value", Json.parseToJsonElement("0.10"))
                            }
                        effective.getValue("unused_decimal").jsonObject shouldBe
                            buildJsonObject {
                                put("type", "decimal")
                                put("value", Json.parseToJsonElement("1E-16384"))
                            }
                        client.get("/automation/runs/${result.runId}/protocol") { bearerAuth(stranger) }.status shouldBe
                            HttpStatusCode.Forbidden

                        val descriptor = client.get("/automation/?bundle=$bundleId") { bearerAuth(owner) }
                        descriptor.status shouldBe HttpStatusCode.OK
                        val selected = Json.parseToJsonElement(descriptor.bodyAsText()).jsonObject
                        selected["bundle"] shouldBe JsonPrimitive(bundleId)
                        val row =
                            selected.getValue("deployments").jsonArray.single {
                                it.jsonObject["name"] ==
                                    JsonPrimitive(DEPLOYMENT)
                            }
                        row.jsonObject["debug"] shouldBe JsonPrimitive(true)
                        row.jsonObject["enabled"] shouldBe JsonPrimitive(true)
                        row.jsonObject["program"] shouldBe JsonPrimitive(program)

                        open(bundleId, token = stranger).status shouldBe HttpStatusCode.NotFound
                        client.get("/automation/?bundle=$bundleId") { bearerAuth(stranger) }.status shouldBe
                            HttpStatusCode.NotFound
                        client.post("/automation/refresh?branch=$CHANGE") { bearerAuth(stranger) }.status shouldBe
                            HttpStatusCode.Forbidden
                        open(bundleId, dry = false).status shouldBe HttpStatusCode.BadRequest
                        open(bundleId, expected = servedRecipe.fingerprints.values).status shouldBe
                            HttpStatusCode.Conflict
                        val replay = open(bundleId)
                        replay.status shouldBe HttpStatusCode.OK
                        Json.decodeFromString<OpenResponse>(replay.bodyAsText()).runId shouldBe result.runId
                        readProtocol() shouldBe protocolBeforeReplay

                        val beforeClose = bookWrites
                        checksUntilClose = 2
                        open(bundleId).status shouldBe HttpStatusCode.NotFound
                        bookWrites shouldBe beforeClose
                        client.get("/automation/?bundle=$bundleId") { bearerAuth(owner) }.status shouldBe
                            HttpStatusCode.NotFound
                        val unavailable = client.get("/automation/") { bearerAuth(owner) }
                        unavailable.status shouldBe HttpStatusCode.OK
                        Json
                            .parseToJsonElement(
                                unavailable.bodyAsText(),
                            ).jsonObject
                            .getValue("previews")
                            .jsonArray.size shouldBe
                            0
                        bookWrites shouldBe beforeClose
                        checksUntilClose = null
                        open = true

                        transaction {
                            val rows = Runs.selectAll().associateBy { it[Runs.id].toString() }
                            rows.size shouldBe 3
                            rows.getValue(servedId)[Runs.bundle] shouldBe served.id
                            rows.getValue(unchangedId)[Runs.bundle] shouldBe unchanged
                            val run = rows.getValue(result.runId)
                            run[Runs.bundle] shouldBe bundleId
                            run[Runs.fpValues] shouldBe draftValues
                            run[Runs.runAs] shouldBe "maya"
                            run[Runs.dryRun] shouldBe true
                            Approvals.selectAll().map { it[Approvals.id] to it[Approvals.status] }.toSet() shouldBe
                                approvals
                            ProgramWindows.selectAll().count() shouldBe 0L
                            Batches.selectAll().map { it[Batches.state] } shouldBe List(3) { "preview" }
                            val protocol =
                                RunProtocol
                                    .selectAll()
                                    .filter { it[RunProtocol.run].toString() == result.runId }
                                    .groupBy({ it[RunProtocol.section] }, { it[RunProtocol.payload].jsonObject })
                            val opening =
                                protocol.getValue(ProtocolSection.AUTOMATION.wire).single {
                                    it["event"] ==
                                        JsonPrimitive("opened")
                                }
                            opening["approvals"] shouldBe JsonPrimitive("draft-values")
                            opening.getValue("fps").jsonObject["values"] shouldBe JsonPrimitive(draftValues)
                            val close =
                                protocol.getValue(ProtocolSection.WRITES.wire).single {
                                    it["event"] ==
                                        JsonPrimitive("closed")
                                }
                            close["applied"] shouldBe JsonPrimitive(0)
                        }
                        fixture.rowWrites.get() shouldBe 0

                        val pending = open(bundleId, key = "pin-through-expiry")
                        pending.status shouldBe HttpStatusCode.Created
                        val pinned = Json.decodeFromString<OpenResponse>(pending.bodyAsText())
                        registryClock.now = registryClock.now.plus(Duration.ofHours(24))
                        val replacementId = refresh(OTHER_CHANGE)
                        val replacement = bundles.previews().single().bundle
                        replacement.branch shouldBe OTHER_CHANGE
                        replacement.id shouldBe replacementId
                        open(bundleId).status shouldBe HttpStatusCode.NotFound
                        client.get("/automation/?bundle=$bundleId") { bearerAuth(owner) }.status shouldBe
                            HttpStatusCode.NotFound
                        decideAndClose(pinned.runId).verdict.none shouldBe 1L
                        transaction {
                            Runs.selectAll().single { it[Runs.id].toString() == pinned.runId }[Runs.bundle] shouldBe
                                bundleId
                        }
                        fixture.rowWrites.get() shouldBe 0
                        bundles.served shouldBe served

                        registryClock.now = registryClock.now.plus(Duration.ofHours(24))
                        val draftWorld = draft.resolve("automation/programs.json")
                        val enabledDebug = draftWorld.readText()
                        draftWorld.writeText(
                            enabledDebug.replace("\"debug\": true,", "\"debug\": true, \"enabled\": false,"),
                        )
                        commit = "d".repeat(40)
                        open(refresh()).status shouldBe HttpStatusCode.Forbidden
                        draftWorld.writeText(enabledDebug.replace("\"debug\": true,", "\"debug\": false,"))
                        commit = "e".repeat(40)
                        open(refresh()).status shouldBe HttpStatusCode.BadRequest
                        draftWorld.writeText(enabledDebug)

                        val draftManifestPath = draft.resolve("$bundlePath/manifest.json")
                        val pristineDraft = draftManifestPath.readText()
                        draftManifestPath.writeText(
                            pristineDraft.replace(draftValues, servedRecipe.fingerprints.values),
                        )
                        commit = "1".repeat(40)
                        open(refresh()).status shouldBe HttpStatusCode.BadRequest

                        // A loader-valid draft cannot substitute different executable text under the old text hash.
                        val changedSql = sql.replace("0.05", "0.09")
                        val changedHash = Fingerprints.sha256(changedSql)
                        draft.resolve("$bundlePath/$routeFile").writeText(changedSql)
                        draftManifestPath.writeText(pristineDraft.replace(hash, changedHash))
                        commit = "f".repeat(40)
                        open(refresh()).status shouldBe HttpStatusCode.BadRequest
                        transaction { Runs.selectAll().count() } shouldBe 4L
                    }
                }
            } finally {
                runtime.shutdown()
                fixture.close()
            }
        }
    })
