package dev.hookline.api.config;

import dev.hookline.api.auth.CurrentTenantResolver;
import dev.hookline.common.ssrf.AddressPolicy;
import dev.hookline.common.ssrf.HostResolver;
import dev.hookline.common.ssrf.UrlValidator;
import java.util.List;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.method.support.HandlerMethodArgumentResolver;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

@Configuration
@EnableConfigurationProperties(SsrfProperties.class)
public class WebConfig implements WebMvcConfigurer {

    @Override
    public void addArgumentResolvers(List<HandlerMethodArgumentResolver> resolvers) {
        resolvers.add(new CurrentTenantResolver());
    }

    @Bean
    UrlValidator urlValidator(SsrfProperties ssrf) {
        return new UrlValidator(new AddressPolicy(ssrf.allowedHosts()), ssrf.allowHttp(), HostResolver.system());
    }
}
