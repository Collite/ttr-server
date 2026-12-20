// SPDX-License-Identifier: Apache-2.0
// Does every org.tatrman artifact on Maven Central resolve, at its newest version and on its own, for someone who has
// Maven Central only? See README.md beside this file.
import java.net.HttpURLConnection
import java.net.URI
import org.gradle.api.attributes.Attribute

// `java-library`, not `base`: variant-aware modules (Guava) need the JVM attributes it puts on runtimeClasspath.
// Nothing is compiled.
plugins {
    `java-library`
}

val central = "https://repo1.maven.org/maven2"

// -PalsoFrom=<maven repository folder> tries a repair before it is published. A run with it proves nothing public.
val alsoFrom = findProperty("alsoFrom") as String?

repositories {
    alsoFrom?.let { folder ->
        maven {
            url = uri(rootDir.resolve(folder))
            content { includeGroup("org.tatrman") }
        }
    }
    mavenCentral() // No GitHub Packages and no credentials: that is the whole claim.
}

fun read(url: String): String {
    var failure: Exception? = null
    repeat(3) { attempt ->
        try {
            val connection = URI(url).toURL().openConnection() as HttpURLConnection
            connection.connectTimeout = 30_000
            connection.readTimeout = 30_000
            return connection.inputStream.bufferedReader().use { it.readText() }
        } catch (e: java.io.IOException) {
            failure = e
            Thread.sleep(2_000L * (attempt + 1))
        }
    }
    throw GradleException("could not read $url, so nothing is known", failure)
}

/** Every artifact of the group, from Central's own index, at the version its metadata calls the release. */
fun newestOnCentral(): Map<String, String> {
    val artifacts =
        Regex("href=\"([a-z0-9][a-z0-9-]*)/\"")
            .findAll(read("$central/org/tatrman/"))
            .map { it.groupValues[1] }
            .toSortedSet()
    // An index that changed its shape must not read as "nothing to check".
    val known = listOf("server-proto", "ttr-plan-proto")
    check(artifacts.containsAll(known)) { "Central's index of org.tatrman lists none of $known: $artifacts" }
    return artifacts.associateWith { artifact ->
        val metadata = read("$central/org/tatrman/$artifact/maven-metadata.xml")
        requireNotNull(Regex("<release>([^<]+)</release>").find(metadata)) { "no <release> for $artifact" }
            .groupValues[1]
    }
}

tasks.register("verifyPublicResolution") {
    // One configuration per artifact: resolved together, a newer version asked by one would hide what another lacks.
    val runtime = configurations.runtimeClasspath.get().attributes
    val alone =
        newestOnCentral().map { (artifact, version) ->
            val coordinate = "org.tatrman:$artifact:$version"
            val configuration = configurations.detachedConfiguration(dependencies.create(coordinate))
            runtime.keySet().forEach { key ->
                @Suppress("UNCHECKED_CAST")
                val attribute = key as Attribute<Any>
                configuration.attributes.attribute(attribute, runtime.getAttribute(attribute)!!)
            }
            coordinate to configuration
        }
    val alsoUsed = alsoFrom
    doLast {
        val broken =
            alone.mapNotNull { (coordinate, configuration) ->
                try {
                    configuration.files
                    null
                } catch (e: Exception) {
                    val cause = generateSequence<Throwable>(e) { it.cause }.last()
                    coordinate to cause.message.orEmpty().lineSequence().first()
                }
            }
        if (alsoUsed != null) println("NOT A PROOF: org.tatrman was also looked for in $alsoUsed")
        println("${alone.size - broken.size} of ${alone.size} org.tatrman artifacts resolve")
        if (broken.isNotEmpty()) {
            throw GradleException(
                broken.joinToString("\n", prefix = "do not resolve from Maven Central:\n") { (coordinate, why) ->
                    "  $coordinate: $why"
                },
            )
        }
    }
}
