// SPDX-License-Identifier: Apache-2.0
import com.google.protobuf.gradle.*

plugins {
    `java-library`
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.protobuf)
    alias(libs.plugins.ktlint)
}

val protobufVersion =
    libs.versions.protobuf
        .asProvider()
        .get()

dependencies {
    constraints {
        implementation(libs.guava) { because("security floor") }
    }
    api(project(":shared:proto"))
    api(libs.protobuf.java)
    api(libs.protobuf.kotlin)
    api(libs.grpc.stub)
    api(libs.grpc.protobuf)
    api(libs.grpc.kotlin.stub)
    // Generated grpc-kotlin stubs reference kotlinx.coroutines.flow.Flow.
    api(libs.kotlinx.coroutines.core)

    testImplementation(libs.bundles.kotest)
}

protobuf {
    protoc {
        artifact = "com.google.protobuf:protoc:$protobufVersion"
    }
    plugins {
        id("grpc") {
            artifact = "io.grpc:protoc-gen-grpc-java:1.78.0"
        }
        id("grpckt") {
            artifact = "io.grpc:protoc-gen-grpc-kotlin:1.5.0:jdk8@jar"
        }
    }
    generateProtoTasks {
        all().forEach { task ->
            // The descriptor set the breaking check reads (scripts/proto_breaking.sh), the same
            // way :shared:proto writes it. Imports included, so the set resolves on its own.
            task.generateDescriptorSet = true
            task.descriptorSetOptions.includeImports = true
            task.descriptorSetOptions.path =
                layout.buildDirectory
                    .file("descriptors/${task.sourceSet.name}.desc")
                    .get()
                    .asFile.path
            task.builtins {
                id("kotlin") { }
            }
            task.plugins {
                id("grpc")
                id("grpckt")
            }
        }
    }
}

tasks.named<Test>("test") {
    useJUnitPlatform()
    val descriptor = layout.buildDirectory.file("descriptors/main.desc")
    inputs.file(descriptor)
    systemProperty("docwh.descriptor", descriptor.get().asFile.absolutePath)
    inputs.dir("src/main/proto")
}

ktlint {
    // Generated proto Kotlin sources are not human-authored — exclude.
    filter {
        exclude { it.file.path.contains("/build/generated/") }
    }
}
