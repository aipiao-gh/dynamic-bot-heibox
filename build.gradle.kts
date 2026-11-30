import org.gradle.api.file.DuplicatesStrategy
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    kotlin("jvm") version "2.4.0"
}

group = "top.colter.dynamic"
version = "0.1.0"

repositories {
    mavenCentral()
}

dependencies {
    val core = "top.colter.dynamic:dynamic-bot-core:0.0.7"
    compileOnly(core)
    compileOnly("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")
    compileOnly("org.jetbrains.kotlinx:kotlinx-serialization-json:1.11.0")
    testImplementation(core)
    testImplementation(kotlin("test-junit5"))
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    jvmToolchain(21)
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
        freeCompilerArgs.add("-Xjdk-release=17")
    }
}

tasks.test {
    useJUnitPlatform()
}

// All dependencies are provided by dynamic-bot 0.0.11.
tasks.register<Jar>("fatJar") {
    group = "build"
    description = "Assembles the installable dynamic-bot plugin."
    archiveClassifier.set("all")
    duplicatesStrategy = DuplicatesStrategy.FAIL
    from(sourceSets.main.map { it.output })
}
