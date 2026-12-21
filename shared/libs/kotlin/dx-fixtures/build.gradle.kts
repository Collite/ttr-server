// SPDX-License-Identifier: Apache-2.0
import java.security.MessageDigest

plugins {
    base
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.ktlint)
    `java-library`
}

// The DX fixtures' one source. This module ships it whole as resources under `dx-fixtures/`, with an index of every
// file's sha256 (`dx-fixtures/INDEX.sha256`), so a repository that tests against the fixtures takes this artefact
// instead of keeping a copy.
val fixtures = rootProject.layout.projectDirectory.dir("shared/proto/fixtures/dx")

val fixturesIndex =
    tasks.register("fixturesIndex") {
        val source = fixtures
        val out = layout.buildDirectory.dir("generated/fixtures-index")
        inputs.dir(source).withPathSensitivity(PathSensitivity.RELATIVE)
        outputs.dir(out)
        doLast {
            val root = source.asFile
            val lines =
                root
                    .walkTopDown()
                    .filter { it.isFile }
                    .map { it.relativeTo(root).invariantSeparatorsPath to it }
                    .sortedBy { it.first }
                    .map { (path, file) ->
                        val digest = MessageDigest.getInstance("SHA-256").digest(file.readBytes())
                        digest.joinToString("") { b -> "%02x".format(b) } + "  " + path
                    }.toList()
            val target = out.get().file("dx-fixtures/INDEX.sha256").asFile
            target.parentFile.mkdirs()
            target.writeText(lines.joinToString("\n", postfix = "\n"))
        }
    }

tasks.processResources {
    from(fixtures) { into("dx-fixtures") }
    from(fixturesIndex)
}

tasks.test {
    useJUnitPlatform()
    inputs.dir(fixtures).withPathSensitivity(PathSensitivity.RELATIVE)
    systemProperty("dx.fixtures", fixtures.asFile.absolutePath)
}

dependencies {
    implementation(libs.kotlin.stdlib)

    testImplementation(libs.bundles.kotest)
}
