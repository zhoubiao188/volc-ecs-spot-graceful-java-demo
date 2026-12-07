package com.example.volcengine.ecs.experiment;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

/**
 * 本地 CLB 模拟器：轮询转发 + HTTP 健康检查 + 手动摘除/恢复。
 *
 * <p>生产环境对应火山引擎 CLB/ALB：监听器、后端服务器组、健康检查、
 * 以及通过 OpenAPI 摘除后端服务器。这里只保留和实验相关的语义。</p>
 */
final class MiniClb implements AutoCloseable {

    private static final int HEALTH_INTERVAL_SECONDS = 1;
    private static final int UNHEALTHY_THRESHOLD = 2;
    private static final int HEALTHY_THRESHOLD = 2;

    /** 每次转发完成后记一条，用于按“完成时间”统计某个窗口内的成功率。 */
    record ForwardEvent(long epochMs, String backend, boolean failed) {
    }

    private final List<Backend> backends;
    private final int port;

    private final HttpServer server;
    private final ExecutorService handlerPool;
    private final ScheduledExecutorService healthScheduler;
    private final HttpClient proxyClient;
    private final HttpClient healthClient;
    private final AtomicInteger roundRobin = new AtomicInteger();
    private final List<ForwardEvent> events = Collections.synchronizedList(new ArrayList<>());

    MiniClb(List<Backend> backends, int port) throws IOException {
        this.backends = backends;
        this.port = port;
        this.server = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 0);
        this.handlerPool = Executors.newFixedThreadPool(64);
        this.healthScheduler = Executors.newSingleThreadScheduledExecutor();
        this.proxyClient = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofMillis(800))
                .build();
        this.healthClient = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofMillis(300))
                .build();
        server.setExecutor(handlerPool);
        server.createContext("/", this::handle);
    }

    void start() {
        server.start();
        healthScheduler.scheduleAtFixedRate(this::checkAll, 0, HEALTH_INTERVAL_SECONDS, TimeUnit.SECONDS);
    }

    Backend backend(String name) {
        return backends.stream()
                .filter(b -> b.name.equals(name))
                .findFirst()
                .orElseThrow();
    }

    void deregister(String name) {
        Backend backend = backend(name);
        backend.enabled = false;
        backend.healthy = false;
    }

    void register(String name) {
        Backend backend = backend(name);
        backend.resetCounters();
        backend.enabled = true;
        backend.healthy = false;
    }

    /**
     * 只清空业务转发计数，不动健康检查状态。
     */
    void resetTrafficCounters() {
        for (Backend backend : backends) {
            backend.forwarded.reset();
            backend.succeeded.reset();
            backend.failed.reset();
        }
        synchronized (events) {
            events.clear();
        }
    }

    /**
     * 按完成时间筛选某个时间点之后的后端转发结果。
     */
    List<ForwardEvent> eventsSince(long epochMs) {
        synchronized (events) {
            return events.stream().filter(e -> e.epochMs() >= epochMs).toList();
        }
    }

    boolean waitUntilAllHealthy(long timeoutMs) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (backends.stream().allMatch(Backend::routable)) {
                return true;
            }
            Thread.sleep(50);
        }
        return false;
    }

    boolean waitUntilUnhealthy(String name, long timeoutMs) throws InterruptedException {
        Backend backend = backend(name);
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (!backend.healthy) {
                return true;
            }
            Thread.sleep(20);
        }
        return false;
    }

    private void handle(HttpExchange exchange) throws IOException {
        try {
            String path = exchange.getRequestURI().getPath();
            if (path.equals("/admin/stats")) {
                respondJson(exchange, 200, statsJson());
                return;
            }
            if (path.equals("/admin/deregister")) {
                String name = queryParam(exchange, "instance");
                if (name == null || backends.stream().noneMatch(b -> b.name.equals(name))) {
                    respondJson(exchange, 400, "{\"ok\":false,\"error\":\"unknown-instance\"}");
                    return;
                }
                deregister(name);
                respondJson(exchange, 200, "{\"ok\":true,\"deregistered\":\"" + name + "\"}");
                return;
            }
            if (path.equals("/admin/register")) {
                String name = queryParam(exchange, "instance");
                if (name == null || backends.stream().noneMatch(b -> b.name.equals(name))) {
                    respondJson(exchange, 400, "{\"ok\":false,\"error\":\"unknown-instance\"}");
                    return;
                }
                register(name);
                respondJson(exchange, 200, "{\"ok\":true,\"registered\":\"" + name + "\"}");
                return;
            }
            proxy(exchange);
        } catch (Exception e) {
            safeRespond(exchange, 500, ("{\"ok\":false,\"error\":\"" + escape(e.getClass().getSimpleName()) + "\"}")
                    .getBytes(StandardCharsets.UTF_8));
        } finally {
            exchange.close();
        }
    }

    private void proxy(HttpExchange exchange) throws IOException {
        URI uri = exchange.getRequestURI();
        Backend backend = pick();
        if (backend == null) {
            safeRespond(exchange, 502,
                    "{\"ok\":false,\"error\":\"no-healthy-backend\"}".getBytes(StandardCharsets.UTF_8));
            return;
        }

        backend.forwarded.increment();
        String targetUrl = "http://127.0.0.1:" + backend.port + uri.getPath()
                + (uri.getRawQuery() == null ? "" : "?" + uri.getRawQuery());
        HttpRequest request = HttpRequest.newBuilder(URI.create(targetUrl))
                .version(HttpClient.Version.HTTP_1_1)
                .timeout(Duration.ofMillis(1500))
                .GET()
                .build();

        try {
            HttpResponse<byte[]> response = proxyClient.send(request, HttpResponse.BodyHandlers.ofByteArray());
            boolean failed = response.statusCode() >= 500;
            if (failed) {
                backend.failed.increment();
            } else {
                backend.succeeded.increment();
            }
            events.add(new ForwardEvent(System.currentTimeMillis(), backend.name, failed));

            exchange.getResponseHeaders().add("X-Instance", backend.name);
            exchange.getResponseHeaders().add("X-CLB", "mini-clb");
            response.headers().firstValue("Content-Type")
                    .ifPresent(v -> exchange.getResponseHeaders().add("Content-Type", v));
            byte[] body = response.body();
            exchange.sendResponseHeaders(response.statusCode(), body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        } catch (Exception e) {
            backend.failed.increment();
            events.add(new ForwardEvent(System.currentTimeMillis(), backend.name, true));
            String error = e.getClass().getSimpleName();
            String body = "{\"ok\":false,\"error\":\"backend-unreachable\",\"backend\":\""
                    + backend.name + "\",\"cause\":\"" + escape(error) + "\"}";
            safeRespond(exchange, 502, body.getBytes(StandardCharsets.UTF_8));
        }
    }

    private Backend pick() {
        int size = backends.size();
        for (int i = 0; i < size; i++) {
            int index = Math.floorMod(roundRobin.getAndIncrement(), size);
            Backend backend = backends.get(index);
            if (backend.routable()) {
                return backend;
            }
        }
        return null;
    }

    private void checkAll() {
        for (Backend backend : backends) {
            if (!backend.enabled) {
                backend.healthy = false;
                continue;
            }
            try {
                HttpRequest request = HttpRequest.newBuilder(
                                URI.create("http://127.0.0.1:" + backend.port + "/health"))
                        .version(HttpClient.Version.HTTP_1_1)
                        .timeout(Duration.ofMillis(500))
                        .GET()
                        .build();
                HttpResponse<Void> response = healthClient.send(request, HttpResponse.BodyHandlers.discarding());
                if (response.statusCode() == 200) {
                    markSuccess(backend);
                } else {
                    markFailure(backend);
                }
            } catch (Exception e) {
                markFailure(backend);
            }
        }
    }

    private void markSuccess(Backend backend) {
        backend.consecutiveFailures.set(0);
        int successes = backend.consecutiveSuccesses.incrementAndGet();
        if (successes >= HEALTHY_THRESHOLD) {
            backend.healthy = true;
        }
    }

    private void markFailure(Backend backend) {
        backend.consecutiveSuccesses.set(0);
        int failures = backend.consecutiveFailures.incrementAndGet();
        if (failures >= UNHEALTHY_THRESHOLD) {
            backend.healthy = false;
        }
    }

    private String statsJson() {
        String body = backends.stream()
                .map(b -> String.format(
                        "{\"name\":\"%s\",\"port\":%d,\"enabled\":%s,\"healthy\":%s,"
                                + "\"forwarded\":%d,\"succeeded\":%d,\"failed\":%d}",
                        b.name, b.port, b.enabled, b.healthy,
                        b.forwarded.sum(), b.succeeded.sum(), b.failed.sum()))
                .collect(Collectors.joining(",", "[", "]"));
        return "{\"ok\":true,\"backends\":" + body + "}";
    }

    private String queryParam(HttpExchange exchange, String key) {
        String query = exchange.getRequestURI().getRawQuery();
        if (query == null || query.isBlank()) {
            return null;
        }
        for (String pair : query.split("&")) {
            int idx = pair.indexOf('=');
            if (idx > 0 && pair.substring(0, idx).equals(key)) {
                return URLDecoder.decode(pair.substring(idx + 1), StandardCharsets.UTF_8);
            }
        }
        return null;
    }

    private void respondJson(HttpExchange exchange, int status, String json) throws IOException {
        byte[] body = json.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json; charset=utf-8");
        exchange.sendResponseHeaders(status, body.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(body);
        }
    }

    private void safeRespond(HttpExchange exchange, int status, byte[] body) {
        try {
            exchange.getResponseHeaders().add("Content-Type", "application/json; charset=utf-8");
            exchange.sendResponseHeaders(status, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        } catch (IOException ignored) {
            // 客户端可能已经超时断开，不影响统计。
        }
    }

    private static String escape(String value) {
        return value == null ? "" : value.replace("\"", "\\\"");
    }

    @Override
    public void close() {
        server.stop(0);
        healthScheduler.shutdownNow();
        handlerPool.shutdownNow();
    }
}
