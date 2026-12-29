package dev.hookline.api.config;

import java.io.IOException;
import java.time.Duration;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.Resource;
import org.springframework.http.CacheControl;
import org.springframework.web.servlet.config.annotation.ResourceHandlerRegistry;
import org.springframework.web.servlet.config.annotation.ViewControllerRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;
import org.springframework.web.servlet.resource.PathResourceResolver;

/**
 * Serves the dashboard's built files from the jar at {@code /dashboard/} (ADR-011, docs/08-dashboard.md §5). The
 * dashboard routes in the browser, so a page URL such as {@code /dashboard/apps/shoestore} has no file: those
 * answer with {@code index.html}, and the app shows the page. A missing file with an extension (a stale
 * {@code assets/…js}) stays a 404 rather than getting HTML in its place. Security headers: {@code DashboardHeadersFilter}.
 */
@Configuration
public class DashboardConfig implements WebMvcConfigurer {
    private static final String LOCATION = "classpath:/static/dashboard/";

    @Override
    public void addResourceHandlers(ResourceHandlerRegistry registry) {
        // Built files have a content hash in their name, so a browser may keep them for good.
        registry.addResourceHandler("/dashboard/assets/**")
                .addResourceLocations(LOCATION + "assets/")
                .setCacheControl(CacheControl.maxAge(Duration.ofDays(365)).cachePublic().immutable());
        // index.html names the current hashed files, so it is checked with the server on every load.
        registry.addResourceHandler("/dashboard/**")
                .addResourceLocations(LOCATION)
                .setCacheControl(CacheControl.noCache())
                .resourceChain(true)
                .addResolver(new SpaFallbackResolver());
    }

    @Override
    public void addViewControllers(ViewControllerRegistry registry) {
        registry.addRedirectViewController("/", "/dashboard/");
        registry.addRedirectViewController("/dashboard", "/dashboard/");
        // The resource handler ignores an empty path, so the dashboard's root page is forwarded explicitly.
        registry.addViewController("/dashboard/").setViewName("forward:/dashboard/index.html");
    }

    /** The file if it exists; otherwise {@code index.html} for page paths (no extension in the last segment). */
    static class SpaFallbackResolver extends PathResourceResolver {
        @Override
        protected Resource getResource(String resourcePath, Resource location) throws IOException {
            Resource file = location.createRelative(resourcePath);
            if (!resourcePath.isEmpty() && file.isReadable()) {
                return file;
            }
            String last = resourcePath.substring(resourcePath.lastIndexOf('/') + 1);
            if (last.contains(".")) {
                return null;
            }
            Resource index = location.createRelative("index.html");
            return index.isReadable() ? index : null;
        }
    }
}
