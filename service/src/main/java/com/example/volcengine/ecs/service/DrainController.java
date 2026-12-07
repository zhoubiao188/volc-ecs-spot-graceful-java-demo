package com.example.volcengine.ecs.service;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 内部运维接口，只监听内网，不经过公网 CLB。
 *
 * <p>收到 ECS 抢占式实例中断通知后，编排流程是：</p>
 * <ol>
 *     <li>调用 CLB OpenAPI 把本实例从后端服务器组摘除；</li>
 *     <li>调用 /internal/drain，标记 DRAINING 并等待在途请求归零；</li>
 *     <li>发送 SIGTERM，Spring Boot 优雅停机。</li>
 * </ol>
 */
@RestController
public class DrainController {

    private final InstanceState state;

    @Value("${app.instance:unknown}")
    private String instance;

    public DrainController(InstanceState state) {
        this.state = state;
    }

    @PostMapping("/internal/drain")
    public Map<String, Object> drain(@RequestParam(defaultValue = "10000") long timeoutMs)
            throws InterruptedException {
        long start = System.currentTimeMillis();
        state.startDraining();

        int activeAtDrain = state.active();
        int maxActive = activeAtDrain;
        long deadline = start + timeoutMs;
        while (state.active() > 0 && System.currentTimeMillis() < deadline) {
            maxActive = Math.max(maxActive, state.active());
            Thread.sleep(20);
        }

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("instance", instance);
        body.put("drained", state.active() == 0);
        body.put("activeAtDrain", activeAtDrain);
        body.put("maxActive", maxActive);
        body.put("activeNow", state.active());
        body.put("waitedMs", System.currentTimeMillis() - start);
        return body;
    }

    @GetMapping("/internal/status")
    public Map<String, Object> status() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("instance", instance);
        body.put("phase", state.phase().name());
        body.put("active", state.active());
        body.put("ts", System.currentTimeMillis());
        return body;
    }
}
