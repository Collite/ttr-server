// SPDX-License-Identifier: Apache-2.0
import com.google.cloud.tools.jib.gradle.JibExtension
import groovy.json.JsonSlurper

plugins {
    base
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.ktlint) apply false
    // SV-P1 S4 — vanniktech on the root classpath (`apply false`) so the shared
    // MavenCentralBuildService registers once for the whole build; each published
    // lib applies it for real in the publishing convention below.
    alias(libs.plugins.maven.publish.vanniktech) apply false
    alias(libs.plugins.jib) apply false
}

allprojects {
    // The open-spine group id: plain `org.tatrman` (kantheon's own group carries
    // an extra segment; server artifacts do not). The license/ownership boundary
    // is physical — server artifacts live under org.tatrman:* the same as the
    // tatrman toolchain (contracts §1, §7).
    group = "org.tatrman"
    version = providers.gradleProperty("tatrman-server.version").orNull ?: "0.0.0-SNAPSHOT"
}

// Every image says what it was built from: org.opencontainers.image.source, and .revision with the commit checked out
// (`unknown` in a tree that is no Git checkout). This is the one place that sets them, for every module that applies Jib;
// the Dockerfile images get the same two from the release workflows. `checkImageLabels` reads them back from the built
// image (the tarball's config) and CI runs it.
val imageSource = "https://github.com/Collite/ttr-server"
val imageRevision =
    providers
        .exec {
            commandLine("git", "rev-parse", "HEAD")
            isIgnoreExitValue = true
        }.standardOutput.asText
        .map { it.trim().ifEmpty { "unknown" } }

subprojects {
    pluginManager.withPlugin("com.google.cloud.tools.jib") {
        extensions.configure<JibExtension> {
            container.labels.put("org.opencontainers.image.source", imageSource)
            container.labels.put("org.opencontainers.image.revision", imageRevision)
        }
        tasks.register("checkImageLabels") {
            group = "verification"
            description = "The built image carries org.opencontainers.image.source and .revision."
            dependsOn("jibBuildTar")
            val tarFile = layout.buildDirectory.file("jib-image.tar")
            val image = tarTree(tarFile)
            val want =
                imageRevision.map {
                    mapOf("org.opencontainers.image.source" to imageSource, "org.opencontainers.image.revision" to it)
                }
            doLast {
                val built = JsonSlurper().parse(image.matching { include("config.json") }.singleFile) as Map<*, *>
                val labels = (built["config"] as Map<*, *>)["Labels"] as Map<*, *>? ?: emptyMap<String, String>()
                val wrong = want.get().filter { (name, value) -> labels[name] != value }
                if (wrong.isNotEmpty()) {
                    val found = wrong.map { (name, value) -> "$name is ${labels[name]}, expected $value" }
                    throw GradleException("$path: the built image lacks its labels:\n  " + found.joinToString("\n  "))
                }
                logger.lifecycle("$path: " + want.get().keys.joinToString(" ") { "$it=${labels[it]}" })
                // One image per service: they would fill a CI runner's disk.
                tarFile.get().asFile.delete()
            }
        }
    }
}

// Ktor selects Netty 4.2. Align modules that only the Arrow/gRPC or Lettuce paths
// request as well. Netty's separately versioned native TLS artifacts aren't part of 4.x.
abstract class NettyAlignmentRule : ComponentMetadataRule {
    override fun execute(context: ComponentMetadataContext) {
        val details = context.details
        val id = details.id
        if (id.group == "io.netty" && id.version.startsWith("4.")) {
            details.belongsTo("io.netty:netty-alignment:${id.version}")
        }
    }
}

val alignedNettyProjects =
    setOf(
        ":services:automation",
        ":services:charon",
        ":services:llm-gateway",
        ":services:query",
        ":tools:query-mcp",
    )

subprojects {
    if (path in alignedNettyProjects) {
        dependencies.components.all<NettyAlignmentRule>()
    }

    plugins.withId("org.jetbrains.kotlin.jvm") {
        extensions.configure<org.jetbrains.kotlin.gradle.dsl.KotlinJvmProjectExtension> {
            jvmToolchain(21)
        }

        // ── Component test tier (mirrors kantheon's testing arc) ─────────────
        // A dedicated `componentTest` source set (`src/componentTest/kotlin`)
        // for **real-dependency** Testcontainers specs, physically separate from
        // `src/test` so the `test` PR gate stays mocked-only. Kotest ships its
        // own JUnit-Platform engine; isolation from the mocked `test` gate is the
        // source-set split plus the classpath guard below.
        extensions.configure<org.gradle.testing.base.TestingExtension> {
            suites.register("componentTest", org.gradle.api.plugins.jvm.JvmTestSuite::class.java) {
                dependencies {
                    implementation(project())
                    implementation(libs.kotest.runner.junit5)
                    implementation(libs.kotest.assertions.core)
                    implementation(libs.kotest.property)
                    implementation(libs.testcontainers)
                }
                targets.configureEach {
                    testTask.configure {
                        useJUnitPlatform()
                        shouldRunAfter(tasks.named("test"))
                    }
                }
            }

            // ── Integration test tier (cluster-bound; skips without -Pcontext) ─
            suites.register("integrationTest", org.gradle.api.plugins.jvm.JvmTestSuite::class.java) {
                dependencies {
                    implementation(project())
                    implementation(libs.kotest.runner.junit5)
                    implementation(libs.kotest.assertions.core)
                    implementation(libs.kotest.property)
                }
                targets.configureEach {
                    testTask.configure {
                        useJUnitPlatform()
                        shouldRunAfter(tasks.named("test"))
                        onlyIf { providers.gradleProperty("context").isPresent }
                        providers.gradleProperty("context").orNull?.let { systemProperty("context", it) }
                        providers.gradleProperty("namespace").orNull?.let { systemProperty("namespace", it) }
                    }
                }
            }
        }

        // What the component tests need beyond the unit build, downloaded without compiling or running them. The CI job
        // that saves the dependency cache runs it: the jobs that run the component tests read that cache offline.
        tasks.register("componentTestDependencies") {
            group = "verification"
            description = "Downloads the libraries of the component tests."
            val libraries =
                files(
                    configurations.named("componentTestCompileClasspath"),
                    configurations.named("componentTestRuntimeClasspath"),
                )
            inputs.files(libraries)
            doLast { logger.info("{} files", libraries.files.size) }
        }

        // The unit `test` gate must never run a component/integration spec.
        // Fail fast if either higher tier's output leaks onto the unit classpath.
        val higherTierClassesDirs =
            extensions.getByType<org.gradle.api.tasks.SourceSetContainer>().let { sets ->
                sets["componentTest"].output.classesDirs + sets["integrationTest"].output.classesDirs
            }
        tasks.named<org.gradle.api.tasks.testing.Test>("test") {
            doFirst {
                val higherTierFiles = higherTierClassesDirs.files
                val leaked = classpath.files.filter { it in higherTierFiles }
                require(leaked.isEmpty()) {
                    "Higher-tier (component/integration) classes on the unit `test` classpath: $leaked. " +
                        "test-all must stay mocked-only."
                }
            }
        }
    }

    plugins.withId("org.jlleitschuh.gradle.ktlint") {
        // ktlint config picked up from .editorconfig at repo root.
    }
}

// ── SV-P0 interim publishing (S5 wrinkle) ────────────────────────────────────
// The shared libs + proto stubs moved from kantheon, but kantheon's staying
// agents/tools/services still consume them (otel-config, logging-config,
// ktor-configurator, the client libs, the spine proto stubs, …). They publish
// `0.0.1-LOCAL` to Maven Local so kantheon resolves them as `org.tatrman:*`
// artifacts — the SAME mechanism kantheon already uses for `ttr-metadata`
// (standing facts). Flips to the 0.9.x public line at SV-P1 gate 3. Test-support
// libs (component-testkit, integration-harness) are server-internal → not published.
val publishableLibs =
    setOf(
        ":shared:proto",
        ":shared:libs:kotlin:otel-config",
        ":shared:libs:kotlin:logging-config",
        ":shared:libs:kotlin:ktor-configurator",
        ":shared:libs:kotlin:db-common",
        ":shared:libs:kotlin:data-formatter",
        // FZ-P3 — the extracted fuzzy engine, consumed by a downstream platform (NX-B pattern).
        ":shared:libs:kotlin:lex-matcher-core",
        // text (RG-P0.S3 — the one S-2 fold) is now published: lex-matcher-core depends on it, so
        // A downstream platform (consuming lex-matcher-core) needs the fold resolvable — exactly the cross-repo
        // consumer the RG-P0.S3 note anticipated. diagnostics still has no external consumer.
        ":shared:libs:kotlin:text",
        ":shared:libs:kotlin:fuzzy-common",
        ":shared:libs:kotlin:whois-common",
        ":shared:libs:kotlin:keycloak-auth",
        ":shared:libs:kotlin:meta-client",
        ":shared:libs:kotlin:llm-client",
        // CH-D5 — the Charon transfer seam, consumed by tatrman-platform's radegast
        // (CH-P2 cutover) behind the unchanged TransferMover in-process seam.
        ":shared:libs:kotlin:transfer-core",
        // OL W3·S1 (OL-C27) — the grounding kernel: the plan.v1 recipe scaffolding (grounding-core)
        // and the `ground:<kind>` trigger slice read from the compiled lexicon (grounding-lexicon).
        // The time service in ttr-platform builds on both as published artefacts (OL-C28).
        ":shared:libs:kotlin:grounding-core",
        ":shared:libs:kotlin:grounding-lexicon",
        // The document warehouse: its wire contracts, the extraction work-item protocol, the pgmq
        // queue client, the document parser and the operator bearer adapter, so services built
        // outside this repository can depend on them. proto-docwh's one project edge is server-proto.
        ":shared:proto-docwh",
        ":shared:libs:kotlin:dx-protocol",
        // The DX fixtures' one source, released whole so that other repositories test against it without a copy.
        ":shared:libs:kotlin:dx-fixtures",
        ":shared:libs:kotlin:pgmq-client",
        ":shared:libs:kotlin:doc-parser",
        ":shared:libs:kotlin:docwh-operator-auth",
        // capabilities-client TRIMMED at SV-P1 S2 (2026-07-11): no external consumer
        // (kantheon keeps its own copy; nothing published depends on it). Publishing it
        // would be a maintenance promise with no taker — re-add here if a consumer appears.
    )
// Security floors for libraries that mostly arrive through other libraries, so that no runtime
// classpath resolves an older one. A published library declares its own floors in its own build
// file, and only for what it brings in: a constraint travels to its consumers.
subprojects {
    if (path in publishableLibs) return@subprojects
    plugins.withId("org.jetbrains.kotlin.jvm") {
        listOf(
            rootProject.libs.jackson.databind,
            rootProject.libs.jackson.annotations,
            rootProject.libs.guava,
            rootProject.libs.json.smart,
            rootProject.libs.httpcore5.asProvider(),
            rootProject.libs.httpcore5.h2,
            rootProject.libs.httpclient5,
            rootProject.libs.bouncycastle,
        ).forEach { floor ->
            dependencies.constraints.add("implementation", floor) { because("security floor") }
        }
    }
}
// SV-P1 S4 — Maven Central coordinates need a per-artifact name + description
// (the GH Packages POM did not). artifactId = project.name except `:shared:proto`
// → `server-proto` (a bare "proto" coordinate is too generic).
val pomMeta: Map<String, Triple<String, String, String>> =
    mapOf(
        // path to Triple(artifactId, POM name, POM description)
        ":shared:proto" to Triple("server-proto", "TTR Server Proto", "gRPC/protobuf wire contracts for the TTR read-spine services (meta.v1, query.v1, translate.v1, validate.v1, dispatch.v1, worker.v1, transfer.v1, metis.v1, …)."),
        ":shared:libs:kotlin:otel-config" to Triple("otel-config", "TTR Server OTel Config", "OpenTelemetry bootstrap shared by the TTR read-spine services."),
        ":shared:libs:kotlin:logging-config" to Triple("logging-config", "TTR Server Logging Config", "Logback/structured-logging bootstrap shared by the TTR read-spine services."),
        ":shared:libs:kotlin:ktor-configurator" to Triple("ktor-configurator", "TTR Server Ktor Configurator", "Shared Ktor server bootstrap (routing, health, OTel, error handling) for the TTR read-spine services."),
        ":shared:libs:kotlin:db-common" to Triple("db-common", "TTR Server DB Common", "Shared JDBC/connection-pool helpers for the TTR worker services."),
        ":shared:libs:kotlin:data-formatter" to Triple("data-formatter", "TTR Server Data Formatter", "Shared result/value formatting for the TTR read-spine services."),
        ":shared:libs:kotlin:lex-matcher-core" to Triple("lex-matcher-core", "TTR Lex Matcher Core", "The embedded fuzzy-matching engine (token index + vocabulary, index-first retrieval, cascade) for the TTR services."),
        ":shared:libs:kotlin:text" to Triple("text", "TTR Text", "The one S-2 text fold (lowercase → NFD → strip marks) every TTR matcher shares."),
        ":shared:libs:kotlin:fuzzy-common" to Triple("fuzzy-common", "TTR Server Fuzzy Common", "Shared fuzzy-matching types for the TTR services."),
        ":shared:libs:kotlin:whois-common" to Triple("whois-common", "TTR Server Whois Common", "Shared identity/role-source (roleSource: bearer|whois) types for the TTR services."),
        ":shared:libs:kotlin:keycloak-auth" to Triple("keycloak-auth", "TTR Server Keycloak Auth", "Shared Keycloak/OBO bearer-auth helpers for the TTR services."),
        ":shared:libs:kotlin:meta-client" to Triple("meta-client", "TTR Meta Client", "gRPC client for the metadata service (meta.v1)."),
        ":shared:libs:kotlin:llm-client" to Triple("llm-client", "TTR LLM Client", "Client for the llm-gateway service (llm.v1)."),
        ":shared:libs:kotlin:transfer-core" to Triple("transfer-core", "TTR Transfer Core", "The Charon transfer seam (MoveExecutor + Plan + CharonError over transfer.v1) for in-process embedding behind a TransferMover."),
        ":shared:libs:kotlin:grounding-core" to Triple("grounding-core", "TTR Grounding Core", "The grounding kernel's plan.v1 recipe scaffolding: Expression builders (PlanExpr) and the derived SQL preview (SqlRenderer)."),
        ":shared:libs:kotlin:grounding-lexicon" to Triple("grounding-lexicon", "TTR Grounding Lexicon", "The ground:<kind> trigger slice read from the compiled lexicon archive (GroundingSlice, GroundingSliceSource)."),
        ":shared:proto-docwh" to Triple("proto-docwh", "TTR Document Warehouse Proto", "gRPC/protobuf wire contracts of the document warehouse Store and Pipeline services (docwh.store.v1, docwh.pipeline.v1)."),
        ":shared:libs:kotlin:dx-protocol" to Triple("dx-protocol", "TTR Document Extraction Protocol", "Document extraction work-item and completion JSON, the structural type registry and the pack YAML parser."),
        ":shared:libs:kotlin:dx-fixtures" to Triple("dx-fixtures", "TTR Document Extraction Fixtures", "The document extraction fixtures as resources: wire samples, the structural type registry and schemas, the hartland-mini pack, with a sha256 index."),
        ":shared:libs:kotlin:pgmq-client" to Triple("pgmq-client", "TTR pgmq Client", "A plain JDBC client for pgmq queues, with the pgmq 1.13.0 SQL-only install as a Flyway migration location."),
        ":shared:libs:kotlin:doc-parser" to Triple("doc-parser", "TTR Document Parser", "Parses Markdown, HTML, PDF, plain text and JSON sections into a document node tree for ingestion."),
        ":shared:libs:kotlin:docwh-operator-auth" to Triple("docwh-operator-auth", "TTR Document Warehouse Operator Auth", "Resolves operator bearer identities and realm roles (RS256 over JWKS) for the document warehouse Pipeline."),
    )

// Licences of third-party material a published library ships besides its Apache-2.0 code, as NOTICE
// records them: Triple(name, url, comments), added to that library's POM after Apache-2.0.
val extraLicences: Map<String, List<Triple<String, String, String>>> =
    mapOf(
        ":shared:libs:kotlin:pgmq-client" to
            listOf(
                Triple(
                    "The PostgreSQL License",
                    "https://github.com/Collite/ttr-server/blob/master/shared/libs/kotlin/pgmq-client/LICENSE-pgmq",
                    "pgmq 1.13.0 SQL-only install, vendored unchanged; the full text ships as META-INF/LICENSE-pgmq.",
                ),
            ),
        ":shared:libs:kotlin:dx-protocol" to
            listOf(
                Triple(
                    "The MIT License",
                    "https://github.com/Collite/ttr-server/blob/master/shared/libs/kotlin/dx-protocol/src/main/resources/META-INF/LICENSE-PyYAML",
                    "PackYaml adapts seven implicit resolver patterns from PyYAML 6.0.3; the full text ships as META-INF/LICENSE-PyYAML.",
                ),
            ),
    )

subprojects {
    if (path !in publishableLibs) return@subprojects
    // vanniktech owns the publication (adds the sources + javadoc jars Central
    // requires) and the Central Portal target; the GH Packages block below stays
    // the pre-release staging lane (RO-17: Central is the public registry).
    apply(plugin = "com.vanniktech.maven.publish")
    val (artifact, pomName, pomDescription) =
        pomMeta[path] ?: error("publishableLibs entry $path has no pomMeta (name/description) — Central requires both")
    extensions.configure<com.vanniktech.maven.publish.MavenPublishBaseExtension> {
        publishToMavenCentral()
        // Central requires signatures; the Central CI lane supplies the key. Local
        // builds + the GH Packages staging lane don't sign — gate on the key so
        // signAllPublications() doesn't hard-fail those (it fails a non-SNAPSHOT
        // version when unkeyed).
        if (providers.environmentVariable("ORG_GRADLE_PROJECT_signingInMemoryKey").isPresent ||
            providers.gradleProperty("signingInMemoryKey").isPresent
        ) {
            signAllPublications()
        }
        coordinates("org.tatrman", artifact, version.toString())
        pom {
            name.set(pomName)
            description.set(pomDescription)
            inceptionYear.set("2025")
            url.set("https://github.com/Collite/ttr-server")
            licenses {
                license {
                    name.set("The Apache License, Version 2.0")
                    url.set("https://www.apache.org/licenses/LICENSE-2.0.txt")
                    distribution.set("https://www.apache.org/licenses/LICENSE-2.0.txt")
                }
                extraLicences[path].orEmpty().forEach { (licenceName, licenceUrl, licenceComments) ->
                    license {
                        name.set(licenceName)
                        url.set(licenceUrl)
                        distribution.set("repo")
                        comments.set(licenceComments)
                    }
                }
            }
            developers {
                developer {
                    id.set("collite")
                    name.set("Collite")
                    url.set("https://github.com/Collite")
                }
            }
            scm {
                connection.set("scm:git:https://github.com/Collite/ttr-server.git")
                developerConnection.set("scm:git:git@github.com:Collite/ttr-server.git")
                url.set("https://github.com/Collite/ttr-server")
            }
        }
    }
    extensions.configure<org.gradle.api.publish.PublishingExtension> {
        repositories {
            maven {
                name = "GitHubPackages"
                url = uri("https://maven.pkg.github.com/Collite/ttr-server")
                credentials {
                    username = providers.gradleProperty("gpr.user").orNull ?: System.getenv("GITHUB_ACTOR")
                    password = providers.gradleProperty("gpr.token").orNull ?: System.getenv("GITHUB_TOKEN")
                }
            }
        }
    }
}
