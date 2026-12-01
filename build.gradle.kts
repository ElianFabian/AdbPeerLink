import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    kotlin("jvm") version "2.2.10"
    `java-library`
    id("com.android.application") version "9.2.1" apply false
    id("com.android.library") version "9.2.1" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.2.10" apply false
    application
}

val jitpack = providers.environmentVariable("JITPACK").orNull == "true"
val publicationGroup = if (jitpack) {
    val ownerGroup = providers.environmentVariable("GROUP").get()
    val repository = providers.environmentVariable("ARTIFACT").get()
    "$ownerGroup.$repository"
} else {
    "dev.adbpeerlink"
}
val publicationVersion = if (jitpack) providers.environmentVariable("VERSION").get() else "0.2.0"

allprojects {
    group = publicationGroup
    version = publicationVersion
}

repositories {
    mavenCentral()
}

dependencies {
    api(project(":transport"))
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

tasks.register<JavaExec>("adbSample") {
    group = "application"
    description = "Launch the installed interactive peer sample on two or three ADB devices."
    dependsOn(":sample:assembleDebug")
    classpath = sourceSets.main.get().runtimeClasspath
    mainClass.set(application.mainClass)
    standardInput = System.`in`
    argumentProviders.add(CommandLineArgumentProvider {
        val sampleOptions = adbTestOptions.filter { (property, _, _) ->
            property in setOf("adbSerialA", "adbSerialB", "adbExecutable")
        } + Triple("adbSerialC", "--serial-c", providers.gradleProperty("adbSerialC"))
        listOf("--sample") + sampleOptions.flatMap { (_, flag, value) ->
            value.orNull?.let { listOf(flag, it) }.orEmpty()
        }
    })
}


tasks.register<JavaExec>("adbWatch") {
    group = "application"
    description = "Keep an interactive relay in sync with authorized ADB devices."
    classpath = sourceSets.main.get().runtimeClasspath
    mainClass.set(application.mainClass)
    standardInput = System.`in`
    val activity = providers.gradleProperty("adbAppActivity")
    val adb = providers.gradleProperty("adbExecutable")
    argumentProviders.add(CommandLineArgumentProvider {
        listOf("--watch") +
            activity.orNull?.let { listOf("--activity", it) }.orEmpty() +
            adb.orNull?.let { listOf("--adb", it) }.orEmpty()
    })
}
