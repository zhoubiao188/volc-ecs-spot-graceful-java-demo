package com.example.volcengine.ecs.cloud;

import com.volcengine.ApiClient;
import com.volcengine.clb.ClbApi;
import com.volcengine.clb.model.RemoveServerGroupBackendServersRequest;
import com.volcengine.sign.Credentials;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.concurrent.TimeUnit;

/**
 * 部署在 ECS 实例内的下线工具。收到抢占式实例中断通知后执行：
 *
 * <pre>
 * 1. 从 IMDS 读取实例 ID 与回收时间（100.96.0.96）
 * 2. 调用 CLB OpenAPI RemoveServerGroupBackendServers，把本实例从后端服务器组摘除
 * 3. 等待摘流收敛（默认 1s，按 CLB 健康检查/连接 draining 配置调整）
 * 4. 调用本地应用 /internal/drain，等待在途请求归零
 * 5. 可选：向应用 PID 发送 SIGTERM，交给 Spring Boot 优雅停机
 * </pre>
 *
 * <p>环境变量：</p>
 * <pre>
 * VOLCENGINE_ACCESS_KEY / VOLCENGINE_SECRET_KEY  AK/SK（建议使用实例角色）
 * VOLCENGINE_REGION                            默认 cn-beijing
 * CLB_SERVER_GROUP_ID                          必填，CLB 后端服务器组 ID
 * ECS_INSTANCE_ID                              可选，缺省从 IMDS 读取
 * APP_PORT                                     应用端口，默认 18101
 * DRAIN_DELAY_MS                               摘流后等待时间，默认 1000
 * DRAIN_TIMEOUT_MS                             应用 drain 超时，默认 30000
 * APP_PID                                      可选，填写后发送 SIGTERM
 * </pre>
 *
 * <p>注意：真实环境请用实例角色（IAM）而不是把 AK/SK 写进环境变量；
 * 不同地域、不同 CLB 类型的参数以火山引擎官方文档为准。</p>
 */
public final class VolcSpotDrainTool {

    private static final String METADATA_BASE = "http://100.96.0.96/latest";
    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(1))
            .build();

    public static void main(String[] args) throws Exception {
        Config config = Config.fromEnv();
        System.out.printf("[spot-drain] instance=%s serverGroup=%s region=%s%n",
                config.instanceId(), config.serverGroupId(), config.region());

        String terminationTime = metadata("/spot_instance_termination_time", null);
        if (terminationTime != null && !terminationTime.isBlank()) {
            System.out.println("[spot-drain] spot termination time (UTC): " + terminationTime);
        }

        ApiClient apiClient = new ApiClient()
                .setCredentials(Credentials.getEnvCredentials())
                .setRegion(config.region());
        ClbApi clbApi = new ClbApi(apiClient);
        clbApi.removeServerGroupBackendServers(new RemoveServerGroupBackendServersRequest()
                .serverGroupId(config.serverGroupId())
                .addServerIdsItem(config.instanceId()));
        System.out.println("[spot-drain] removed from CLB server group");

        Thread.sleep(config.drainDelayMs());
        String drain = post("http://127.0.0.1:" + config.appPort()
                + "/internal/drain?timeoutMs=" + config.drainTimeoutMs());
        System.out.println("[spot-drain] app drain: " + drain);

        if (config.appPid() > 0) {
            Process killer = new ProcessBuilder("kill", "-TERM", Long.toString(config.appPid()))
                    .inheritIO()
                    .start();
            if (!killer.waitFor(5, TimeUnit.SECONDS)) {
                System.err.println("[spot-drain] failed to send SIGTERM in 5s");
            } else {
                System.out.println("[spot-drain] sent SIGTERM to app pid=" + config.appPid());
            }
        }
    }

    private static String metadata(String path, String token) {
        try {
            HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(METADATA_BASE + path))
                    .timeout(Duration.ofMillis(800))
                    .GET();
            if (token != null) {
                builder.header("X-volc-ecs-metadata-token", token);
            }
            HttpResponse<String> response = HTTP.send(builder.build(), HttpResponse.BodyHandlers.ofString());
            return response.statusCode() == 200 ? response.body().trim() : null;
        } catch (Exception e) {
            return null;
        }
    }

    private static String fetchToken() {
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(METADATA_BASE + "/api/token"))
                    .timeout(Duration.ofMillis(800))
                    .header("X-volc-ecs-metadata-token-ttl-seconds", "60")
                    .PUT(HttpRequest.BodyPublishers.noBody())
                    .build();
            HttpResponse<String> response = HTTP.send(request, HttpResponse.BodyHandlers.ofString());
            return response.statusCode() == 200 ? response.body().trim() : null;
        } catch (Exception e) {
            return null;
        }
    }

    private static String post(String url) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(40))
                .POST(HttpRequest.BodyPublishers.noBody())
                .build();
        return HTTP.send(request, HttpResponse.BodyHandlers.ofString()).body();
    }

    private record Config(String region, String serverGroupId, String instanceId,
                          int appPort, int drainDelayMs, int drainTimeoutMs, long appPid) {

        static Config fromEnv() {
            String region = env("VOLCENGINE_REGION", "cn-beijing");
            String serverGroupId = require("CLB_SERVER_GROUP_ID");
            String instanceId = env("ECS_INSTANCE_ID", null);
            if (instanceId == null || instanceId.isBlank()) {
                String token = fetchToken();
                instanceId = metadata("/instance_id", token);
            }
            if (instanceId == null || instanceId.isBlank()) {
                throw new IllegalStateException(
                        "cannot resolve ECS instance id: set ECS_INSTANCE_ID or enable IMDS");
            }
            return new Config(
                    region,
                    serverGroupId,
                    instanceId,
                    Integer.parseInt(env("APP_PORT", "18101")),
                    Integer.parseInt(env("DRAIN_DELAY_MS", "1000")),
                    Integer.parseInt(env("DRAIN_TIMEOUT_MS", "30000")),
                    Long.parseLong(env("APP_PID", "0")));
        }

        private static String env(String key, String fallback) {
            String value = System.getenv(key);
            return value == null || value.isBlank() ? fallback : value;
        }

        private static String require(String key) {
            String value = System.getenv(key);
            if (value == null || value.isBlank()) {
                throw new IllegalStateException("missing required env: " + key);
            }
            return value;
        }
    }
}
