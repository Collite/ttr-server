// SPDX-License-Identifier: Apache-2.0
plugins {
    base
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.ktlint)
    `java-library`
}

dependencies {
    implementation(libs.kotlin.stdlib)
    testImplementation(libs.bundles.kotest)

    "componentTestImplementation"(project(":shared:libs:kotlin:dx-protocol"))
    "componentTestImplementation"(libs.testcontainers.postgresql)
    "componentTestImplementation"(project(":shared:libs:kotlin:component-testkit"))
    "componentTestImplementation"(libs.postgresql)
    "componentTestImplementation"(libs.hikaricp)
    "componentTestImplementation"(libs.flyway.core)
    "componentTestImplementation"(libs.flyway.pgsql)
    "componentTestImplementation"(libs.kotlinx.serialization.json)
}

tasks.processResources {
    from("LICENSE-pgmq") { into("META-INF") }
}

tasks.test {
    useJUnitPlatform()
    inputs.file(layout.projectDirectory.file("LICENSE-pgmq"))
}

tasks.named<Test>("componentTest") {
    val fixtures = rootProject.layout.projectDirectory.dir("shared/proto/fixtures/dx")
    val peer = rootProject.layout.projectDirectory.dir("workers/worker-docproc")
    systemProperty("dx.fixtures", fixtures.asFile.absolutePath)
    inputs.dir(fixtures).withPathSensitivity(PathSensitivity.RELATIVE)
    if (peer.file("tests/roundtrip_peer.py").asFile.isFile) {
        systemProperty("dx.workerDocprocDir", peer.asFile.absolutePath)
        val peerSources =
            fileTree(peer) {
                include("src/**", "tests/**", "pyproject.toml", "uv.lock")
                exclude("**/__pycache__/**", "**/.pytest_cache/**")
            }
        inputs.files(peerSources).withPathSensitivity(PathSensitivity.RELATIVE)
    }
    val requirePeer =
        providers
            .gradleProperty("dx.requirePeer")
            .orElse(providers.environmentVariable("DX_REQUIRE_PEER"))
    systemProperty("dx.requirePeer", requirePeer.getOrElse("false"))
    providers.gradleProperty("dx.bench").orNull?.let { systemProperty("dx.bench", it) }
    testLogging { showStandardStreams = true }
}
