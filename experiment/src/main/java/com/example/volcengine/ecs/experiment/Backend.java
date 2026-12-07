package com.example.volcengine.ecs.experiment;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;

/**
 * CLB 后端服务器组里的一个 ECS 实例。
 */
final class Backend {

    final String name;
    final int port;

    final AtomicInteger consecutiveFailures = new AtomicInteger();
    final AtomicInteger consecutiveSuccesses = new AtomicInteger();

    final LongAdder forwarded = new LongAdder();
    final LongAdder succeeded = new LongAdder();
    final LongAdder failed = new LongAdder();

    volatile boolean enabled = true;
    volatile boolean healthy = false;

    Backend(String name, int port) {
        this.name = name;
        this.port = port;
    }

    boolean routable() {
        return enabled && healthy;
    }

    void resetCounters() {
        forwarded.reset();
        succeeded.reset();
        failed.reset();
        consecutiveFailures.set(0);
        consecutiveSuccesses.set(0);
    }
}
