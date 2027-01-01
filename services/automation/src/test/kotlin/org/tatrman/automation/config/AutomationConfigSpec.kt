// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.config

import com.typesafe.config.ConfigException
import com.typesafe.config.ConfigFactory
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.tatrman.automation.checks.ChecksConfig
import org.tatrman.automation.llm.LlmConfig
import org.tatrman.automation.runner.ProcedureRoute
import java.net.URI
import java.time.Duration

/** AU contracts §8: the typed config, fail-at-load naming every missing required key, secrets kept out of logs. */
class AutomationConfigSpec :
    StringSpec({
        val required =
            """
            automation.db.host = "pg"
            automation.door.queryUrl = "query:7240"
            automation.door.metadataUrl = "metadata:7212"
            automation.auth.jwksUrl = "http://keycloak:8080/realms/r/protocol/openid-connect/certs"
            automation.auth.issuer = "https://id.example/realms/r"
            """.trimIndent()

        // The packaged application.conf supplies every default; the test supplies only the required keys.
        fun load(
            hocon: String,
            env: Map<String, String> = emptyMap(),
        ) = AutomationConfig.load(
            ConfigFactory
                .parseString(
                    hocon,
                ).withFallback(ConfigFactory.parseResources("application.conf"))
                .resolve(),
            env,
        )

        "the defaults of application.conf type cleanly once the required keys are set" {
            val c = load(required)
            c.door shouldBe DoorConfig("query:7240", "metadata:7212", sidecarUrl = null)
            c.auth.jwksUrl shouldBe "http://keycloak:8080/realms/r/protocol/openid-connect/certs"
            c.auth.issuer shouldBe "https://id.example/realms/r"
            c.auth.audience shouldBe null
            c.auth.authorMap shouldBe emptyMap()
            c.db.getString("database") shouldBe "automation"
            // The longest step and 30 s more, on both sides of a connection that died without a word.
            c.db.getLong("socketTimeoutSeconds") shouldBe 150
            c.db.getLong("idleInTransactionSeconds") shouldBe 150
            c.budgets shouldBe BudgetsConfig(Duration.ofSeconds(60), Duration.ofMinutes(30), 200)
            c.retention shouldBe RetentionConfig(stagingHours = 24, graceHours = 1, protocolDays = 400)
            c.engine shouldBe EngineConfig(url = null, ca = null, Duration.ofSeconds(5))
            c.previews shouldBe PreviewsConfig(emptyList(), 24)
            c.bundleGit.branch shouldBe "master"
            c.staging.kind shouldBe "local"
            c.paused shouldBe false
            c.clockSkew shouldBe Duration.ZERO
            c.connections shouldBe emptyMap()
        }

        "a setting that this version no longer has is ignored where a deployment still sets it" {
            val left =
                """
                automation.budgets.detailLimit = 50
                automation.worldZones = "us=America/New_York"
                automation.engine.clientId = "process-engine"
                """.trimIndent()
            // Also a value that an earlier version refused at the start.
            for (zones in listOf("us=America/New_York", "us=Mars/Olympus")) {
                val env = mapOf("AUTOMATION_WORLD_ZONES" to zones, "AUTOMATION_ENGINE_CLIENT_ID" to "process-engine")
                val c = load("$required\n$left", env)
                c.budgets shouldBe load(required).budgets
                c.engine shouldBe load(required).engine
                c.pgSchemas shouldBe emptyMap()
            }
        }

        "where a verdict is written: through the door, unless the operator says directly" {
            load(required).verdictSink shouldBe VerdictSink.DOOR
            load("$required\nautomation.verdicts.sink = direct").verdictSink shouldBe VerdictSink.DIRECT
            shouldThrow<IllegalArgumentException> { load("$required\nautomation.verdicts.sink = table") }
                .message shouldBe "automation.verdicts.sink must be door or direct, not table"
        }

        "a callback is tried for a day, or for as many hours as the operator says" {
            load(required).callbacks.window shouldBe Duration.ofHours(24)
            load("$required\nautomation.callbacks.windowHours = \"48\"").callbacks.window shouldBe Duration.ofHours(48)
            for (hours in listOf(0, -1, 721)) {
                shouldThrow<IllegalArgumentException> { load("$required\nautomation.callbacks.windowHours = $hours") }
                    .message shouldBe "automation.callbacks.windowHours must be from 1 to 720"
            }
        }

        "no credential leaves with a callback but those the operator names, with or without the prefix" {
            load(required).callbacks.credentials shouldBe emptySet()
            load("$required\nautomation.callbacks.credentials = \"\"").callbacks.credentials shouldBe emptySet()
            load("$required\nautomation.callbacks.credentials = \"DESK, TTR_CONN_SHOP\"").callbacks.credentials shouldBe
                setOf("TTR_CONN_DESK", "TTR_CONN_SHOP")
        }

        "the raw route is on unless the operator switches it off" {
            load(required).rawEnabled shouldBe true
            load("$required\nautomation.raw.enabled = false").rawEnabled shouldBe false
            // As the chart gives it.
            load("$required\nautomation.raw.enabled = \"false\"").rawEnabled shouldBe false
        }

        "an LLM gateway: none, or one with its key and who pays; the key is in no text of the configuration" {
            load(required).llm shouldBe null
            // As the chart leaves it without a gateway.
            load("$required\nautomation.llm { gatewayUrl = \"\", gatewayKey = \"\" }").llm shouldBe null
            val url = "$required\nautomation.llm.gatewayUrl = \"http://llm-gateway:7280\""
            shouldThrow<IllegalArgumentException> { load(url) }.message shouldContain "automation.llm.gatewayKey"
            shouldThrow<IllegalArgumentException> { load("$url\nautomation.llm.gatewayKey = ttrk-key") }
                .message shouldContain "automation.llm.costCenter"
            val whole = load("$url\nautomation.llm { gatewayKey = ttrk-key, costCenter = orders-1 }")
            whole.llm shouldBe LlmConfig(URI("http://llm-gateway:7280"), "ttrk-key", "orders-1")
            "$whole" shouldNotContain "ttrk-key"
            load(
                "$url\nautomation.llm { gatewayKey = k, costCenter = c, callsAtOnce = \"2\", maxCallsPerStep = \"9\" }",
            ).llm
                ?.let { it.callsAtOnce to it.maxCallsPerStep } shouldBe (2 to 9)
        }

        "the size of a message: 32 MiB, or what the operator says, and never nothing" {
            load(required).maxMessageBytes shouldBe 33_554_432
            // As the chart gives it.
            load("$required\ngrpc.max-message-size-bytes = \"67108864\"").maxMessageBytes shouldBe 67_108_864
            shouldThrow<IllegalArgumentException> { load("$required\ngrpc.max-message-size-bytes = 0") }
                .message shouldBe "grpc.max-message-size-bytes must be positive"
        }

        "the largest body of a request: 1 MiB, or what the operator says, up to the size of a message" {
            load(required).maxRequestBytes shouldBe 1_048_576
            // As the chart gives it.
            load("$required\nautomation.maxRequestBytes = \"65536\"").maxRequestBytes shouldBe 65_536
            load("$required\nautomation.maxRequestBytes = 33554432").maxRequestBytes shouldBe 33_554_432
            for (bad in listOf(0, 65_535, 33_554_433)) {
                shouldThrow<IllegalArgumentException> { load("$required\nautomation.maxRequestBytes = $bad") }
                    .message shouldBe "automation.maxRequestBytes ($bad) must be in 65536..33554432, " +
                    "which is grpc.max-message-size-bytes"
            }
        }

        "several replicas need a staging store they share" {
            load(required).replicas shouldBe 1
            val refused = shouldThrow<IllegalArgumentException> { load("$required\nautomation.replicas = 2") }
            refused.message shouldContain "automation.staging.kind = local"
            val redis = "\nautomation.staging { kind = redis, url = \"redis://redis:6379/0\" }"
            load("$required\nautomation.replicas = 2$redis").replicas shouldBe 2
            shouldThrow<IllegalArgumentException> { load("$required\nautomation.replicas = 0$redis") }
        }

        "the workflow engine: the packaged values are the class's defaults, and unsafe ones are refused" {
            val replica = "\nautomation.engine.replica = pod-1"
            load(required + replica).workflow shouldBe WorkflowConfig("pod-1")
            load(required).calls shouldBe CallsConfig()
            load(required + "\nautomation.calls.defaultRetry = 5").calls.defaultRetry shouldBe 5
            load(required + "\nautomation.engine.maxRounds = \"7\"").workflow.maxRounds shouldBe 7
            load(required + "\nautomation.decide.smallBytes = 0").workflow.smallBytes shouldBe 0
            load(required + "\nautomation.decide.maxHeldShare = 50").workflow.maxHeldBytes(1_000) shouldBe 500
            load(required + "\nautomation.retention.protocolDays = 3").workflow.protocolKept shouldBe Duration.ofDays(3)
            load(required + "\nautomation.engine.replica = \"\"").workflow.replica.isNotBlank() shouldBe true
            for ((bad, message) in listOf(
                "engine.threads = 0" to "automation.engine.threads must be in 1..256",
                "engine.deadlineThreads = 17" to "automation.engine.deadlineThreads must be in 0..16",
                "engine.deadlineEveryMs = 0" to "automation.engine.deadlineEveryMs must be positive",
                "engine.lockRenewSeconds = 30" to "automation.engine.lockRenewSeconds must be positive and below",
                "engine.acquireWaitMs = 5001" to "automation.engine.acquireWaitMs must be positive and at most",
                "engine.longestStepSeconds = 0" to "automation.engine.longestStepSeconds must be positive",
                "engine.maxRounds = 0" to "automation.engine.maxRounds must be in 1..10000",
                "engine.maxRounds = 10001" to "automation.engine.maxRounds must be in 1..10000",
                "calls.defaultRetry = 0" to "automation.calls.defaultRetry must be positive",
                "decide.smallBytes = -1" to "automation.decide.smallBytes must not be negative",
                "decide.maxHeldShare = 0" to "automation.decide.maxHeldShare is a percentage from 1 to 100",
                "decide.maxHeldShare = 101" to "automation.decide.maxHeldShare is a percentage from 1 to 100",
                "requests.defaultDeadline = 0s" to "automation.requests.defaultDeadline must be positive",
            )) {
                shouldThrow<IllegalArgumentException> { load(required + "\nautomation.$bad") }.message shouldContain
                    message
            }
        }

        "preview capacity defaults to 16 and requires a positive limit" {
            load(required).previews.max shouldBe 16
            load(required + "\nautomation.bundle.previews.max = 1").previews.max shouldBe 1
            for (limit in listOf(0, -1)) {
                shouldThrow<IllegalArgumentException> { load(required + "\nautomation.bundle.previews.max = $limit") }
                    .message shouldContain "automation.bundle.previews.max must be positive"
            }
        }

        "protocol history accepts its default and bounds and rejects unsafe cutoffs at config load" {
            for (days in listOf(1L, 400L, 36_500L)) {
                load(required + "\nautomation.retention.protocolDays = $days").retention.protocolDays shouldBe days
            }
            for (days in listOf(-1L, 0L, 36_501L, Long.MAX_VALUE)) {
                shouldThrow<IllegalArgumentException> {
                    load(required + "\nautomation.retention.protocolDays = $days")
                }.message shouldContain "automation.retention.protocolDays"
            }
        }

        "S3.2: automation.engine.* from env — an empty value is unset" {
            load(required, mapOf("AUTOMATION_ENGINE_URL" to "")).engine.url shouldBe null
            val e =
                load(
                    required,
                    mapOf(
                        "AUTOMATION_ENGINE_URL" to "http://engine:8080/engine-rest",
                        "AUTOMATION_ENGINE_CA" to "/etc/engine/ca.pem",
                    ),
                ).engine
            e.url shouldBe "http://engine:8080/engine-rest"
            e.ca shouldBe "/etc/engine/ca.pem"
        }

        "review-273 F8: an empty AUTOMATION_DOOR_IRIS_URL / _WRITE_ROUTES is unset; a value is read" {
            load(required, mapOf("AUTOMATION_DOOR_IRIS_URL" to "")).door.irisUrl shouldBe null
            load(required, mapOf("AUTOMATION_DOOR_IRIS_URL" to "  ")).door.irisUrl shouldBe null
            load(required, mapOf("AUTOMATION_DOOR_IRIS_URL" to "http://iris-bff:8080")).door.irisUrl shouldBe
                "http://iris-bff:8080"
            load(required, mapOf("AUTOMATION_DOOR_WRITE_ROUTES" to "")).door.writeRoutes shouldBe emptyMap()
            load(required).query shouldBe QueryConfig(1000, 10_000, 500)
        }

        "the routes of procedure calls are read whole, or the service does not start" {
            fun routes(value: String?) =
                load(required, listOfNotNull(value?.let { "AUTOMATION_DOOR_PROCEDURE_ROUTES" to it }).toMap())
                    .door.procedureRoutes

            for (none in listOf(null, "", "  ")) routes(none) shouldBe emptyMap()
            routes(" hartland/hartland_erp=erp-write/erp-main, other/erp = w2/7.erp_x ") shouldBe
                mapOf(
                    "hartland/hartland_erp" to ProcedureRoute("erp-write", "erp-main"),
                    "other/erp" to ProcedureRoute("w2", "7.erp_x"),
                )
            load("$required\nautomation.door.procedureRoutes = \"a/b=c/d\"").door.procedureRoutes shouldBe
                mapOf("a/b" to ProcedureRoute("c", "d"))
            for (value in listOf(
                "a/b",
                "a/b=c",
                "a=c/d",
                "a/b=c/d/e",
                "a/b/c=d/e",
                "a/b=/d",
                "a/b=c/",
                "a/b=c/d=e/f",
                "a/b=c/d e",
                "a/b=c/d,a/b=e/f",
            )) {
                withClue(value) {
                    shouldThrow<IllegalArgumentException> { routes(value) }.message shouldContain
                        "automation.door.procedureRoutes"
                }
            }
        }

        "world schemas are explicit configuration, with demo pinned to cz through the environment" {
            load(required).pgSchemas shouldBe emptyMap()
            load(required, mapOf("AUTOMATION_PG_DOOR_ROLE" to "au_door")).pgDoorRole shouldBe "au_door"
            load(
                required + "\nautomation.pgSchemas = \"demo=us\"",
                mapOf("AUTOMATION_PG_SCHEMAS" to "demo=cz"),
            ).pgSchemas shouldBe
                mapOf("demo" to "cz")
            for (value in listOf(
                "demo",
                "demo=",
                "demo=cz,demo=us",
                "demo=cz,other=cz",
                "demo=automation",
                "demo=pgmq",
                "demo=pg_catalog",
                "demo=cz;drop",
            )) {
                shouldThrow<IllegalArgumentException> {
                    load(required, mapOf("AUTOMATION_PG_SCHEMAS" to value))
                }.message shouldContain "pgSchemas"
            }
        }

        "a missing required key fails at load, and the message names every missing key at once" {
            val e = shouldThrow<IllegalArgumentException> { load("""automation.door.queryUrl = "query:7240"""") }
            e.message shouldContain "automation.db.host"
            e.message shouldContain "automation.door.metadataUrl"
            e.message shouldContain "automation.auth.jwksUrl"
            e.message shouldContain "automation.auth.issuer"
            e.message shouldNotContain "automation.door.queryUrl"
        }

        "a blank required key counts as missing" {
            val e = shouldThrow<IllegalArgumentException> { load(required + "\nautomation.auth.jwksUrl = \"\"") }
            e.message shouldContain "automation.auth.jwksUrl"
        }

        "the token endpoint defaults to the JWKS URL's sibling; an explicit one wins" {
            load(required).auth.tokenUrl shouldBe "http://keycloak:8080/realms/r/protocol/openid-connect/token"
            load(required + "\nautomation.auth.tokenUrl = \"https://id.example/token\"").auth.tokenUrl shouldBe
                "https://id.example/token"
        }

        val previewAuthority =
            """
            automation.bundle.previews.authority {
                url = "https://studio.example"
                repositoryId = "17"
                credential = "change-verifier:synthetic"
            }
            """.trimIndent()

        "the verifier token URL is separate from the named identity endpoint" {
            val base = "$required\n$previewAuthority\nautomation.auth.tokenUrl = \"http://keycloak/token\""
            val c = load(base + "\nAUTOMATION_CHANGE_PREVIEW_TOKEN_URL = \"https://verifier.example:8443/token\"")
            c.previews.authority?.tokenUrl shouldBe "https://verifier.example:8443/token"
            c.auth.tokenUrl shouldBe "http://keycloak/token"
        }

        "preview CA paths are independent and an authority CA requires HTTPS" {
            val base =
                "$required\n$previewAuthority\n" +
                    "AUTOMATION_CHANGE_PREVIEW_TOKEN_URL = \"https://verifier.example/token\""
            val defaults = load(base).previews.authority
            defaults?.caFile shouldBe null
            defaults?.tokenCaFile shouldBe null
            val configured =
                load(
                    "$base\nAUTOMATION_CHANGE_PREVIEW_AUTHORITY_CA_FILE = \"/fixture/authority.pem\"\n" +
                        "AUTOMATION_CHANGE_PREVIEW_TOKEN_CA_FILE = \"/fixture/token.pem\"",
                ).previews.authority
            configured?.caFile shouldBe "/fixture/authority.pem"
            configured?.tokenCaFile shouldBe "/fixture/token.pem"
            shouldThrow<IllegalArgumentException> {
                load(
                    base.replace("https://studio.example", "http://studio.example") +
                        "\nAUTOMATION_CHANGE_PREVIEW_AUTHORITY_CA_FILE = \"/fixture/ca.pem\"",
                )
            }.message shouldContain "caFile"
            shouldThrow<IllegalArgumentException> {
                load("$base\nAUTOMATION_CHANGE_PREVIEW_TOKEN_CA_FILE = \" \"")
            }.message shouldContain "tokenCaFile"
        }

        "the verifier token URL requires an HTTPS endpoint and a configured authority" {
            shouldThrow<IllegalArgumentException> { load("$required\n$previewAuthority") }
                .message shouldContain "automation.bundle.previews.authority.tokenUrl"
            for (url in listOf(
                "http://verifier.example/token",
                "/token",
                "https://verifier.example",
                "https://verifier.example/",
                "https://verifier.example:65536/token",
                "https://user:fixture-secret@verifier.example/token",
                "https://verifier.example/token?secret=fixture-secret",
                "https://verifier.example/token#fixture-secret",
                "https://user:fixture-secret@verifier.example/invalid path",
            )) {
                val error =
                    shouldThrow<IllegalArgumentException> {
                        load("$required\n$previewAuthority\nautomation.bundle.previews.authority.tokenUrl = \"$url\"")
                    }
                error.message shouldContain "automation.bundle.previews.authority.tokenUrl"
                error.message shouldNotContain "fixture-secret"
            }
            shouldThrow<IllegalArgumentException> {
                load(required + "\nautomation.bundle.previews.authority.tokenUrl = \"https://verifier.example/token\"")
            }.message shouldContain "preview authority URL is required"
        }

        "without a tokenUrl, a JWKS URL that is not Keycloak-shaped fails at load, named" {
            val e =
                shouldThrow<IllegalArgumentException> {
                    load(required + "\nautomation.auth.jwksUrl = \"https://id.example/keys.json\"")
                }
            e.message shouldContain "auth.tokenUrl"
        }

        "the author map: author=principal pairs, comma-separated; a malformed pair fails at load" {
            load(
                required +
                    "\nautomation.auth.authorMap = \"ops@hartland.example=svc-hartland-automation, Jana Nová = jana\"",
            ).auth.authorMap shouldBe
                mapOf("ops@hartland.example" to "svc-hartland-automation", "Jana Nová" to "jana")
            val e =
                shouldThrow<IllegalArgumentException> {
                    load(required + "\nautomation.auth.authorMap = \"a=b, lonely\"")
                }
            e.message shouldContain "'lonely'"
        }

        "a golden set is measured within bounds of its own, each with a default and above zero" {
            val c = load(required).checks
            c.maxScoreCases shouldBe 500
            c.scoreTimeout shouldBe Duration.ofMinutes(25)
            c.scorePerMinute shouldBe 120
            val given = "\nautomation.checks { maxScoreCases = 10, scoreTimeout = 90s, scorePerMinute = 30 }"
            load(required + given).checks.let {
                it.maxScoreCases shouldBe 10
                it.scoreTimeout shouldBe Duration.ofSeconds(90)
                it.scorePerMinute shouldBe 30
            }
            for (key in listOf("maxScoreCases", "scoreTimeout", "scorePerMinute")) {
                withClue(key) {
                    shouldThrow<IllegalArgumentException> { load("$required\nautomation.checks.$key = 0") }
                        .message shouldContain key
                }
            }
        }

        "who may pause: names separated by commas, nobody unless they are given; it needs an audience" {
            load(required).ops.pauseRoles shouldBe emptySet()
            val roles = "\nautomation.ops.pauseRoles = \"operators, on-call\""
            load("$required\nautomation.auth.audience = automation$roles").ops.pauseRoles shouldBe
                setOf("operators", "on-call")
            shouldThrow<IllegalArgumentException> { load(required + roles) }.message shouldContain "auth.audience"
        }

        "who may approve: names separated by commas, nobody unless they are given; it needs an audience" {
            load(required).ops.approveRoles shouldBe emptySet()
            val roles = "\nautomation.ops.approveRoles = \"process-owners, on-call\""
            load("$required\nautomation.auth.audience = automation$roles").ops.approveRoles shouldBe
                setOf("process-owners", "on-call")
            shouldThrow<IllegalArgumentException> { load(required + roles) }.message shouldContain "auth.audience"
        }

        "checks: nobody may ask for one unless roles are given, and each bound has a default and is above zero" {
            val c = load(required).checks
            c.roles shouldBe emptySet()
            c.parallel shouldBe 2
            c.maxCaseBytes shouldBe (1L shl 20)
            c.maxFileBytes shouldBe (8L shl 20)
            val roles = "\nautomation.ops.checkRoles = \"release-ci, operators\""
            load("$required\nautomation.auth.audience = automation$roles").checks.roles shouldBe
                setOf("release-ci", "operators")
            shouldThrow<IllegalArgumentException> { load(required + roles) }.message shouldContain "auth.audience"
            val given = "\nautomation.checks { parallel = 1, caseTimeout = 90s, maxCaseBytes = 10, maxFileBytes = 2m }"
            load(required + given).checks shouldBe
                ChecksConfig(
                    parallel = 1,
                    caseTimeout = Duration.ofSeconds(90),
                    maxCaseBytes = 10,
                    maxFileBytes = 2L shl 20,
                )
            for (key in listOf("parallel", "caseTimeout", "maxCaseBytes", "maxFileBytes")) {
                withClue(key) {
                    shouldThrow<IllegalArgumentException> { load("$required\nautomation.checks.$key = 0") }
                        .message shouldContain key
                }
            }
        }

        "who may review: names separated by commas, nobody unless they are given; it needs an audience" {
            load(required).ops.reviewRoles shouldBe emptySet()
            val roles = "\nautomation.ops.reviewRoles = \"clerks, leads\""
            load("$required\nautomation.auth.audience = automation$roles").ops.reviewRoles shouldBe
                setOf("clerks", "leads")
            shouldThrow<IllegalArgumentException> { load(required + roles) }.message shouldContain "auth.audience"
        }

        "that no connection opens in the service's schemas is said by the estate alone" {
            load(required).ops.onlyByName shouldBe false
            val word = "\nautomation.auth.audience = automation\nautomation.ops.onlyByName ="
            load("$required$word true").ops.onlyByName shouldBe true
            shouldThrow<ConfigException> { load("$required$word \"in no case\"") }
        }

        "who may refresh a preview: whoever may refresh the served bundle, unless it is given" {
            load(required).previews.refreshRoles shouldBe setOf("ops")
            val served = "$required\nautomation.auth.refreshRoles = \"operators, release-ci\""
            load(served).previews.refreshRoles shouldBe setOf("operators", "release-ci")
            load("$served\nautomation.previews.refreshRoles = \" \"").previews.refreshRoles shouldBe
                setOf("operators", "release-ci")
            val both = load("$served\nautomation.previews.refreshRoles = \"analysts, studio\"")
            both.previews.refreshRoles shouldBe setOf("analysts", "studio")
            both.auth.refreshRoles shouldBe setOf("operators", "release-ci")
        }

        "connections: HOCON first, the TTR_CONN_<NAME> env over it; other env ignored" {
            val c =
                load(
                    required + "\nautomation.connections { N8N = \"from-hocon\", MAIL = \"smtp\" }",
                    env = mapOf("TTR_CONN_N8N" to "from-env", "TTR_CONN_" to "nameless", "HOME" to "/root"),
                )
            c.connections shouldBe mapOf("N8N" to "from-env", "MAIL" to "smtp")
        }

        "toString never prints a credential or the bundle token" {
            val c =
                load(
                    required + "\nautomation.bundle.git.token = \"ghp_secret\"",
                    env = mapOf("TTR_CONN_N8N" to "s3cr3t-value"),
                )
            val printed = c.toString()
            printed shouldNotContain "ghp_secret"
            printed shouldNotContain "s3cr3t-value"
            printed shouldContain "N8N"
        }

        "remote staging loads explicit namespace settings and hides credential-bearing URLs" {
            val c =
                load(
                    required + """
                automation.staging {
                    kind = redis
                    url = "redis://au:private-password@redis:6379/2"
                    prefix = "hartland/au"
                }
            """,
                )
            c.staging.prefix shouldBe "hartland/au"
            c.staging.url shouldContain "private-password"
            c.toString() shouldNotContain "private-password"
            c.staging.toString() shouldNotContain "private-password"
            val s3 =
                load(
                    required + """
                automation.staging {
                    kind = seaweed
                    url = "http://seaweed:8333"
                    bucket = "au-staging"
                    anonymous = true
                }
            """,
                )
            s3.staging.bucket shouldBe "au-staging"
            s3.staging.anonymous shouldBe true
        }

        "what is staged in redis outlives the service's own clean-up, and an output has a largest size" {
            val c = load(required)
            c.staging.expiryHours shouldBe 72
            c.staging.maxOutputBytes shouldBe 16 * 1024 * 1024
            val redis = "\nautomation.staging { kind = redis, url = \"redis://redis:6379/0\" }"
            val refused =
                shouldThrow<IllegalArgumentException> { load("$required$redis\nautomation.staging.expiryHours = 24") }
            refused.message shouldBe
                "automation.staging.expiryHours (24) must be longer than automation.retention.stagingHours (24)"
            load("$required$redis\nautomation.staging.expiryHours = 25").staging.expiryHours shouldBe 25
            // Nothing expires in another store.
            load("$required\nautomation.staging.expiryHours = 1").staging.kind shouldBe "local"
            for (key in listOf("expiryHours", "maxOutputBytes")) {
                shouldThrow<IllegalArgumentException> { load("$required\nautomation.staging.$key = 0") }
                    .message shouldBe "automation.staging.$key must be positive"
            }
        }

        "invalid staging kinds and unsafe namespaces fail before storage IO" {
            for (kind in listOf("s3", "Redis", "")) {
                shouldThrow<IllegalArgumentException> { StagingConfig(kind, "/tmp", null) }
            }
            for (prefix in listOf("", "/au", "au/", "../au", "au/../x", "au/*", "au/[x]")) {
                shouldThrow<IllegalArgumentException> { StagingConfig("local", "/tmp", null, prefix = prefix) }
            }
            shouldThrow<IllegalArgumentException> { StagingConfig("local", null, null) }
        }

        "remote staging rejects malformed and ambiguous URLs without exposing a secret" {
            for (url in listOf(
                "redis://u:secret@/0",
                "http://u:secret@redis/0",
                "redis://u:secret@redis/x",
                "redis://redis/0?q=secret",
            )) {
                shouldThrow<IllegalArgumentException> { StagingConfig("redis", null, url) }.message shouldNotContain
                    "secret"
            }
            for (url in listOf(
                "http://u:secret@seaweed",
                "http://seaweed/bucket",
                "file:///tmp",
                "http://seaweed#secret",
            )) {
                shouldThrow<IllegalArgumentException> { StagingConfig("seaweed", null, url, bucket = "au-staging") }
                    .message shouldNotContain "secret"
            }
            shouldThrow<IllegalArgumentException> { StagingConfig("seaweed", null, "http://seaweed") }
        }

        "clock.skew is read when set (test only)" {
            load(required + "\nautomation.clock.skew = 90s").clockSkew shouldBe Duration.ofSeconds(90)
        }

        "door aliases are explicit world-storage pairs and malformed or repeated routes fail at load" {
            load(required + "\nautomation.door.routes = \"demo/erp_db=us-erp, demo/automation_db=us-ledger\"")
                .door.routes shouldBe mapOf("demo/erp_db" to "us-erp", "demo/automation_db" to "us-ledger")
            for (raw in listOf("erp_db=us", "demo/erp_db=", "demo/erp_db=http://db", "a/b=x,a/b=y", "a/b=x=y")) {
                shouldThrow<IllegalArgumentException> {
                    load(required + "\nautomation.door.routes = \"$raw\"")
                }.message shouldContain "door.routes"
            }
        }

        "S2.3: the approvals bypass is gone (read nowhere); dev routes are off unless AUTOMATION_DEV_ROUTES" {
            val plain = load(required)
            plain.devRoutes shouldBe false
            plain.toString() shouldNotContain "approvals"
            // A leftover `approvals = off` is not read: the loaded config is the same as without it.
            load(required + "\nautomation.approvals = off\nautomation.development = true") shouldBe plain
            load(required + "\nautomation.devRoutes = true").devRoutes shouldBe true
        }
    })
