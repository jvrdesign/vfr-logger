// Pure Kotlin/JVM: the port of vfrlog/ (kwp, tables, ramvars, scheduler,
// session, recorder, sim). No Android imports, so `gradlew :core:test` runs on
// the PC without a phone.
plugins {
    alias(libs.plugins.kotlin.jvm)
}

// Java 17 bytecode, same as :app, compiled with whatever JDK runs Gradle
// (Android Studio's bundled JBR).
java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}
kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    testImplementation(libs.kotlin.test)
    testImplementation(libs.kotlinx.serialization.json)   // reads tests/vectors.json
}

tasks.test {
    useJUnitPlatform()
    // Shared with the Python tests; written by tests/make_vectors.py.
    val vectors = rootProject.file("../tests/vectors.json")
    inputs.file(vectors)
    inputs.file(rootProject.file("../tests/example.vfrvars"))
    systemProperty("vfrlog.vectors", vectors.absolutePath)
    testLogging { events("passed", "failed", "skipped") }
}
