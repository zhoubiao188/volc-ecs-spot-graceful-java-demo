# 一台 ECS 被回收，152 个请求失败：Java 服务如何做到 0 错误下线

抢占式实例能省不少钱，但它有一个绕不开的问题：**实例随时可能被回收**。

很多团队已经在 Spring Boot 里开了 `server.shutdown=graceful`，以为这样就安全了。我们用 3 台实例、200 req/s 做了一个可复现的实验：只加优雅停机，回收瞬间仍然失败了 128 个请求；把“摘流”补上之后，失败数才真正变成 0。

项目地址（可运行）：

<https://github.com/zhoubiao188/volc-ecs-spot-graceful-java-demo>

## 一、先看结果

实验环境：macOS / Apple Silicon / JDK 19 / 8 核，3 台 Spring Boot 实例挂在本地 CLB 模拟器后面，固定 200 req/s，每个订单查询耗时 300ms，第 4 秒回收实例 `b`。

| 场景 | 总请求 | 错误数 | 总错误率 | P50 | P95 | P99 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| S0 直接 `kill -9` | 2,802 | 152 | 5.42% | 305ms | 312ms | 330ms |
| S1 只发 `SIGTERM` | 2,801 | 128 | 4.57% | 305ms | 312ms | 313ms |
| S2 摘流 + drain + `SIGTERM` | 2,801 | **0** | **0.00%** | 306ms | 312ms | 314ms |

只看总错误率还不够直观，因为 14 秒里大部分时间实例是健康的。把镜头拉到回收动作触发后的 5 秒：

| 场景 | 窗口请求 | 窗口错误 | 窗口错误率 | 打到 b 的请求 | b 失败 | b 错误率 | CLB 摘除耗时 | drain 等待 | drain 时在途 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| S0 `kill -9` | 1,001 | 152 | 15.18% | 152 | 152 | 100.00% | 1,980ms | - | - |
| S1 只 `SIGTERM` | 1,000 | 128 | 12.80% | 149 | 128 | 85.91% | 1,935ms | - | - |
| S2 摘流 + drain | 999 | **0** | **0.00%** | 21 | **0** | **0.00%** | 0ms | 248ms | 16 |

三个结论：

1. **`kill -9` 下，打到 b 的 152 个请求全部失败**。CLB 花了 1.98 秒才发现这台实例不可用。
2. **只加 Spring Boot 优雅停机，仍然失败 128 个**。它确实救回了 21 个已经在执行的在途请求（149 个转发里 21 个成功），但对 CLB 继续转发过来的**新请求**无能为力。
3. **先摘流、再 drain，0 失败**。摘除后 CLB 立即停止转发，drain 等 16 个在途请求跑完（248ms），再发 `SIGTERM`，进程看到的最终状态是 `phase=DRAINING, active=0`。

> CLB 是项目里的本地 Java 模拟器（1 秒健康检查、连续 2 次失败判 unhealthy），用于复现云上语义；生产环境换成火山引擎 CLB，服务代码和下线流程不变。固定 200 req/s 是为了让数据可比，不代表线上容量。

## 二、为什么只加 SIGTERM 不够？

`SIGTERM` 的语义是“请优雅退出”。Spring Boot 收到之后会：

- 停止 Web 容器接收**新连接**；
- 等待已经进入应用的请求执行完；
- 关闭线程池和上下文，然后退出。

问题在于：**CLB 不知道你在优雅退出**。

CLB 判断后端是否可用，靠的是健康检查。以火山引擎 CLB 的默认值为例：响应超时 2 秒、检测间隔 2 秒、不健康阈值 3 次。也就是说，从实例开始拒绝新连接，到 CLB 把它摘掉，最坏要经历约 `2s × 3 = 6s`。在这 6 秒里，CLB 仍然会把新请求转发到这台实例。

我们的模拟器把参数调小到了 1 秒 × 2 次，仍然有 1.9 秒的窗口。按 200 req/s、3 台实例均摊计算，1.9 秒会产生约 127 个打到 b 的新请求；实测 S1 失败 128 个，和理论值几乎一致。

这也解释了 S1 的 149 / 128 / 21：

- 149 个请求在触发后被转发到 b；
- 其中 21 个是 `SIGTERM` 之前已经进入应用的，被优雅停机保护下来了；
- 剩下 128 个是 CLB 在健康检查失败前继续转发的新请求，全部失败。

所以，**优雅停机解决的是“进程内”的问题，优雅下线解决的是“进程 + 负载均衡 + 控制面”的问题**。两者不是一回事。

## 三、正确的下线状态机

火山引擎 ECS 抢占式实例在回收前会发出中断通知。根据官方文档，非 GPU 实例提前 **5 分钟**通知，GPU 实例提前 **1 小时**；也可以通过实例元数据读取具体的回收时间。

这 5 分钟足够做一次完整的优雅下线：

```text
收到中断通知
   │
   ├─ 1. 调用 CLB OpenAPI，把本实例从后端服务器组摘除
   │       RemoveServerGroupBackendServers(ServerGroupId, ServerIds)
   │
   ├─ 2. 等待摘流收敛
   │       让已经进入 CLB、选中本实例的请求先落到应用
   │       生产环境按健康检查间隔 / 连接 draining 配置设置
   │
   ├─ 3. POST /internal/drain
   │       应用进入 DRAINING，不再接收新业务请求
   │       阻塞等待在途请求归零
   │
   ├─ 4. 发送 SIGTERM
   │       Spring Boot 优雅停机，关闭线程池和上下文
   │
   └─ 5. 进程退出，弹性伸缩/运维系统补一台新实例
```

这里的关键顺序是：**先让 CLB 停止转发，再让应用停止接收**。如果反过来，应用先拒绝新请求，CLB 还没摘流，用户就会看到 503。

## 四、应用侧代码

应用只需要一个可靠的状态机，核心是“进入 DRAINING 后不接新请求，但等在途请求跑完”。

```java
@Component
public class InstanceState {

    public enum Phase { READY, DRAINING }

    private volatile Phase phase = Phase.READY;
    private final AtomicInteger active = new AtomicInteger();

    public boolean tryEnter() {
        if (phase != Phase.READY) {
            return false;
        }
        active.incrementAndGet();
        // 与 startDraining() 竞态时回滚，避免放进来一个“新请求”
        if (phase != Phase.READY) {
            active.decrementAndGet();
            return false;
        }
        return true;
    }

    public void exit() {
        active.decrementAndGet();
    }

    public void startDraining() {
        phase = Phase.DRAINING;
    }

    public int active() {
        return active.get();
    }
}
```

业务接口在入口处调用 `tryEnter()`，`finally` 里调用 `exit()`：

```java
@GetMapping("/api/orders/{id}")
public ResponseEntity<?> order(@PathVariable String id) throws InterruptedException {
    if (!state.tryEnter()) {
        return ResponseEntity.status(503)
                .body(Map.of("error", "instance-draining"));
    }
    try {
        Thread.sleep(workMs);   // 模拟数据库 + 下游聚合
        return ResponseEntity.ok(Map.of("ok", true, "id", id));
    } finally {
        state.exit();
    }
}
```

内部 drain 接口只监听内网，不经过公网 CLB：

```java
@PostMapping("/internal/drain")
public Map<String, Object> drain(@RequestParam(defaultValue = "10000") long timeoutMs)
        throws InterruptedException {
    state.startDraining();

    int activeAtDrain = state.active();
    long deadline = System.currentTimeMillis() + timeoutMs;
    while (state.active() > 0 && System.currentTimeMillis() < deadline) {
        Thread.sleep(20);
    }

    return Map.of(
            "drained", state.active() == 0,
            "activeAtDrain", activeAtDrain,
            "activeNow", state.active());
}
```

健康检查也要跟着状态走，而不是只判断进程是否活着：

```java
@GetMapping("/health")
public ResponseEntity<String> health() {
    return state.isReady()
            ? ResponseEntity.ok("ok")
            : ResponseEntity.status(503).body("draining");
}
```

最后打开 Spring Boot 的优雅停机：

```yaml
server:
  shutdown: graceful
  tomcat:
    # 空闲 keep-alive 连接不要拖住停机；按业务 RT 调整
    keep-alive-timeout: 1s
spring:
  lifecycle:
    timeout-per-shutdown-phase: 30s
```

## 五、接入火山引擎

### 5.1 获取中断通知

有三种方式，任选其一或组合使用：

1. **控制台/云监控事件**：事件中心里看“抢占型实例中断，实例释放”，状态为“计划执行/Scheduled”。
2. **ECS OpenAPI**：`DescribeSystemEvents`，`Types.N=SpotInstanceInterruption_Delete`，过滤 `Status=Scheduled`。
3. **实例元数据 IMDS**：`http://100.96.0.96/latest/spot_instance_termination_time`，返回 UTC 回收时间；实例 ID 在 `/latest/instance_id`。

IMDS 支持类似 IMDSv2 的 Token 加固：先 `PUT /latest/api/token`，请求头 `X-volc-ecs-metadata-token-ttl-seconds`；后续请求带 `X-volc-ecs-metadata-token`。

### 5.2 调用 CLB 摘流

项目里的 `cloud` 模块直接依赖火山引擎官方 Java SDK：

```xml
<dependency>
    <groupId>com.volcengine</groupId>
    <artifactId>volcengine-java-sdk-clb</artifactId>
    <version>2.0.39</version>
</dependency>
```

摘流只需要一个调用：

```java
ApiClient apiClient = new ApiClient()
        .setCredentials(Credentials.getEnvCredentials())
        .setRegion("cn-beijing");

ClbApi clbApi = new ClbApi(apiClient);
clbApi.removeServerGroupBackendServers(
        new RemoveServerGroupBackendServersRequest()
                .serverGroupId(serverGroupId)
                .addServerIdsItem(instanceId));
```

完整工具在 `cloud/src/main/java/.../VolcSpotDrainTool.java`：

1. 从 IMDS 读取实例 ID 和回收时间；
2. 调 `RemoveServerGroupBackendServers` 摘流；
3. 等待 1 秒（按 CLB 配置调整）；
4. 调本地 `/internal/drain`；
5. 可选：向应用 PID 发 `SIGTERM`。

生产环境建议用实例角色（IAM）而不是把 AK/SK 写进环境变量。

### 5.3 CLB 参数怎么配

- 健康检查：检测间隔 2 秒、超时 2 秒、不健康阈值 3 次（默认值），摘除窗口最坏约 6 秒；如果业务对错误率敏感，可以适当调小间隔和阈值。
- 连接优雅中断：火山引擎 CLB 的这个能力目前主要面向 **TCP/UDP 监听器**，HTTP/HTTPS 监听器不适用。HTTP 服务不能指望 CLB 帮你排空长连接，必须自己做应用层 drain。
- 权重调 0 **不等于**摘流：已有长连接仍可能复用，正确做法是调用摘除接口。

### 5.4 弹性伸缩的边界

弹性伸缩（AS）的生命周期挂钩支持 `SCALE_IN` / `SCALE_OUT`，适合**正常缩容**：AS 会先把实例移出 CLB/RDS，再进入“移出挂起中”，挂钩给你时间做收尾，最后才删除实例。

但要注意：**生命周期挂钩不响应抢占式实例回收**。抢占回收要靠上面的中断事件/IMDS。两套机制不要混为一谈：

- 抢占回收：中断通知 → 摘流 → drain → 停机；
- 正常缩容：AS 生命周期挂钩 → 收尾 → 删除。

挂钩超时要大于 drain 超时 + 停机时间，并且变更期间至少保留 1 台健康后端。

## 六、复现实验

```bash
git clone https://github.com/zhoubiao188/volc-ecs-spot-graceful-java-demo
cd volc-ecs-spot-graceful-java-demo

# 编译 + 三组实验，约 75 秒
./scripts/benchmark.sh

# 结果
cat benchmark/result.md
```

只跑“摘流 + drain”：

```bash
java -cp experiment/target/experiment-1.0.0.jar \
  com.example.volcengine.ecs.experiment.EcsSpotExperiment --scenario=S2
```

实验里可以改参数：

```bash
QPS=500 WORK_MS=100 DURATION=20 ./scripts/benchmark.sh
```

## 七、踩坑清单

1. **只加 `server.shutdown=graceful`**：只能保护在途请求，挡不住 CLB 继续转发的新请求。
2. **先停应用、后摘流**：顺序反了，摘流生效前会有大量 503。
3. **健康检查只看端口**：TCP 端口活着不代表应用能接请求；用 HTTP `/health` 并反映 `DRAINING` 状态。
4. **权重调 0 当摘流**：长连接仍可能复用，必须调用摘除接口。
5. **drain 超时太短**：要大于最慢业务 RT；Spring Boot 的 `timeout-per-shutdown-phase` 要大于 drain 超时。
6. **keep-alive 拖住停机**：Tomcat 的空闲长连接可能让优雅停机多等几秒，按业务设置 `keep-alive-timeout`。
7. **把 AS 生命周期挂钩当成抢占回收**：挂钩只响应伸缩活动，不响应抢占回收。
8. **无状态假设不成立**：抢占式实例被回收后本地盘数据不可恢复，会话、临时文件、本地缓存都要外置。

## 八、结论

- 抢占式实例的回收不是“关机”那么温柔，**5 分钟通知**是留给下线流程的，不是留给重启的。
- `SIGTERM` 解决进程内优雅，**摘流**解决进程外优雅，两者缺一不可。
- 本次实验里，正确流程把回收窗口的错误请求从 **152 个降到 0 个**；只加优雅停机则仍有 **128 个**失败。
- 代码和实验都可以在本地跑通，换成真实火山引擎 CLB/ECS 时，服务侧代码不需要改。

项目地址：

<https://github.com/zhoubiao188/volc-ecs-spot-graceful-java-demo>

如果这篇对你有帮助，欢迎在评论区聊聊你们线上是怎么做实例下线的。
