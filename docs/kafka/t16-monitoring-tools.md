# 速览：监控、压测与诊断工具箱

前面每一篇结尾都有一节"观察与诊断"，散落着指标名和命令。这一篇把它们收拢成一个工具箱：日常该盯哪些指标、消费延迟怎么看、手边有哪些命令行工具，以及怎样用自带的压测工具量出可信的数字。下一篇综合演练会用到这里的方法。

文中"实测"来自云端 Kafka 4.4.0，1 个控制器 + 3 个 broker 跑在同一台 2 核机器上，压测工具也跑在这台机器上，绝对数字远低于真实服务器，只看规律。脚本见 <a href="/xbb-notes/kafka/t16.sh" target="_blank">t16.sh</a>。

## 先放下一个直觉：压测跑出来的就是性能

最常见的压测方式是"不限速，能发多快发多快"，然后报告吞吐和延迟。吞吐没问题，延迟却几乎一定是错的。实测：同一个集群、同样的数据（电表 JSON，lz4 压缩，`acks=all`），不限速时每秒约 10.7 万条，p50 延迟 873 毫秒；限速到每秒 8 万条，p50 只有 7 毫秒，p99 670 毫秒；每秒 2 万条时 p99 153 毫秒。

原因在专题 4：生产者先把记录放进缓冲区攒批，发不出去的就在缓冲区里排队。不限速时缓冲区一直是满的，测到的延迟主要是排队时间，而不是 Kafka 处理一条记录要多久。所以压测要分两步：先不限速找到最大吞吐，再在若干个低于它的固定速率上测延迟，画出"速率—延迟"曲线，看延迟从哪里开始陡增。

![不同发送速率下的生产延迟](./images/t16-latency-vs-rate.svg)

## 压测工具的正确用法

**`kafka-producer-perf-test.sh`。** 关键参数：`--throughput` 设为 -1 是不限速，设为正数是目标速率；`--record-size` 用随机字符填充，几乎不能压缩，要测压缩效果就用 `--payload-file` 提供真实样本（每行一条）；`--producer-props` 传 `acks`、`compression.type`、`linger.ms` 等配置；`--warmup-records` 排除开头连接建立、元数据获取的影响。输出最后一行依次是：条数、每秒条数、每秒 MB（按压缩前的记录大小算）、平均和最大延迟、p50、p95、p99、p99.9。

实测几组对比（不限速）：200 字节随机负载、6 分区，每秒约 2.6 万条，p50 4.8 秒——随机数据压缩无效，带宽和 CPU 都先到顶；换成 68 字节的电表 JSON 加 lz4，每秒约 10.7 万条；同样数据写单分区，每秒约 8.6 万条。顺带量了磁盘占用：100 万条电表 JSON 在每个副本上占约 43 MB，即每条约 43 字节（样本只有 2000 种不同的行，压缩率偏乐观）。

**`kafka-consumer-perf-test.sh`。** 输出两组速率：`nMsg.sec` 按整个运行时间算，包含加入组、再均衡的时间；`fetch.nMsg.sec` 只算拉取阶段。实测读 200 万条：整体每秒约 36 万条，其中再均衡用了 3.7 秒；只看拉取阶段是每秒约 109 万条。短压测里两者能差三倍，要看后者，或者把运行时间拉长。

**几条共同的注意事项。** 压测客户端和 broker 不要跑在同一台机器上（实测环境正是反例，CPU 被争抢）；数据要用真实的大小和可压缩性；读压测要区分读页缓存里的热数据和读磁盘上的冷数据（专题 3），回放场景应该先让数据冷下来再测；每组参数至少跑几次，看波动。

## 消费延迟（lag）

**按条数。** `kafka-consumer-groups.sh --describe --group <组名>` 列出每个分区的 CURRENT-OFFSET（组已提交的位移）、LOG-END-OFFSET（分区末尾）和两者的差 LAG。注意它比较的是**已提交位移**，消费者实际处理到的位置可能更靠前（专题 6 的位置与已提交位移之别），lag 会周期性地呈锯齿状。共享组用 `kafka-share-groups.sh --describe`，4.2 起也有 LAG 列（专题 9）。

**按时间。** 条数不直观："落后 50 万条"是落后 1 分钟还是 1 小时，取决于写入速率。按时间算的 lag——已提交位移处那条记录的时间戳与当前时间之差——更贴近业务（"告警晚了多久"）。Kafka 自带工具不直接给出，常见做法是外部监控工具计算，或在消费者里用最近处理记录的时间戳上报。

**客户端指标。** 消费者自身暴露 `records-lag-max`（它负责的分区中最大的 lag），比服务端查询更及时；配合 `records-consumed-rate` 能看出是"写得太快"还是"消费变慢"。

## 关键的服务端指标

按"出了什么事"来组织，都是 broker 或控制器上的 JMX 指标（实测在 4.4.0 broker 上读取过前几项）：

| 关心的问题 | 指标 | 正常值 |
|---|---|---|
| 有没有副本掉队（专题 11） | `kafka.server:type=ReplicaManager,name=UnderReplicatedPartitions` | 0 |
| 有没有分区停写 | `...ReplicaManager,name=UnderMinIsrPartitionCount` | 0 |
| ISR 是否反复抖动 | `...ReplicaManager,name=IsrShrinksPerSec` / `IsrExpandsPerSec` | 接近 0 |
| 有没有分区不可用 | `kafka.controller:type=KafkaController,name=OfflinePartitionsCount` | 0 |
| 控制器是否正常 | `kafka.controller:type=KafkaController,name=ActiveControllerCount` | 所有控制器加起来为 1 |
| broker 忙不忙（专题 5） | `kafka.server:type=KafkaRequestHandlerPool,name=RequestHandlerAvgIdlePercent`、`kafka.network:type=SocketServer,name=NetworkProcessorAvgIdlePercent` | 越接近 1 越闲，持续低于 0.3 要警惕 |
| 请求慢在哪（专题 5） | `kafka.network:type=RequestMetrics,name=TotalTimeMs,request=Produce`（及 `RequestQueueTimeMs`、`LocalTimeMs`、`RemoteTimeMs`、`ResponseSendTimeMs`） | 看分位数和趋势 |
| 流量 | `kafka.server:type=BrokerTopicMetrics,name=BytesInPerSec` / `BytesOutPerSec` / `MessagesInPerSec` | 与业务曲线吻合 |

KRaft 下要注意一点：控制器相关的指标（离线分区数、活跃控制器数）在**控制器节点**上，不在 broker 上——实测在 broker 上查这两个指标什么都没有。只部署了 broker 监控、漏掉控制器，是 KRaft 迁移后常见的监控缺口。

JMX 指标通常用 Prometheus 的 JMX exporter 导出，再在 Grafana 里看；这些是外部生态，不属于 Kafka 本身。

## 命令行工具

安装包 `bin/` 下的工具覆盖了绝大部分排查需要：

- `kafka-topics.sh`：建、删、看主题；`--describe` 的 `--under-replicated-partitions`、`--under-min-isr-partitions`、`--unavailable-partitions` 是巡检三件套（专题 11）。
- `kafka-configs.sh`：查看和修改主题、broker、组的配置；`--describe --all` 列出包括默认值在内的全部配置，本系列核对默认值都用它。
- `kafka-consumer-groups.sh`：查看 lag、成员、状态；`--reset-offsets` 按时间或偏移量重置位移（专题 6）。
- `kafka-get-offsets.sh`：查分区的起止偏移量，或某个时间点对应的偏移量。
- `kafka-dump-log.sh`：直接解析段文件，看批、索引、事务标记、元数据日志（专题 3、12、速览 14）。
- `kafka-reassign-partitions.sh`：分区重分配和限流（专题 8）。
- `kafka-metadata-quorum.sh`：控制器法定人数的状态（速览 14）。
- `kafka-cluster.sh`：查集群 ID、列出端点、注销 broker 或控制器。
- `kafka-transactions.sh`：列出、描述、查找挂起的事务并手动中止（专题 12）。
- `kafka-features.sh`：查看和升级特性版本（速览 14）。

## 自动均衡（了解即可）

分区重分配是手工活：算出新的分布、执行、限流、等待（专题 8）。broker 多了以后，常用开源的 Cruise Control 自动做这件事：它持续收集各 broker 的负载，按目标（磁盘、网络、leader 数均衡等）生成重分配方案并执行。它不是 Apache Kafka 的一部分，引入前要评估它的运维成本。

## 诊断的起手式

把上面的工具串起来，四类常见现象的第一步分别是：

- **消费延迟变大**：先看 lag 是所有分区一起涨，还是个别分区涨。一起涨，看消费者处理速度和组是否在反复再均衡（专题 7）；个别分区涨，看是否卡在某条记录上（专题 10）或者有热点 key（专题 8）。
- **生产变慢**：看请求耗时拆解是排队、本地写入还是等待远端副本（专题 5）；等待远端多，看 ISR 和副本拉取（专题 11）。
- **数据丢了**：看是否超过了保留期被删（速览 15）、消费者是否因 `auto.offset.reset` 跳过了一段（专题 6）、是否发生过 unclean 选举（broker 日志里的截断记录，专题 11）。
- **数据重复了**：看生产者是否关了幂等、消费者是否发生过再均衡或崩溃重启（专题 6、7、12）。
