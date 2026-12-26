package dev.hookline.worker.config;

import dev.hookline.common.ssrf.AddressPolicy;
import dev.hookline.common.ssrf.HostResolver;
import dev.hookline.worker.delivery.ResultClassifier;
import dev.hookline.worker.delivery.RetrySchedule;
import dev.hookline.worker.delivery.Router;
import dev.hookline.worker.delivery.SafeDnsResolver;
import dev.hookline.worker.delivery.WebhookHttpClient;
import java.time.Clock;
import java.util.concurrent.ThreadLocalRandom;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class DeliveryConfig {

    @Bean
    Clock clock() {
        return Clock.systemUTC();
    }

    @Bean
    SafeDnsResolver safeDnsResolver(WorkerProperties properties) {
        return new SafeDnsResolver(new AddressPolicy(properties.ssrf().allowedHosts()), HostResolver.system());
    }

    @Bean(destroyMethod = "close")
    WebhookHttpClient webhookHttpClient(SafeDnsResolver dnsResolver, WorkerProperties properties) {
        return new WebhookHttpClient(dnsResolver, properties.worker().delivery());
    }

    @Bean
    ResultClassifier resultClassifier() {
        return new ResultClassifier();
    }

    @Bean
    RetrySchedule retrySchedule(WorkerProperties properties) {
        return new RetrySchedule(properties.retry().delays(), properties.retry().jitterMax(),
                properties.deferred().delay(), () -> ThreadLocalRandom.current().nextDouble());
    }

    @Bean
    Router router(RetrySchedule schedule) {
        return new Router(schedule);
    }
}
