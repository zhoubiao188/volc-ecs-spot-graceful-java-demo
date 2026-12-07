package com.example.volcengine.ecs.experiment;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 三组对照实验：
 *
 * <pre>
 * S0  kill -9，模拟实例被直接回收，没有任何优雅下线
 * S1  只发 SIGTERM，依赖 Spring Boot 优雅停机，但 CLB 还在转发
 * S2  中断通知 -> CLB 摘除 -> 等待已进入 CLB 的请求落地 -> drain -> SIGTERM
 * </pre>
 */
public final class EcsSpotExperiment {

    private static final int CLB_PORT = 18100;
    private static final String[] NAMES = {"a", "b", "c"};
    private static final int[] APP_PORTS = {18101, 18102, 18103};
    private static final Pattern ACTIVE_AT_DRAIN = Pattern.compile("\"activeAtDrain\":(\\d+)");
    private static final Pattern WAITED_MS = Pattern.compile("\"waitedMs\":(\\d+)");

    enum Scenario {
        S0("S0", "直接 kill -9（无优雅下线）"),
        S1("S1", "只发 SIGTERM（CLB 仍在转发）"),
        S2("S2", "摘流 + drain + SIGTERM");

        final String code;
        final String title;

        Scenario(String code, String title) {
            this.code = code;
            this.title = title;
        }
    }

    record Options(int qps, int durationSeconds, int triggerAtSeconds, int workMs,
                   Path serviceJar, String scenario) {
    }

    record ActionOutcome(long removedAfterMs, long drainWaitedMs, int activeAtDrain) {
    }

    record Stats(int total, int errors, double errorRate,
                 long p50, long p95, long p99,
                 int windowTotal, int windowErrors, double windowErrorRate) {
    }

    record Counters(long forwarded, long succeeded, long failed) {
    }

    record ScenarioRun(Scenario scenario, Stats stats, ActionOutcome action, Counters backendB) {
    }

    public static void main(String[] args) throws Exception {
        Options options = parse(args);
        if (!Files.exists(options.serviceJar())) {
            System.err.println("service jar not found: " + options.serviceJar());
            System.err.println("run `mvn -q -DskipTests package` first");
            System.exit(2);
        }
        Files.createDirectories(Path.of("logs"));

        List<Scenario> scenarios = Arrays.stream(Scenario.values())
                .filter(s -> options.scenario().equals("all")
                        || options.scenario().equalsIgnoreCase(s.code))
                .toList();
        if (scenarios.isEmpty()) {
            System.err.println("unknown scenario: " + options.scenario());
            System.exit(2);
        }

        List<ScenarioRun> runs = new ArrayList<>();
        for (Scenario scenario : scenarios) {
            runs.add(runScenario(options, scenario));
        }

        String summary = renderMarkdown(options, runs);
        System.out.println();
        System.out.println(summary);
        Path result = Path.of("benchmark", "result.md");
        Files.createDirectories(result.getParent());
        Files.writeString(result, summary + System.lineSeparator(), StandardCharsets.UTF_8);
        System.out.println("[experiment] wrote " + result.toAbsolutePath());
    }

    private static ScenarioRun runScenario(Options options, Scenario scenario) throws Exception {
        System.out.printf("%n=== %s %s ===%n", scenario.code, scenario.title);
        List<InstanceProcess> processes = new ArrayList<>();
        MiniClb clb = null;
        LoadRunner load = null;
        try {
            List<Backend> backends = List.of(
                    new Backend("a", APP_PORTS[0]),
                    new Backend("b", APP_PORTS[1]),
                    new Backend("c", APP_PORTS[2]));
            clb = new MiniClb(backends, CLB_PORT);
            clb.start();

            for (int i = 0; i < NAMES.length; i++) {
                Path log = Path.of("logs", scenario.code.toLowerCase(Locale.ROOT) + "-" + NAMES[i] + ".log");
                processes.add(InstanceProcess.start(NAMES[i], APP_PORTS[i], options.workMs(),
                        options.serviceJar(), log));
            }
            if (!clb.waitUntilAllHealthy(15_000)) {
                throw new IllegalStateException("CLB did not mark all instances healthy in time");
            }
            System.out.println("[experiment] CLB reports all 3 instances healthy");

            InstanceProcess b = processes.get(1);
            load = new LoadRunner("http://127.0.0.1:" + CLB_PORT);
            long t0 = System.currentTimeMillis();
            load.start(options.qps());

            sleepUntil(t0 + options.triggerAtSeconds() * 1000L);
            clb.resetTrafficCounters();
            long triggerAt = System.currentTimeMillis();

            ActionOutcome action = switch (scenario) {
                case S0 -> kill9(clb, b, triggerAt);
                case S1 -> sigtermOnly(clb, b, triggerAt);
                case S2 -> spotAware(clb, b);
            };

            sleepUntil(t0 + options.durationSeconds() * 1000L);
            load.stop();
            Thread.sleep(300);

            List<LoadRunner.Record> records = load.records();
            Stats stats = computeStats(records, t0, options.triggerAtSeconds());
            List<MiniClb.ForwardEvent> events = clb.eventsSince(triggerAt);
            long bForwarded = events.stream().filter(e -> e.backend().equals("b")).count();
            long bFailed = events.stream().filter(e -> e.backend().equals("b") && e.failed()).count();
            Counters counters = new Counters(bForwarded, bForwarded - bFailed, bFailed);

            System.out.printf(Locale.ROOT,
                    "[experiment] %s total=%d errors=%d (%.2f%%) window=%d windowErrors=%d "
                            + "(%.2f%%) bForwarded=%d bFailed=%d removedAfter=%dms drainWait=%dms activeAtDrain=%d%n",
                    scenario.code, stats.total(), stats.errors(), stats.errorRate(),
                    stats.windowTotal(), stats.windowErrors(), stats.windowErrorRate(),
                    counters.forwarded(), counters.failed(), action.removedAfterMs(),
                    action.drainWaitedMs(), action.activeAtDrain());

            return new ScenarioRun(scenario, stats, action, counters);
        } finally {
            if (load != null) {
                load.stop();
            }
            for (InstanceProcess process : processes) {
                process.close();
                process.waitForExit(5_000);
            }
            if (clb != null) {
                clb.close();
            }
            Thread.sleep(800);
        }
    }

    private static ActionOutcome kill9(MiniClb clb, InstanceProcess b, long triggerAt)
            throws InterruptedException {
        b.kill9();
        boolean removed = clb.waitUntilUnhealthy("b", 10_000);
        long removedAfter = System.currentTimeMillis() - triggerAt;
        System.out.printf("[experiment] kill -9 pid=%d, CLB removed b after %dms (detected=%s)%n",
                b.pid(), removedAfter, removed);
        return new ActionOutcome(removedAfter, -1, -1);
    }

    private static ActionOutcome sigtermOnly(MiniClb clb, InstanceProcess b, long triggerAt)
            throws InterruptedException {
        b.sigterm();
        boolean removed = clb.waitUntilUnhealthy("b", 10_000);
        long removedAfter = System.currentTimeMillis() - triggerAt;
        boolean exited = b.waitForExit(10_000);
        System.out.printf("[experiment] SIGTERM pid=%d, CLB removed b after %dms (detected=%s), "
                        + "processExited=%s%n", b.pid(), removedAfter, removed, exited);
        return new ActionOutcome(removedAfter, -1, -1);
    }

    private static ActionOutcome spotAware(MiniClb clb, InstanceProcess b) throws Exception {
        long start = System.currentTimeMillis();
        clb.deregister("b");
        long removedAfter = System.currentTimeMillis() - start;

        // 模拟“等待 CLB 摘流生效”：让已经进入 CLB、选中 b 的请求先完成本地建连。
        // 生产环境应按 CLB 的摘流收敛时间设置，这里本地回环 50ms 足够。
        Thread.sleep(50);

        DrainResponse drain = callDrain(b);
        b.sigterm();
        boolean exited = b.waitForExit(10_000);
        System.out.printf("[experiment] spot-aware: deregistered b in %dms, activeAtDrain=%d, "
                        + "drainWaited=%dms, drained=%s, processExited=%s%n",
                removedAfter, drain.activeAtDrain(), drain.waitedMs(), drain.drained(), exited);
        return new ActionOutcome(removedAfter, drain.waitedMs(), drain.activeAtDrain());
    }

    private static DrainResponse callDrain(InstanceProcess b) throws IOException {
        // 用 HttpURLConnection 而不是 HttpClient：显式 Connection: close，
        // 避免 drain 后残留 keep-alive 连接影响 Spring Boot 优雅停机的观察。
        URL url = URI.create("http://127.0.0.1:" + b.port() + "/internal/drain?timeoutMs=5000").toURL();
        HttpURLConnection connection = (HttpURLConnection) url.openConnection();
        connection.setRequestMethod("POST");
        connection.setConnectTimeout(500);
        connection.setReadTimeout(8_000);
        connection.setRequestProperty("Connection", "close");
        connection.setDoOutput(true);
        try (OutputStream ignored = connection.getOutputStream()) {
            // 无请求体
        }
        int status = connection.getResponseCode();
        try (InputStream in = status >= 400 ? connection.getErrorStream() : connection.getInputStream()) {
            String body = in == null ? "" : new String(in.readAllBytes(), StandardCharsets.UTF_8);
            int active = extractInt(ACTIVE_AT_DRAIN, body, -1);
            int waited = extractInt(WAITED_MS, body, -1);
            return new DrainResponse(active, waited, body.contains("\"drained\":true"));
        } finally {
            connection.disconnect();
        }
    }

    private record DrainResponse(int activeAtDrain, int waitedMs, boolean drained) {
    }

    private static int extractInt(Pattern pattern, String body, int fallback) {
        Matcher matcher = pattern.matcher(body);
        return matcher.find() ? Integer.parseInt(matcher.group(1)) : fallback;
    }

    private static Stats computeStats(List<LoadRunner.Record> records, long t0, int triggerAtSeconds) {
        int total = records.size();
        int errors = (int) records.stream().filter(LoadRunner.Record::failed).count();
        double errorRate = total == 0 ? 0 : errors * 100.0 / total;

        long[] latencies = records.stream().mapToLong(LoadRunner.Record::latencyMs).sorted().toArray();
        long p50 = percentile(latencies, 50);
        long p95 = percentile(latencies, 95);
        long p99 = percentile(latencies, 99);

        long windowStart = t0 + triggerAtSeconds * 1000L;
        long windowEnd = windowStart + 5_000;
        int windowTotal = 0;
        int windowErrors = 0;
        for (LoadRunner.Record record : records) {
            // 用“完成时间”归属窗口：触发瞬间已被 kill -9 打断的在途请求也应算进故障窗口。
            long completedAt = record.startEpochMs() + record.latencyMs();
            if (completedAt >= windowStart && completedAt < windowEnd) {
                windowTotal++;
                if (record.failed()) {
                    windowErrors++;
                }
            }
        }
        double windowErrorRate = windowTotal == 0 ? 0 : windowErrors * 100.0 / windowTotal;

        return new Stats(total, errors, round2(errorRate), p50, p95, p99,
                windowTotal, windowErrors, round2(windowErrorRate));
    }

    private static long percentile(long[] sorted, int percentile) {
        if (sorted.length == 0) {
            return 0;
        }
        int index = (int) Math.ceil(percentile / 100.0 * sorted.length) - 1;
        return sorted[Math.max(0, Math.min(index, sorted.length - 1))];
    }

    private static double round2(double value) {
        return Math.round(value * 100.0) / 100.0;
    }

    private static String renderMarkdown(Options options, List<ScenarioRun> runs) {
        StringBuilder md = new StringBuilder();
        md.append("# 实测结果\n\n");
        md.append("生成时间：")
                .append(LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")))
                .append("\n\n");
        md.append("环境：macOS / Apple Silicon / JDK ")
                .append(System.getProperty("java.version"))
                .append(" / ")
                .append(Runtime.getRuntime().availableProcessors())
                .append(" 核；固定到达率 ")
                .append(options.qps())
                .append(" req/s，业务耗时 ")
                .append(options.workMs())
                .append(" ms，3 台实例，第 ")
                .append(options.triggerAtSeconds())
                .append(" 秒回收实例 b。\n\n");

        md.append("## 总览\n\n");
        md.append("| 场景 | 总请求 | 错误数 | 总错误率 | P50 | P95 | P99 |\n");
        md.append("| --- | ---: | ---: | ---: | ---: | ---: | ---: |\n");
        for (ScenarioRun run : runs) {
            Stats s = run.stats();
            md.append(String.format(Locale.ROOT,
                    "| %s %s | %d | %d | %.2f%% | %d ms | %d ms | %d ms |%n",
                    run.scenario().code, run.scenario().title,
                    s.total(), s.errors(), s.errorRate(), s.p50(), s.p95(), s.p99()));
        }

        md.append("\n## 故障窗口（触发后 5 秒）\n\n");
        md.append("| 场景 | 窗口请求 | 窗口错误 | 窗口错误率 | 实例 b 转发 | 实例 b 失败 | b 错误率 | CLB 摘除耗时 | drain 等待 | drain 时在途 |\n");
        md.append("| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |\n");
        for (ScenarioRun run : runs) {
            Stats s = run.stats();
            ActionOutcome a = run.action();
            Counters c = run.backendB();
            double bErrorRate = c.forwarded() == 0 ? 0 : c.failed() * 100.0 / c.forwarded();
            md.append(String.format(Locale.ROOT,
                    "| %s %s | %d | %d | %.2f%% | %d | %d | %.2f%% | %s | %s | %s |%n",
                    run.scenario().code, run.scenario().title,
                    s.windowTotal(), s.windowErrors(), s.windowErrorRate(),
                    c.forwarded(), c.failed(), round2(bErrorRate),
                    a.removedAfterMs() < 0 ? "-" : a.removedAfterMs() + " ms",
                    a.drainWaitedMs() < 0 ? "-" : a.drainWaitedMs() + " ms",
                    a.activeAtDrain() < 0 ? "-" : String.valueOf(a.activeAtDrain())));
        }

        md.append("\n> 说明：错误 = HTTP 5xx 或客户端连接异常；实例 b 的转发/失败计数从回收动作触发时开始统计。\n");
        md.append("> CLB 为本地 Java 模拟器（1s 健康检查、连续 2 次失败判 unhealthy），用于复现语义，不代表线上容量。\n");
        return md.toString();
    }

    private static void sleepUntil(long epochMs) throws InterruptedException {
        while (true) {
            long remaining = epochMs - System.currentTimeMillis();
            if (remaining <= 0) {
                return;
            }
            Thread.sleep(Math.min(remaining, 20));
        }
    }

    private static Options parse(String[] args) {
        int qps = 200;
        int duration = 14;
        int triggerAt = 4;
        int workMs = 300;
        Path serviceJar = Path.of("service", "target", "service-1.0.0.jar");
        String scenario = "all";

        for (String arg : args) {
            if (arg.startsWith("--qps=")) {
                qps = Integer.parseInt(arg.substring("--qps=".length()));
            } else if (arg.startsWith("--duration=")) {
                duration = Integer.parseInt(arg.substring("--duration=".length()));
            } else if (arg.startsWith("--trigger-at=")) {
                triggerAt = Integer.parseInt(arg.substring("--trigger-at=".length()));
            } else if (arg.startsWith("--work-ms=")) {
                workMs = Integer.parseInt(arg.substring("--work-ms=".length()));
            } else if (arg.startsWith("--service-jar=")) {
                serviceJar = Path.of(arg.substring("--service-jar=".length()));
            } else if (arg.startsWith("--scenario=")) {
                scenario = arg.substring("--scenario=".length());
            } else {
                System.err.println("unknown argument: " + arg);
                System.exit(2);
            }
        }
        return new Options(qps, duration, triggerAt, workMs, serviceJar, scenario);
    }
}
