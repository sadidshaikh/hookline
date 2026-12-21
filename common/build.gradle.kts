plugins {
    `java-library`
}

dependencies {
    // Message records expose JsonNode payloads, so Jackson is part of this module's API.
    api("tools.jackson.core:jackson-databind")
}
