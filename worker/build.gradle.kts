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
}
