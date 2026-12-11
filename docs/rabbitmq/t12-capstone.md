# 综合：电表数据接入链路的设计、诊断与故障演练

> **在主线里的位置**：核心模块五，也是 12 个核心专题的最后一篇。前 11 篇各讲一个机制，本篇把它们装成一条完整链路——网关 → RabbitMQ 集群 → receiver → 数据库——然后动手搞破坏：杀消费者、杀节点、触发内存告警、塞毒消息、让数据库停摆、一口气补传 10 万条。每次演练结束都用同一个办法校验数据库，看八个丢失点（专题 1）是不是真的都堵住了。
> **前置**：专题 1～11；速览 15（部署与配置）、速览 16（监控工具）。本篇**没有新机制**，新出现的只有几个"把机制组装起来才会碰到"的概念，都在本篇定义。
> **读法**：先读第〇节"先看模型"；第一节 1.1～1.3 是设计，1.4～1.9 是六个演练（每个都按"现象 → 看哪里 → 原因 → 处置"写），1.10～1.11 是诊断与监控。
> **版本**：以 4.4 为准，与 3.13 的差异汇总在 1.14 节；实验为**云端 4.4.1 实测**：单机 3 节点集群（2 核、8 GB 内存，3 个节点共用），客户端 pika 1.5.0，数据库用 SQLite。吞吐数字只在这台机器上有意义，看相对关系，不要当容量基准。
> **说明**：本笔记公开发布，名称与数据均为虚构。

## 〇、先看模型（读正文之前）

### 0.1 例子里的角色

| 例子里的叫法 | 在消息系统里的角色 | 是谁的东西 |
|---|---|---|
| **网关** | **生产者** | 我们自己写的业务服务：发布电表累计读数。演练里起 1～4 个进程。不是 RabbitMQ 的组件，也不是 API 网关 |
| **receiver** | **消费者** | 我们自己写的业务服务：把读数写进数据库、算区间增量。演练里起 A、B 两个实例 |
| **数据库** | receiver 的存储 | 我们自己的。演练里用 SQLite，代表"receiver 依赖的下游" |
| **broker** | 被学习的系统 | RabbitMQ 3 节点集群：r1、r2、r3 |
| **演练脚本** | 人 | 扮演运维：杀进程、改水位、让数据库"停摆"，并做最后的校验 |

正文讲机制时一律说"生产者""消费者""broker"。

### 0.2 本篇的概念

本篇用到的机制全部来自前面的专题，下表只列出处，并给本篇新出现的几个概念下定义。

| 概念 | 一句话 | 出处 |
|---|---|---|
| publisher confirm、mandatory、message_id | 生产者知道"broker 收下了"、"路由不到会退回"、每条消息有业务唯一编号 | 专题 2、4、6 |
| quorum 队列、leader、多数派 | 3 副本的队列，leader 定顺序，多数派写盘才算数 | 专题 7、8 |
| 单活消费者（SAC）、按电表分区 | 一个分区同一时刻只有一个消费者；`x-modulus-hash` 按电表号选分区 | 专题 5 |
| 手动确认、prefetch、redelivered | 写库后才 ack；最多 50 条在途；重投的消息带标记 | 专题 5 |
| 幂等写库 | 主键 (电表, 时间)，重复跳过，乱序时重算前后两条增量 | 专题 6 |
| 投递上限、延迟重试、死信、停车场 | 退回超过 5 次就死信；退回后等几秒再投；格式错误直接进停车场 | 专题 9 |
| 资源告警、flow、blocked | 节点内存或磁盘越线时整个集群的发布连接被暂停 | 专题 11 |
| **演练**（game day） | 在可控环境里主动制造故障，验证"设计上应该没事"的地方真的没事 | 本篇 1.3 |
| **校验** | 每次演练结束检查数据库：行数、缺了几条、增量算错几行；"应该有什么"由电表号和序号推出来 | 本篇 1.3 |
| **重试预算** | 一条消息从第一次投递到被送进停车场，最多能等多久；由投递上限和延迟序列算出来 | 本篇 1.8 |
| **疑似掉线**（suspected down） | quorum 队列发现某节点失联时，对那个节点上的消费者"先不判死"的中间状态 | 本篇 1.6 |
| **同步 / 异步 confirm** | 逐条等 confirm 再发下一条 / 一边发一边收 confirm，限制在途条数 | 专题 4；本篇 1.9 实测差 30 倍 |

### 0.3 一张图：整条链路和每层的设计选择

![电表数据接入链路：网关、交换机、两个分区、停车场、两个 receiver、数据库](./images/t12-model.svg)

### 0.4 先给结论：六个演练

| 演练 | 制造的故障 | 实测结果（校验：缺 / 错） | 学到什么 | 正文 |
|---|---|---|---|---|
| 0 基线 | 无 | 1000 条，0 / 0 | 链路本身是对的，后面的偏差都来自故障 | 1.4 |
| 1 kill 消费者 | `kill -9` 正在消费的 receiver | 3000 条，0 / 0；待命的 B 约 2.5 s 接管，收到 100 条重投 | 重投条数 = 被杀时的未确认数 = prefetch × 分区数 | 1.5 |
| 2 kill 节点 | `kill -9` 两个分区的 leader 所在节点（网关、一个 receiver 也连在上面） | 6000 条，0 / 0；网关 0.5 s 后在别的节点恢复发布，重发的 1 条被幂等吸收；**活跃消费者在这个节点上的分区停了约 40 s** | 单活消费者 + quorum 队列：消费者所在节点宕机，分区最多停 60 s（`consumer_disconnected_timeout`） | 1.6 |
| 3 内存告警 | 一个节点的内存水位调到 50 MB | 4000 条，0 / 0；网关被卡 14 s，只消费的连接照常 | 告警作用于整个集群；pika 的 blocked 回调在卡住期间根本没机会执行 | 1.7 |
| 4 毒消息 + 数据库停摆 | 2 条毒消息；数据库停 6 s / 20 s | 6 s：600 条，0 / 0，停车场只有 2 条毒消息；**20 s：600 条正常读数全进了停车场** | 依赖整体不可用时要暂停消费，不能逐条退回 | 1.8 |
| 5 补传 10 万条 | 4 个网关不限速补传 | 10 万条，0 / 0；异步 confirm 7.2 s 发完，积压峰值约 6.5 万，30.9 s 全部入库；同步 confirm 要 218 s | 同步 confirm 本身就是瓶颈；积压是正常的削峰 | 1.9 |

### 0.5 对照 Spring 写法

| 本篇的设计 | Spring 里的对应 |
|---|---|
| 分区交换机 | `new CustomExchange("meter.in", "x-modulus-hash", true, false)`（Spring 没有专门的构建方法；4.3 起 broker 内置这个类型） |
| 分区队列 | `QueueBuilder.durable("meter.readings.p0").quorum().singleActiveConsumer().deliveryLimit(5).deadLetterExchange("meter.dlx").overflow(QueueBuilder.Overflow.rejectPublish).maxLength(200000)`，再 `.withArgument("x-dead-letter-strategy", "at-least-once")`、`.withArgument("x-delayed-retry-type", "failed")` 及 min / max |
| 生产者 | `spring.rabbitmq.publisher-confirm-type: correlated`、`publisher-returns: true`、`template.mandatory: true`；`RabbitTemplate` 的 confirm 是异步回调，天然就是 1.9 节的"异步 confirm"；`CorrelationData` 里带 message_id，nack 或退回时重发 |
| 发布与消费分开连接 | `RabbitTemplate.setUsePublisherConnection(true)`（专题 11） |
| 消费者 | `listener.simple.prefetch: 50`；`acknowledge-mode: auto`（方法正常返回才 ack）；抛 `AmqpRejectAndDontRequeueException` = 永久性失败，其他异常 = 退回重投（`default-requeue-rejected` 默认 true） |
| 退回用 reject 还是 nack | 4.3+ 的 quorum 队列只有 reject 计入投递次数。Spring AMQP 4.0.6 / 4.1.2 / 4.2.0 起单条消息用 `basicReject`；更早的版本用 nack，投递上限不起作用（专题 9） |
| 依赖停摆时暂停消费 | `RabbitListenerEndpointRegistry.getListenerContainer(id).stop()`，恢复后 `start()`；或者在监听方法外加断路器（1.8） |
| 告警通知 | `ConnectionBlockedEvent` / `ConnectionUnblockedEvent`，由客户端的 I/O 线程触发，不存在 1.7 节 pika 的问题 |

### 0.6 正文怎么展开

1.1 八个丢失点各由谁兜底 → 1.2 参数逐项取值 → 1.3 演练怎么做、怎么校验 → 1.4～1.9 六个演练 → 1.10 诊断：从四类现象出发 → 1.11 监控与告警阈值 → 1.12 串联图 → 1.13 局限 → 1.14 版本差异与 3.13 对照。

## 一、核心概念

### 1.1 先把链路画全：八个丢失点各由谁兜底

**结论：八个丢失点里，broker 自己能兜住的只有 ④⑤（多数派写盘、自动选主）和一半的 ⑧（长度上限拒收而不是挤掉）；其余五个都要靠生产者和消费者的写法。重复和乱序是兜住丢失点的代价，统一由消费端的幂等写库吸收。**

| 丢失点（专题 1） | 本链路怎么兜 | 兜底的一方 | 演练 |
|---|---|---|---|
| ① 生产者在发出前崩溃 | outbox（专题 6）。本篇网关的读数来自设备，崩溃后靠设备端补传，所以没有演练 | 生产者 | — |
| ② 消息在网络上，连接断了 | confirm；没拿到 confirm 的消息在别的节点上重发 | 生产者 | 2 |
| ③ 路由不到任何队列 | mandatory：被退回就等一下重发；监控退回数 | 生产者 | — |
| ④ 到了队列没落盘，broker 崩溃 | quorum 队列：多数派写盘后才回 confirm | broker | 2 |
| ⑤ 一台机器整个坏了 | 3 副本，leader 自动重选 | broker | 2 |
| ⑥ 投给消费者后消费者崩溃 | 手动确认，写库成功才 ack | 消费者 | 1 |
| ⑦ 一直失败，超过投递上限 | 不再静默丢弃，死信进停车场；消费者区分失败类型 | broker + 消费者 | 4 |
| ⑧ 积压被挤掉或过期 | `reject-publish`：满了拒收（生产者收到 nack 会重发），而不是挤掉旧的；不设消息 TTL | broker + 生产者 | 5 |

兜住丢失点带来的副作用，以及谁来吸收：

| 副作用 | 从哪来 | 谁吸收 |
|---|---|---|
| 重复 | ② 的重发（broker 其实收到了，只是 confirm 丢了）；⑥ 的重投（写了库、没来得及 ack） | 数据库主键 (电表, 时间)：第二次直接跳过 |
| 乱序 | 延迟重试（这一条去等了，后面的先处理）；换消费者（旧消费者的未确认消息退回后重投） | 写库时按时间找前一条算增量，并重算后一条（专题 6） |

### 1.2 拓扑与参数：每个取值的理由

**结论：参数都从"要兜住哪个丢失点"推出来；每个取值都有代价，下表把代价写在旁边。**

**交换机与分区**

| 参数 | 取值 | 理由 | 代价 |
|---|---|---|---|
| 交换机类型 | `x-modulus-hash`，routing key = 电表号 | 同一块表永远进同一个分区，配合单活消费者保证每块表按顺序处理（专题 5） | 分区数改了，表和分区的对应会整体洗牌；实测 20 块表分成 12 : 8，不完全均匀 |
| 分区数 | 2 | 一个分区只能有一个活跃消费者，分区数就是消费并行度的上限 | 分区越多，队列越多、leader 越分散，运维越复杂 |

**分区队列**（两个分区参数相同）

| 参数 | 取值 | 理由 | 代价 |
|---|---|---|---|
| 队列类型 | quorum，3 副本 | 丢失点 ④⑤ | 写放大（每条写 3 份）、内存比 classic 多（专题 11） |
| 单活消费者 | 开 | 按电表保序 | 节点宕机时分区可能停摆（1.6）；待命实例空闲 |
| `x-delivery-limit` | 5 | 毒消息不会无限重投 | 决定了重试预算（1.8） |
| `x-delayed-retry-*` | `failed`，1～4 s | 退回的消息等一会儿再投，不在队头空转（专题 9） | 重试期间同一块表的后续读数会先处理，乱序靠幂等吸收 |
| 死信 | `meter.dlx` → 停车场；`at-least-once` | 丢失点 ⑦：超限的消息不丢 | 要求 `reject-publish`；停车场需要人处理 |
| 长度上限 | 20 万条，`reject-publish` | 丢失点 ⑧：满了拒收而不是挤掉；同时是 at-least-once 死信的前提 | 满了以后生产者收到 nack，要能退避重发 |

**生产者**：持久消息 + message_id；异步 confirm，每个进程最多 500 条在途；nack 或退回时退避 0.5 s 重发同一条；连接断开时换节点重连，没拿到 confirm 的那条重发。

**消费者**：prefetch 50；三种处理结果——

| 情况 | 动作 | 消息去向 |
|---|---|---|
| 格式错误（永久性失败，重试没用） | `reject(requeue=false)` | 立刻死信进停车场 |
| 写库失败、原因不明（当作暂时性） | `reject(requeue=true)` | 延迟 1～4 s 再投；第 6 次还失败就进停车场 |
| 写库成功（包括"重复，跳过"） | `ack` | 从队列删除 |

### 1.3 演练怎么做：一个脚本、一个校验

**结论：每个演练都按同一个套路——重建拓扑、清空数据库 → 起 receiver → 网关发读数 → 中途制造故障 → 等全部入库 → 校验。校验不靠"看起来没报错"，而是拿数据库和"应该有的读数"逐条对。**

**"应该有的读数"是推出来的，不用另外记录**：第 m 块表的第 i 条读数固定为

- 时间 = 2026-12-01 00:00 + i × 15 分钟
- 累计电量 = 1000 + m × 10 + i × 0.5

所以校验只要知道"多少块表、每块多少条"，就能逐条推出数据库里应该有什么。

**校验三项**：

| 检查 | 怎么算 | 说明什么 |
|---|---|---|
| 行数 | `count(*)` = 表数 × 每表条数 | 多了说明幂等失效（主键会挡住，正常不会多） |
| 缺几条 | 推出来的 (电表, 时间) 在数据库里找不到的个数 | 丢失点有没有漏 |
| 增量算错几行 | 每块表按时间排序，每行的增量 ≠ 本行电量 − 上一行电量 的行数 | 乱序和重复有没有被正确处理 |

**观察手段**：

- receiver、网关各自把统计写进文件：新写、重复、redelivered、退回次数、重连次数、连在哪个节点。
- broker 侧用 `rabbitmqctl list_queues / list_consumers / list_connections`。CPU 打满时一次要 3～7 秒，所以采样很稀；quorum 队列的统计每 5 秒才刷新一次（专题 11）。

演练脚本：<a href="/xbb-notes/rabbitmq/t12.py" target="_blank">t12.py</a>（集群用专题 7 的 <a href="/xbb-notes/rabbitmq/cluster.sh" target="_blank">cluster.sh</a>）。

### 1.4 演练 0：基线

**结论：没有故障时，1000 条读数全部入库、0 缺 0 错；两个 receiver 各当一个分区的活跃消费者。这是后面所有演练的对照。**

```text
[   0.0s] ==== 演练 0：基线（20 块表 × 50 条 = 1000 条；2 个 receiver，各首选一个分区）
[   4.9s] 活跃消费者： p0: A（活跃）；p0: B（待命）；p1: A（待命）；p1: B（活跃）
[   7.5s] 网关 base：confirm 成功 1000、nack 0、退回 0、重连 0、重发 0、最长一次等 confirm 7 ms、连在端口 5683
[   8.5s] receiver A：新写 600、重复 0、redelivered 0、暂时性退回 0、毒消息 0、重连 0、按分区 {'meter.readings.p0': 600}、连在端口 5683
[   8.5s] receiver B：新写 400、重复 0、redelivered 0、暂时性退回 0、毒消息 0、重连 0、按分区 {'meter.readings.p1': 400}、连在端口 5683
[   9.0s] 校验数据库：1000 行（应为 1000），缺 0 条，增量算错 0 行
```

- **活跃消费者**：每个 receiver 先订阅自己首选的分区，2 秒后再订阅另一个。单活消费者按订阅先后决定谁活跃，所以 A 活跃在 p0、B 活跃在 p1，各自在另一个分区上待命。如果两个 receiver 同时把两个分区都订阅上，先连上的那个会在两个分区上都活跃，另一个完全闲着——演练 1 就是这种情况。
- **600 : 400**：20 块表按哈希分成 12 块和 8 块。分区不均匀是哈希的正常结果。

### 1.5 演练 1：kill -9 正在消费的 receiver

**结论：待命的 receiver 约 2.5 秒内接管；被杀的 receiver 手上 100 条未确认消息全部重投给接管者，一条不丢。重投条数 = prefetch × 它活跃的分区数。**

设置：A 先订阅（两个分区都由 A 活跃消费），B 后订阅（两个分区都待命）；receiver 每条慢 4 ms，处理不过网关的 400 条/秒，让 prefetch 装满。

```text
[   0.0s] ==== 演练 1：kill -9 正在消费的 receiver（20 块表 × 150 条 = 3000 条，网关每秒 400 条）
[   6.9s] 活跃消费者（A 先注册，两个分区都由 A 消费）： p0: A（活跃）；p0: B（待命）；p1: A（活跃）；p1: B（待命）
[  13.2s] kill -9 receiver A（此时已写 1066 条；队列 unacked：{'p1': 50, 'p0': 50}）
[  15.6s]   活跃消费者： p0: B（活跃）；p1: B（活跃）
[  17.5s]   活跃消费者： p0: B（活跃）；p1: B（活跃）
[  19.4s]   活跃消费者： p0: B（活跃）；p1: B（活跃）
[  19.4s] 网关 k：confirm 成功 3000、nack 0、退回 0、重连 0、重发 0、最长一次等 confirm 36 ms、连在端口 5683
[  25.4s] receiver A：新写 1066、重复 0、redelivered 0、暂时性退回 0、毒消息 0、重连 0、按分区 {'meter.readings.p1': 518, 'meter.readings.p0': 548}、连在端口 5682（被杀前最后一次记录）
[  25.4s] receiver B：新写 1934、重复 0、redelivered 100、暂时性退回 0、毒消息 0、重连 0、按分区 {'meter.readings.p1': 682, 'meter.readings.p0': 1252}、连在端口 5681
[  25.9s] 校验数据库：3000 行（应为 3000），缺 0 条，增量算错 0 行
```

| 现象 | 看哪里 | 原因 | 处置 |
|---|---|---|---|
| A 进程消失；两个分区的 unacked 各 50 | `list_queues ... messages_unacknowledged`、`list_consumers ... active` | A 的 TCP 连接断了，broker 把它的 100 条未确认消息退回队列（专题 5），并激活待命的 B | 不用人管。确认 B 收到 redelivered = 100，A 的 1066 + B 的 1934 = 3000 |

- **为什么是 100**：prefetch 50 是按消费者算的，A 在两个分区上各有一个消费者，各装满 50 条。
- **为什么重复是 0**：只有"写完库、还没 ack"的那一刻被杀才会产生重复。这个窗口只有一次 ack 的时间，这次没碰上；碰上了，主键会挡住（专题 6 实测过）。
- **待命的代价**：这次 B 在 A 被杀前一条消息都没处理。单活消费者的保序是用"待命实例闲置"换来的。

### 1.6 演练 2：kill -9 leader 所在节点

**结论：broker 侧的故障转移很快——leader 在剩下的节点里重选，发布最长只被卡了 0.5 秒；连在被杀节点上的网关 0.5 秒后在别的节点恢复发布，重发的 1 条被幂等吸收。但如果某个分区的活跃消费者也连在这个节点上，这个分区会停摆：quorum 队列把那个消费者标成"疑似掉线"，默认等 60 秒才让待命的消费者接手。**

#### 1.6.1 网关和一个 receiver 都连在被杀的节点上

设置：拓扑建好后查出两个分区的 leader 都在 r1；让网关、以及 p1 的活跃消费者 B 都连 r1，A 连 r2；网关每秒发 200 条；第 8 秒 `kill -9` r1，40 秒后重启它。

```text
[   0.0s] ==== 演练 2：kill -9 分区 p0 的 leader 所在节点（20 块表 × 300 条 = 6000 条，网关每秒 200 条）；网关和 receiver B 都连在这个节点上
[   1.1s] leader： {'meter.readings.p1': 'r1@vm', 'meter.parking': 'r1@vm', 'meter.readings.p0': 'r1@vm'}
[   5.8s] receiver A 连在端口 5682，receiver B 连在端口 5681；活跃消费者：p0: A（活跃）；p0: B（待命）；p1: A（待命）；p1: B（活跃）
[  13.8s] kill -9 节点 r1@vm；此时网关已 confirm 1524 条，连在端口 5681
[  20.9s]   leader：{'meter.readings.p1': 'r2@vm', 'meter.parking': 'r2@vm', 'meter.readings.p0': 'r2@vm'}；队列 (messages, ready, unacked)：{'p1': (1, 0, 1), 'p0': (0, 0, 0)}；数据库 2292 行；网关已 confirm 2801
[  27.8s]   leader：{...同上}；队列 (messages, ready, unacked)：{'p1': (748, 748, 0), 'p0': (0, 0, 0)}；数据库 3088 行；网关已 confirm 4129
[  34.7s]   leader：{...同上}；队列 (messages, ready, unacked)：{'p1': (1136, 1136, 0), 'p0': (0, 0, 0)}；数据库 3895 行；网关已 confirm 5473
[  40.4s]   leader：{...同上}；队列 (messages, ready, unacked)：{'p1': (1788, 1788, 0), 'p0': (0, 0, 0)}；数据库 4212 行；网关已 confirm 6000
[  46.1s]   leader：{...同上}；队列 (messages, ready, unacked)：{'p1': (1788, 1788, 0), 'p0': (0, 0, 0)}；数据库 4212 行；网关已 confirm 6000
[  52.0s]   leader：{...同上}；队列 (messages, ready, unacked)：{'p1': (1788, 1788, 0), 'p0': (0, 0, 0)}；数据库 4212 行；网关已 confirm 6000
[  53.3s] 活跃消费者：p0: A（活跃）；p0: B（待命）；p0: B（待命）；p1: A（待命）；p1: B（待命）；p1: B（活跃）
[  53.3s] 重启节点 r1@vm（kill 后 40 s）
[  57.8s] 网关 L：confirm 成功 6000、nack 0、退回 0、重连 1、重发 1、最长一次等 confirm 26 ms、连在端口 5683、断线到恢复 [0.51] s
[  57.8s] 全部入库（kill 后 44 s）
[  58.1s] receiver A：新写 5388、重复 1、redelivered 50、暂时性退回 0、毒消息 0、重连 0、按分区 {'meter.readings.p0': 3601, 'meter.readings.p1': 1788}、连在端口 5682
[  58.1s] receiver B：新写 612、重复 0、redelivered 0、暂时性退回 0、毒消息 0、重连 1、按分区 {'meter.readings.p1': 612}、连在端口 5682
[  58.8s] 重启后 leader： {'meter.readings.p1': 'r2@vm', 'meter.parking': 'r2@vm', 'meter.readings.p0': 'r2@vm'}
[  58.8s] 校验数据库：6000 行（应为 6000），缺 0 条，增量算错 0 行
```

（`{...同上}` 是笔记里省略的重复内容，其余为原样输出。）

逐段解读：

| 现象 | 说明了什么 |
|---|---|
| 7 秒后 leader 都换到了 r2 | 剩下两个节点仍是多数派，各分区自己重选 leader（专题 7） |
| 网关"重连 1、重发 1、断线到恢复 0.51 s" | 网关发现连接断了，按地址列表连上 r3（端口 5683），把那条没拿到 confirm 的读数重发 |
| A 的"重复 1" | 被重发的那条其实已经被多数派写下，只是 confirm 没送回来——重发造成了一条重复，主键挡住了 |
| p0 一直是 0，p1 涨到 1788 且 unacked = 0 | p1 的活跃消费者 B 随 r1 一起"断了"，但队列没有把活跃位让给待命的 A；网关照常发，消息都积在 p1 |
| 第 53 秒的消费者列表：p1 里 "B（活跃）" 还在，另有一个 "B（待命）" | 活跃的是那个已经不存在的旧 B；新 B 重连到 r2 后重新订阅，只能排在待命位 |
| r1 重启后 4 秒全部入库，A 收到 redelivered 50 | r1 回来后，队列确认旧 B 已经不在了，把它的 50 条未确认消息退回，并激活 A |
| 重启后 leader 没有迁回 r1 | 集群不会自动把 leader 挪回去（专题 8） |

**原因**（4.4.1 源码 `rabbit_fifo.erl`）：队列收到"某节点失联"（`noconnection`）的通知时，分不清是网络断了还是节点死了。它把那个节点上的消费者标成 `suspected_down`，先不判死，然后启动 `consumer_disconnected_timeout` 计时器，默认 60000 ms（`deps/rabbit/Makefile`）。计时器到期还没恢复，才把这个消费者的未确认消息退回，并激活下一个待命的消费者。普通（竞争）消费者模式下，这只影响那个消费者手上的未确认消息；**单活消费者模式下，整个分区要等它**。

源码里的设计说明（PR #10637）：Mnesia 时代收到 `noconnection` 就立刻退回所有消息；换成 Khepri 后不再需要这样，节点短暂失联时消费者应先当"疑似"处理。这个机制的起始版本没有逐版核实。

![消费者所在节点宕机时，单活消费者分区的停摆过程与两次实测](./images/t12-suspect.svg)

#### 1.6.2 处置：把等待时间调短

同样的演练，先用 policy 把等待时间设为 5 秒：

```bash
rabbitmqctl set_policy t12-dto '^meter\.readings\.' '{"consumer-disconnected-timeout":5000}' --apply-to queues
```

```text
[   3.7s] policy 生效： meter.readings.p0	[{<<"consumer-disconnected-timeout">>, 5000}]
[  17.1s] kill -9 节点 r1@vm；此时网关已 confirm 1534 条，连在端口 5681
[  24.5s]   leader：{'meter.readings.p1': 'r2@vm', 'meter.parking': 'r2@vm', 'meter.readings.p0': 'r3@vm'}；队列 (messages, ready, unacked)：{'p1': (0, 0, 0), 'p0': (1, 0, 1)}；数据库 2846 行；网关已 confirm 2845
[  31.8s]   ……；队列 (messages, ready, unacked)：{'p1': (0, 0, 0), 'p0': (0, 0, 0)}；数据库 4249 行；网关已 confirm 4249
[  39.2s]   ……；队列 (messages, ready, unacked)：{'p1': (0, 0, 0), 'p0': (0, 0, 0)}；数据库 5662 行；网关已 confirm 5662
[  57.7s] 活跃消费者：p0: A（活跃）；p0: B（待命）；p0: B（待命）；p1: A（活跃）；p1: B（待命）；p1: B（待命）
[  61.3s] 网关 L：confirm 成功 6000、nack 0、退回 0、重连 1、重发 1、最长一次等 confirm 35 ms、连在端口 5682、断线到恢复 [0.53] s
[  61.8s] receiver A：新写 5384、重复 0、redelivered 0、暂时性退回 0、毒消息 0、重连 0、按分区 {'meter.readings.p0': 3600, 'meter.readings.p1': 1784}、连在端口 5682
[  62.5s] 校验数据库：6000 行（应为 6000），缺 0 条，增量算错 0 行
```

- 数据库行数一直跟着网关的 confirm 数走，p1 没有积压：5 秒后旧 B 被移到待命位，A 接手了 p1。
- 第 57.7 秒 p1 里已经没有"B（活跃）"。

| 现象 | 看哪里 | 原因 | 处置 |
|---|---|---|---|
| 节点宕机后某个分区 ready 一直涨、unacked 为 0，其他分区正常 | `list_queues name messages_ready messages_unacknowledged`；`list_consumers queue_name consumer_tag active`：活跃的消费者是不是连在宕机节点上 | 活跃消费者被标为疑似掉线，最长等 60 秒 | 能接受最多 60 秒的停顿就不用管；不能接受就用 policy 调短 `consumer-disconnected-timeout`，或 `rabbitmq.conf` 里设 `consumer_disconnected_timeout` |

**调短的代价**（推论，未实测）：等待时间是为了容忍网络短暂抖动。调短以后，抖动一下就会有另一个消费者接手；旧消费者恢复后，同一个分区可能有两个消费者同时在处理，单活消费者"同一时刻只有一个"的保证就打破了——下游必须幂等。本篇的写库方式承受得住，按到达顺序做累加的写法就不行。

#### 1.6.3 对照：网关和消费者都不在被杀的节点上

另一次运行，leader 同样在 r1，但网关连 r2、receiver 连 r2 和 r3（随机分配的结果）：网关没有断线，**最长一次等 confirm 502 ms**——这就是 leader 重选期间发布被卡住的时间；receiver 重连 0 次，数据库 6000 行、0 缺 0 错。

### 1.7 演练 3：内存告警

**结论：只要一个节点越过内存水位，整个集群的发布连接就被暂停；只消费的连接照常，积压被消费完后就停在那里。告警一解除，发布自动恢复，一条不丢。用 pika 阻塞式连接 + 逐条等 confirm 时，blocked 回调在卡住期间根本执行不了。**

设置：网关、receiver 都是各自独立的连接；第 5 秒把 **r2** 的内存水位调成绝对值 50 MB（必然越线），15 秒后恢复 0.6。网关这次连在 r1 上。

```text
[   0.0s] ==== 演练 3：内存告警（r2 的水位调到 absolute 50 MB；20 块表 × 200 条 = 4000 条，网关每秒 200 条）
[   9.1s] r2 设置内存水位 absolute 50MB；网关已 confirm 960
[  13.6s]   连接状态：gateway=blocked、receiver-A=blocking、receiver-B=blocking；网关已 confirm 1216；数据库 1216 行
[  16.8s]   连接状态：gateway=blocked、receiver-A=blocking、receiver-B=blocking；网关已 confirm 1216；数据库 1216 行
[  20.0s]   连接状态：gateway=blocked、receiver-A=blocking、receiver-B=blocking；网关已 confirm 1216；数据库 1216 行
[  23.2s]   连接状态：gateway=blocked、receiver-A=blocking、receiver-B=blocking；网关已 confirm 1216；数据库 1216 行
[  23.9s] 告警：[{{resource_limit,memory,r2@vm},[]}]
[  23.9s] r2 恢复内存水位 0.6
[  39.2s] 网关 M：confirm 成功 4000、nack 0、退回 0、重连 0、重发 0、最长一次等 confirm 14204 ms、连在端口 5681；blocked 事件（相对设置水位的秒数）：[('blocked', 14.2), ('unblocked', 14.2)]
[  40.2s] receiver A：新写 2400、重复 0、redelivered 0、暂时性退回 0、毒消息 0、重连 0、按分区 {'meter.readings.p0': 2400}、连在端口 5683
[  40.2s] receiver B：新写 1600、重复 0、redelivered 0、暂时性退回 0、毒消息 0、重连 0、按分区 {'meter.readings.p1': 1600}、连在端口 5681
[  40.7s] 校验数据库：4000 行（应为 4000），缺 0 条，增量算错 0 行
[  41.5s] 告警核对：[]
```

| 看到的 | 说明了什么 |
|---|---|
| 告警在 r2，连在 r1 的网关也是 blocked | 资源告警作用于整个集群（专题 11） |
| receiver 是 blocking，数据库行数 = 网关 confirm 数 | 只消费、从没发布过的连接不受影响，把已有的积压全部消费完 |
| 设置水位后网关又多发了约 250 条才停 | 内存检测是周期性的，越线到告警有一点延迟（按每秒 200 条推算约 1 秒） |
| 最长一次等 confirm 14.2 s | 正好是告警持续的时间：网关卡在那一次发布里 |
| blocked 和 unblocked 两个回调都在 14.2 秒才执行 | pika 阻塞式连接只在 `process_data_events` 里执行回调（专题 11）；网关卡在同步等 confirm 里，回调直到告警解除、这次发布返回后才有机会跑。**想靠 blocked 通知做"告警时先缓存到本地"，在这种写法下做不到** |

| 现象 | 看哪里 | 原因 | 处置 |
|---|---|---|---|
| 所有生产者同时变慢或卡死，不报错 | `rabbitmq-diagnostics check_alarms`（4.4.1 不要用 `check_local_alarms`，它已是空操作，速览 16）；`list_connections name state` 里的 blocked | 某个节点内存或磁盘越线 | 先找是哪个节点、哪种资源（`rabbitmq-diagnostics memory_breakdown`）；扩容或消费积压；生产者侧设 confirm 超时并本地缓存 |

### 1.8 演练 4：毒消息 + 数据库停摆

**结论：真正的毒消息（格式错误、违反约束）被准确地送进停车场，不影响其他读数。但数据库整个停摆时，如果消费者对每条消息都"退回重试"，消耗的是每条消息自己的重试次数：本设计的重试预算约 14 秒，数据库停 6 秒没事，停 20 秒就把 600 条正常读数全部送进了停车场。**

设置：先发 2 条毒消息——

- m5 的一条格式错误（不是 JSON）：receiver 判为永久性失败，`reject(requeue=false)`；
- m6 的一条 `energy_kwh` 为空：写库时触发 NOT NULL 约束失败，receiver 分不清，按暂时性处理，`reject(requeue=true)`。

然后创建"数据库不可用"标记（receiver 看到它就对每条消息 `reject(requeue=true)`），网关发 600 条，N 秒后删除标记。

**数据库停 6 秒**：

```text
[   0.0s] ==== 演练 4：毒消息 + 数据库暂时不可用（20 块表 × 30 条 = 600 条，外加 2 条毒消息）
[   4.2s] 发了 2 条毒消息：m5 的格式错误；m6 的 energy_kwh 为空（数据库 NOT NULL 约束失败，receiver 当成暂时性错误退回）
[   4.2s] 数据库"不可用"开始（6 秒）
[  10.2s] 数据库恢复
[  27.2s] receiver A：新写 360、重复 0、redelivered 1080、暂时性退回 1080、毒消息 1、重连 0、按分区 {'meter.readings.p0': 1441}、连在端口 5683
[  27.2s] receiver B：新写 240、重复 0、redelivered 725、暂时性退回 726、毒消息 0、重连 0、按分区 {'meter.readings.p1': 966}、连在端口 5681
[  27.7s] 校验数据库：600 行（应为 600），缺 0 条，增量算错 0 行
[  27.7s] 停车场：
[  27.7s]   b'{not json'：x-first-death-reason=rejected，x-death={'reason': 'rejected', 'queue': 'meter.readings.p0', 'count': 1}，x-delivery-count=1
[  27.7s]   b'{"meter": "m6", "ts": 1796082300, "energ'：x-first-death-reason=delivery_limit，x-death={'reason': 'delivery_limit', 'queue': 'meter.readings.p1', 'count': 1}，x-delivery-count=6
```

- 360 条读数被退回 1080 次 = 每条 3 次：第 1、2、3 次投递时数据库都不可用，等了 1 + 2 + 3 = 6 秒，第 4 次投递成功。
- B 的 726 次 = 240 × 3 + m6 的 6 次。
- 格式错误的那条只投递 1 次就进了停车场，原因 `rejected`；m6 那条投递 6 次后按 `delivery_limit` 进停车场——**投递上限兜住了消费者分类错误的情况**。

**数据库停 20 秒**（其他不变）：

```text
[   4.2s] 数据库"不可用"开始（20 秒）
[  24.2s] 数据库恢复
[  36.2s] receiver A：新写 0、重复 0、redelivered 1800、暂时性退回 2160、毒消息 1、重连 0、按分区 {'meter.readings.p0': 2161}、连在端口 5681
[  36.2s] receiver B：新写 0、重复 0、redelivered 1205、暂时性退回 1446、毒消息 0、重连 0、按分区 {'meter.readings.p1': 1446}、连在端口 5683
[  36.3s] 校验数据库：0 行（应为 600），缺 600 条，增量算错 0 行
[  36.3s] 停车场：
[  36.3s]   b'{not json'：x-first-death-reason=rejected，……，x-delivery-count=1
[  36.3s]   b'{"meter": "m6", ……'：x-first-death-reason=delivery_limit，……，x-delivery-count=6
[  36.3s]   b'{"meter": "m1", "ts": 1796083200, "energ'：x-first-death-reason=delivery_limit，x-death={'reason': 'delivery_limit', 'queue': 'meter.readings.p1', 'count': 1}，x-delivery-count=6
[  36.3s]   b'{"meter": "m2", "ts": 1796083200, "energ'：x-first-death-reason=delivery_limit，……，x-delivery-count=6
[  37.0s] 停车场共 602 条，按原因：{'rejected': 1, 'delivery_limit': 601}
```

每条读数都被投递 6 次（360 × 6 = 2160，240 × 6 + 6 = 1446），然后进了停车场。**消息没丢，但链路已经"失败"了**：数据库里一行都没有，要人去停车场重放。

**重试预算是推出来的**：

| 第几次投递 | 1 | 2 | 3 | 4 | 5 | 6 |
|---|---|---|---|---|---|---|
| 距第 1 次投递 | 0 s | 1 s | 3 s | 6 s | 10 s | 14 s |
| 失败后再等 | 1 s | 2 s | 3 s | 4 s | 4 s | 超限 → 停车场 |

延迟序列每次加 1 秒、封顶 `x-delayed-retry-max`（专题 9 实测），投递上限 5 意味着第 6 次投递失败就死信。所以一条读数最多能"扛" 14 秒的故障——6 秒落在预算里，20 秒超出。

![重试预算：投递上限与延迟序列决定一条消息最多能扛多久，以及停 6 秒和停 20 秒两次实测](./images/t12-retry.svg)

| 现象 | 看哪里 | 原因 | 处置 |
|---|---|---|---|
| 停车场突然涨了一大批，原因都是 `delivery_limit`，内容看起来都正常 | 停车场的条数、`x-first-death-reason`；同时段下游（数据库）的可用性 | 依赖整体不可用，却按"这条消息有问题"逐条退回，耗尽了每条消息的重试预算 | ① 区分两种失败：依赖不可用时**暂停消费**（不 ack、不退回；Spring 里停监听容器或用断路器），恢复后再继续；② 按"最长能容忍多久的故障"算投递上限和延迟；③ 停车场的消息修好后重放，下游幂等所以安全 |
| 停车场有零星几条，原因 `rejected` | 消息体 | 真正的毒消息 | 修数据或修代码，再决定重放还是丢弃 |

暂停消费也有自己的问题：单活消费者模式下，一个实例停了，待命的另一个会接手、同样失败，所以要所有实例一起停；停的期间积压在涨，要留意长度上限（20 万条）。

### 1.9 演练 5：补传 10 万条

**结论：用同步 confirm（发一条、等一条）时，网关本身就是瓶颈——4 个进程合计约 460 条/秒，10 万条要 218 秒，队列根本积压不起来。改成异步 confirm 后 7.2 秒发完（约 1.4 万条/秒），队列积压峰值约 6.5 万条，receiver 按自己的速度（约 4,700 条/秒）在 30.9 秒时全部入库。这就是削峰：多出来的部分在队列里排队。**

**同步 confirm**（每条都等 confirm，脚本 `backfill sync`）：

```text
[ 218.2s] 网关 B0：confirm 成功 25000、nack 0、退回 0、重连 0、重发 0、最长一次等 confirm 72 ms、连在端口 5683
……（B1～B3 相同，各 25000 条）
[ 218.2s] receiver A：新写 45000、……   receiver B：新写 55000、……
[ 218.8s] 校验数据库：100000 行（应为 100000），缺 0 条，增量算错 0 行
```

整个过程中 ready 始终是 0。一条 confirm 要等 3 副本里的多数派写盘（专题 7），在这台 2 核机器上每条约 9 毫秒（每个网关约 115 条/秒），4 个进程合计也只有约 460 条/秒。

**异步 confirm**（每个网关最多 500 条在途，脚本 `backfill async`）：

```text
[   0.0s] ==== 演练 5：补传 10 万条（100 块表 × 1000 条，4 个网关进程各负责 25 块表，不限速，异步 confirm（每个网关最多 500 条在途））
[   6.3s]   已 confirm  22252；数据库   3300 行；积压（已 confirm − 已入库）约  18952
[   8.3s]   已 confirm  53937；数据库   6431 行；积压（已 confirm − 已入库）约  47506
[  15.1s]   [rabbitmqctl，8.3s 发出、耗时 6.9s] ready 75724、unacked 100
[  17.1s]   已 confirm 100000；数据库  35409 行；积压（已 confirm − 已入库）约  64591
[  19.1s]   已 confirm 100000；数据库  45267 行；积压（已 confirm − 已入库）约  54733
[  21.1s]   已 confirm 100000；数据库  55078 行；积压（已 confirm − 已入库）约  44922
[  23.2s]   已 confirm 100000；数据库  65083 行；积压（已 confirm − 已入库）约  34917
[  26.9s]   [rabbitmqctl，23.2s 发出、耗时 3.8s] ready 25793、unacked 100
[  28.9s]   已 confirm 100000；数据库  91426 行；积压（已 confirm − 已入库）约   8574
[  30.9s]   已 confirm 100000；数据库 100000 行；积压（已 confirm − 已入库）约      0
[  30.9s] 网关发布耗时（第一个开始到最后一个收齐 confirm）：7.2 s，约 13854 条/秒
[  30.9s] 网关 B0：confirm 成功 25000、nack 0、退回 0、重连 0、重发 0、最长一次等 confirm 238 ms、连在端口 5683、ack 帧 10527 个
……（B1～B3 相似：最长等 confirm 248～292 ms，ack 帧 9204～10889 个）
[  31.2s] receiver A：新写 45000、重复 0、redelivered 0、……、按分区 {'meter.readings.p0': 45000}
[  31.2s] receiver B：新写 55000、重复 0、redelivered 0、……、按分区 {'meter.readings.p1': 55000}
[  31.2s] 全部入库于 30.9s；积压峰值（2 s 采样）约 64591
[  31.5s] 校验数据库：100000 行（应为 100000），缺 0 条，增量算错 0 行
```

![补传 10 万条：已 confirm 与已入库两条曲线，中间的距离就是积压](./images/t12-backfill.svg)

逐项解读：

- **ack 帧约 1 万个对 2.5 万条消息**：broker 用 multiple 批量确认（专题 4），平均一个 ack 帧确认 2～3 条。
- **最长等 confirm 约 250 ms**：在途 500 条时，最后一条要排在前面 499 条之后。在途数越大吞吐越高，单条等待越长。
- **ready 75724 与"积压约 47506"不一致**：前者是 `rabbitmqctl` 在 8.3 s 发出、跑了 6.9 s 才返回的值，中间网关又发了几万条；quorum 队列的统计还要再晚 5 秒。CPU 打满时 broker 侧的观测本身就滞后，这正是 1.11 节建议用 Prometheus 定期采集、而不是临时敲命令的原因。
- **unacked 一直是 100**：两个 receiver 各 prefetch 50，始终装满——消费者是瓶颈（专题 11 的 1.6 节）。
- **receiver 的速度**：发布期间约 3,300 条/秒（和网关抢 CPU），发完后约 4,700 条/秒。
- **没出现 flow**：这次网关在 broker 侧的采样点之前就发完了；同一台机器上 3 个节点 + 4 个网关 + 2 个 receiver 抢 2 个核，这里的数字只能看相对关系。

| 现象 | 看哪里 | 原因 | 处置 |
|---|---|---|---|
| 补传很慢，队列却没有积压，broker CPU 不高 | 生产者每条 confirm 的等待时间 | 同步 confirm，每条一次往返加一次多数派写盘 | 异步 confirm（Spring `RabbitTemplate` 的 correlated 模式本来就是异步的），限制在途数 |
| 积压很高，unacked = 消费者数 × prefetch | `list_queues ... messages_ready messages_unacknowledged consumers` | 消费者处理速度跟不上 | 正常的削峰，按"积压 ÷（消费速度 − 发布速度）"估算消完的时间；要更快就加分区（单活消费者下加实例没用） |
| 积压逼近长度上限 | ready 与 `x-max-length` 的比值 | 补传量超过了设计容量 | 生产者会收到 nack、退避重发，不丢；但应提前告警（1.11） |

### 1.10 诊断：从四类现象出发

**结论：先按现象归类，再按"生产者 → broker → 消费者"的顺序看几个固定指标。大多数问题用 5 个命令就能定位。**

| 现象 | 先看 | 再看 | 常见原因（本篇的哪个演练） |
|---|---|---|---|
| **丢了**：数据库缺读数 | 生产者有没有收到 nack、退回、confirm 超时；停车场有没有 | 队列是否设了 `drop-head` 或消息 TTL；消费者是不是先 ack 后写库 | 被送进停车场（4）；confirm 没开或没处理 nack；自动确认 |
| **重复了**：同一读数入库两次 | 下游有没有唯一约束 | 生产者重发次数、消费者 redelivered 次数 | 网关断线重发（2）；消费者被杀（1）——有幂等就不是问题 |
| **堆积了**：ready 一直涨 | `consumers` 是不是 0；unacked 是否等于消费者数 × prefetch | 活跃消费者是不是连在已宕机的节点上；停车场、退回次数 | 消费者跟不上（5）；单活分区停摆（2）；依赖停摆在空转重试（4） |
| **变慢了**：发布或端到端延迟变大 | `check_alarms`；连接 state 是 flow 还是 blocked | 生产者是不是同步 confirm；leader 是否都挤在一个节点 | 资源告警（3）；同步 confirm（5）；leader 重选期间（2，约 0.5 s） |

最常用的 5 个命令：

```bash
rabbitmq-diagnostics check_alarms                                    # 有没有资源告警（不要用 check_local_alarms）
rabbitmqctl list_queues name type messages_ready messages_unacknowledged consumers leader
rabbitmqctl list_consumers queue_name consumer_tag active            # 单活消费者：谁是活跃的
rabbitmqctl list_connections name state                              # running / flow / blocked / blocking
rabbitmqctl list_queues name messages | grep parking                 # 停车场有没有东西
```

### 1.11 监控指标与告警阈值

**结论：把上面的命令换成 Prometheus 指标定期采集（速览 16）。阈值从本链路的设计参数推出来，下表是本篇的取值示例，不是官方默认值。**

| 指标 | 来源（速览 16） | 告警条件（示例） | 对应的故障 |
|---|---|---|---|
| 每个分区的 ready | `/metrics/detailed?family=queue_coarse_metrics` 的 `rabbitmq_detailed_queue_messages_ready` | 超过长度上限的 50%（10 万条）；或 10 分钟内持续上涨 | 积压、单活分区停摆 |
| 每个分区的 consumers | `/metrics/detailed?family=queue_consumer_count` 的 `rabbitmq_detailed_queue_consumers`（和上一行合成一次请求：`?family=queue_coarse_metrics&family=queue_consumer_count`） | 等于 0 | 所有 receiver 都挂了 |
| 停车场条数 | 同上（`meter.parking` 的 messages） | 大于 0 | 毒消息、重试预算耗尽 |
| 资源告警 | `/metrics` 的 `rabbitmq_alarms_memory_used_watermark`、`rabbitmq_alarms_free_disk_space_watermark` | 等于 1 | 所有发布暂停 |
| 节点内存 | `rabbitmq_process_resident_memory_bytes` ÷ `rabbitmq_resident_memory_limit_bytes` | 超过 80% | 告警前的预警 |
| 生产者侧：nack、退回、confirm 超时、重连次数 | 业务自己的指标（Spring 可用 Micrometer） | 大于 0 | 队列满、路由错、节点故障 |
| 消费者侧：退回次数、redelivered 比例 | 业务自己的指标 | 退回次数突增 | 依赖停摆（4） |
| leader 分布 | `rabbitmq_detailed_queue_info{membership="leader"}`（请求上面任一 family 时一起输出，源码 `prometheus_rabbitmq_core_metrics_collector.erl`） | 都在一个节点上 | 节点重启后没有重新平衡（2） |

两条不在 broker 指标里、但演练暴露出来的检查：

- **活跃消费者在哪个节点**：单活分区停摆时，ready 在涨、consumers 不为 0，看起来"有人在消费"。只有 `list_consumers` 的 active 列能看出活跃的是不是一个已经不在的消费者。
- **端到端延迟**：broker 不知道数据库里是不是真的写进去了。本篇的校验（缺几条）在生产上可以做成定期对账：按电表检查最新读数时间有没有落后太多（专题 10 的缺数检查就是这个思路）。

### 1.12 串联图

![串联：八个丢失点、链路里由谁兜底、哪个演练验证过](./images/t12-chain.svg)

### 1.13 局限与适用边界

- **单机 3 节点**：三个节点在同一台 2 核机器上，没有真实网络，没有网络分区、延迟抖动；吞吐数字只能看相对关系。
- **没演练的故障**：网络分区（专题 8 讲过机制）、磁盘告警（专题 11 实测过）、磁盘损坏、整个集群宕机、滚动升级（速览 15）、丢失点 ①（专题 6）。
- **`kill -9` 不等于所有宕机**：进程被杀时 TCP 连接立刻断开，客户端马上知道；机器断电或网线拔掉时，要等心跳超时才发现（专题 8 实测 pika 心跳 4 秒时 18 秒才发现），停顿会更长。
- **SQLite 不是生产数据库**："数据库不可用"是用一个标记文件模拟的，真实数据库还有连接池耗尽、慢查询、部分失败等情况。
- **疑似掉线的起始版本、调短后的副作用**没有逐版核实和实测（1.6）。
- 每个场景都只跑了一到几次，没有统计意义上的重复。

### 1.14 版本差异：前 11 个专题汇总，以及在 3.13 上怎么做

**结论：本篇的设计有 4 处依赖 4.x 的新特性：x-modulus-hash（4.3）、quorum 延迟重试（4.3）、nack 不计入投递次数（4.3）、默认投递上限（4.0）。在 3.13 上都有替代做法，但要多写代码或多声明队列。**

| 本篇用到的 | 4.4 | 在 3.13 上怎么做 | 出处 |
|---|---|---|---|
| 按电表分区 | `x-modulus-hash` 交换机，4.3 起内置 | 启用随包插件 `rabbitmq_consistent_hash_exchange`，用 `x-consistent-hash` 交换机（binding key 是权重） | 专题 5 |
| 退回后延迟重投 | quorum 队列 `x-delayed-retry-*`（4.3） | TTL 等待队列 + 死信回流，或分档等待队列（`x-death` 数次数） | 专题 9、10 |
| 投递上限 | quorum 队列默认 20（4.0 起），本篇设 5 | 必须显式设 `x-delivery-limit`，否则毒消息无限重投 | 专题 9 |
| reject / nack 计数 | 4.3 起只有 reject 计入 | 两者都计入；Spring 新旧版本都没问题 | 专题 9 |
| 消费者超时 | 4.3 起只对 quorum 队列生效，只取消这个消费者 | classic、quorum 都生效，关闭整个 channel | 专题 5 |
| 元数据存储 | Khepri（4.3 起唯一） | Mnesia；网络分区要配 `cluster_partition_handling`（如 `pause_minority`） | 专题 8 |
| 疑似掉线等待 | `consumer_disconnected_timeout` 默认 60 s | 未核实；PR #10637 的说明是 Mnesia 时代收到 `noconnection` 会立刻退回消息 | 本篇 1.6 |
| 告警检查命令 | `check_alarms`（`check_local_alarms` 在 4.4.1 是空操作） | `check_local_alarms` 可用 | 速览 16 |
| 原生延迟消息 | quorum 队列 `x-opt-delivery-time`（4.4） | 分档 TTL 队列或延迟消息插件（插件已于 2026-04 归档） | 专题 10 |
| classic 队列存储 | CQv2；4.4 新文件格式 `.sqs` | CQv1 默认，官方强烈推荐 v2 | 专题 3 |
| at-least-once 死信 | 可用 | 可用（3.10 起） | 专题 9 |
| 单活消费者、长度上限、资源告警、credit flow | 相同 | 相同 | 专题 5、11 |
| Spring AMQP | 4.0.6 / 4.1.2 / 4.2.0 起单条退回用 reject | 3.x 版本用 nack 也没问题（3.13 两者都计数） | 专题 9 |

## 二、易混淆 / 易错点

| 易混淆点 | 说明 |
|---|---|
| broker 没丢 ≠ 链路没丢 | 八个丢失点里有五个要靠生产者和消费者的写法 |
| 有待命消费者 ≠ 宕机后立刻接手 | 消费者被杀（连接断开）时约 2.5 s 接手；消费者所在**节点**宕机时最多等 60 s |
| leader 重选很快 ≠ 分区很快恢复消费 | leader 重选期间发布最长卡 0.5 秒；消费者的活跃位要等疑似掉线超时 |
| 消息进了停车场 ≠ 消息有问题 | 依赖停摆时，正常消息也会耗尽重试预算进停车场 |
| 投递上限 ≠ 重试次数的全部含义 | 上限 × 延迟序列 = 能扛多久的故障，要一起算 |
| 退回重试 ≠ 暂停消费 | 前者消耗每条消息的预算，后者不消耗；依赖整体不可用时用后者 |
| 收到 blocked 回调 ≠ 能及时响应 | pika 阻塞式连接 + 同步 confirm 时，回调要等告警解除后才执行 |
| 同步 confirm ≠ 更可靠 | 和异步 confirm 的可靠性一样，只是慢得多（本篇实测差 30 倍） |
| 队列没积压 ≠ 系统很快 | 可能是生产者本身发不快（同步 confirm） |
| `list_queues` 的数 ≠ 此刻的数 | CPU 忙时命令本身要几秒；quorum 队列统计每 5 秒刷新一次 |
| 重启后的节点 ≠ 重新成为 leader | 集群不会自动把 leader 迁回去 |
| 单活消费者 ≠ 两个实例都在干活 | 按订阅先后决定活跃者，可能一个实例在所有分区上都活跃，另一个闲着 |

## 三、诊断实践

### 3.1 实验汇总（云端 4.4.1，单机 3 节点）

1. 基线：1000 条，0 缺 0 错；A、B 各活跃一个分区（1.4）。
2. kill 消费者：B 约 2.5 s 接管，redelivered 100 = prefetch 50 × 2 个分区；3000 条，0 缺 0 错（1.5）。
3. kill leader 节点：网关 0.51 s 后恢复、重发 1 条、重复 1 条被挡住；活跃消费者在该节点上的分区停了约 40 s，直到节点重启；policy 设 5 s 后无积压；6000 条，0 缺 0 错（1.6）。
4. 内存告警：网关卡 14.2 s，receiver 照常消费；blocked 回调在 14.2 s 才执行；4000 条，0 缺 0 错（1.7）。
5. 毒消息 + 数据库停摆：6 s 时 600 条全部入库、停车场 2 条；20 s 时 600 条全进停车场（`delivery_limit`，投递 6 次）（1.8）。
6. 补传 10 万条：同步 confirm 218 s、没有积压；异步 confirm 7.2 s 发完、积压峰值约 6.5 万、30.9 s 全部入库；均 0 缺 0 错（1.9）。

### 3.2 出问题时看哪里

见 1.10 节的四类现象表和 5 个命令、1.11 节的监控指标。每个演练小节末尾的"现象 → 看哪里 → 原因 → 处置"表可以直接当排障手册用。

### 3.3 本地复现

先按专题 7 用 `cluster.sh form` 在一台机器（或一个容器）里组好 3 节点集群，然后：

```bash
export CLUSTER=/path/to/cluster.sh
python3 t12.py baseline
python3 t12.py killrecv
python3 t12.py killleader both        # 也可以：（不加参数，随机连）/ pin / both5s
python3 t12.py memalarm               # 会临时改 r2 的内存水位，结束时恢复 0.6
python3 t12.py poison 6               # 也可以：poison 20
python3 t12.py backfill async         # 也可以：backfill sync（约 4 分钟）
```

脚本：<a href="/xbb-notes/rabbitmq/t12.py" target="_blank">t12.py</a>（会删除并重建 `meter.in`、`meter.dlx`、`meter.readings.p0/p1`、`meter.parking`；数据库和日志在 `/tmp/t12`）。`killleader` 和 `memalarm` 会杀节点、改水位，只在测试集群上跑。

### 3.4 自己的系统上线前，演练清单

| 演练 | 怎么做 | 通过标准 |
|---|---|---|
| 杀消费者 | `kill -9` 一个消费者实例 | 未确认消息重投；下游无缺、无重复 |
| 杀节点 | 停掉 leader 最多的那个节点；也试一次"消费者连在这个节点上" | 生产者自动重连；分区停顿时间在可接受范围内 |
| 资源告警 | 临时调低一个节点的内存水位 | 生产者不丢消息（confirm 超时后本地缓存或重试）；告警解除后自动恢复 |
| 毒消息 | 发一条格式错误、一条违反约束的消息 | 进停车场，不阻塞其他消息 |
| 依赖停摆 | 让下游停比重试预算更长的时间 | 消费暂停，没有正常消息进停车场 |
| 补传 | 按预估的最大补传量一次性发 | 积压在长度上限以内；消完时间符合预期 |
| 对账 | 每次演练后 | 0 缺、0 错 |

## 四、与其他章节的关联

| 章节 | 在本篇的作用 |
|---|---|
| 专题 1 导读 | 八个丢失点是本篇 1.1 节的骨架 |
| 专题 2 路由 | mandatory 与退回；交换机按电表分区 |
| 专题 3 持久化 | classic 队列的写缓冲是本篇改用 quorum 的原因之一 |
| 专题 4 confirm | 同步 / 异步 confirm 的吞吐差距在演练 5 里重现 |
| 专题 5 消费确认 | prefetch、redelivered、单活消费者；演练 1 |
| 专题 6 幂等 | 所有重复和乱序最后都由它吸收 |
| 专题 7、8 quorum 与集群 | leader 重选、连接落点、leader 不迁回；演练 2 |
| 专题 9 死信与重试 | 投递上限、延迟重试、停车场；演练 4 |
| 专题 10 延迟 | 缺数检查可以做成本篇的生产对账 |
| 专题 11 流控与积压 | 资源告警、pika 回调、consumer 是瓶颈的判断；演练 3、5 |
| 速览 15、16 | 配置与 policy；监控指标与 `check_alarms` |
| 已学 MQTT | 网关从设备收读数时的 QoS 与补传，是本篇丢失点 ① 的上游 |

## 五、复习 checklist

- [ ] 能说出八个丢失点各由链路里的哪一方、哪个设置兜住，以及重复和乱序由谁吸收
- [ ] 能为本篇的每个队列参数说出取值理由和代价
- [ ] 能说出校验的三项，以及"应该有的读数"为什么不需要另外记录
- [ ] 能解释 kill 消费者后重投条数为什么是 100
- [ ] 能说出消费者所在节点宕机时单活分区为什么停摆、最长多久、怎么调、调短的代价
- [ ] 能解释网关重发为什么会产生一条重复
- [ ] 能说出内存告警时生产者、只消费的连接各是什么状态，以及 pika 回调为什么来得晚
- [ ] 能用投递上限和延迟序列算出重试预算，并说明依赖停摆时为什么要暂停消费
- [ ] 能解释同步 confirm 为什么让补传慢 30 倍、队列却不积压
- [ ] 能从"丢了 / 重复了 / 堆积了 / 变慢了"四类现象出发说出先看什么、再看什么
- [ ] 能列出本链路要监控的指标和告警条件
- [ ] 能说出本设计在 3.13 上要改哪 4 处、怎么改

> 依据：官方文档（4.4）Production Checklist、Monitoring、Reliability Guide、Quorum Queues（Single Active Consumer、Poison Message Handling、Delayed Retry）、Consumers、Memory and Disk Alarms；RabbitMQ 4.4.1 源码 `rabbit_fifo.erl`（`suspected_down`、`consumer_disconnected_timeout`）、`rabbit_quorum_queue.erl`（`get_consumer_disconnected_timeout/1`）、`rabbit_policies.erl`、`deps/rabbit/Makefile`、`priv/schema/rabbit.schema`；rabbitmq-server PR #10637 的设计说明；Spring AMQP 源码 `QueueBuilder`、`CustomExchange`、`BlockingQueueConsumer`；其余为云端 4.4.1 实测（单机 3 节点集群）。
