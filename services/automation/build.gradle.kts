// SPDX-License-Identifier: Apache-2.0
import javax.inject.Inject
import org.apache.tools.ant.taskdefs.condition.Os

plugins {
    base
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.ktor)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.ktlint)
    alias(libs.plugins.jib)
}

application {
    mainClass.set("org.tatrman.automation.ApplicationKt")
    applicationDefaultJvmArgs = listOf("--add-opens=java.base/java.nio=ALL-UNNAMED")
}

// ✅D-MW-86 (MW S4.1): Zip64 for the fat jar — at grammar 0.22.7 automation's shadowJar is 64 636 / 65 535 entries of
// legitimate library weight. The structural reductions are ttr-core's (`ttr-concept-cli` split; the `ttr-yaml` validator
// stack, S1.5.9 Found 3). Precedent: tools/query-mcp.
tasks.withType<com.github.jengelman.gradle.plugins.shadow.tasks.ShadowJar>().configureEach {
    isZip64 = true
}

kotlin {
    jvmToolchain(21)
    // The real HTTP/JWKS realm is shared test support, never production code or a unit-test classpath
    // dependency of the component tier. Each tier compiles it independently alongside its own specs.
    sourceSets.named("test") { kotlin.srcDir("src/testSupport/kotlin") }
    sourceSets.named("componentTest") { kotlin.srcDir("src/testSupport/kotlin") }
}

// A finding of a refresh names the version of the library that computed the fingerprints.
tasks.processResources {
    val version =
        libs.versions.tatrman.ttr.metadata
            .get()
    inputs.property("fingerprintLibrary", version)
    filesMatching("fingerprints.properties") { expand("version" to version) }
}

/** Where a test task's own processes put their temporary files. The place is no input: the cache holds for every checkout. */
class TemporaryFiles(
    @get:Internal val folder: File,
) : CommandLineArgumentProvider {
    override fun asArguments() = listOf("-Djava.io.tmpdir=$folder")
}

interface FilesOfTask {
    @get:Inject
    val files: FileSystemOperations
}

// The specs copy bundles, make Git repositories and unpack DuckDB's library, hundreds of megabytes in a run. So that they do
// not pile up in the system's temporary folder, each task has its own under `build/`, emptied before each run.
tasks.withType<Test>().configureEach {
    val folder =
        layout.buildDirectory
            .dir("tmp/$name/files")
            .get()
            .asFile
    val task = objects.newInstance<FilesOfTask>()
    jvmArgumentProviders.add(TemporaryFiles(folder))
    // A folder there that is no repository must not find this checkout's.
    environment("GIT_CEILING_DIRECTORIES", listOf(folder, folder.parentFile).joinToString(File.pathSeparator))
    doFirst {
        task.files.delete { delete(folder) }
        folder.mkdirs()
    }
}

tasks.test {
    useJUnitPlatform()
    jvmArgs("--add-opens=java.base/java.nio=ALL-UNNAMED")
    // ErrorEnvelopeSpec sweeps the main sources for raising sites, and PgmqVendorSpec reads the vendored
    // migration: inputs the test task does not see on its own, so a change to them must rerun it.
    inputs.dir("src/main/kotlin")
    inputs.dir("src/main/resources")
    // The bundle fixture is copied into a throwaway git repo by the specs (S0.2).
    inputs.dir("src/test/resources/bundles")
    inputs.dir("src/test/resources/approval-evidence")
    inputs.dir("src/test/resources/calendar-preview")
    inputs.dir("src/test/resources/runner")
    // QueryRouteTextsSpec reads the lines that services/translate measures.
    inputs.file("../translate/src/test/resources/statement-lines.json")
}

// In CI the component tier runs in two parts side by side (`.github/workflows/ci.yml`; `just test-component-workflow`
// and `just test-component-rest`). `-PcomponentPart=workflow` takes the specs of the package `workflow` whose names
// begin A to P, `-PcomponentPart=rest` takes everything else, and without the property every spec runs.
val componentPart = providers.gradleProperty("componentPart").orNull

// The one rule of both parts. It reads the class file, so a nested or generated class (`Spec$1`) goes with its spec.
val isInWorkflowPart = { file: FileTreeElement ->
    !file.isDirectory &&
        file.path.substringBeforeLast('/') == "org/tatrman/automation/workflow" &&
        file.name.first() in '0'..'0' // trial: finds nothing
}

tasks.named<Test>("componentTest") {
    when (componentPart) {
        null -> Unit
        // A directory has to pass, or Gradle never looks into it.
        "workflow" -> include { it.isDirectory || isInWorkflowPart(it) }
        "rest" -> exclude { isInWorkflowPart(it) }
        else -> error("componentPart is `workflow` or `rest`, not `$componentPart`")
    }
    jvmArgs("--add-opens=java.base/java.nio=ALL-UNNAMED")
    inputs.dir("src/test/resources/bundles")
    inputs.dir("src/test/resources/approval-evidence")
    inputs.dir("src/test/resources/calendar-preview")
    inputs.dir("src/test/resources/workflow-bundles")
    // ApproveAllSpec runs it.
    inputs.file(rootProject.file("scripts/approve-all.sh"))
}

val osArch = System.getProperty("os.arch").lowercase()
val isArm64 = osArch.contains("aarch64") || osArch.contains("arm64")
val isCi = System.getenv("CI") != null

jib {
    from {
        image = "ghcr.io/collite/eclipse-temurin:21-jre" // mirror of the Docker official image (mirror-base-images.yml)
        platforms {
            if (isCi) {
                platform {
                    architecture = "arm64"
                    os = "linux"
                }
                platform {
                    architecture = "amd64"
                    os = "linux"
                }
            } else {
                platform {
                    architecture = if (isArm64) "arm64" else "amd64"
                    os = "linux"
                }
            }
        }
    }
    to {
        image = "automation:dev"
    }
    container {
        mainClass = "org.tatrman.automation.ApplicationKt"
        ports = listOf("7131")
        jvmFlags = listOf("--add-opens=java.base/java.nio=ALL-UNNAMED")
        // A workflow run names the release it was performed by: the tag of the image.
        environment =
            mapOf("AUTOMATION_VERSION" to (System.getProperty("jib.to.image")?.substringAfterLast(':') ?: "dev"))
    }
    dockerClient {
        executable = "docker"
        val targetSocket =
            System.getenv("DOCKER_HOST") ?: if (Os.isFamily(Os.FAMILY_MAC)) {
                "unix://${System.getProperty("user.home")}/.rd/docker.sock"
            } else {
                "npipe:////./pipe/docker_engine"
            }
        environment = mapOf("DOCKER_HOST" to targetSocket)
    }
}

dependencies {
    implementation(project(":shared:libs:kotlin:ktor-configurator"))
    implementation(project(":shared:libs:kotlin:otel-config"))
    implementation(project(":shared:libs:kotlin:logging-config"))

    // The ledger — the shared DatabaseConnection (Hikari + Exposed), Flyway for the schema and the
    // vendored pgmq (D-130: SQL-only, no extension), the Exposed json/java-time column types.
    implementation(project(":shared:libs:kotlin:db-common"))
    implementation(libs.exposed.core)
    implementation(libs.exposed.jdbc)
    implementation(libs.exposed.json)
    implementation(libs.exposed.java.time)
    implementation(libs.postgresql)
    implementation(libs.flyway.core)
    implementation(libs.flyway.pgsql)

    // The workflow engine, a library in this process. Left out: Spring (only its XML configuration reader uses it) and
    // the Scala FEEL engine (DMN is off).
    implementation(libs.cibseven.engine) {
        exclude(group = "org.springframework")
        exclude(group = "org.camunda.feel")
        exclude(group = "org.cibseven.feel")
        exclude(group = "org.scala-lang")
        exclude(group = "com.lihaoyi")
    }
    implementation(libs.java.uuid.generator)
    implementation(libs.hikaricp)

    // Identity (S0.3): the shared LR G2b bearer verifier (RS256 over the realm's JWKS) and the Keycloak
    // client-credentials provider for the named identities; java-jwt reads the verified token's claims.
    implementation(project(":shared:libs:kotlin:mcp-identity"))
    implementation(project(":shared:libs:kotlin:keycloak-auth"))
    implementation(libs.auth0.java.jwt)
    implementation(libs.ktor.server.auth)

    // The bundle (S0.2): the automation repo's model + automation package through ttr-metadata (grammar 0.16's
    // automation tier), checked out by ttr-metadata-git's GitArchiveStorage; jgit reads the commit's author.
    // Metadata's GetStatus (the drift handshake) over the shared protos.
    implementation(libs.tatrman.ttr.metadata)
    implementation(libs.tatrman.ttr.metadata.git)
    implementation(libs.tatrman.ttr.parser)
    implementation(libs.apache.commons.compress)
    // Runtime preview predicates use the compiler's parser, type checker and plan lowering.
    // The emitter rides the existing grammar pin; no private SQL-expression parser lives here.
    implementation(libs.tatrman.ttrp.emit)
    implementation(libs.jgit)
    implementation(project(":shared:proto"))
    implementation(libs.grpc.netty.shaded)
    implementation(libs.grpc.kotlin.stub)
    implementation(libs.kotlinx.serialization.json)

    implementation(libs.ktor.server.core)
    implementation(libs.ktor.server.netty)
    implementation(libs.ktor.server.content.negotiation)
    implementation(libs.ktor.server.status.pages)
    implementation(libs.ktor.serialization.kotlinx.json)

    implementation(libs.arrow.vector)
    implementation(libs.arrow.memory.netty)
    implementation(libs.duckdb.jdbc)
    implementation(project(":shared:libs:kotlin:transfer-core"))
    implementation(libs.aws.sdk.s3)
    implementation(libs.lettuce.core)

    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.typesafe.config)
    implementation(libs.slf4j.api)
    implementation(libs.logback.classic)
    implementation(libs.logstash.logback.encoder)
    implementation(libs.ktor.opentelemetry)
    api(libs.otel.logback.appender)

    testImplementation(libs.bundles.kotest)
    testImplementation(libs.mockk)
    testImplementation(libs.ktor.server.test.host)
    // InMemoryMetricReader for the AutomationTelemetry assertions.
    testImplementation(libs.opentelemetry.sdk.testing)

    // Component tier — the ledger over a REAL Postgres (Testcontainers): Flyway migrates clean, pgmq
    // round-trips, the idempotency claim races. `src/componentTest`, so the unit gate stays Docker-free.
    "componentTestImplementation"(libs.testcontainers.postgresql)
    "componentTestImplementation"(project(":shared:libs:kotlin:component-testkit"))
    // Capture write spans and structured logs in the disposable writer fixtures.
    "componentTestImplementation"(libs.opentelemetry.sdk.testing)
    "componentTestImplementation"(libs.logback.classic)
    // At run time the engine comes with the service.
    "componentTestCompileOnly"(libs.cibseven.engine) { isTransitive = false }
    // S3.5 review-354 F2: a spy ledger injects a failed or late answer completion.
    "componentTestImplementation"(libs.mockk)
    "componentTestImplementation"(libs.ktor.server.test.host)
    // S3.1: the query/runs/templates routes are specified over HTTP against the real ledger.
    "componentTestImplementation"(libs.ktor.server.auth)
    "componentTestImplementation"(libs.ktor.server.content.negotiation)
    "componentTestImplementation"(libs.ktor.server.status.pages)
    "componentTestImplementation"(libs.ktor.serialization.kotlinx.json)
    // Ad hoc attempt spans propagate through the existing Kotlin context extension.
    "componentTestImplementation"(libs.opentelemetry.extension.kotlin)
    "componentTestImplementation"(project(":shared:libs:kotlin:mcp-identity"))
    "componentTestImplementation"(libs.jgit)
    "componentTestImplementation"(libs.auth0.java.jwt)
    "componentTestImplementation"(project(":shared:libs:kotlin:db-common"))
    "componentTestImplementation"(libs.exposed.core)
    "componentTestImplementation"(libs.exposed.jdbc)
    "componentTestImplementation"(libs.exposed.json)
    "componentTestImplementation"(libs.exposed.java.time)
    "componentTestImplementation"(libs.postgresql)
    "componentTestImplementation"(libs.hikaricp)
    "componentTestImplementation"(libs.flyway.core)
    "componentTestImplementation"(libs.flyway.pgsql)
    "componentTestImplementation"(libs.typesafe.config)
    "componentTestImplementation"(libs.kotlinx.serialization.json)
    "componentTestImplementation"(libs.kotlinx.coroutines.core)
    "componentTestImplementation"(libs.arrow.vector)
    "componentTestImplementation"(project(":shared:libs:kotlin:transfer-core"))
    "componentTestImplementation"(libs.aws.sdk.s3)
    "componentTestImplementation"(libs.lettuce.core)
    "componentTestImplementation"(libs.grpc.netty.shaded)
    "componentTestImplementation"(libs.tatrman.ttr.metadata)
    // S2.2's component fake unparses row_writes with the pinned translator's own RowWriteUnparser (D2's contract).
    "componentTestImplementation"(libs.tatrman.ttr.translator)
    "componentTestImplementation"(project(":shared:libs:kotlin:translate-snapshot"))
    "componentTestImplementation"(project(":shared:proto"))
}
