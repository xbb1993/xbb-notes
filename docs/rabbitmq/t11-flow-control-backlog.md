# 流控与积压：削峰时 broker 在付什么代价

> **在主线里的位置**：核心模块四第三篇，主线三"削峰与积压"的主体。网关断网恢复后一口气补传，消息先在队列里排着——这就是积压。本篇回答三件事：积压的代价是什么（内存、磁盘、延迟）；积压过多时 broker 用哪三道闸门保护自己；生产者、消费者各自该怎么配合。也会讲完八个丢失点里 **⑧ 积压被挤掉或过期**中"被长度上限挤掉"的那一半。
> **前置**：专题 3（classic 队列的存储）、专题 4（publisher confirm、nack）、专题 5（ready、unacked、prefetch）、专题 7（quorum 队列、WAL）、专题 9（死信）、专题 10（延迟消息计入队列长度）。本篇新出现的概念都在本篇定义。
> **读法**：先读第〇节"先看模型"，再读正文的推导和实测。配套动画：<a href="/xbb-notes/rabbitmq-t11-credit.html" target="_blank">credit flow：额度如何一环环传回发布者</a>。
> **版本**：以 4.4 为准，与 3.13 的差异见 1.11 节；实验为**云端 4.4.1 实测**（单节点，2 核、8 GB 内存），客户端 pika 1.5.0。
> **说明**：本笔记公开发布，名称与数据均为虚构。
> **修订（2026-12-10）**：读者问"初始额度用完后，后面的额度由谁发出来？是 broker 的最后一环吗？"。1.3.2 节补充"额度由谁补：先看一段，再加一段"的逐步表，以及"自己被卡住时扣着不补"的源码位置；易混淆表、checklist 相应补充。

## 〇、先看模型（读正文之前）

### 0.1 例子里的角色

| 例子里的叫法 | 在消息系统里的角色 | 是谁的东西 |
|---|---|---|
| **网关** | **生产者** | 我们自己写的业务服务：发布电表读数；断网时先存在本地，恢复后补传。不是 RabbitMQ 的组件，也不是 API 网关 |
| **receiver** | **消费者** | 我们自己写的业务服务：把读数写进数据库 |
| **运维** | 人 | 实验里由它临时调低内存水位、调高磁盘下限，触发告警 |
| **broker** | 被学习的系统 | RabbitMQ 节点（集群） |

正文讲机制时一律说"生产者""消费者""broker"。

### 0.2 本篇的概念：一句话 + 在哪一侧 + 谁来写

按正文出现的顺序排列。

| 概念 | 一句话 | 在哪一侧 | 谁创建 / 谁写 |
|---|---|---|---|
| **削峰** / **积压** | 发布比消费快时，差值留在队列里慢慢消费；留下来的这部分就是积压 | broker（队列） | 发布与消费速度之差 |
| **ready / unacked**（专题 5） | 队列里等待投递的消息数 / 已投递、消费者还没确认的消息数 | broker（队列） | 队列进程计数 |
| **RSS**（resident set size，常驻内存） | 操作系统看到的、一个进程实际占用的物理内存 | 操作系统 | 操作系统统计 |
| **Erlang 进程**、**邮箱** | RabbitMQ 内部的轻量级执行单元；进程之间发消息，消息先进接收方的邮箱排队 | broker 内部 | broker |
| **背压**（back pressure） | 下游处理不过来时，让上游放慢，而不是无限制地堆在中间 | — | 设计思想 |
| **credit flow**（额度流控） | 相邻两个内部进程之间按"额度"发消息，额度用完就停，卡住一环环往回传 | broker 内部 | broker 自动维护 |
| **连接状态 flow** | 这条连接的读取进程正被额度卡住，或 5 秒内被卡住过 | broker（连接） | 由额度状态推出 |
| **资源告警**（resource alarm） | 节点内存超过水位、或磁盘剩余低于下限时，阻塞整个集群的发布连接 | broker（集群） | broker 检测；阈值由运维配置 |
| **内存水位** `vm_memory_high_watermark` | 触发内存告警的阈值，默认物理内存的 0.6 | broker 配置 | 运维 |
| **磁盘下限** `disk_free_limit` | 数据目录所在磁盘剩余空间低于它时触发磁盘告警，默认 50 MB | broker 配置 | 运维 |
| **connection.blocked / unblocked** | broker 通知客户端"你被阻塞了 / 解除了"的协议扩展 | broker → 客户端 | broker 发；客户端注册回调接收 |
| **连接状态 blocked / blocking** | 告警期间：发过消息、已被暂停的连接 / 还没发过消息、暂时不受影响的连接 | broker（连接） | 由告警状态推出 |
| **队列长度上限** `x-max-length` / `x-max-length-bytes` | 队列最多存多少条 / 多少字节（只数 ready） | broker（队列） | 声明队列时或 policy 设置 |
| **溢出策略** `x-overflow` | 超过上限时怎么办：`drop-head`、`reject-publish`、`reject-publish-dlx` | broker（队列） | 声明队列时或 policy 设置 |
| **consumer capacity**（消费者容量） | 队列能把消息立刻交给消费者的时间占比，0～1 | broker（classic 队列） | 队列进程统计 |
| **分片** | 把一个逻辑队列拆成多个队列，分摊到多个进程 | 我们的设计 | 我们声明、按 key 路由 |

### 0.3 一张图：三道闸门，各管一个范围

![broker 的三道闸门：流控管一条发布路径，资源告警管整个集群，长度上限管一个队列](./images/t11-model.svg)

### 0.4 先给结论

| 问题 | 结论 | 正文 |
|---|---|---|
| 积压的代价在哪？ | 主要在磁盘：100 万条约 200 B 的消息，classic 约 354 MB、quorum 约 401 MB。classic 内存几乎不涨；quorum 的 WAL 让内存大幅起伏，RSS 峰值约 1 GB | 1.2 |
| 发布太快时 broker 怎么办？ | 内部进程之间按额度（{400, 200}）发消息，卡住一环环往回传，最后读取进程停读 socket，发布者变慢；连接显示 flow。不报错、不用配置 | 1.3 |
| 内存或磁盘越线会怎样？ | 整个集群所有**发过消息**的连接被暂停（实测 confirm 等了 6.0 秒），只消费的连接照常；同一条连接上的消费者也会停 | 1.4 |
| 队列设了长度上限，满了怎么办？ | `drop-head` 静默挤掉最旧的（丢失点 ⑧）；`reject-publish` 拒收并 nack；`reject-publish-dlx` 拒收、nack 并死信（quorum 不支持，会退化成 drop-head） | 1.5 |
| 积压在涨，瓶颈在哪一侧？ | 依次看：有没有告警 → 连接是不是 flow → 有没有消费者 → unacked 是否等于消费者数 × prefetch | 1.6 |
| 一个队列太慢，拆成多个行不行？ | 一个队列一个进程，拆分能用上更多 CPU 核心；但本机 2 核已被打满时实测没有提升 | 1.7 |
| 补传 10 万条要怎么设计？ | 生产者开 confirm 并限制在途数、处理 blocked 和 nack、发布与消费分开连接；消费者按 ready 和 unacked 扩容 | 1.8 |

### 0.5 对照 Spring 写法

| 本篇机制 | Spring 里的对应与注意点 |
|---|---|
| 阻塞通知 | `AbstractConnectionFactory` 收到 connection.blocked / unblocked 时发布 `ConnectionBlockedEvent` / `ConnectionUnblockedEvent`（Spring AMQP 2.0 起），用 `@EventListener` 监听 |
| 发布与消费分开连接 | `RabbitTemplate.setUsePublisherConnection(true)`（2.0.2 起）。Spring Boot 默认只有一个 `CachingConnectionFactory`，发布和消费共用一条连接；Boot 没有对应的配置项，用一个 `RabbitTemplateCustomizer` bean 设置 |
| 消费者并发与 prefetch | `spring.rabbitmq.listener.simple.concurrency` / `max-concurrency` / `prefetch`；Spring AMQP 容器的默认 prefetch 是 250 |
| 长度上限与溢出 | `QueueBuilder.durable("meter.readings").maxLength(100000).overflow(QueueBuilder.Overflow.rejectPublish)`。枚举只有 `dropHead`、`rejectPublish`，`reject-publish-dlx` 要写 `.withArgument("x-overflow", "reject-publish-dlx")` |
| 被拒收（nack） | `publisher-confirm-type: correlated`，`ConfirmCallback` 里 `ack == false` 时按退避重发（专题 4） |
| 全局 prefetch | 容器的 `setGlobalQos(true)` 发的是 `basic.qos global=true`，4.3 起 broker 默认拒绝，不要再用 |

### 0.6 正文怎么展开

1.1 削峰就是积压 → 1.2 积压的代价：两种队列的内存与磁盘 → 1.3 第一道闸门：credit flow → 1.4 第二道闸门：资源告警 → 1.5 第三道闸门：长度上限与溢出策略 → 1.6 消费者跟不上：瓶颈在哪一侧 → 1.7 单队列吞吐与分片 → 1.8 补传 10 万条的设计 → 1.9 串联图 → 1.10 局限 → 1.11 版本差异。

## 一、核心概念

### 1.1 削峰就是积压

**结论：发布速度大于消费速度时，差值每秒都留在队列里。"削峰"不是 broker 变快了，而是让消息排队等；排队的代价是存储和延迟。**

场景：网关断网 2 小时，恢复后一口气补传 10 万条历史读数。假设网关每秒能发 2000 条，receiver 每秒只能写库 500 条：

| 时间 | 发出 | 消费 | 积压（ready） |
|---|---|---|---|
| 0～50 s | 每秒 2000 条，共 10 万 | 每秒 500 条，共 2.5 万 | 每秒涨 1500，到 50 s 时 7.5 万 |
| 50～200 s | 0 | 每秒 500 条 | 每秒降 500，到 200 s 时清零 |

两条算式：

- **积压增长速度** = 发布速度 − 消费速度
- **消完需要的时间** = 积压量 ÷（消费速度 − 发布速度）；消费速度不大于发布速度时，永远消不完

最后一条读数要 200 秒后才入库——这就是延迟。下一节看存储的代价。

### 1.2 积压的代价：两种队列的内存与磁盘

**结论：积压的主要成本在磁盘，约每条消息体大小再加一两百字节。classic 队列把消息写进磁盘，内存几乎不涨；quorum 队列的 WAL 会让节点内存大幅起伏，峰值接近 1 GB，消费完也不会马上还给操作系统。**

先定义下面表格里的几个口径：

- **Erlang 已分配**：Erlang 虚拟机分配给各进程、ETS 表（内存里的表）、二进制数据的内存总和（`erlang:memory(total)`）。
- **RSS**：操作系统看到的整个 broker 进程的常驻内存。它比"Erlang 已分配"大，因为 Erlang 的内存分配器释放内存后不一定马上还给操作系统。**内存告警比较的是 RSS**：默认的内存计算策略是 `rss`（源码 `deps/rabbit/Makefile` 的 `vm_memory_calculation_strategy`，4.4.1 运行时 `{ok,rss}`）。
- **队列进程**：每个队列在 broker 里是一个 Erlang 进程（轻量级执行单元，1.3 节细讲），这一列是它自己占的内存。
- **memory_breakdown**：`rabbitmq-diagnostics memory_breakdown`，把节点内存按用途分类，比如 `quorum_ets`（quorum 队列用的内存表）、`allocated_unused` 和 `reserved_unallocated`（分配器手里、没在用的内存）。

**实测**：发布 100 万条约 200 B 的持久消息，不挂消费者，每发 25 万条看一次；最后一次性消费完：

```text
== classic 队列：发布 1,000,000 条约 200 B 的持久消息，没有消费者（起点：Erlang 已分配 70 MB，告警口径 RSS 254 MB）
   已发   250,000：队列   250,000 条；队列进程   1.8 MB；Erlang 已分配 +   3 MB；RSS   298 MB；msg_stores 目录 +  88 MB
   已发   500,000：队列   500,000 条；队列进程   0.4 MB；Erlang 已分配 +   1 MB；RSS   300 MB；msg_stores 目录 + 177 MB
   已发   750,000：队列   750,000 条；队列进程   0.4 MB；Erlang 已分配 +   2 MB；RSS   307 MB；msg_stores 目录 + 265 MB
   已发 1,000,000：队列 1,000,000 条；队列进程   9.6 MB；Erlang 已分配 +  11 MB；RSS   299 MB；msg_stores 目录 + 354 MB
   发布速度（不含等待）：15,641 条/秒
   memory_breakdown 前几项： reserved_unallocated: 122.6465 mb (41.25%) | allocated_unused: 93.8196 mb (31.56%) | code: 21.255 mb (7.15%) | other_system: 18.6044 mb (6.26%)
   消费完 1,000,000 条用时 25.9 s（38,673 条/秒）
   消费完再等  6 s：队列 0 条；队列进程 9.6 MB；Erlang 已分配 +14 MB；RSS 298 MB；msg_stores 目录 +0 MB
   消费完再等 30 s：队列 0 条；队列进程 1.8 MB；Erlang 已分配 +3 MB；RSS 231 MB；msg_stores 目录 +0 MB
== quorum 队列：发布 1,000,000 条约 200 B 的持久消息，没有消费者（起点：Erlang 已分配 70 MB，告警口径 RSS 229 MB）
   已发   250,000：队列   250,000 条；队列进程   9.6 MB；Erlang 已分配 + 232 MB；RSS   387 MB；quorum 目录 +  99 MB
   已发   500,000：队列   500,000 条；队列进程  19.1 MB；Erlang 已分配 +  24 MB；RSS   857 MB；quorum 目录 + 201 MB
   已发   750,000：队列   750,000 条；队列进程  19.3 MB；Erlang 已分配 + 244 MB；RSS   575 MB；quorum 目录 + 300 MB
   已发 1,000,000：队列 1,000,000 条；队列进程  19.2 MB；Erlang 已分配 + 398 MB；RSS   992 MB；quorum 目录 + 401 MB
   发布速度（不含等待）：16,720 条/秒
   memory_breakdown 前几项： reserved_unallocated: 436.8466 mb (50.49%) | allocated_unused: 334.3615 mb (38.65%) | code: 21.255 mb (2.46%) | quorum_queue_procs: 20.2518 mb (2.34%)
   消费完 1,000,000 条用时 24.1 s（41,436 条/秒）
   消费完再等  6 s：队列 0 条；队列进程 0.0 MB；Erlang 已分配 +25 MB；RSS 569 MB；quorum 目录 +11 MB
   消费完再等 30 s：队列 0 条；队列进程 0.1 MB；Erlang 已分配 +21 MB；RSS 484 MB；quorum 目录 +11 MB
```

![积压 100 万条：classic 与 quorum 的内存和磁盘](./images/t11-backlog.svg)

逐项解读：

| 看什么 | classic | quorum |
|---|---|---|
| 磁盘 | 线性涨，约 354 B / 条；消费完回到 +0 | 线性涨，约 401 B / 条（WAL + 段文件）；消费完剩 +11 MB |
| 队列进程内存 | 0.4～9.6 MB，与条数无关 | 按条数分级上涨，100 万条约 20 MB（三次运行 19～28 MB）：每条消息在内存里留一份元数据（专题 7） |
| Erlang 已分配 | 几乎不动 | +24～+398 MB 来回跳：主要是刚写进 WAL 的数据在内存里也有一份（`memory_breakdown` 里的 `quorum_ets`），写出到段文件后才释放 |
| RSS | 稳定在 300 MB 左右 | 最高 992 MB；消费完 30 s 仍是 484 MB，比起点多 255 MB |

为什么不一样：

- **classic**：3.12 起 classic 队列不再区分"lazy 模式"，消息写进磁盘，内存里只留少量状态（专题 3）。积压多少基本只影响磁盘。
- **quorum**：每条消息先写进节点共享的 WAL（预写日志，专题 7），WAL 里的数据在内存里也保留一份，直到被写进各队列的段文件；WAL 上限默认 512 MiB（4.4.1 运行时 `ra` 的 `wal_max_size_bytes` = 536870912）。高速写入时，这一部分内存加上分配器"借了不还"的内存，让 RSS 涨到接近 1 GB。官方持久化配置文档因此建议：节点内存至少是 WAL 上限的 3 倍，高吞吐时 4 倍左右起步。

**换算到补传 10 万条**：磁盘约 35～40 MB，quorum 元数据约 2 MB——对 broker 来说不算什么。真正危险的是**积压上千万条、或者消费者长时间不在**；还有小内存的节点（比如容器只给 1 GB）上跑高速写入的 quorum 队列：按上面的 RSS 峰值推算会碰到内存水位（这一条是推算，没有在小内存节点上实测）。

### 1.3 第一道闸门：credit flow

**结论：broker 内部相邻的进程之间按"额度"发消息：发送方起始 400 个额度，每发一条减 1；接收方每处理 200 条还 200 个。某一环跟不上，它就不还额度，卡住一环环往回传，最后读取进程停止读这个连接的 socket，TCP 缓冲满了，发布者自然变慢。整个过程不报错、不用配置。**

#### 1.3.1 问题：内部进程之间也会"积压"

一条发布的消息在 broker 里要经过几个 Erlang 进程（可以把 Erlang 进程理解成极轻量的线程，每个进程按顺序处理自己邮箱里的消息）：

```text
连接读取进程（读 socket） → channel 进程（路由） → 队列进程（排队） → 存储（写文件）
```

进程之间互相发消息，消息先进接收方的**邮箱**排队。邮箱没有长度上限。如果存储写得慢、读取进程却一直在读，消息就会堆在中间某个进程的邮箱里，内存越涨越高。

朴素做法和它们的缺陷：

| 朴素做法 | 缺陷 |
|---|---|
| 不管，让邮箱堆着 | 内存无上限，最后被操作系统杀掉 |
| 邮箱满了就丢消息 | 发布者以为发成功了，消息却没了 |
| 每条消息都等下一环回一句"收到" | 每条消息一次往返，吞吐极低 |

需要的是**背压**：下游处理不过来时，让上游放慢，而且最终要放慢到发布者那里。

#### 1.3.2 推出设计：按额度发送，攒够了再还

一步一步加规则：

1. **规则一：先给额度**。发送方手里有一定数量的额度，每发一条消息用掉 1 个；额度用完就停下来等。这样中间最多堆"额度数"那么多条，内存有上限。
2. **规则二：批量还额度**。接收方不是每处理一条就还 1 个（那样消息太多），而是每处理 200 条还 200 个。起始额度 400 比 200 大，所以正常情况下额度还回来时发送方手里还剩一些，不会停顿。
3. **规则三：自己被卡住时不还**。如果接收方自己对它的下游也没额度了，它欠上游的额度先攒着不还；等它恢复了再一起还。这一条让"卡住"能一环环往上传。源码 `deps/rabbit_common/src/credit_flow.erl`：`grant/2` 先检查 `blocked()`，为真就把要发的 `bump_credit` 消息存进进程字典的 `credit_deferred`；`unblock/1` 发现自己不再被卡住时，把攒着的消息一次发出去。
4. **规则四：读取进程被卡住就停读 socket**。读取进程的上游是网络，没法"不还额度"，它的办法是不再读这个连接的数据。数据堆在操作系统的 TCP 接收缓冲里，缓冲满了，发布者那边的发送就变慢——背压到达发布者。

规格 {400, 200} 来自源码 `deps/rabbit/Makefile` 的 `credit_flow_default_credit`。

![classic 队列的发布路径与额度传递](./images/t11-credit.svg)

用配套动画把"存储写入"调慢，可以看到：存储的邮箱先涨 → 队列进程额度用完、被卡住 → 它不还额度，channel 进程的额度也用完 → 读取进程的额度用完，显示 flow → TCP 缓冲涨满，发布者被拖到存储的速度。

**额度由谁补：每一段由它的直接下游补，不是由链路的最后一环统一发。** 先看一段，再加一段。

只看一段：channel 进程（上游）→ 队列进程（下游），规格 {400, 200}：

| 步骤 | 输入 | 用哪条规则 | 输出 |
|---|---|---|---|
| ① | channel 发出第 1 条 | 规则一：每发一条额度减 1 | channel 手里剩 399 |
| ② | 队列进程处理完第 200 条 | 规则二：处理满 200 条，给上游回一条 `bump_credit` | channel 额度 +200 |
| ③ | 队列进程处理得慢，channel 把额度用到 0 | 规则一：额度为 0 就停 | channel 对这个队列"被卡住"，不再发 |

补额度的是**队列进程自己**——它是 channel 的直接下游。再加一段：读取进程 → channel 进程 → 队列进程，两段各记各的账：

| 步骤 | 输入 | 用哪条规则 | 输出 |
|---|---|---|---|
| ① | 队列进程慢，channel 对它的额度用完 | 规则一 | **channel 被卡住** |
| ② | channel 照常处理读取进程发来的消息，满 200 条 | 规则三：自己被卡住时不还 | 要还给读取进程的 200 个额度存进 `credit_deferred`，先不发 |
| ③ | 读取进程把对 channel 的 400 个额度用完 | 规则一 | **读取进程被卡住**，连接显示 flow |
| ④ | 读取进程被卡住 | 规则四：停读 socket | TCP 缓冲满，发布者变慢；**发布者收不到任何协议通知**（不同于 1.4 节资源告警的 connection.blocked） |
| ⑤ | 队列进程消化掉积压，给 channel 补额度 | 规则二 | channel 解除卡住，把 `credit_deferred` 里攒着的额度补给读取进程 → 读取进程恢复读 socket |

类比：一条接力的流水线，每个工位只在"自己手上不堆货"时才向上一个工位招手要货。最后一个工位慢下来，前面的工位依次停手，最后停的是门口接货的人。

**quorum 队列用另一套**：channel 发给 quorum 队列的每条命令，在被 leader 执行之前都算"待处理"；待处理数达到 32（`quorum_commands_soft_limit`，4.4.1 运行时 `{ok,32}`）时，同样让读取进程暂停读这个连接（源码 `rabbit_fifo_client.erl`）。多数派写盘、执行之后，待处理数下降，自动恢复。效果和 credit flow 一样。

#### 1.3.3 连接状态 flow：推出来的，不是记录的

连接的 state 显示 `flow`，条件是（源码 `rabbit_reader.erl` 的 `i(state, ...)`）：没有资源告警等其他原因，并且这个连接的读取进程**此刻正被额度卡住，或者 5 秒内被卡住过**。所以 flow 不是一个单独存的标志，而是从"额度状态 + 最近一次被卡住的时刻"推出来的；5 秒的窗口让它不会在 running 和 flow 之间疯狂跳动。

**实测**：3 个发布者不等 confirm、不停地发 1 KB 持久消息 15 秒（broker 忙时一次 `rabbitmqctl` 要几秒，所以采样次数很少）：

```text
  classic  11.1s 发布连接的 state：flow、flow、flow；队列的 state：running
classic：15 秒共收到 473,216 条，约 31,548 条/秒
  quorum   6.0s 发布连接的 state：flow、flow、flow；队列的 state：running
  quorum  12.1s 发布连接的 state：flow、flow、flow；队列的 state：running
  quorum  15.9s 发布连接的 state：flow、flow、flow；队列的 state：running
quorum：15 秒共收到 396,765 条，约 26,451 条/秒
```

另一次运行中还看到过 `running、flow、flow` 这样交替出现。同一时刻用 `top` 看：CPU 空闲 0%，broker 进程占 91%，3 个发布者各占 27%～36%——这台 2 核机器的瓶颈是 CPU。

怎么读：

- **flow 不是错误**。它说明"broker 内部有一环跟不上，正在给这个发布者限速"，发布者没有收到任何异常，只是发得慢了。
- **找瓶颈的老办法**（官方 2014 年博客 Finding bottlenecks with RabbitMQ 3.3）：连接、channel、队列各自都可能显示 flow，沿着链条往下找**最后一个**处于 flow 的环节，瓶颈就在它的下一环——只有连接是 flow，瓶颈在 channel；连接和 channel 是 flow，瓶颈在队列；队列也是 flow，瓶颈在消息存储（磁盘）。
- **4.4.1 的限制**：`rabbitmqctl list_channels` 已经不支持 `state` 列（实测报错 `Info key(s) state are not supported`），命令行只能看连接和 classic 队列的 state，上面这个方法只能用一半。实测里队列是 running、连接是 flow，按老办法瓶颈在 channel 或队列进程这一段，结合 CPU 打满，说明是算力不够。

credit flow 的四要素：

| 要素 | credit flow |
|---|---|
| 归属与生命周期 | 每一对"发送方进程—接收方进程"一份：发送方记"还剩多少额度"，接收方记"处理了多少还没还"。随进程创建，进程结束就没了；只在内存里，不持久化 |
| 数据来源 | 规格来自配置 `credit_flow_default_credit`（默认 {400, 200}）；计数由双方进程各自维护（存在各自的进程字典里，即 Erlang 进程私有的键值存储） |
| 操作主体与对象 | 发送方每发一条，拿自己手里的额度减 1，到 0 就停；接收方每处理一条计数加 1，满 200 还额度，自己被卡住时攒着。"被卡住"描述的是发送方此刻能不能继续发 |
| 与相邻概念的配合 | 读取进程被卡住 → 停读 socket → TCP 背压到发布者（专题 4 的 confirm 也随之变慢）；连接的 flow 状态由它推出；quorum 队列用"待处理命令数 32"代替 |

### 1.4 第二道闸门：资源告警

**结论：任一节点的内存（RSS）超过水位、或磁盘剩余低于下限，整个集群所有发过消息的连接都被暂停读取，只消费的连接照常。发布者收到 connection.blocked 通知，发布卡住但不报错；告警解除后自动恢复。同一条连接上的消费者也会一起停。**

#### 1.4.1 问题：credit flow 管不了"总量"

credit flow 只保证每条发布路径上"中间堆得不多"。但积压本身是合法的：消息已经进了队列、写了磁盘，额度照样会还回来。队列一直涨，磁盘总会写满；quorum 的 WAL 内存（1.2 节）也会把 RSS 推高。需要一个看**节点总资源**的保护。

#### 1.4.2 两个阈值

| 阈值 | 默认值 | 比较什么 |
|---|---|---|
| 内存水位 `vm_memory_high_watermark` | 0.6（物理内存的 60%；容器里是容器的内存上限） | 节点 RSS（默认计算策略 `rss`） |
| 磁盘下限 `disk_free_limit` | 50000000 字节（50 MB） | 数据目录所在磁盘的剩余空间 |

两个默认值都在云端 4.4.1 运行时核对过（`{ok,0.6}`、`{ok,50000000}`）。磁盘不是实时检查的：broker 定期调用 `df`，按"假设磁盘正被高速写满"估算还有多久碰到下限，据此在 100 毫秒到 10 秒之间决定下次检查的间隔——离下限越近查得越勤（源码 `rabbit_disk_monitor.erl`）。50 MB 的默认值在生产环境一般要调大（专题 15 再讲）。

#### 1.4.3 告警时发生什么

1. 某个节点检测到越线，告警在集群内广播；**集群里所有节点**都开始阻塞发布连接（官方文档；本篇只测了单节点）。
2. 每条连接的读取进程收到一次发布时，发现有告警，就把自己标记为该阻塞：停止读这条连接，发送 connection.blocked 通知，state 变成 `blocked`（源码 `rabbit_reader.erl` 的 `publish_received/1`、`maybe_block/1`）。
3. 告警期间还没发过消息的连接，state 显示 `blocking`：它们"一旦发布就会被阻塞"，眼下照常工作。
4. 被阻塞期间，broker 暂停这条连接的心跳检测，不会因为读不到心跳而断开它。
5. 所有告警解除后，broker 恢复读取，发送 connection.unblocked。

blocked / blocking 也是推出来的状态：由"有没有告警"和"这条连接在告警期间有没有发过消息"决定。

#### 1.4.4 实测：告警的时间线

两个发布者（A 每条都等 confirm，B 不等）每 0.5 秒发一条，一个只消费的连接每秒处理一条。2.67 秒时把内存水位临时设为 50 MB（低于节点当前用量）：

```text
[ 0.15s] 发布者A：第 1 条已确认
[ 0.15s] 消费者：收到 存量 的第 1 条
[ 0.65s] 发布者A：第 2 条已确认
[ 1.15s] 发布者A：第 3 条已确认
[ 1.16s] 消费者：收到 存量 的第 2 条
[ 1.65s] 发布者A：第 4 条已确认
[ 2.16s] 发布者A：第 5 条已确认
[ 2.16s] 消费者：收到 存量 的第 3 条
[ 2.67s] （运维）：把内存水位设为 50 MB（低于节点当前用量）
[ 3.11s] 发布者B：收到 connection.blocked 通知
[ 3.16s] 消费者：收到 存量 的第 4 条
[ 4.17s] 消费者：收到 存量 的第 5 条
[ 5.17s] 消费者：收到 存量 的第 6 条
[ 5.81s] （运维）：告警：Memory alarm on node rabbit@vm
[ 6.17s] 消费者：收到 存量 的第 7 条
[ 6.52s] （运维）：list_connections 的 state：blocked、blocked、blocking
[ 7.17s] 消费者：收到 存量 的第 8 条
[ 8.18s] 消费者：收到 存量 的第 9 条
[ 8.64s] 发布者B：收到 connection.unblocked 通知
[ 8.65s] 发布者A：第 6 条已确认（等了 6.0 s）
[ 8.65s] 发布者A：收到 connection.blocked 通知
[ 8.65s] 发布者A：收到 connection.unblocked 通知
[ 8.66s] （运维）：内存水位恢复为默认的 0.6
[ 9.15s] 发布者A：第 7 条已确认
[ 9.18s] 消费者：收到 存量 的第 10 条
[ 9.65s] 发布者A：第 8 条已确认
[10.15s] 发布者A：第 9 条已确认
[10.18s] 消费者：收到 发布者B 的第 1 条
[10.66s] 发布者A：第 10 条已确认
```

![内存告警时间线：发布者卡住、消费者照常；混用连接的消费者也会停](./images/t11-alarm.svg)

逐条解读：

- **A 卡住 6 秒，没有报错**。它发出第 6 条后一直等 confirm，直到告警解除。对应用来说，这就是"发消息的线程卡住了"。
- **B 的 publish 调用照常返回**。它不等 confirm，`basic_publish` 只是把数据写进本地 socket；broker 不读这条连接，数据就停在 TCP 缓冲里。B 以为发出去了，其实还没到 broker——这时 B 的进程崩溃，这些消息就丢了（丢失点 ②，靠 confirm + 重发兜底，专题 4）。
- **B 在 0.44 秒后就收到了 blocked 通知**，说明 broker 发通知很及时；A 的两个回调都在 8.65 秒才执行，原因在客户端：pika 的阻塞式连接把这两个通知先放进待派发队列，只在 `process_data_events` 里执行（pika 源码 `blocking_connection.py`），A 一直卡在等 confirm，轮不到执行。
- **消费者每秒照收**，state 是 `blocking`。
- "运维恢复水位"打印在 8.66 秒，是因为命令返回后才打印；解除实际发生在命令执行期间。

**磁盘告警结果相同**（把磁盘下限临时调到 1000 GB）：

```text
[ 2.60s] （运维）：把磁盘下限设为 1000 GB（高于可用空间）
[ 2.68s] 发布者B：收到 connection.blocked 通知
[ 3.22s] （运维）：告警：Free disk space alarm on node rabbit@vm
[ 3.85s] （运维）：list_connections 的 state：blocked、blocked、blocking
[ 6.51s] 发布者A：第 6 条已确认（等了 3.9 s）
[ 6.51s] 发布者A：收到 connection.blocked 通知
[ 6.51s] 发布者A：收到 connection.unblocked 通知
[ 6.51s] 发布者B：收到 connection.unblocked 通知
[ 6.52s] （运维）：磁盘下限恢复为默认的 50000000 字节
```

（只保留了告警相关的行；消费者同样每秒照收。）

#### 1.4.5 实测：同一条连接既发布又消费

**结论：broker 停读的是整条连接，不分 channel。消费者发出的 ack 也读不到，prefetch 用完后就收不到新消息——发布把消费一起拖死了。**

一条连接上开两个 channel，一个每 0.5 秒发布一条，一个消费（prefetch 1，每条处理 1 秒后 ack）；另一条连接只消费，作对照：

```text
[ 2.03s] 混用连接的消费者：收到第 3 条
[ 2.03s] 独立连接的消费者：收到第 3 条
[ 3.19s] （运维）：把内存水位设为 50 MB
[ 3.19s] 混用连接的消费者：收到第 4 条
[ 3.19s] 独立连接的消费者：收到第 4 条
[ 4.23s] 独立连接的消费者：收到第 5 条
[ 5.26s] 独立连接的消费者：收到第 6 条
[ 6.11s] （运维）：list_connections 的 state：blocking、blocked
[ 6.29s] 独立连接的消费者：收到第 7 条
[ 7.33s] 独立连接的消费者：收到第 8 条
[ 8.37s] 独立连接的消费者：收到第 9 条
[ 9.14s] （运维）：内存水位恢复为 0.6
[ 9.14s] 混用连接的消费者：收到第 5 条
[ 9.42s] 独立连接的消费者：收到第 10 条
```

（省略了前 2 秒和恢复后的行。）混用连接的消费者在 3.19 秒收到第 4 条，1 秒后发出的 ack 没被 broker 读到，第 5 条直到告警解除才来。

这在生产上的后果：告警往往是因为积压太多；要解除告警就得靠消费者把积压消费掉；而消费者和发布者共用连接时，它的 ack 发不进去，积压消不掉，告警解除不了——互相等。Spring AMQP 文档专门提醒了这一点：Spring Boot 默认只有一个 `CachingConnectionFactory`，生产者和消费者在同一个应用里就可能这样卡死，建议发布用单独的连接（0.5 节）。

资源告警的四要素：

| 要素 | 资源告警 |
|---|---|
| 归属与生命周期 | 每个节点各自检测自己的内存和磁盘；告警状态在集群内广播，效果是集群级的。从越线开始，到回到阈值以内结束 |
| 数据来源 | 内存：操作系统报告的 RSS，与水位比较；磁盘：数据目录所在磁盘的剩余空间，与下限比较。阈值来自配置（`rabbitmq.conf` 或运行时命令） |
| 操作主体与对象 | 每条连接的读取进程：收到一次发布时，拿"现在有没有告警"判断，有就停读整条连接、发 blocked。描述的是"这条连接此刻能不能被读" |
| 与相邻概念的配合 | 和 credit flow 用同一个手段（停读 socket），但 credit flow 只管一条路径、自动消失；告警管整个集群、要等资源回落。与心跳：阻塞期间暂停心跳检测。与 confirm：被阻塞时 confirm 不来，发布者的等待会超时（专题 4） |

### 1.5 第三道闸门：长度上限与溢出策略

**结论：给队列设长度上限（条数或字节，只数 ready 的消息），超了按溢出策略处理：`drop-head` 挤掉队头最旧的消息，发布者照样收到 ack，被挤掉的消息没配死信就直接没了（丢失点 ⑧）；`reject-publish` 拒收新消息，发布者收到 nack；`reject-publish-dlx` 拒收并死信，但 quorum 队列不支持，会悄悄退化成 drop-head。**

#### 1.5.1 为什么要给队列设上限

资源告警是"整个集群停发"，代价太大：一个失控的队列会把所有业务的发布都卡住。长度上限把影响限制在**一个队列**之内：这个队列满了，只有发往它的消息受影响。

上限有两种，可以同时设，先碰到哪个算哪个：

| 参数 | 含义 |
|---|---|
| `x-max-length`（policy 里是 `max-length`） | 最多多少条 |
| `x-max-length-bytes`（policy 里是 `max-length-bytes`） | 消息体最多多少字节 |

**只数 ready 的消息**：已经投递、还没确认的（unacked）不算。quorum 队列还会把**还没到期的延迟消息**（专题 10）和**正在等待 at-least-once 死信的消息**（专题 9）算进去（源码 `rabbit_fifo.erl` 的 `is_over_limit/1`：ready + 延迟 + 待死信 > 上限）。

#### 1.5.2 三种溢出策略

**实测**：上限 5 条，依次发布读数 1～8，开 confirm，配了死信交换机：

```text
classic drop-head         ：ack [1, 2, 3, 4, 5, 6, 7, 8]，nack []；队列里剩 [4, 5, 6, 7, 8]；进了死信 [1, 2, 3]
classic reject-publish    ：ack [1, 2, 3, 4, 5]，nack [6, 7, 8]；队列里剩 [1, 2, 3, 4, 5]；进了死信 []
classic reject-publish-dlx：ack [1, 2, 3, 4, 5]，nack [6, 7, 8]；队列里剩 [1, 2, 3, 4, 5]；进了死信 [6, 7, 8]
quorum  drop-head         ：ack [1, 2, 3, 4, 5, 6, 7, 8]，nack []；队列里剩 [4, 5, 6, 7, 8]；进了死信 [1, 2, 3]
quorum  reject-publish    ：ack [1, 2, 3, 4, 5, 6]，nack [7, 8]；队列里剩 [1, 2, 3, 4, 5, 6]；进了死信 []
quorum  reject-publish-dlx：ack [1, 2, 3, 4, 5, 6, 7, 8]，nack []；队列里剩 [4, 5, 6, 7, 8]；进了死信 [1, 2, 3]
classic 上限 3：先发 1～3 并取出不确认，再发 4～6 → 被 ack 的 [4, 5, 6]；队列 ready / unacked = ['3', '3']
quorum  上限 3：先发 1～3 并取出不确认，再发 4～6 → 被 ack 的 [4, 5, 6]；队列 ready / unacked = ['3', '3']
```

![三种溢出策略：上限 5 条，发布 1～8](./images/t11-overflow.svg)

逐条解读：

| 策略 | 发布者看到什么 | 消息去哪 | 对"不丢"的影响 |
|---|---|---|---|
| `drop-head`（默认） | 全部 ack | 最旧的被挤出，配了死信就进死信（原因 `maxlen`），没配就丢弃 | **静默丢失**：发布者收到 ack，以为万事大吉（丢失点 ⑧） |
| `reject-publish` | 超出的收到 nack | 新消息不进队列 | 不丢，但发布者必须处理 nack：重发或减速 |
| `reject-publish-dlx` | 超出的收到 nack | 新消息不进队列，同时进死信 | 不丢；死信里有一份可以补救。仅 classic |

两个 quorum 的特殊点：

- **reject-publish 是近似上限**：实测收下了第 6 条才开始拒。源码里超限的判断是"条数 > 上限"，第 6 条到达时队列里只有 5 条，不超；收下后变成 6 条，之后才拒。拒收之后，要等队列降到上限的 80% 以下才重新接收（`LOW_LIMIT` 0.8），不是降到 4 条就马上收。
- **reject-publish-dlx 不支持，而且不报错**：声明时不报错，broker 日志里打一条 `Invalid overflow strategy` 警告，然后按 drop-head 处理——实测结果和 drop-head 一模一样。本想"满了拒收并留底"，结果变成"满了静默挤掉旧消息"。用 quorum 队列时，溢出策略只能选 `drop-head` 或 `reject-publish`。

另外一条（官方文档）：一条消息路由到多个队列时，只要其中一个队列用 `reject-publish` 拒收，发布者收到的就是 nack，其他队列里可能已经有了这条消息；发布者重发时要靠消费端幂等（专题 6）去重。

长度上限的四要素：

| 要素 | 队列长度上限 |
|---|---|
| 归属与生命周期 | 属于一个队列；在声明参数或 policy 里设置，队列存在期间一直生效（改 policy 可以随时调整） |
| 数据来源 | 上限由我们写；当前长度由队列进程自己计数（ready 条数、ready 字节数），是单独记录的计数，不是每次去数 |
| 操作主体与对象 | 新消息入队时，队列拿"当前 ready（quorum 还加上延迟和待死信）"与上限比；超了按溢出策略处理新来的或最旧的那条 |
| 与相邻概念的配合 | `reject-publish` 的结果通过 publisher confirm 的 nack 告诉发布者（专题 4）；`drop-head` 挤掉的消息走死信（专题 9，原因 `maxlen`）；延迟消息占名额（专题 10） |

#### 1.5.3 receiver 的队列要不要设上限？

电表读数不能丢，而且积压一般是暂时的：

- **不设上限 + 监控告警**：积压由磁盘承担，靠 ready 的监控告警提前发现。这是读数队列的默认选择。
- **设上限 + `reject-publish`**：想防止一个队列把磁盘写满、拖垮整个集群时用。前提是网关处理 nack：本地先存着，退避后重发。
- **不要用 `drop-head`**：除非这类消息"只要最新的就行"（比如设备的实时状态），旧的丢了无所谓。

### 1.6 消费者跟不上：瓶颈在哪一侧

**结论：积压在涨时，先排除 broker 侧（告警、flow），再看消费侧：有没有消费者、每个消费者手上是不是都满了（unacked = 消费者数 × prefetch）。classic 队列还能看 consumer capacity；quorum 队列在 4.4.1 不报这个值。**

#### 1.6.1 consumer capacity 是什么

**定义**：队列能把消息**立刻**交给某个消费者的时间占比，0～1（管理界面显示成百分比）。

- 1（100%）：队列从来不用等消费者，有消息就能投出去——消费者跟得上。
- 远小于 1：大部分时间所有消费者手上都满了（prefetch 用完），队列只能等——消费者跟不上。
- 0：没有消费者。

它是推出来的：classic 队列进程记录"可投递 / 不可投递"两种状态的切换时刻，算一个滑动平均（源码 `rabbit_queue_consumers.erl` 的 `capacity/1`）。官方 2014 年的博客还给过一个经验：prefetch 太小时这个值也会低，因为消费者处理完一条才能拿下一条，中间队列在等。

**quorum 队列不能靠它**：4.4.1 里 `list_queues` 的 consumer_capacity 列对 quorum 队列是空的（下面的实测）；Broadcom 的知识库文章说 4.3.1 起 Prometheus 里这个指标对 quorum 队列恒为 0，原因是 quorum 的状态机升级后不再记录这项统计。

#### 1.6.2 实测

发布者约每秒 140 条，prefetch 10；慢消费者每条处理 20 毫秒（约每秒 50 条），每 4 秒看一次队列：

```text
classic 队列，1 个慢消费者：
   4s 已发   631 条 → ready   396  unacked  10  consumers 1  consumer_capacity 0.045705670717087074
   8s 已发  1159 条 → ready   726  unacked  10  consumers 1  consumer_capacity 0.0050146425839455505
  12s 已发  1683 条 → ready  1057  unacked  10  consumers 1  consumer_capacity 0.002369768046717362
classic 队列，4 个慢消费者：
   4s 已发   632 条 → ready     0  unacked   0  consumers 4  consumer_capacity 1.0
   8s 已发  1166 条 → ready     0  unacked   0  consumers 4  consumer_capacity 1.0
  12s 已发  1683 条 → ready     0  unacked   0  consumers 4  consumer_capacity 1.0
classic 队列，1 个快消费者：
   4s 已发   634 条 → ready     0  unacked   0  consumers 1  consumer_capacity 0.9998541395286964
   8s 已发  1168 条 → ready     0  unacked   0  consumers 1  consumer_capacity 0.9999907444087642
  12s 已发  1707 条 → ready     0  unacked   0  consumers 1  consumer_capacity 0.999999417546755
quorum 队列，1 个慢消费者：
   4s 已发   635 条 → ready   374  unacked  10  consumers 1  consumer_capacity 
   8s 已发  1176 条 → ready   750  unacked  10  consumers 1  consumer_capacity 
  12s 已发  1716 条 → ready   750  unacked  10  consumers 1  consumer_capacity 
quorum 队列，1 个快消费者：
   4s 已发   631 条 → ready     0  unacked   0  consumers 1  consumer_capacity 
   8s 已发  1156 条 → ready     0  unacked   0  consumers 1  consumer_capacity 
  12s 已发  1697 条 → ready     0  unacked   0  consumers 1  consumer_capacity 
```

逐条解读：

- **一个慢消费者**：ready 每 4 秒涨约 330 条（140 − 50 ≈ 每秒 90 条）；unacked 一直是 10 = 1 个消费者 × prefetch 10，说明它手上一直是满的；capacity 从 4.6% 掉到 0.2%。
- **4 个慢消费者**：合计每秒约 200 条，超过发布速度，ready 一直是 0，capacity 1.0。加并发就解决了。
- **quorum 慢消费者**：ready 和 unacked 表现一样，capacity 是空的。第 8 秒和第 12 秒都读到 750：quorum 队列的统计每 5 秒才刷新一次（源码 `rabbit_quorum_queue.erl` 的 tick 间隔 5000 毫秒；classic 的 `collect_statistics_interval` 也是 5000 毫秒），看监控时要允许几秒的滞后。

#### 1.6.3 排查顺序

![积压在涨时的排查顺序与实测信号](./images/t11-signals.svg)

| 顺序 | 看什么 | 说明是谁的问题 | 怎么办 |
|---|---|---|---|
| ① | `rabbitmq-diagnostics alarms` 有告警 | broker 资源 | 看 `memory_breakdown`、磁盘剩余；扩容或加快消费 |
| ② | 发布连接 state 是 flow | broker 内部某一环（磁盘、CPU、复制） | 看节点 CPU、磁盘 IO；flow 本身不是故障 |
| ③ | consumers = 0 | 消费者不在了 | 查消费端：崩溃、被取消，或混用连接被告警卡住 |
| ④ | unacked ≈ 消费者数 × prefetch（classic 再看 capacity 远低于 1） | 消费者处理太慢 | 加并发；查处理耗时，多半是写库慢——这时加消费者也要看数据库扛不扛得住 |

prefetch 的取舍在专题 5 讲过：调大 prefetch 只能减少"等下一条"的空隙，处理本身慢（写库慢）时，要加的是并发，不是 prefetch。

### 1.7 单队列吞吐与分片

**结论：一个队列就是一个 Erlang 进程，同一时刻只能在一个 CPU 核心上跑，所以单个队列的吞吐有上限。把一个队列拆成多个（分片），能把负载分到多个核心上；但前提是机器还有空闲的核心。本机 2 核、CPU 已打满时，实测拆成 3 个队列没有任何提升。**

**实测**：同样 3 个发布者不等 confirm 发 1 KB 持久消息 15 秒，对比"都发进 1 个队列"和"各发 1 个队列"：

```text
classic，3 个发布者 → 1 个队列：15 秒共 470,047 条，约 31,336 条/秒
classic，3 个发布者 → 3 个队列：15 秒共 490,586 条，约 32,706 条/秒
quorum，3 个发布者 → 1 个队列：15 秒共 404,831 条，约 26,989 条/秒
quorum，3 个发布者 → 3 个队列：15 秒共 388,627 条，约 25,908 条/秒
```

为什么没提升：这台机器只有 2 个核心，3 个发布者也跑在同一台机器上，`top` 显示 CPU 空闲 0%。瓶颈是整台机器的算力，不是单个队列进程，拆成几个队列都一样。这个实验**不能证明分片没用**，只说明了分片的前提。

什么时候分片有用：

| 条件 | 说明 |
|---|---|
| 单个队列进程是瓶颈 | 节点还有空闲核心，但这个队列的进程占满了一个核心 |
| 能接受顺序只在分片内保证 | 按电表 ID 哈希分片（专题 5），同一块表的读数仍然有序 |
| 消费端也跟着分 | 每个分片都要有消费者 |

分片之前先测：用 `top` 看是不是还有空闲核心，看连接是不是 flow。

### 1.8 补传 10 万条：把三道闸门串起来设计

**结论：让发布者被"流控"自然放慢，而不是撞上"告警"或"长度上限"；生产者要能处理 blocked 和 nack；消费者按 ready 和 unacked 扩容。**

| 位置 | 做法 | 防的是什么 |
|---|---|---|
| 网关（生产者） | 开 confirm，并限制在途（发出但还没确认）消息数，比如最多 1000 条 | 被流控时自然变慢；断线时最多重发 1000 条 |
| 网关 | 监听 blocked / unblocked；卡住时记录日志、暂停补传，不要当成网络故障去重连 | 告警期间重连只会制造更多连接 |
| 网关 | 收到 nack 时，本地留着，退避后重发 | `reject-publish` 拒收不丢数据 |
| 网关 | 发布用单独的连接（Spring：`setUsePublisherConnection(true)`） | 告警时把同一连接上的消费一起拖死 |
| 队列 | 读数队列用 quorum、不设上限或设 `reject-publish`，绝不用 `drop-head` | 丢失点 ⑧ |
| broker | 磁盘留足余量（≈ 条数 × 每条落盘大小），磁盘下限调大；quorum 节点内存 ≥ 3～4 倍 WAL 上限 | 告警 |
| receiver（消费者） | 看 ready 和 unacked 扩容；写库批量化 | 积压消不下去 |
| 监控 | ready、发布 / 投递速度、连接 state、告警、RSS、磁盘剩余 | 提前发现 |

算一算：10 万条读数约 200 B，磁盘约 40 MB；receiver 每秒 500 条时 200 秒消完。如果网关数量很多、同时恢复，就要乘以网关数——这才是要提前算的量。

### 1.9 串联图

![从补传到三道闸门，再到生产者、消费者的应对](./images/t11-chain.svg)

### 1.10 局限与适用边界

- **单节点实验**：告警的"集群级"效果来自官方文档，本篇没有在集群上验证；quorum 的复制会让流控出现得更早，也没有测。
- **积压实验的数字只代表这台机器**：2 核、8 GB、云盘，约 200 B 的消息。消息更大时，classic 会把消息体放进共享的消息存储，磁盘和内存的曲线会不同；quorum 的 RSS 峰值与写入速度、WAL 上限有关。
- **1 GB 小内存节点会不会触发告警**：是按 RSS 峰值推算的，没有实测。
- **找瓶颈的老办法只能用一半**：4.4.1 命令行看不到 channel 的 state；管理界面是否还显示，未核实。
- **consumer capacity 对 quorum 队列不可用**：只能靠 ready、unacked 和消费速度判断。
- **流控和告警都只能"让发布者等"**，不能替发布者决定该丢还是该存；发布者自己的缓冲和重发策略才是最后一道保障。

### 1.11 版本差异

| 版本 | 变化 |
|---|---|
| 3.x | credit flow、资源告警、长度上限与溢出策略都已存在；quorum 队列不支持 `reject-publish-dlx` |
| 3.12 | classic 队列不再区分 lazy 模式：消息写进磁盘，积压时内存平稳 |
| 4.1 | quorum 队列内存占用更低、更平稳（官方 4.1 性能博客） |
| 4.3 | `basic.qos global=true`（全局 prefetch）默认被拒绝；Broadcom 知识库：4.3.1 起 quorum 队列的 consumer capacity 指标恒为 0 |
| 4.4.1（实测） | `list_channels` 不支持 `state` 列；quorum 队列的 consumer_capacity 列为空 |

在 3.13 上：三道闸门的行为与本篇相同；classic 队列同样写盘；quorum 队列的 consumer capacity 还能用（Broadcom 文章说 4.2.x 正常报值）。

## 二、易混淆 / 易错点

| 易混淆点 | 说明 |
|---|---|
| flow ≠ 故障 | flow 是正常的限速，说明 broker 内部某一环跟不上；不报错、自动恢复 |
| flow ≠ blocked | flow 是 credit flow，只影响这一条发布路径，随时消失；blocked 是资源告警，整个集群都停 |
| 补额度的 ≠ 链路的最后一环 | 每一段由它的直接下游补；下游自己被卡住时先扣着不补，压力才一段段传到发布者 |
| flow 时发布者 ≠ 收到通知 | credit flow 只靠停读 socket 让 TCP 变慢，没有任何协议帧；connection.blocked 只在资源告警时发 |
| blocking ≠ blocked | blocking：告警期间还没发过消息，暂时照常；blocked：发过消息，已被暂停读取 |
| 只消费的连接不受告警影响 ≠ 消费者不受影响 | 和发布共用一条连接的消费者也会停（ack 读不到） |
| 不报错 ≠ 发出去了 | 被阻塞时不等 confirm 的 publish 照常返回，数据只是停在本地 TCP 缓冲里 |
| Erlang 已分配 ≠ 告警用的内存 | 告警比较的是 RSS，包括分配器还没还给操作系统的部分 |
| 长度上限 ≠ 队列里所有消息 | 只数 ready；unacked 不算；quorum 还算延迟消息和待死信消息 |
| drop-head 收到 ack ≠ 消息还在 | 被挤掉的消息没配死信就直接丢了 |
| quorum + reject-publish-dlx ≠ 报错 | 声明成功、日志警告、按 drop-head 处理 |
| quorum 的 reject-publish ≠ 精确上限 | 会多收一条；降到 80% 才重新接收 |
| capacity 为空 ≠ 消费者正常 | quorum 队列在 4.4.1 不报这个值 |
| 分片 ≠ 一定更快 | 前提是还有空闲 CPU 核心 |

## 三、诊断实践

### 3.1 实验汇总（云端 4.4.1，单节点）

1. 积压 100 万条：classic 内存平稳、磁盘线性；quorum RSS 峰值 992 MB（1.2 节）。
2. 流控：3 个发布者打满 2 核 CPU，发布连接显示 flow（1.3 节）。
3. 内存告警、磁盘告警：发布者卡住 6.0 s / 3.9 s，只消费的连接照常（1.4 节）。
4. 混用连接：告警期间消费者也停了 6 秒（1.4.5 节）。
5. 三种溢出策略与 unacked 不占上限（1.5 节）。
6. 消费者跟不上的信号；quorum 队列 capacity 为空（1.6 节）。
7. 1 个队列 vs 3 个队列：本机无差别（1.7 节）。

### 3.2 出问题时看哪里

| 现象 | 先看什么 | 可能原因 |
|---|---|---|
| 发布越来越慢，但没报错 | `list_connections name state` 是不是 flow | broker 内部跟不上（磁盘、CPU、复制） |
| 所有服务的发布同时卡住 | `rabbitmq-diagnostics alarms` | 集群里某个节点内存或磁盘告警 |
| 告警期间消费者也不动了 | 消费者和发布者是不是同一条连接 | 混用连接，ack 读不到 |
| 告警迟迟不解除 | 消费速度、混用连接 | 积压消不掉；消费者被一起卡住 |
| 内存告警但消息不多 | `memory_breakdown`：`quorum_ets`、`reserved_unallocated` | quorum 的 WAL 内存和分配器未释放的内存 |
| 消息"少了"，发布者都收到了 ack | 队列的 `x-max-length` 与 `x-overflow` | drop-head 挤掉了旧消息 |
| 发布者收到大量 nack | 队列长度、溢出策略 | `reject-publish` 拒收 |
| 声明了 reject-publish-dlx，死信里却是旧消息 | 队列类型、broker 日志 | quorum 不支持，退化成 drop-head |
| ready 持续上涨 | consumers、unacked、capacity | 见 1.6.3 的排查顺序 |

```bash
rabbitmq-diagnostics alarms                         # 有没有资源告警
rabbitmq-diagnostics memory_breakdown --unit mb     # 内存花在哪（quorum_ets、binary、reserved_unallocated…）
rabbitmq-diagnostics status                         # 内存水位、磁盘剩余与下限
rabbitmqctl list_connections name state             # running / flow / blocked / blocking
rabbitmqctl list_queues name type messages_ready messages_unacknowledged consumers consumer_capacity
```

### 3.3 本地复现

单节点即可：

```bash
docker run -d --name rmq --hostname rmq -p 5672:5672 -p 15672:15672 rabbitmq:4.4-management   # 标签先 pull 确认
export RMQCTL="docker exec rmq rabbitmqctl" RMQDIAG="docker exec rmq rabbitmq-diagnostics"
export RMQDU="docker exec rmq du -sb" RMQDATA=/var/lib/rabbitmq/mnesia/rabbit@rmq
pip install pika
python3 t11.py overflow     # 也可以：backlog / memalarm / diskalarm / sameconn / flow / shard / consumer
```

注意：`memalarm`、`diskalarm`、`sameconn` 会临时修改内存水位或磁盘下限，结束时恢复默认值；`diskalarm` 把下限设为 1000 GB，可用空间更大的机器上要改大；`backlog` 会写入约 400 MB 数据。本地多核机器上跑 `shard`，结果可能和本篇不同。

脚本：<a href="/xbb-notes/rabbitmq/t11.py" target="_blank">t11.py</a>（会删除并重建以 `t11.` 开头的测试队列）。

## 四、与其他章节的关联

| 专题 | 关联 |
|---|---|
| 专题 3 持久化 | classic 队列写盘的方式决定了积压时内存平稳 |
| 专题 4 publisher confirm | 被流控、被阻塞时 confirm 变慢或不来；reject-publish 的结果是 nack |
| 专题 5 ack 与 prefetch | unacked = 消费者数 × prefetch 说明消费者全满；按电表分片保序 |
| 专题 6 幂等 | 路由到多个队列时部分拒收，重发会产生重复 |
| 专题 7 quorum 队列 | WAL 与段文件决定了积压时的内存曲线；待处理命令软上限 |
| 专题 9 死信 | drop-head 挤掉的消息以 `maxlen` 原因进死信 |
| 专题 10 延迟消息 | quorum 队列里还没到期的延迟消息占长度上限 |
| 专题 12 综合 | 补传演练、告警演练用本篇的排查顺序 |
| 已学 MQTT | 压测拐点：发布速度超过处理能力后，延迟和内存一起涨；网关本地缓冲 + 重发 |
| 已学 InfluxDB | 写入限流也是背压：下游写不动时让上游等 |

## 五、复习 checklist

- [ ] 能用"增长速度 = 发布 − 消费"算出积压量和消完的时间
- [ ] 能说出积压 100 万条时 classic 和 quorum 的内存、磁盘曲线为什么不同，以及 quorum 节点内存该留多少
- [ ] 能区分"Erlang 已分配"和 RSS，知道告警比较的是哪个
- [ ] 能从"邮箱无上限"推出 credit flow 的四条规则，说出 {400, 200} 的含义
- [ ] 能说出额度由谁补，用"一段 → 两段"的步骤讲清卡住怎样一环环传到发布者
- [ ] 知道连接 flow 状态的判定条件，以及沿链条找瓶颈的方法和它在 4.4.1 的限制
- [ ] 能说出资源告警的两个阈值、默认值、作用范围，以及 blocked 和 blocking 的区别
- [ ] 能解释为什么混用连接会让消费者在告警时一起停，以及 Spring 里怎么分开
- [ ] 能说出三种溢出策略下发布者看到什么、消息去哪，以及 quorum 的两个特殊点
- [ ] 知道长度上限数哪些消息
- [ ] 能按 1.6.3 的顺序判断积压的瓶颈在哪一侧
- [ ] 能说出分片有用的前提
- [ ] 能为"补传 10 万条"给出生产者、队列、broker、消费者、监控五方面的设计

> 依据：官方文档（4.4）Flow Control、Memory and Disk Alarms、Blocked Connection Notifications、Queue Length Limit、Memory Use、Persistence Configuration、Consumers（consumer capacity）；官方博客 Finding bottlenecks with RabbitMQ 3.3（2014）、4.1 性能改进（2025）；RabbitMQ 4.4.1 源码 `deps/rabbit/Makefile`、`rabbit_reader.erl`、`credit_flow.erl`、`rabbit_fifo_client.erl`、`rabbit_fifo.erl`、`rabbit_disk_monitor.erl`、`rabbit_queue_consumers.erl`、`rabbit_quorum_queue.erl`；Spring AMQP 参考文档 Blocked Connections and Resource Constraints、Using a Separate Connection，源码 `QueueBuilder`、`AbstractMessageListenerContainer`；Broadcom 知识库 444235；其余为云端 4.4.1 实测。
