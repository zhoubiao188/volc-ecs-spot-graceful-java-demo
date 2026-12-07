package com.example.volcengine.ecs.experiment;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 固定到达率的压测器。请求记录包含开始时间、状态码、耗时与命中的实例。
 */
final class LoadRunner implements AutoCloseable {

    record Record(long startEpochMs, int status, long latencyMs, String instance, String error) {
        boolean failed() {
            return status < 0 || status >= 500;
        }
    }

    private final String baseUrl;
    private final List<Record> records = Collections.synchronizedList(new ArrayList<>());
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
    private final ExecutorService workers = Executors.newFixedThreadPool(128);
    private final HttpClient client;
    private final AtomicLong sequence = new AtomicLong();
    private volatile boolean running = true;

    LoadRunner(String baseUrl) {
        this.baseUrl = baseUrl;
        this.client = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofMillis(800))
                .build();
    }

    void start(int qps) {
        long periodNanos = 1_000_000_000L / qps;
        scheduler.scheduleAtFixedRate(this::fire, 0, periodNanos, TimeUnit.NANOSECONDS);
    }

    private void fire() {
        if (!running) {
            return;
        }
        long id = sequence.incrementAndGet();
        try {
            workers.submit(() -> send(id));
        } catch (RuntimeException ignored) {
            // 停止阶段线程池可能已经关闭。
        }
    }

    private void send(long id) {
        long startNanos = System.nanoTime();
        long startEpochMs = System.currentTimeMillis();
        try {
            HttpRequest request = HttpRequest.newBuilder(
                            URI.create(baseUrl + "/api/orders/" + id))
                    .version(HttpClient.Version.HTTP_1_1)
                    .timeout(Duration.ofMillis(2000))
                    .GET()
                    .build();
            HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
            long latencyMs = (System.nanoTime() - startNanos) / 1_000_000;
            String instance = response.headers().firstValue("X-Instance").orElse("-");
            records.add(new Record(startEpochMs, response.statusCode(), latencyMs, instance, null));
        } catch (Exception e) {
            long latencyMs = (System.nanoTime() - startNanos) / 1_000_000;
            records.add(new Record(startEpochMs, -1, latencyMs, "-", e.getClass().getSimpleName()));
        }
    }

    void stop() throws InterruptedException {
        running = false;
        scheduler.shutdownNow();
        scheduler.awaitTermination(2, TimeUnit.SECONDS);
        workers.shutdown();
        workers.awaitTermination(5, TimeUnit.SECONDS);
    }

    List<Record> records() {
        synchronized (records) {
            return new ArrayList<>(records);
        }
    }

    long sent() {
        return sequence.get();
    }

    @Override
    public void close() throws InterruptedException {
        stop();
    }
}
