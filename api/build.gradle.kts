import com.github.gradle.node.npm.task.NpmTask

plugins {
    alias(libs.plugins.spring.boot)
    alias(libs.plugins.node.gradle)
}

dependencies {
    implementation(project(":common"))
    implementation("org.springframework.boot:spring-boot-starter-webmvc")
    implementation("org.springframework.boot:spring-boot-starter-validation")
    implementation("org.springframework.boot:spring-boot-starter-actuator")
    implementation("org.springframework.boot:spring-boot-starter-jdbc")
    // api owns the schema: it runs the Flyway migrations on startup.
    implementation("org.springframework.boot:spring-boot-starter-flyway")
    implementation("org.flywaydb:flyway-database-postgresql")
    implementation("org.springframework.boot:spring-boot-starter-kafka")
    implementation("org.springframework.boot:spring-boot-starter-data-redis")
    implementation("com.github.ben-manes.caffeine:caffeine")
    runtimeOnly("org.postgresql:postgresql")
    runtimeOnly("io.micrometer:micrometer-registry-prometheus")
}

// The dashboard (docs/08-dashboard.md §5, ADR-011): built from ../dashboard with a Node the plugin downloads, and
// copied into the jar as static files served at /dashboard. `-PskipDashboard` leaves it out for fast backend builds.
val dashboardDir = rootProject.layout.projectDirectory.dir("dashboard")

node {
    download.set(true)
    version.set("26.15.1")
    distBaseUrl.set(null as String?) // the repository is declared in settings.gradle.kts
    npmInstallCommand.set("ci")
    nodeProjectDir.set(dashboardDir.asFile)
}

val buildDashboard = tasks.register<NpmTask>("buildDashboard") {
    description = "Builds the dashboard into dashboard/dist."
    dependsOn(tasks.npmInstall)
    args.set(listOf("run", "build"))
    // The API types are generated from openapi.yaml during the build, so the contract is an input and the
    // generated file is not.
    inputs.files(fileTree(dashboardDir.dir("src")) { exclude("api/schema.d.ts") })
    inputs.dir(dashboardDir.dir("public"))
    inputs.files(dashboardDir.files("index.html", "package.json", "package-lock.json", "tsconfig.json", "vite.config.ts"))
    inputs.file(rootProject.layout.projectDirectory.file("docs/api/openapi.yaml"))
    outputs.dir(dashboardDir.dir("dist"))
}

if (!providers.gradleProperty("skipDashboard").isPresent) {
    tasks.processResources {
        from(buildDashboard) { into("static/dashboard") }
    }
}
