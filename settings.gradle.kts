plugins {
    // Downloads the JDK named by the toolchain (Java 25) if it is not installed.
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

rootProject.name = "hookline"

dependencyResolutionManagement {
    repositories {
        mavenCentral()
        // Node.js for the dashboard build (node-gradle plugin, api/build.gradle.kts). Declared here rather than by
        // the plugin, because a repository added in a project would make Gradle ignore the ones above.
        ivy {
            name = "Node.js"
            setUrl("https://nodejs.org/dist/")
            patternLayout { artifact("v[revision]/[artifact](-v[revision]-[classifier]).[ext]") }
            metadataSources { artifact() }
            content { includeModule("org.nodejs", "node") }
        }
    }
}

include("common", "api", "worker", "mock-receiver")
