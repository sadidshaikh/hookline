package dev.hookline.api.config;

import dev.hookline.api.auth.SessionProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

/** Dashboard sessions: their settings, and scheduling for the expired-session cleanup. */
@Configuration
@EnableScheduling
@EnableConfigurationProperties(SessionProperties.class)
public class SessionConfig {
}
