import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    kotlin("jvm") version "2.2.10"
    `java-library`
    application
}

version = "0.1.0"

repositories {
    mavenCentral()
}

dependencies {
    api("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.8.1")
    testImplementation("junit:junit:4.13.2")
}

java {
    sourceCompatibility = JavaVersion.VERSION_1_8
    targetCompatibility = JavaVersion.VERSION_1_8
}

kotlin.compilerOptions {
    jvmTarget = JvmTarget.JVM_1_8
}

application {
    mainClass.set("adbpeerlink.RelayMainKt")
}

val adbTestComponent = providers.gradleProperty("adbTestComponent")
val adbTestOptions = mapOf(
    "adbTestComponent" to "--test-service",
    "adbSerialA" to "--serial-a",
    "adbSerialB" to "--serial-b",
    "adbExecutable" to "--adb",
    "adbTestTimeoutMs" to "--timeout-ms",
    "adbReadyTimeoutMs" to "--ready-timeout-ms",
).map { (property, flag) -> Triple(property, flag, providers.gradleProperty(property)) }

tasks.register<JavaExec>("adbTest") {
    group = "verification"
    description = "Run an installed Android peer test service on two ADB devices."
    classpath = sourceSets.main.get().runtimeClasspath
    mainClass.set(application.mainClass)
    argumentProviders.add(CommandLineArgumentProvider {
        if (!adbTestComponent.isPresent) {
            throw GradleException("Set -PadbTestComponent to the installed test service component")
        }
        adbTestOptions.flatMap { (_, flag, value) ->
            value.orNull?.let { listOf(flag, it) }.orEmpty()
        }
    })
    doFirst {
        val windows = System.getProperty("os.name").startsWith("Windows")
        val wrapper = if (windows) ".\\gradlew.bat" else "./gradlew"
        val options = adbTestOptions.mapNotNull { (property, _, value) ->
            value.orNull?.let {
                val argument = "-P$property=$it"
                val escaped = if (windows) argument.replace("'", "''") else argument.replace("'", "'\"'\"'")
                "'$escaped'"
            }
        }
        systemProperty("adbpeerlink.gradleRetryCommand", (listOf(wrapper, "adbTest") + options).joinToString(" "))
    }
}
