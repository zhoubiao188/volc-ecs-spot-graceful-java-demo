package com.example.volcengine.ecs.service;

import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * 实例运行状态 + 在途请求计数。
 *
 * <p>进入 DRAINING 后不再接收新的业务请求，但已经进入的业务请求会继续执行，
 * 直到 {@link #active()} 归零。负载均衡摘流、应用 drain、进程退出必须按这个状态机协作。</p>
 */
@Component
public class InstanceState {

    private static final Logger log = LoggerFactory.getLogger(InstanceState.class);

    public enum Phase {
        READY,
        DRAINING
    }

    private volatile Phase phase = Phase.READY;
    private final AtomicInteger active = new AtomicInteger();

    /**
     * 业务请求入口。先自增再复查状态，避免与 startDraining() 竞态时放进来一个“新请求”。
     */
    public boolean tryEnter() {
        if (phase != Phase.READY) {
            return false;
        }
        active.incrementAndGet();
        if (phase != Phase.READY) {
            active.decrementAndGet();
            return false;
        }
        return true;
    }

    public void exit() {
        active.decrementAndGet();
    }

    public int active() {
        return active.get();
    }

    public boolean isReady() {
        return phase == Phase.READY;
    }

    public Phase phase() {
        return phase;
    }

    public void startDraining() {
        phase = Phase.DRAINING;
    }

    @PreDestroy
    public void onShutdown() {
        log.info("shutdown hook: phase={}, active={}", phase, active.get());
    }
}
