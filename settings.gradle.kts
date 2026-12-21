plugins {
    // Downloads the JDK named by the toolchain (Java 25) if it is not installed.
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

rootProject.name = "hookline"

dependencyResolutionManagement {
    repositories {
        mavenCentral()
    }
}

include("common", "api", "worker", "mock-receiver")
