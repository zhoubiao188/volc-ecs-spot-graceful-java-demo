# 一台 ECS 被回收，为什么你的 Java 服务还是会报错？

> 火山引擎 ECS 抢占式实例回收 + Java 优雅下线实战。
> 3 台实例、200 req/s、第 4 秒回收实例 `b`：错误请求从 **152 个降到 0 个**。

项目地址：<https://github.com/zhoubiao188/volc-ecs-spot-graceful-java-demo>

## 问题

抢占式实例便宜，但会被回收。很多团队以为“加了 Spring Boot 优雅停机就安全了”，
真实情况是：

- `SIGTERM` 只能让 **应用** 停止接收新请求、等待在途请求结束；
- 负载均衡 **不知道** 这台实例要走了，健康检查还没失败之前，它会继续转发；
- 这段时间里，新请求要么被应用拒绝（503），要么连接被拒绝（502）。

所以“优雅停机”不等于“优雅下线”。完整的下线至少需要三方协作：
**ECS 中断通知 → CLB 摘流 → 应用 drain → 进程退出**。

## 本机实测

环境：macOS / Apple Silicon / JDK 19.0.2 / 8 核；固定到达率 **200 req/s**，
每个订单查询耗时 **300 ms**，3 台 Spring Boot 实例在本地 CLB 后面，第 4 秒回收实例 `b`。

| 场景 | 总请求 | 错误数 | 总错误率 | P50 | P95 | P99 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| S0 直接 `kill -9` | 2,802 | 152 | 5.42% | 305 ms | 312 ms | 330 ms |
| S1 只发 `SIGTERM` | 2,801 | 128 | 4.57% | 305 ms | 312 ms | 313 ms |
| S2 摘流 + drain + `SIGTERM` | 2,801 | **0** | **0.00%** | 306 ms | 312 ms | 314 ms |

故障窗口（回收动作触发后 5 秒）：

| 场景 | 窗口请求 | 窗口错误 | 窗口错误率 | 打到 b 的请求 | b 失败 | b 错误率 | CLB 摘除耗时 | drain 等待 | drain 时在途 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| S0 `kill -9` | 1,001 | 152 | 15.18% | 152 | 152 | 100.00% | 1,980 ms | - | - |
| S1 只 `SIGTERM` | 1,000 | 128 | 12.80% | 149 | 128 | 85.91% | 1,935 ms | - | - |
| S2 摘流 + drain | 999 | **0** | **0.00%** | 21 | **0** | **0.00%** | 0 ms | 248 ms | 16 |

三个关键结论：

1. **`kill -9` 下，打到 b 的 152 个请求全部失败**；CLB 花了 1.98 秒才发现实例不可用。
2. **只加 Spring Boot 优雅停机，仍然失败 128 个**。它确实救回了 21 个已在执行的在途请求
   （149 个转发里 21 个成功），但对 CLB 继续转发的**新请求**无能为力。
3. **先摘流、再 drain，0 失败**。摘除后 CLB 立即停止转发，drain 等 16 个在途请求跑完（248 ms），
   然后发 `SIGTERM`，进程看到的是 `phase=DRAINING, active=0`。

> CLB 是本地 Java 模拟器（1 秒健康检查、连续 2 次失败判 unhealthy），用于复现云上语义；
> 生产环境把 `MiniClb` 换成火山引擎 CLB/ALB，把 `kill -9` 换成 ECS 抢占式实例回收事件即可。
> 固定 200 req/s 是为了让数据可比，不代表线上容量。

## 架构

```text
                    ┌──────────────────────────────────────────┐
  200 req/s ──────▶ │ MiniClb :18100                            │
                    │ 轮询转发 / 1s 健康检查 / 手动摘除           │
                    └───────┬──────────────┬──────────────┬─────┘
                            │              │              │
                     ┌──────▼─────┐  ┌─────▼──────┐  ┌────▼───────┐
                     │ ECS a:18101│  │ ECS b:18102│  │ ECS c:18103│
                     │ Spring Boot│  │ Spring Boot│  │ Spring Boot│
                     └────────────┘  └─────┬──────┘  └────────────┘
                                           │ 第 4 秒：模拟回收
                                           ▼
                     ┌──────────────────────────────────────────┐
                     │ S0: kill -9                               │
                     │ S1: SIGTERM（CLB 仍在转发）                │
                     │ S2: 摘流 → POST /internal/drain → SIGTERM  │
                     └──────────────────────────────────────────┘
```

## 快速开始

环境要求：JDK 17+、Maven 3.8+。

```bash
# 编译 + 跑三组对照实验，约 75 秒
./scripts/benchmark.sh

# 结果写入 benchmark/result.md
cat benchmark/result.md
```

也可以只跑某一个场景：

```bash
java -cp experiment/target/experiment-1.0.0.jar \
  com.example.volcengine.ecs.experiment.EcsSpotExperiment --scenario=S2
```

手动观察三个实例：

```bash
./scripts/run-demo.sh
curl http://127.0.0.1:18101/api/orders/1
curl -X POST 'http://127.0.0.1:18102/internal/drain?timeoutMs=5000'
./scripts/stop-demo.sh
```

## 核心代码

应用侧只需要一个可靠的状态机：

```java
// InstanceState：READY 才接新请求；DRAINING 后只等在途请求结束
public boolean tryEnter() {
    if (phase != Phase.READY) return false;
    active.incrementAndGet();
    if (phase != Phase.READY) {   // 与 startDraining() 竞态时回滚
        active.decrementAndGet();
        return false;
    }
    return true;
}
```

```java
// /internal/drain：先摘流，再调用它；它会阻塞到在途请求归零
state.startDraining();
while (state.active() > 0 && System.currentTimeMillis() < deadline) {
    Thread.sleep(20);
}
```

```yaml
server:
  shutdown: graceful
spring:
  lifecycle:
    timeout-per-shutdown-phase: 30s
```

完整流程：

1. 收到 ECS 抢占式实例中断通知；
2. 调用 CLB OpenAPI，把本实例从后端服务器组摘除；
3. 等一个“摘流收敛时间”（生产环境按 CLB 配置，本 demo 本地回环 50 ms）；
4. `POST /internal/drain`，标记 `DRAINING` 并等待 `active == 0`；
5. 发送 `SIGTERM`，Spring Boot 优雅停机；
6. 进程退出后，弹性伸缩组补一台新实例。

## 火山引擎生产落地

- **ECS**：非 GPU 抢占式实例提前 5 分钟发中断通知（GPU 提前 1 小时）。
  可以通过控制台/云监控事件、`DescribeSystemEvents`（`SpotInstanceInterruption_Delete`）
  或 IMDS `http://100.96.0.96/latest/spot_instance_termination_time` 获取回收时间。
- **CLB**：后端服务器组开启 HTTP 健康检查；摘除实例时调用
  `RemoveServerGroupBackendServers`，再停应用。CLB 的连接优雅中断目前主要面向 TCP/UDP，
  HTTP/HTTPS 服务必须自己做应用层 drain。
- **弹性伸缩**：`SCALE_IN` 生命周期挂钩适合正常缩容，**不响应抢占式实例回收**；
  抢占回收要走中断通知流程。
- **应用**：`/health` 只反映“是否应该接流量”，不要把“进程活着”当成“可以接流量”。

`cloud` 模块（`VolcSpotDrainTool`）直接依赖官方 SDK，演示了 IMDS 读取 + CLB 摘流 + 应用 drain
的完整调用链；需要真实 AK/SK 和 CLB 资源才能执行，本地实验不依赖它。

> 各产品的中断通知时长、OpenAPI 参数和控制台路径以火山引擎官方文档为准；
> 本项目用本地模拟器复现语义，不依赖真实云资源即可跑通。

## 目录

```text
service/      Spring Boot 源站：订单接口、/health、/internal/drain
experiment/   本地 CLB、进程编排、压测与三组实验
cloud/        火山引擎 SDK：IMDS + CLB RemoveServerGroupBackendServers + 应用 drain
scripts/      一键压测 / 手动启动 / 停止
benchmark/    实测结果（result.md）
docs/         社区文章
```

## License

MIT
