# 速览：KRaft、部署与升级

前面多次提到"控制器"：它决定每个分区的 leader（专题 11）、维护 ISR、分配 producer id（专题 12）、记录 broker 的心跳。这一篇快速过一遍控制器本身：它在 4.x 里叫 KRaft，是怎么组织的；部署时有哪些角色和选择；以及版本升级要注意什么。电表平台如果自建 Kafka，这些都是上线前要拍板的事。

文中"实测"来自云端 Kafka 4.4.0，3 个控制器 + 1 个 broker 跑在同一台机器上，脚本见 <a href="/xbb-notes/kafka/quorum.sh" target="_blank">quorum.sh</a>。参数默认值用 `kafka-configs.sh --describe --all` 核对过。

## 先放下一个旧认知：Kafka 需要 ZooKeeper

很多资料和老系统里，Kafka 集群旁边总有一个 ZooKeeper 集群，用来存元数据和选控制器。**4.0 起 ZooKeeper 模式已被移除**，Kafka 只支持 KRaft。3.9 是最后一个同时支持两种模式的版本，也是从 ZooKeeper 迁移到 KRaft 的"桥"：老集群要先升到 3.9、完成迁移，再升 4.x。如果在面试题或旧文档里看到 ZooKeeper 相关的细节（例如 `/brokers/ids` 节点、控制器选举抢 ZooKeeper 节点），那是 3.x 之前的世界。

## KRaft 是什么

把元数据交给外部系统有两个老问题：控制器切换时，新控制器要把全部元数据从 ZooKeeper 读出来，分区一多就要几十秒甚至几分钟；元数据存在两个系统里，两边的一致性也难保证。

KRaft 的思路是：**元数据本身也写成一个日志**。所有元数据变更——创建主题、分区的 leader 和 ISR 变化、broker 注册、配置修改、特性版本——都是内部主题 `__cluster_metadata` 里的一条记录。实测从元数据日志里统计记录类型，能看到分区记录、主题记录、broker 注册记录、配置记录，还有分配 producer id 段的记录。

这个日志由一组**控制器**用 Raft 协议复制：其中一个是 leader，负责写入；其余是 follower，向 leader 拉取；一条记录被多数派写到才算提交。broker 也拉取这个日志，但只是**观察者**，不参与投票；它们把元数据应用到本地内存，用来处理读写请求。控制器切换时，新 leader 本来就有完整的日志，不需要再从外部加载。

注意这里有两套复制：元数据用 Raft（多数派），分区数据用 ISR（专题 11）。

![KRaft 控制器法定人数与 broker](./images/t14-kraft.svg)

## 法定人数的大小与故障

Raft 需要多数派存活才能写入，所以控制器通常是 3 个（容忍 1 个故障）或 5 个（容忍 2 个）；偶数个没有好处（4 个也只容忍 1 个）。

实测（3 个控制器）：

- `kill -9` 控制器 leader 后约 2.2 秒，另一个控制器当选（follower 等不到 leader 的响应超过 `controller.quorum.fetch.timeout.ms` 默认 2 秒，开始选举；选举超时 `controller.quorum.election.timeout.ms` 默认 1 秒）。这期间 broker 的读写不受影响。
- 再 kill 一个，只剩 1 个控制器，失去多数派：创建主题失败；已有分区上，不用幂等的普通写入和不用消费者组的读取照常工作——分区数据的读写不经过控制器。但两类操作卡住了：幂等生产者（4.x 默认开启）初始化时要向控制器申请 producer id 段，拿不到就发不出去；这个新集群里 `__consumer_offsets` 还没建，第一次使用消费者组要建它，也做不到。恢复两个控制器后，一切自动恢复。

所以"控制器挂了不影响数据面"只对一部分操作成立。另外，控制器失去多数派期间，broker 宕机也没人能把它移出 ISR、重新选 leader，那些分区会一直不可用。

## 部署的几个选择

**角色。** 每个节点用 `process.roles` 声明是 `broker`、`controller`，还是两者兼任（合并模式）。合并模式省机器，适合开发和小规模环境；官方文档不建议在关键的生产环境用，因为控制器和 broker 争用资源，一台机器出问题同时影响两类角色。生产上通常是独立的 3 台控制器 + 若干 broker。

**格式化。** 每个节点首次启动前都要用 `kafka-storage.sh format` 格式化数据目录，写入集群 ID（所有节点相同）。控制器还要知道初始的投票者：单个控制器用 `--standalone`；多个控制器一起起步时用 `--initial-controllers`，列出每个控制器的 id、地址和目录 ID（实测 3 个控制器就是这样格式化的）；broker 用 `--no-initial-controllers`。4.4 起格式化出来的目录不再向前兼容（KIP-1170），格式化工具和运行的版本要一致。

**动态法定人数。** 3.9 起（KIP-853），控制器集合可以在线增减：新控制器先以观察者身份加入、追上日志，再用 `kafka-metadata-quorum.sh add-controller` 成为投票者；一次只能加或减一个。配置上用 `controller.quorum.bootstrap.servers` 代替旧的 `controller.quorum.voters`。用旧方式（静态投票者）格式化的集群，4.1 起支持升级为动态。`kafka-metadata-quorum.sh describe --status` 和 `--replication` 能看到当前 leader、各控制器和 broker 的日志进度。

**元数据日志的大小。** 元数据日志会定期生成快照（默认累积 20 MB 变更或每小时一次），旧的日志段随后删除，所以它不会无限增长。

**broker 机器。** 前面几篇已经推出了几条：页缓存是吞吐的关键（专题 3），所以 JVM 堆不必大，把内存留给操作系统；顺序写对磁盘友好，但磁盘容量和保留期要一起算（速览 15）；每个分区的每个段都是打开的文件，分区多时要调大文件句柄上限（专题 8）；副本用 `broker.rack` 分散到不同机架或可用区（专题 11）。

## 版本升级

Kafka 的升级分两步，第二步才真正启用新功能：

1. **滚动升级二进制**：逐台停 broker（正常关闭，让 leader 先迁走）、换新版本、启动，等分区副本都回到 ISR 再做下一台。这一步完成后，集群跑的是新代码，但行为仍兼容旧版本，可以回退。
2. **升级特性版本**：`kafka-features.sh upgrade --release-version 4.4`，把 `metadata.version` 等特性版本提到新版本。这一步之后，新的元数据格式、新协议才生效；部分特性版本不能降级。

特性版本是 4.x 里很多新功能的开关：`transaction.version`（新事务协议，专题 12）、`group.version`（新消费者组协议，专题 7）、`share.version`（共享组，专题 9）、`eligible.leader.replicas.version`（ELR，专题 11）、`kraft.version`（动态法定人数）。新格式化的集群直接启用当前版本支持的最高级别（实测 4.4 新集群这几项都是最高值）；从老版本升级上来的集群，要按发布说明逐项开启。`kafka-features.sh describe` 能看到每一项的当前值。

客户端方面，4.0 要求 Java 客户端至少 2.1（更老的协议版本已被移除），broker 需要 Java 17，客户端需要 Java 11；跨大版本升级前先查发布说明的"兼容性"一节。

## 观察与诊断

- **控制器健康**：`kafka-metadata-quorum.sh describe --status` 看 LeaderId、LeaderEpoch（频繁增长说明控制器反复切换）、MaxFollowerLag；`--replication` 看每个节点的 Lag 和最后拉取时间，某个 broker 的 Lag 持续增大，说明它的元数据落后。
- **broker 被隔离**：broker 心跳超时后会被控制器标记为失效，它上面的分区 leader 会迁走。broker 日志里的 `BrokerLifecycleManager` 和控制器日志里的注册、隔离记录是排查入口。
- **升级后功能没生效**：先 `kafka-features.sh describe`，看对应特性版本是否已经提上去。
