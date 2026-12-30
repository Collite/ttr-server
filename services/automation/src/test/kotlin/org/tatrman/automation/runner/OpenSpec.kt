// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.runner

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import kotlinx.serialization.json.*
import org.tatrman.automation.api.*
import org.tatrman.automation.bundle.*
import org.tatrman.automation.identity.*
import org.tatrman.automation.ledger.*
import org.tatrman.ttr.parser.model.AutoValue
import org.tatrman.ttr.parser.model.SourceLocation
import org.tatrman.ttr.metadata.model.RunAsRef as ModelRunAs
import java.time.Duration
import java.time.Instant
import java.util.UUID

class OpenSpec :
    StringSpec({
        val original = BundleFixture.load()
        val now = BundleFixture.LOADED_AT
        val caller = Caller("maya-id", "maya", setOf("hartland-sales-managers"), TokenKind.PERSON, "verified")
        val recipe = "release_order"
        val deployment = "release_native_event"
        val program = "release_on_placement"

        fun bundle() =
            original.copy(
                deployments =
                    original.deployments +
                        (deployment to original.deployments.getValue(deployment).copy(runAs = ModelRunAs.Caller)),
            )

        fun request(port: JsonObject = buildJsonObject { put("key", "4711") }) = OpenRequest(deployment, port)

        // Port validation is independent of adoption of the new hero's contextual writer action.
        fun portOnly(source: Bundle): Bundle {
            val keyRecipe = source.recipes.getValue("decide_return")
            return source.copy(
                recipes =
                    source.recipes +
                        ("decide_return" to keyRecipe.copy(recipe = keyRecipe.recipe.copy(wiring = emptyList()))),
            )
        }

        fun refused(
            code: ErrorCode,
            action: () -> Unit,
        ): AutomationException =
            shouldThrow<AutomationException>(action).also {
                it.code shouldBe
                    code
            }

        fun service(
            b: Bundle = bundle(),
            approved: ApprovalReader = ApprovalReader { _, _, _ -> true },
            claim: (RunOpen) -> Claim = { Claim.Claimed(UUID.randomUUID(), startedAt = BundleFixture.clock.instant()) },
            paused: Boolean = false,
            detailLimit: Int = 200,
        ) = Open(
            {
                b.withActions(b.actions)
            },
            approved,
            ServiceTokens(emptyMap(), {
                error("no token exchange at open")
            }),
            claim,
            { "protocol:$it" },
            { paused },
            Duration.ofSeconds(
                60,
            ),
            Duration.ofMinutes(30),
            BundleFixture.clock,
            detailLimit,
            engineClient = "process-engine",
        )

        "opens refuse missing writer-default evidence; S2.3 removed the development bypass" {
            for (value in listOf<AutoValue>(
                AutoValue.Obj(emptyList(), SourceLocation.UNKNOWN),
                AutoValue.Null(SourceLocation.UNKNOWN),
            )) {
                val b = bundle()
                val r = b.recipes.getValue(recipe)
                val metadata =
                    r.recipe.copy(
                        wiring =
                            listOf(
                                ManifestWiring(listOf("way.release"), "release", mapOf("order" to "order_number")),
                            ),
                    )
                val changed =
                    b
                        .copy(
                            recipes =
                                b.recipes + (
                                    recipe to
                                        r.copy(
                                            recipe = metadata,
                                            manifest = r.manifest.copy(recipe = metadata),
                                        )
                                ),
                        ).withActions(
                            b.actions + (
                                "release" to
                                    b.actions.getValue("release").copy(
                                        properties = listOf("writer_defaults" to value),
                                    )
                            ),
                        )
                changed.recipes
                    .getValue(recipe)
                    .recipe.fingerprints shouldBe r.recipe.fingerprints
                changed.programFps shouldBe b.programFps
                changed.deploymentFps shouldBe b.deploymentFps
                refused(ErrorCode.RECIPE_STALE) {
                    service(changed, claim = { error("must not claim unapproved defaults") })
                        .open(recipe, request(), caller)
                }
                Staleness.of(changed, deployment, ApprovalReader { _, _, _ -> true }).coverage shouldBe
                    mapOf(recipe to CoverageKind.MISSING)
                Registry(ExecutorType.builtin()).cell(changed, changed.deployments.getValue(deployment)).status shouldBe
                    Registry.REFUSED
                val unrelated =
                    changed.copy(
                        recipes =
                            changed.recipes +
                                (recipe to r.copy(recipe = r.recipe.copy(wiring = emptyList()))),
                    )
                service(unrelated).open(recipe, request(), caller).httpStatus shouldBe 201
            }
        }

        "an unmapped calendar storage refuses before claim even with valid model scope" {
            val calendar = BundleFixture.load(CalendarFixture.copyTo(BundleFixture.copy()))
            val selected =
                calendar.copy(
                    deployments =
                        calendar.deployments +
                            (deployment to calendar.deployments.getValue(deployment).copy(runAs = ModelRunAs.Caller)),
                )
            refused(ErrorCode.DOOR_REFUSED) {
                service(
                    selected,
                    claim = { error("calendar route refusal must not claim") },
                ).open(recipe, request(), caller)
            }
        }

        "open pins the bundle, model, fingerprints, verified identity, bindings and dry-run before claiming" {
            var recorded: RunOpen? = null
            val id = UUID.randomUUID()
            val result =
                service(claim = {
                    recorded = it
                    Claim.Claimed(id, startedAt = BundleFixture.clock.instant())
                }).open(recipe, request(), caller)
            result.httpStatus shouldBe 201
            result.response.runId shouldBe id.toString()
            result.response.status shouldBe "open"
            result.context!!.keys shouldBe listOf(mapOf("order_number" to "4711"))
            result.context!!.modelFp shouldBe original.modelFp
            result.context!!.identity.principal shouldBe "maya"
            result.context!!
                .bindings
                .getValue("as_of")
                .value shouldBe now
            recorded!!.bundle shouldBe original.id
            recorded!!.fpText shouldBe
                original.recipes
                    .getValue(recipe)
                    .recipe.fingerprints.text
            recorded!!.fpProgram shouldBe original.programFps.getValue(program)
            recorded!!.caller shouldBe "maya"
            recorded!!.callerSubject shouldBe caller.sub
            // S2.2: a wet deployment opened without `dryRun` is an auto run (§1.2: dryRun is only true-ward).
            recorded!!.dryRun shouldBe false
            result.context!!.dryRun shouldBe false
            recorded!!.asOf shouldBe now
        }
        "dryRun is only true-ward: a request or a dry_run deployment makes the run dry, false never makes it wet" {
            val runs = mutableListOf<RunOpen>()
            val claim = { open: RunOpen ->
                runs += open
                Claim.Claimed(UUID.randomUUID(), startedAt = BundleFixture.clock.instant())
            }
            service(claim = claim).open(recipe, request().copy(dryRun = true), caller).context!!.dryRun shouldBe true
            val b = bundle()
            val dry =
                b.copy(
                    deployments =
                        b.deployments + (deployment to b.deployments.getValue(deployment).copy(dryRun = true)),
                )
            service(dry, claim = claim).open(recipe, request().copy(dryRun = false), caller).context!!.dryRun shouldBe
                true
            runs.map { it.dryRun } shouldBe listOf(true, true)
            // A dry and a wet open of the same request never share an idempotency key.
            service(claim = claim).open(recipe, request(), caller)
            runs.last().dryRun shouldBe false
            runs.last().idempotencyKey shouldNotBe runs.first().idempotencyKey
            // A replay asOf runs wet only on a debug deployment.
            refused(
                ErrorCode.AS_OF,
            ) { service().open(recipe, request().copy(asOf = "2026-10-01T10:00:00+02:00"), caller) }
        }
        "deployment guard options are pinned at open and recorded in opening policy" {
            val b = bundle()
            val optedIn =
                b.copy(
                    deployments =
                        b.deployments + (
                            deployment to
                                b.deployments.getValue(deployment).copy(allowRestrictedView = true, readCeiling = 17)
                        ),
                )
            var recorded: RunOpen? = null
            val result =
                service(optedIn, claim = {
                    recorded = it
                    Claim.Claimed(UUID.randomUUID(), startedAt = BundleFixture.clock.instant())
                })
                    .open(recipe, request(), caller)
            result.context!!.allowRestrictedView shouldBe true
            result.context!!.readCeiling shouldBe 17
            recorded!!.openingProtocol!!.jsonObject["allowRestrictedView"] shouldBe JsonPrimitive(true)
            recorded!!.openingProtocol!!.jsonObject["readCeiling"] shouldBe JsonPrimitive(17)
            service().open(recipe, request(), caller).context!!.allowRestrictedView shouldBe false
        }

        "detail limit is pinned and journalled before claiming, and invalid limits never claim" {
            var recorded: RunOpen? = null
            val result =
                service(detailLimit = 7, claim = {
                    recorded = it
                    Claim.Claimed(UUID.randomUUID(), startedAt = BundleFixture.clock.instant())
                }).open(recipe, request(), caller)
            result.context!!.detailLimit shouldBe 7
            recorded!!.openingProtocol!!.jsonObject["detailLimit"] shouldBe JsonPrimitive(7)
            service().open(recipe, request(), caller).context!!.detailLimit shouldBe 200
            shouldThrow<IllegalArgumentException> {
                service(detailLimit = 0, claim = { error("must not claim") }).open(recipe, request(), caller)
            }
        }

        "authored action detail limits are pinned before claim and recorded with the opening policy" {
            val b = bundle()
            val loaded = b.recipes.getValue(recipe)
            val action = b.actions.values.first()
            val metadata =
                loaded.recipe.copy(
                    roles =
                        ManifestRoles(
                            routes =
                                listOf(
                                    ManifestRoute("release", detail = listOf("shortfall")),
                                ),
                        ),
                    wiring = listOf(ManifestWiring(listOf("release"), action.qname.name)),
                )
            val limited =
                b
                    .copy(
                        recipes = b.recipes + (recipe to loaded.copy(recipe = metadata)),
                    ).withActions(
                        b.actions + (
                            action.qname.name to
                                action.copy(
                                    properties =
                                        listOf(
                                            "detail_limit" to AutoValue.Num(3.0, SourceLocation.UNKNOWN, "3"),
                                        ),
                                )
                        ),
                    )
            var recorded: RunOpen? = null
            val result =
                service(limited, claim = {
                    recorded = it
                    Claim.Claimed(UUID.randomUUID(), startedAt = BundleFixture.clock.instant())
                })
                    .open(recipe, request(), caller)
            result.context!!.detailLimits shouldBe mapOf("release" to 3)
            recorded!!.openingProtocol!!.jsonObject["detailLimits"] shouldBe buildJsonObject { put("release", 3) }
            val invalid =
                limited.withActions(
                    limited.actions + (
                        action.qname.name to
                            action.copy(
                                properties =
                                    listOf(
                                        "detail_limit" to AutoValue.Num(0.0, SourceLocation.UNKNOWN, "0"),
                                    ),
                            )
                    ),
                )
            shouldThrow<IllegalArgumentException> {
                service(invalid, claim = { error("must not claim") }).open(recipe, request(), caller)
            }
        }

        "response matrix: closed replays 200; a live claim returns 202 and no second context" {
            val id = UUID.randomUUID()
            val replay = service(claim = { Claim.Replay(id, dryRun = false) }).open(recipe, request(), caller)
            replay.httpStatus shouldBe 200
            replay.response.replayed shouldBe true
            replay.response.protocolRef shouldBe "protocol:$id"
            replay.context shouldBe null
            replay.response.dryRun shouldBe false
            service(
                claim = { Claim.Replay(id, dryRun = true) },
            ).open(recipe, request(), caller).response.dryRun shouldBe
                true
            val running =
                service(claim = {
                    Claim.Running(id, RunStatus.EVALUATED, dryRun = false)
                }).open(recipe, request(), caller)
            running.response.dryRun shouldBe false
            service(claim = { Claim.Running(id, RunStatus.EVALUATED, dryRun = true) })
                .open(recipe, request(), caller)
                .response.dryRun shouldBe true
            running.httpStatus shouldBe 202
            running.response.status shouldBe "evaluated"
            running.response.location shouldBe "/automation/runs/$id"
            running.context shouldBe null
        }
        "all refusals precede the claim: paused, unknown recipe/deployment, mismatch and disabled" {
            var claims = 0

            fun s(
                b: Bundle = bundle(),
                paused: Boolean = false,
            ) = service(b, claim = {
                claims++
                Claim.Claimed(UUID.randomUUID(), startedAt = BundleFixture.clock.instant())
            }, paused = paused)
            refused(ErrorCode.PAUSED) { s(paused = true).open(recipe, request(), caller) }
            refused(ErrorCode.RECIPE) { s().open("absent", request(), caller) }
            refused(ErrorCode.DEPLOYMENT) { s().open(recipe, request().copy(deployment = "absent"), caller) }
            refused(ErrorCode.PORT) { s().open("decide_return", request(), caller) }
            val b = bundle()
            refused(ErrorCode.DISABLED) {
                s(
                    b.copy(
                        deployments =
                            b.deployments + (deployment to b.deployments.getValue(deployment).copy(enabled = false)),
                    ),
                ).open(recipe, request(), caller)
            }
            claims shouldBe 0
        }
        "identity grants use the deployment world; no grant and unmapped credentials refuse" {
            val noGrant = caller.copy(roles = emptySet())
            refused(ErrorCode.IDENTITY) {
                service(original).open(recipe, request(), noGrant)
            }.detail!!.jsonObject["reason"] shouldBe
                JsonPrimitive("no-grant")
            refused(
                ErrorCode.IDENTITY,
            ) { service(original).open(recipe, request(), caller) }.detail!!.jsonObject["reason"] shouldBe
                JsonPrimitive("unmapped")
        }
        "approvals report each stale class; stale exports refuse; no row means stale (no bypass)" {
            for ((kind, code, differs) in listOf(
                Triple("recipe", ErrorCode.RECIPE_STALE, "text"),
                Triple("values", ErrorCode.RECIPE_STALE, "values"),
                Triple("program", ErrorCode.PROGRAM_STALE, "program"),
                Triple("deployment", ErrorCode.DEPLOYMENT_STALE, "deployment"),
            )) {
                val e =
                    refused(code) {
                        service(
                            approved =
                                ApprovalReader {
                                    k,
                                    _,
                                    _,
                                    ->
                                    k != kind
                                },
                        ).open(recipe, request(), caller)
                    }
                e.detail!!.jsonObject["differs"]!!.jsonArray shouldBe JsonArray(listOf(JsonPrimitive(differs)))
            }
            val off = service(approved = ApprovalReader { _, _, _ -> false })
            refused(ErrorCode.RECIPE_STALE) { off.open(recipe, request(), caller) }
            val on = service()
            refused(ErrorCode.RECIPE_STALE) { on.open(recipe, request().copy(recipeFingerprint = "old"), caller) }
            refused(ErrorCode.PROGRAM_STALE) { on.open(recipe, request().copy(programFingerprint = "old"), caller) }
            refused(
                ErrorCode.DEPLOYMENT_STALE,
            ) { on.open(recipe, request().copy(deploymentFingerprint = "old"), caller) }
        }
        "a stale text names the two compilers when the approved one is another's" {
            val served =
                original.recipes
                    .getValue(recipe)
                    .manifest.toolchain

            fun stale(
                compiledBy: String?,
                vararg missing: String,
            ) = refused(ErrorCode.RECIPE_STALE) {
                val approved =
                    object : ApprovalReader {
                        override fun approved(
                            kind: String,
                            obj: String,
                            fp: String,
                        ) = kind !in missing

                        override fun latestToolchain(
                            kind: String,
                            obj: String,
                        ) = compiledBy
                    }
                service(approved = approved).open(recipe, request(), caller)
            }
            for (missing in listOf(arrayOf("recipe"), arrayOf("recipe", "values"))) {
                val e = stale("ttrp-before", *missing)
                e.message shouldBe
                    "recipe fingerprint differs: compiled by $served, approved before as compiled by ttrp-before; " +
                    "look at what changed, then approve it"
                e.detail!!.jsonObject["toolchain"] shouldBe
                    buildJsonObject {
                        put("approved", "ttrp-before")
                        put("current", served)
                    }
            }
            for (e in listOf(stale(served, "recipe"), stale(null, "recipe"), stale("ttrp-before", "values"))) {
                e.message shouldBe "recipe fingerprint differs"
                e.detail!!.jsonObject.keys shouldBe setOf("differs", "approved", "current")
            }
        }
        "ports are exact typed shapes: text keys never coerce numbers; empty keys mean no candidates" {
            refused(ErrorCode.PORT) { service().open(recipe, request(buildJsonObject { put("key", 4711) }), caller) }
            refused(ErrorCode.PORT) {
                service().open(
                    recipe,
                    request(
                        buildJsonObject {
                            put("key", "4711")
                            put("none", true)
                        },
                    ),
                    caller,
                )
            }
            refused(
                ErrorCode.PORT,
            ) { service().open(recipe, request(buildJsonObject { put("key", JsonNull) }), caller) }
            val b = bundle()
            val keys = b.copy(programs = b.programs + (program to b.programs.getValue(program).copy(port = "keys")))
            service(keys)
                .open(
                    recipe,
                    request(
                        buildJsonObject {
                            put("keys", JsonArray(emptyList()))
                        },
                    ),
                    caller,
                ).context!!
                .keys shouldBe
                emptyList()
            refused(ErrorCode.PORT) { service().open(recipe, request(buildJsonObject { put("none", true) }), caller) }
        }
        "key ports validate key types and preserve the engine event clock" {
            val d = "decide_native_event"
            val sourceBundle =
                bundle().copy(
                    deployments =
                        original.deployments + (d to original.deployments.getValue(d).copy(runAs = ModelRunAs.Caller)),
                )
            val b = portOnly(sourceBundle)
            val at = "2026-10-20T09:00:00+02:00"
            val req =
                OpenRequest(
                    d,
                    buildJsonObject {
                        putJsonObject("key") { put("line_id", 123) }
                        put("at", at)
                    },
                )
            val opened = service(b).open("decide_return", req, caller)
            opened.context!!.keys shouldBe listOf(mapOf("line_id" to 123L))
            opened.context!!
                .bindings
                .getValue("as_of")
                .value shouldBe Instant.parse("2026-10-20T07:00:00Z")
            refused(ErrorCode.PORT) {
                service(b).open(
                    "decide_return",
                    req.copy(
                        port =
                            buildJsonObject {
                                putJsonObject("key") { put("line_id", "123") }
                            },
                    ),
                    caller,
                )
            }
            refused(ErrorCode.PORT) {
                service(b).open("decide_return", req.copy(port = buildJsonObject { putJsonObject("key") {} }), caller)
            }
            refused(ErrorCode.PORT) {
                service(b).open(
                    "decide_return",
                    req.copy(
                        port =
                            buildJsonObject {
                                putJsonObject("key") {
                                    put("line_id", 123)
                                    put("surprise", 1)
                                }
                            },
                    ),
                    caller,
                )
            }
            val p = "decide_on_request"
            val run = b.copy(programs = b.programs + (p to b.programs.getValue(p).copy(asOf = "run")))
            service(run)
                .open("decide_return", req, caller)
                .context!!
                .bindings
                .getValue("as_of")
                .value shouldBe now
        }
        "literal replay and now are parsed once; malformed or unsupported as-of refuses" {
            val result =
                service().open(
                    recipe,
                    request().copy(asOf = "2026-10-01T10:00:00+02:00", dryRun = true),
                    caller,
                )
            result.context!!
                .bindings
                .getValue("as_of")
                .value shouldBe Instant.parse("2026-10-01T08:00:00Z")
            service()
                .open(recipe, request().copy(asOf = "now"), caller)
                .context!!
                .bindings
                .getValue("as_of")
                .value shouldBe
                now
            refused(
                ErrorCode.AS_OF,
            ) { service().open(recipe, request().copy(asOf = "yesterday", dryRun = true), caller) }
            refused(ErrorCode.BUNDLE) { service().open(recipe, request().copy(bundle = "preview:x"), caller) }
        }
        "resolved key spellings and event timestamp offsets produce the same derived idempotency key" {
            val recorded = mutableListOf<RunOpen>()
            val s =
                service(claim = {
                    recorded += it
                    Claim.Claimed(UUID.randomUUID(), startedAt = BundleFixture.clock.instant())
                })
            s.open(
                recipe,
                request(
                    buildJsonObject {
                        put("key", "4711")
                        put("at", "2026-10-20T09:00:00+02:00")
                    },
                ),
                caller,
            )
            s.open(
                recipe,
                request(
                    buildJsonObject {
                        putJsonObject("key") { put("order_number", "4711") }
                        put("at", "2026-10-20T07:00:00Z")
                    },
                ),
                caller,
            )
            recorded[0].idempotencyKey shouldBe recorded[1].idempotencyKey
            refused(ErrorCode.AS_OF) { s.open(recipe, request().copy(asOf = "event"), caller) }
            refused(ErrorCode.PORT) { s.open(recipe, request().copy(idempotencyKey = " "), caller) }
        }
        "composite keys require every column and declared scalar types" {
            val b = bundle()
            val r = b.recipes.getValue(recipe)
            val composite =
                b.copy(
                    recipes =
                        b.recipes +
                            (
                                recipe to
                                    r.copy(recipe = r.recipe.copy(key = listOf("order.order_number", "order.customer")))
                            ),
                )
            val valid =
                request(
                    buildJsonObject {
                        putJsonObject("key") {
                            put("order_number", "4711")
                            put("customer", 42)
                        }
                    },
                )
            service(composite).open(recipe, valid, caller).context!!.keys shouldBe
                listOf(mapOf("order_number" to "4711", "customer" to 42L))
            refused(ErrorCode.PORT) { service(composite).open(recipe, request(), caller) }
            refused(ErrorCode.PORT) {
                service(composite).open(
                    recipe,
                    valid.copy(
                        port =
                            buildJsonObject {
                                putJsonObject("key") {
                                    put("order_number", "4711")
                                    put("customer", "42")
                                }
                            },
                    ),
                    caller,
                )
            }
        }
        "key-port deployments retain the selected program identity and fingerprint" {
            val d = "decide_native_event"
            val sourceBundle =
                original.copy(
                    deployments =
                        original.deployments + (d to original.deployments.getValue(d).copy(runAs = ModelRunAs.Caller)),
                )
            val b = portOnly(sourceBundle)
            var row: RunOpen? = null
            val result =
                service(b, claim = {
                    row = it
                    Claim.Claimed(UUID.randomUUID(), startedAt = BundleFixture.clock.instant())
                }).open(
                    "decide_return",
                    OpenRequest(d, buildJsonObject { put("key", 123) }),
                    caller,
                )
            result.context!!.keys shouldBe listOf(mapOf("line_id" to 123L))
            row!!.program shouldBe "decide_on_request"
            row!!.fpProgram shouldBe original.programFps.getValue("decide_on_request")
        }
        "the execution start is the committed claim time rather than request time or user asOf" {
            val started = now.plusSeconds(8)
            val result =
                service(claim = { Claim.Claimed(UUID.randomUUID(), startedAt = started) })
                    .open(recipe, request().copy(asOf = now.minusSeconds(86400).toString(), dryRun = true), caller)
            result.context!!.startedAt shouldBe started
            result.context!!
                .bindings
                .getValue("as_of")
                .value shouldBe now.minusSeconds(86400)
        }

        "program budgets and overrides resolve before the claim; debug runs use the verified caller" {
            val b = bundle()
            val p = b.programs.getValue(program)
            val configured =
                b.copy(
                    programs =
                        b.programs + (
                            program to
                                p.copy(
                                    budgetSync =
                                        org.tatrman.ttr.metadata.model
                                            .AutomationDuration(0.25, "seconds"),
                                    budgetBatch =
                                        org.tatrman.ttr.metadata.model
                                            .AutomationDuration(2.0, "minutes"),
                                    overrides =
                                        listOf(
                                            "tolerance" to
                                                org.tatrman.ttr.parser.model.AutoValue
                                                    .Num(
                                                        0.04,
                                                        org.tatrman.ttr.parser.model.SourceLocation.UNKNOWN,
                                                        "0.04",
                                                    ),
                                        ),
                                )
                        ),
                )
            var row: RunOpen? = null
            val result =
                service(configured, claim = {
                    row = it
                    Claim.Claimed(UUID.randomUUID(), startedAt = BundleFixture.clock.instant())
                }).open(recipe, request(), caller)
            row!!.budgetSync shouldBe Duration.ofMillis(250)
            row!!.budgetBatch shouldBe Duration.ofMinutes(2)
            result.context!!.syncBudget shouldBe Duration.ofMillis(250)
            row!!.openingProtocol!!.jsonObject["budgetSyncMs"] shouldBe JsonPrimitive(250)
            row!!.openingProtocol!!.jsonObject["budgetBatchMs"] shouldBe JsonPrimitive(120000)
            result.context!!
                .bindings
                .getValue("tolerance")
                .value shouldBe java.math.BigDecimal("0.04")
            val debug =
                original.copy(
                    deployments =
                        original.deployments +
                            (deployment to original.deployments.getValue(deployment).copy(debug = true)),
                )
            service(
                debug,
            ).open(recipe, request(), caller.copy(roles = emptySet())).context!!.identity.principal shouldBe
                "maya"
        }
        "derived keys are scoped and stable; supplied keys survive refresh" {
            val opens = mutableListOf<RunOpen>()
            val s =
                service(claim = {
                    opens += it
                    Claim.Claimed(UUID.randomUUID(), startedAt = BundleFixture.clock.instant())
                })
            s.open(recipe, request(), caller)
            s.open(recipe, request(), caller)
            opens[0].idempotencyKey shouldBe opens[1].idempotencyKey
            s.open(recipe, request(), caller.copy(sub = "other", principal = "other"))
            (opens[0].idempotencyKey == opens[2].idempotencyKey) shouldBe false
            s.open(recipe, request().copy(idempotencyKey = "engine:1"), caller)
            val changed = bundle().copy(modelFp = "new-model")
            service(changed, claim = {
                opens += it
                Claim.Claimed(UUID.randomUUID(), startedAt = BundleFixture.clock.instant())
            }).open(recipe, request().copy(idempotencyKey = "engine:1"), caller)
            opens[3].idempotencyKey shouldBe opens[4].idempotencyKey
        }
    })
