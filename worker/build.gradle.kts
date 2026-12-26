plugins {
    alias(libs.plugins.spring.boot)
}

dependencies {
    implementation(project(":common"))
    implementation("org.springframework.boot:spring-boot-starter-webmvc")
    implementation("org.springframework.boot:spring-boot-starter-actuator")
    implementation("org.springframework.boot:spring-boot-starter-kafka")
    // Reads config and writes history. The schema itself is owned and migrated by api.
    implementation("org.springframework.boot:spring-boot-starter-jdbc")
    implementation("com.github.ben-manes.caffeine:caffeine")
    // Delivery gate: circuit breaker, in-flight leases and rate limits, in Lua scripts (04-LLD §4.5).
    implementation("org.springframework.boot:spring-boot-starter-data-redis")
    // Outbound webhooks: classic (blocking) API on virtual threads (ADR-009).
    implementation("org.apache.httpcomponents.client5:httpclient5")
    runtimeOnly("org.postgresql:postgresql")
    runtimeOnly("io.micrometer:micrometer-registry-prometheus")

    // Integration tests against real Kafka, Postgres and Redis in containers (docs/06 §1).
    testImplementation("org.testcontainers:testcontainers-junit-jupiter")
    testImplementation("org.testcontainers:testcontainers-kafka")
    testImplementation("org.testcontainers:testcontainers-postgresql")
    testImplementation("org.awaitility:awaitility")
    // The schema belongs to api; tests apply api's migrations with Flyway.
    testImplementation("org.springframework.boot:spring-boot-starter-flyway")
    testImplementation("org.flywaydb:flyway-database-postgresql")
}
