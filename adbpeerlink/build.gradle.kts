plugins {
    id("com.android.library")
    `maven-publish`
}

android {
    namespace = "adbpeerlink"
    compileSdk = 36
    defaultConfig { minSdk = 26 }

    publishing {
        singleVariant("release") {
            withSourcesJar()
        }
    }
}

repositories {
    google()
    mavenCentral()
}

dependencies {
    api(project(":transport"))
    testImplementation("junit:junit:4.13.2")
}

publishing {
    publications {
        register<MavenPublication>("release") {
            afterEvaluate { from(components["release"]) }
        }
    }
}
