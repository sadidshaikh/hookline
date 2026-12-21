package dev.hookline.api.config;

import dev.hookline.api.ingest.IngestProperties;
import dev.hookline.common.messages.MessageCodec;
import io.lettuce.core.ClientOptions;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.data.redis.autoconfigure.LettuceClientOptionsBuilderCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
@EnableConfigurationProperties(IngestProperties.class)
public class IngestConfig {

    /** Kafka message format, independent of the web layer's JSON settings. */
    @Bean
    MessageCodec messageCodec() {
        return new MessageCodec();
    }

    /**
     * While Redis is disconnected, fail commands immediately instead of queueing them until the timeout. Ingest
     * fails open on Redis errors, so failing fast keeps ingest latency normal during a Redis outage.
     */
    @Bean
    LettuceClientOptionsBuilderCustomizer rejectCommandsWhileDisconnected() {
        return options -> options.disconnectedBehavior(ClientOptions.DisconnectedBehavior.REJECT_COMMANDS);
    }
}
