package com.example.volcengine.ecs.experiment;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;

/**
 * 一个本地 Java 进程，扮演一台 ECS 实例。
 */
final class InstanceProcess implements AutoCloseable {

    private final String name;
    private final int port;
    private final Process process;

    private InstanceProcess(String name, int port, Process process) {
        this.name = name;
        this.port = port;
        this.process = process;
    }

    static InstanceProcess start(String name, int port, int workMs, Path serviceJar, Path logFile)
            throws IOException, InterruptedException {
        Path javaBin = Path.of(System.getProperty("java.home"), "bin", "java");
        Files.createDirectories(logFile.getParent());
        ProcessBuilder builder = new ProcessBuilder(
                javaBin.toString(),
                "-jar", serviceJar.toString(),
                "--server.port=" + port,
                "--app.instance=" + name,
                "--app.work-ms=" + workMs);
        builder.redirectErrorStream(true);
        builder.redirectOutput(ProcessBuilder.Redirect.appendTo(logFile.toFile()));
        Process process = builder.start();

        if (!waitReady(port, 200)) {
            process.destroyForcibly();
            throw new IllegalStateException("instance " + name + " on port " + port + " failed to start, see " + logFile);
        }
        System.out.printf("[experiment] instance %s ready on :%d (pid=%d)%n", name, port, process.pid());
        return new InstanceProcess(name, port, process);
    }

    private static boolean waitReady(int port, int attempts) throws InterruptedException {
        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(200))
                .build();
        for (int i = 0; i < attempts; i++) {
            try {
                HttpRequest request = HttpRequest.newBuilder(
                                URI.create("http://127.0.0.1:" + port + "/health"))
                        .timeout(Duration.ofMillis(300))
                        .GET()
                        .build();
                HttpResponse<Void> response = client.send(request, HttpResponse.BodyHandlers.discarding());
                if (response.statusCode() == 200) {
                    return true;
                }
            } catch (IOException ignored) {
                // 还在启动
            }
            Thread.sleep(100);
        }
        return false;
    }

    String name() {
        return name;
    }

    int port() {
        return port;
    }

    long pid() {
        return process.pid();
    }

    /**
     * 模拟 kill -9：进程立即消失，排队的请求和正在执行的请求都不会完成。
     */
    void kill9() {
        process.destroyForcibly();
    }

    /**
     * 模拟 SIGTERM：触发 Spring Boot 优雅停机，但此时 CLB 可能还在转发新请求。
     * 显式调用 kill，避免不同 JVM/OS 对 Process.destroy() 信号语义的差异。
     */
    void sigterm() {
        try {
            Process killer = new ProcessBuilder("kill", "-TERM", Long.toString(process.pid())).start();
            killer.waitFor(2, java.util.concurrent.TimeUnit.SECONDS);
        } catch (Exception e) {
            process.destroy();
        }
    }

    boolean waitForExit(long timeoutMs) throws InterruptedException {
        return process.waitFor(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS);
    }

    boolean isAlive() {
        return process.isAlive();
    }

    String statusJson() throws IOException, InterruptedException {
        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(300))
                .build();
        HttpRequest request = HttpRequest.newBuilder(
                        URI.create("http://127.0.0.1:" + port + "/internal/status"))
                .timeout(Duration.ofMillis(800))
                .GET()
                .build();
        HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
        return response.body();
    }

    @Override
    public void close() {
        if (process.isAlive()) {
            process.destroyForcibly();
        }
    }
}
