package dev.hookline.worker.delivery;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.hookline.common.signing.WebhookHeaders;
import dev.hookline.common.signing.WebhookSecret;
import dev.hookline.common.signing.WebhookVerificationException;
import dev.hookline.common.signing.WebhookVerifier;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;

/**
 * A scriptable webhook receiver for the integration tests. Each endpoint gets its own path, {@code /<name>}, and a
 * script of responses: the first request gets the first response, and so on; the last one repeats. Every request is
 * recorded and its signature checked with the endpoint's secret, like {@code mock-receiver} does.
 */
final class StubReceiver implements AutoCloseable {

    /** One scripted answer. {@code delay} > the client's deadline simulates a hanging receiver. */
    record Response(int status, Map<String, String> headers, Duration delay) {
        static Response status(int status) {
            return new Response(status, Map.of(), Duration.ZERO);
        }

        static Response status(int status, String header, String value) {
            return new Response(status, Map.of(header, value), Duration.ZERO);
        }

        static Response hang(Duration delay) {
            return new Response(200, Map.of(), delay);
        }
    }

    /** What arrived. {@code verified}: the signature matched the endpoint's secret. */
    record Request(String path, String webhookId, boolean verified, Instant at) {
    }

    private final HttpServer server;
    private final WebhookVerifier verifier = new WebhookVerifier();
    private final Map<String, List<Response>> scripts = new ConcurrentHashMap<>();
    private final Map<String, WebhookSecret> secrets = new ConcurrentHashMap<>();
    private final List<Request> requests = new CopyOnWriteArrayList<>();

    StubReceiver() throws IOException {
        server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor()); // a hanging answer blocks only itself
        server.createContext("/", this::handle);
        server.start();
    }

    int port() {
        return server.getAddress().getPort();
    }

    /** Registers {@code /<name>}; returns its URL. */
    String endpoint(String name, WebhookSecret secret, Response... script) {
        secrets.put("/" + name, secret);
        scripts.put("/" + name, new ArrayList<>(List.of(script)));
        return "http://localhost:" + port() + "/" + name;
    }

    List<Request> requests(String name) {
        return requests.stream().filter(r -> r.path().equals("/" + name)).toList();
    }

    private void handle(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getPath();
        byte[] body = exchange.getRequestBody().readAllBytes();
        String id = exchange.getRequestHeaders().getFirst(WebhookHeaders.ID);
        requests.add(new Request(path, id, verified(path, exchange, id, body), Instant.now()));
        Response response = next(path);
        try {
            Thread.sleep(response.delay());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        response.headers().forEach((k, v) -> exchange.getResponseHeaders().add(k, v));
        exchange.sendResponseHeaders(response.status(), -1);
        exchange.close();
    }

    private Response next(String path) {
        List<Response> script = scripts.get(path);
        if (script == null) {
            return Response.status(404);
        }
        synchronized (script) {
            return script.size() > 1 ? script.removeFirst() : script.getFirst();
        }
    }

    private boolean verified(String path, HttpExchange exchange, String id, byte[] body) {
        WebhookSecret secret = secrets.get(path);
        if (secret == null) {
            return false;
        }
        try {
            verifier.verify(secret, id, exchange.getRequestHeaders().getFirst(WebhookHeaders.TIMESTAMP),
                    exchange.getRequestHeaders().getFirst(WebhookHeaders.SIGNATURE), body);
            return true;
        } catch (WebhookVerificationException e) {
            return false;
        }
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
