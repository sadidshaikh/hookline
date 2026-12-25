package dev.hookline.worker.delivery;

import dev.hookline.worker.config.WorkerProperties;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.apache.hc.client5.http.classic.methods.HttpPost;
import org.apache.hc.client5.http.config.ConnectionConfig;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.core5.http.ClassicHttpResponse;
import org.apache.hc.core5.http.ContentType;
import org.apache.hc.core5.http.Header;
import org.apache.hc.core5.http.HttpEntity;
import org.apache.hc.core5.http.io.entity.ByteArrayEntity;
import org.apache.hc.core5.util.TimeValue;
import org.apache.hc.core5.util.Timeout;

/**
 * Sends one webhook POST (docs/04-low-level-design.md §4.8). Blocking API: each call runs on its own virtual thread,
 * so a call waiting 15 s on a slow receiver costs almost nothing.
 *
 * <ul>
 *   <li><b>Total deadline 15 s.</b> HttpClient's own timeouts apply per step (connect, each socket read), so a
 *       receiver sending one byte every few seconds could hold a call forever. A timer cancels any call still
 *       running at 15 s, which closes its connection.</li>
 *   <li><b>At most 1 KB of the response is read.</b> If the body is longer, the connection is closed instead of
 *       reading the rest. Compression is off, so 1 KB on the wire is 1 KB read (no decompression bomb).</li>
 *   <li><b>No redirects, no automatic retries, no cookies, no proxy.</b> Retries are Hookline's decision (tiers),
 *       and a redirect could point at an internal address.</li>
 *   <li><b>SSRF:</b> every connection is resolved by {@link SafeDnsResolver}.</li>
 * </ul>
 */
public class WebhookHttpClient implements AutoCloseable {

    static final int MAX_BODY_BYTES = 1024;

    private final CloseableHttpClient client;
    private final ScheduledThreadPoolExecutor deadlines;
    private final Duration totalTimeout;

    public WebhookHttpClient(SafeDnsResolver dnsResolver, WorkerProperties.Delivery config) {
        this.totalTimeout = config.totalTimeout();
        var connections = PoolingHttpClientConnectionManagerBuilder.create()
                .setDnsResolver(dnsResolver)
                .setMaxConnPerRoute(config.maxConnectionsPerRoute())
                .setMaxConnTotal(config.maxConnectionsTotal())
                .setDefaultConnectionConfig(ConnectionConfig.custom()
                        .setConnectTimeout(Timeout.of(config.connectTimeout()))
                        .setSocketTimeout(Timeout.of(config.totalTimeout()))
                        .build())
                .build();
        this.client = HttpClients.custom()
                .setConnectionManager(connections)
                .setDefaultRequestConfig(RequestConfig.custom()
                        .setConnectionRequestTimeout(Timeout.of(config.totalTimeout()))
                        .setResponseTimeout(Timeout.of(config.totalTimeout()))
                        .setRedirectsEnabled(false)
                        .setContentCompressionEnabled(false)
                        .setAuthenticationEnabled(false)
                        .build())
                .disableRedirectHandling()
                .disableAutomaticRetries()
                .disableCookieManagement()
                .disableContentCompression()
                .disableAuthCaching()
                .setUserAgent("Hookline/1.0")
                .evictIdleConnections(TimeValue.ofMinutes(1))
                .build();
        this.deadlines = new ScheduledThreadPoolExecutor(1, Thread.ofPlatform().name("http-deadline").daemon().factory());
        this.deadlines.setRemoveOnCancelPolicy(true);
    }

    /**
     * Never throws for anything the receiver or the network does; those come back as {@link HttpResult#failure()}.
     * Exceptions other than {@code IOException} are Hookline bugs and propagate.
     */
    public HttpResult post(URI url, Map<String, String> headers, byte[] body) {
        HttpPost post = new HttpPost(url);
        headers.forEach(post::setHeader);
        post.setEntity(new ByteArrayEntity(body, ContentType.APPLICATION_JSON));

        AtomicBoolean deadlineHit = new AtomicBoolean();
        long start = System.nanoTime();
        ScheduledFuture<?> deadline = deadlines.schedule(() -> {
            deadlineHit.set(true);
            post.cancel(); // aborts the connection; the blocked call fails at once
        }, totalTimeout.toMillis(), TimeUnit.MILLISECONDS);
        try (ClassicHttpResponse response = client.executeOpen(null, post, null)) {
            Header retryAfter = response.getFirstHeader("Retry-After");
            byte[] prefix = readPrefix(response.getEntity());
            return HttpResult.response(response.getCode(), retryAfter == null ? null : retryAfter.getValue(), prefix,
                    elapsedMs(start));
        } catch (IOException e) {
            return HttpResult.failure(e, deadlineHit.get(), elapsedMs(start));
        } finally {
            deadline.cancel(false);
        }
    }

    /**
     * Reads at most {@link #MAX_BODY_BYTES}. If the body ended within that, closing the stream returns the connection
     * to the pool; otherwise closing the response (by the caller) discards the connection without reading the rest.
     */
    private static byte[] readPrefix(HttpEntity entity) throws IOException {
        if (entity == null) {
            return new byte[0];
        }
        InputStream in = entity.getContent();
        byte[] prefix = in.readNBytes(MAX_BODY_BYTES);
        if (in.read() == -1) {
            in.close(); // body fully read: keep the connection
        }
        return prefix;
    }

    private static int elapsedMs(long startNanos) {
        return (int) Duration.ofNanos(System.nanoTime() - startNanos).toMillis();
    }

    @Override
    public void close() throws IOException {
        deadlines.shutdownNow();
        client.close();
    }
}
