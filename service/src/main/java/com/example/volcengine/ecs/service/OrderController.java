package com.example.volcengine.ecs.service;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;

@RestController
public class OrderController {

    private final InstanceState state;

    @Value("${app.instance:unknown}")
    private String instance;

    @Value("${app.work-ms:300}")
    private long workMs;

    public OrderController(InstanceState state) {
        this.state = state;
    }

    /**
     * 模拟订单查询：每次请求固定占用 300ms（数据库 + 下游聚合）。
     * 200 QPS 下，单实例大约有 20 个在途请求。
     */
    @GetMapping("/api/orders/{id}")
    public ResponseEntity<Map<String, Object>> order(@PathVariable String id) throws InterruptedException {
        if (!state.tryEnter()) {
            return ResponseEntity.status(503)
                    .header("X-Instance", instance)
                    .header("X-Phase", state.phase().name())
                    .body(Map.of(
                            "ok", false,
                            "instance", instance,
                            "error", "instance-draining"));
        }

        long start = System.currentTimeMillis();
        try {
            Thread.sleep(workMs);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("ok", true);
            body.put("instance", instance);
            body.put("orderId", id);
            body.put("amount", 100 + ThreadLocalRandom.current().nextInt(900));
            body.put("workMs", workMs);
            body.put("servedAt", start);
            return ResponseEntity.ok()
                    .header("X-Instance", instance)
                    .header("X-Phase", InstanceState.Phase.READY.name())
                    .body(body);
        } finally {
            state.exit();
        }
    }

    /**
     * 健康检查只反映“是否还应该接流量”，不负责判断进程是否活着。
     */
    @GetMapping("/health")
    public ResponseEntity<String> health() {
        if (state.isReady()) {
            return ResponseEntity.ok()
                    .header("X-Instance", instance)
                    .body("ok");
        }
        return ResponseEntity.status(503)
                .header("X-Instance", instance)
                .body("draining");
    }
}
