# 集群与故障：节点宕机、网络分区与客户端恢复

> **在主线里的位置**：核心模块三第二篇。专题 7 讲了一个 quorum 队列内部怎么复制；本篇把视角放大到整个集群：集群里什么被复制、什么不被复制；一个节点宕机、节点之间断开（网络分区）时，各类对象分别怎样；客户端怎么发现断线、怎么恢复；计划内的重启怎么做。对应八个丢失点里的 **② 在途断连**（在集群里的样子）和 **⑤ 单机损坏**（classic 队列所在节点宕机），以及专题 6 说的重复来源 **C 故障切换**。
> **前置**：专题 4（confirm、未确认表、重发）、专题 5（未确认的消息在连接断开后退回队列）、专题 6（幂等）、专题 7（Raft：日志、多数派、选举）。本篇新出现的概念都在本篇定义。
> **读法**：先读第〇节"先看模型"，再读正文的推导和实测。
> **版本**：以 4.4 为准，与 3.13 的差异见 1.11 节；实验为**云端 4.4.1 实测**：一台机器上 3 个节点 r1、r2、r3 组成集群，客户端用 pika 1.5.0。
> **说明**：本笔记公开发布，名称与数据均为虚构。
> **修订（2026-12-09）**：读者问"集群里的 classic 队列是不是就相当于那个节点上的单机 broker""消费者能不能指定连某个节点"。新增 1.4.1 节回答前一个问题（基本是，但有三处不同）；1.7 节"连哪个节点"一段扩写并配图，回答后一个问题（由客户端决定，集群不做连接负载均衡；连接位置不决定消息从哪来）；易混淆表、checklist 相应补充。

## 〇、先看模型（读正文之前）

### 0.1 例子里的角色

| 例子里的叫法 | 在消息系统里的角色 | 是谁的东西 |
|---|---|---|
| **网关** | **生产者** | 我们自己写的业务服务：把电表读数发到 RabbitMQ。不是 RabbitMQ 的组件，也不是 API 网关 |
| **receiver** | **消费者** | 我们自己写的业务服务：取读数、算增量、写库 |
| **节点 r1、r2、r3** | 组成一个集群的 3 个 RabbitMQ 节点 | RabbitMQ（被学习的系统） |
| **客户端库** | 生产者、消费者里负责连 broker 的那部分代码 | 我们服务的一部分：实验里是 pika，Spring 里是 `CachingConnectionFactory` 和监听容器 |
| **负载均衡器**（可选） | 客户端和节点之间转发 TCP 连接的设备或软件 | 基础设施，不是 RabbitMQ 的组件，也不是我们的业务服务 |

正文讲机制时一律说"生产者""消费者""节点""客户端"。

### 0.2 本篇的概念：一句话 + 在哪一侧 + 谁来写

按正文出现的顺序排列。

| 概念 | 一句话 | 在哪一侧 | 谁创建 / 谁写 |
|---|---|---|---|
| **集群**（cluster） | 几个 RabbitMQ 节点连成一个整体，共享一份元数据 | broker | 运维把节点加入集群 |
| **节点间连接** | 节点之间的长连接：转发客户端操作、复制日志、同步元数据 | broker 内部 | 自动建立 |
| **元数据**（metadata） | 用户、vhost、权限、交换机、绑定、policy、队列的定义 | broker，每个节点一份完整拷贝 | 客户端声明、运维修改 |
| **元数据存储** | 保存元数据的内部数据库：4.3 起只有 **Khepri**（基于 Raft）；3.x 用 **Mnesia** | broker 内部 | — |
| **网络分区**（network partition） | 节点都还活着，但彼此连不上，集群被分成几块 | 网络 | 网络故障造成 |
| **分区处理策略** | 3.x 里规定"分区之后怎么收拾"的配置：`pause_minority`、`autoheal`、`ignore` | broker 配置 | 4.3 起移除 |
| **心跳**（heartbeat） | 连接空闲时，客户端和 broker 互相定期发的小帧，用来发现"连接其实已经死了" | 客户端与 broker 之间 | 双方协商超时值 |
| **拓扑**（topology） | 交换机、队列、绑定这一整套声明 | broker | 客户端或运维声明 |
| **地址列表** | 客户端配置的多个节点地址，连不上就换下一个 | 客户端 | 我们配置 |
| **自动恢复**（automatic recovery） | 客户端库在连接断开后自动重连，并重建 channel、拓扑、消费者 | 客户端 | 客户端库（Java 客户端自带；Spring 有自己的一套） |
| **维护模式**（maintenance mode） | 计划停机前，先把节点上的客户端连接和 quorum 队列的 leader 挪走 | broker | 运维执行 `rabbitmq-upgrade drain` |
| **重新平衡**（rebalance） | 把 quorum 队列的 leader 重新分散到各节点 | broker | 运维执行 `rabbitmq-queues rebalance` |

### 0.3 一张图：集群里什么被复制

![集群：元数据在每个节点，classic 队列的消息只在一个节点，quorum 队列在多数派](./images/t08-model.svg)

### 0.4 先给结论

| 问题 | 结论 | 正文 |
|---|---|---|
| 集群复制什么？ | 元数据复制到所有节点；消息复不复制看队列类型：classic 只在一个节点，quorum 在多数派上；连接只在它连上的那个节点 | 1.1 |
| classic 队列所在节点宕机？ | 整个队列不可用：开 confirm 时发布收到 nack；不开 confirm 时不报错、消息直接没了；其他操作约 64 s 后报 404。节点回来后，宕机前已确认的消息还在 | 1.2 |
| quorum 队列 leader 所在节点宕机？ | 换 leader；连在别的节点上的消费者不受影响，手里未确认的消息照常确认 | 1.3 |
| 元数据存储为什么换成 Khepri？ | 3.x 的 Mnesia 在分区时两边都能改，合并时只能丢一边；Khepri 基于 Raft，只有多数派一侧能改 | 1.4 |
| 网络分区时怎样？ | 4.3 起只有一种行为：多数派一侧照常；少数派一侧能读不能改元数据，quorum 队列写入等多数派 | 1.5 |
| 客户端怎么发现连接死了？ | 节点进程没了：TCP 立刻报错；节点卡住或网络静默：只能靠心跳超时（实测心跳 4 s 时 18 s 发现；心跳 0 时 40 s 都没发现） | 1.6 |
| 客户端怎么恢复？ | 换节点重连 → 重建 channel 设置和拓扑 → 重新订阅 → 重发未确认的消息；重复靠幂等 | 1.7 |
| 计划内重启怎么做？ | 检查 → drain → 重启 → 等追上 → rebalance，一次一个节点 | 1.8 |

### 0.5 对照 Spring 写法

| 本篇机制 | Spring 里的对应与注意点 |
|---|---|
| 地址列表 | `spring.rabbitmq.addresses: r1:5672,r2:5672,r3:5672`（设了它，`host`、`port` 就被忽略） |
| 连哪个节点 | Spring Boot 的 `spring.rabbitmq.address-shuffle-mode` 默认 `none`：每次都从第一个地址开始试，**所有实例都会连到第一个节点**；想分散就设成 `random`。（Spring AMQP 的 `CachingConnectionFactory` 本身从 3.0 起默认随机选地址，但 Boot 这个属性的默认值是 `none`，以 Boot 为准。） |
| 心跳 | `spring.rabbitmq.requested-heartbeat`。Boot 文档没写默认值；不设时按协商规则，服务端默认 60 s。建议显式设成 10～20 s |
| 自动恢复 | Spring AMQP **关闭**了 Java 客户端自带的自动恢复，用自己的：监听容器的 `recovery-interval` 默认 5000 ms（也可以配退避），每隔这么久尝试重新启动消费者；重新连上时，`RabbitAdmin` 把 Spring 容器里的 `Queue`、`Exchange`、`Binding` bean 重新声明一遍 |
| 发送途中断开 | channel 在 confirm 回来之前关闭时，Spring 会"合成"一个 nack：`CorrelationData` 的结果是 ack=false，按专题 4 重发 |
| 队列"不存在" | `missing-queues-fatal` 默认 true：启动时配置的队列都不存在，应用启动失败；运行中队列被删，消费者重试 3 次（每次间隔 5 s）后停止容器。classic 队列所在节点宕机时，经别的节点操作它得到的也是 404（1.2 节）；Spring 容器遇到这种 404 会怎样，本篇没有实测，用 classic 队列时要留意 |

### 0.6 正文怎么展开

1.1 集群复制什么 → 1.2 节点宕机：classic 队列 → 1.3 节点宕机：quorum 队列的消费者 → 1.4 元数据存储：Mnesia 到 Khepri → 1.5 网络分区 → 1.6 客户端发现断线 → 1.7 客户端恢复 → 1.8 维护模式与滚动重启 → 1.9 串联图 → 1.10 局限 → 1.11 版本差异。

## 一、核心概念

### 1.1 问题：几个节点组成集群后，什么被复制？

**结论：元数据复制到所有节点；消息是否复制取决于队列类型；客户端的连接只在它连上的那个节点。**

一个节点有两个问题：扛不住更多的连接和吞吐；它宕机时什么都不可用。于是把几个节点连成**集群**：客户端连哪个节点都行，节点之间通过**节点间连接**互相转发操作。

先看最小的例子：在 r1 上声明一个交换机、一个 classic 队列和它们之间的绑定，然后到 r3 上去查。

```text
在 r1 上声明交换机、classic 队列和绑定；到 r3 上查询：
  r3 的 list_exchanges： ['t8.meter\tdirect']
  r3 的 list_bindings： [ ……（每个队列到默认交换机的绑定，省略）, 't8.meter\tt8.cq\treading']
  r3 的 list_queues（name type 所在节点）： ['t8.cq\tclassic\tr1@vm']
```

（`list_bindings` 那一行省略了每个队列自动带的、到默认交换机的绑定，其余是原始输出。）

r3 上看得到交换机、绑定和队列的**定义**——这些是元数据；但队列 `t8.cq` 本身**在 r1 上**，它的消息只存在 r1。

| 什么 | 在哪里 | 节点宕机时 |
|---|---|---|
| 元数据：用户、vhost、权限、交换机、绑定、policy、队列的定义 | 每个节点一份完整拷贝 | 剩下的节点上都还在；修改需要多数派（1.4） |
| classic 队列的消息 | 只在队列所在的那个节点 | 这个队列整个不可用（1.2） |
| quorum 队列、stream 的消息 | 在它们的成员节点之间复制 | 多数派还在就继续服务（专题 7、1.3） |
| 客户端的连接和 channel | 只在客户端连上的那个节点 | 连接断开，客户端要自己重连（1.6、1.7） |

元数据这个机制的四要素：

| 要素 | 元数据 |
|---|---|
| 归属与生命周期 | 属于整个集群；每个节点存一份完整拷贝；随声明、删除而变化 |
| 数据来源 | 客户端声明（`queue.declare` 等）、运维命令、管理界面 |
| 操作主体与对象 | 读：任何节点用本地拷贝回答；改：要经过元数据存储的多数派同意（1.4） |
| 与相邻概念的配合 | 队列的**定义**是元数据，队列的**内容**不是；内容是否复制由队列类型决定（专题 7） |

### 1.2 节点宕机（1）：classic 队列所在的节点

**结论：classic 队列所在节点宕机期间，这个队列整个不可用。开着 confirm 时，生产者会收到 nack；不开 confirm 时，生产者什么也不知道，消息就没了。节点回来后，宕机前已确认的消息都还在。**

![classic 队列所在节点宕机：发布、查询、消费各自的表现](./images/t08-cdown.svg)

**实测**：持久的 classic 队列 `t8.cq2` 建在 r2 上，放 10 条持久消息（都等到了 confirm）；kill -9 r2；客户端连在 r1 上操作这个队列。

```text
宕机前（经 r1 查询）： ['t8.cq2\tclassic\tr2@vm\t10']
r2@vm killed
宕机后（经 r1 查询）： []
  经 r1 发布 1 条（不带 mandatory）：收到 nack
  经 r1 发布 1 条（带 mandatory）：收到 nack
  经 r1 被动声明队列：channel 被关闭 404 NOT_FOUND - failed to perform operation on queue 't8.cq2' in vhost '/' due to timeout（64.1s）
  经 r1 basic.get：channel 被关闭 404 NOT_FOUND - failed to perform operation on queue 't8.cq2' in vhost '/' due to timeout（64.3s）
  经 r1 basic.consume：channel 被关闭 404 NOT_FOUND - failed to perform operation on queue 't8.cq2' in vhost '/' due to timeout（64.4s）
r2@vm up
r2 恢复后： ['t8.cq2\tclassic\tr2@vm\t10\trunning']
```

再测"不开 confirm"的情况（另一个队列 `t8.cq3`，宕机前 1 条消息已确认）：

```text
宕机前： ['t8.cq3\tclassic\tr2@vm\t1']
r2@vm killed
  经 r1 发布 3 条（不开 confirm）：basic_publish 没有报错；2 秒后 channel 是否开着： True
r2@vm up
r2 恢复后： ['t8.cq3\tclassic\tr2@vm\t1\trunning'] （宕机期间发的 3 条不在）
```

逐条解读：

- **列表里看不到它**：节点宕机后，经 r1 的 `list_queues` 里没有 `t8.cq2`（加 `--offline` 也看不到）。
- **开 confirm 的发布：nack**。生产者知道没存上，可以按专题 4 等一会儿重发，或者转存。带不带 `mandatory` 都一样：路由本身是成功的（绑定是元数据，还在），只是队列没法接收。
- **不开 confirm 的发布：没有任何信号**。`basic_publish` 不报错，channel 也没被关闭，消息却没有存进来。这是专题 4 里"不开 confirm 就发现不了丢失"的又一个例子。
- **其他操作：约 64 s 后 404**。被动声明、`basic.get`、`basic.consume` 都要等约 64 s，才以 `404 NOT_FOUND ... due to timeout` 关闭 channel。客户端如果在启动时声明这个队列，会卡一分多钟再失败。
- **节点回来后**：队列恢复 `running`，宕机前的 10 条都在（持久化，专题 3）；宕机期间被 nack 的、没开 confirm 发的，都不在。

**顺带验证专题 3 的结论**：不等 confirm 的持久消息，发布后马上 kill -9 节点，会不会丢？

```text
r2@vm killed / r2@vm up
  不等 confirm、发布后 0.3 s 才 kill：重启后 ['t8.cq4\t0']
r2@vm killed / r2@vm up
  不等 confirm、发布后 5 s 才 kill：重启后 ['t8.cq4\t1']
```

0.3 s 时消息还在 broker 进程内存的写缓冲里，没写进文件，进程一死就没了；5 s 后队列空闲、缓冲已经写进文件，重启后还在。这正是专题 3 说的"没有 confirm 等着时，写缓冲要等写满或队列空闲才写进文件"。

**结论**：持久的 classic 队列能扛**重启**，扛不住**宕机期间的使用**，也扛不住**磁盘损坏**。需要在节点宕机期间继续收发，用 quorum 队列。

### 1.3 节点宕机（2）：quorum 队列的消费者

**结论：quorum 队列的 leader 所在节点宕机时，连在别的节点上的消费者不会被取消，手里未确认的消息照常确认，之后继续收到新消息。**

**实测**：quorum 队列 `t8.qq` 的 leader 在 r2；消费者连在 r1 上，prefetch 5，手里拿着 5 条未确认的消息；然后 kill -9 r2。

```text
开始： ['t8.qq\tr2@vm\t[r2@vm, r1@vm, r3@vm]']
消费者（连在 r1）手里未确认： [(1, 1, False), (2, 2, False), (3, 3, False), (4, 4, False), (5, 5, False)]
r2@vm killed
leader 宕机 8 秒后： ['t8.qq\tr1@vm\t[r1@vm, r2@vm, r3@vm]\t[r1@vm, r3@vm]']
  消费者是否被取消： False | channel 是否开着： True
  把手里的 5 条逐条 ack 之后，消费者陆续收到 (delivery tag, seq, redelivered)： [(6, 6, False), (7, 7, False), (8, 8, False), (9, 9, False), (10, 10, False)]
  全部 ack 后： ['t8.qq\t0']
```

（括号里三个数依次是 delivery tag、读数序号、redelivered。新 leader 这次是 r1，另一次运行是 r3：谁先发起选举谁更可能当选。）

为什么消费者不受影响？从现象推断：消费者的登记、"哪些消息借给了谁"都是日志项（专题 7 的 1.3 节），新 leader 执行的是同一份日志，状态里同样有这个消费者和它手里的 5 条；消费者所在节点 r1 上的 channel 进程把后续的 ack 发给新 leader 即可。官方文档没有专门描述这个过程，以上是根据实验和 Raft 模型的推断。

**对比两种"宕机"**：

| 宕掉的是 | 消费者的连接 | 未确认的消息 |
|---|---|---|
| leader 所在节点，消费者连在别的节点 | 不受影响（本实验） | 还在消费者手里，照常确认 |
| 消费者连接所在的节点 | 断开，要重连（1.7） | broker 把它们退回队列，再投递时 redelivered=true（专题 5）→ 可能重复 |

### 1.4 元数据也要多数派：从 Mnesia 到 Khepri

**结论：元数据必须在所有节点上一致。3.x 的 Mnesia 在分区时两边都能改，合并时只能丢掉一边；4.3 起只用 Khepri，它基于 Raft，只有多数派一侧能改，少数派一侧改元数据会超时失败。**

**问题**：交换机、队列、绑定的定义要在每个节点上一样，否则同一条消息经不同节点发布，会被路由到不同的地方。节点之间连不上的时候，一边的修改传不到另一边。

**3.x 的做法（Mnesia）**：每个节点有一份完整拷贝，修改时同步给其他节点。分区时，两边都继续接受修改，于是两边的元数据各自变化；网络恢复后必须选一种**分区处理策略**收拾残局：

| 策略 | 做法 | 代价 |
|---|---|---|
| `ignore`（3.x 默认） | 什么都不做，由人处理 | 两边可能长期不一致 |
| `pause_minority` | 发现自己在少数派一侧的节点主动暂停 | 少数派一侧完全不可用；两边节点数相等时都会暂停 |
| `autoheal` | 选一边为准，另一边的节点重启 | 失败一侧在分区期间的修改全部丢弃 |

**4.x 的做法（Khepri）**：元数据的每次修改都是一条 Raft 日志项（专题 7 的同一套机制），写到多数派才算数。于是：

- 多数派一侧照常修改；少数派一侧的修改凑不齐多数派，超时失败；
- 网络恢复后，少数派照着多数派的日志补齐——不存在"两边冲突"，也就不需要分区处理策略。
- 代价：**少数派一侧不能声明队列、交换机、绑定**。客户端在少数派节点上启动、声明拓扑会失败。

**实测**：kill -9 r2、r3，只剩 r1（与分区时少数派一侧的处境相同）：

```text
r2@vm killed / r3@vm killed
只剩 r1：list_queues（读）用时 0.6s，返回码 0，输出前两行：['name\ttype', 'meter.readings.qq\tquorum']
只剩 r1：声明新队列出错（30.0s）：ConnectionClosedByBroker (541, "INTERNAL_ERROR - Could not declare queue 't8.new' in vhost '/' on node 'r1@vm' because the metadata store operation timed out")
r2@vm up
r2 回来（3 个节点里有 2 个，元数据存储恢复多数）
  list_queues 里有没有 t8.new： []
  只列 r1 本地的队列（--local）： ['t8.new']
  再次声明 t8.new：channel 被关闭 404 NOT_FOUND - failed to perform operation on queue 't8.new' in vhost '/' due to timeout（62.2s）
  rabbitmqctl delete_queue t8.new： Queue was successfully deleted with 0 ready messages
  删除后再声明：成功（0.00s）
r3@vm up
```

- **读照常**：`list_queues` 0.6 s 返回，用的是本地拷贝。
- **改失败**：声明队列 30 s 后超时，而且是**整个连接**被关闭（541 是连接级错误），同一连接上的其他 channel 也跟着没了。
- **陷阱**：多数派恢复后，那个超时的声明留下了一条"有记录、没有队列进程"的残留：集群范围的 `list_queues` 看不到它，只有 `--local` 能看到；再声明同名队列会卡约 62 s 后 404。`rabbitmqctl delete_queue` 删掉它之后，再声明立即成功。原因推测：超时的那次修改其实已经写进了元数据的 Raft 日志，多数派恢复后被提交了，但对应的队列进程没有启动。这是 4.4.1 上的实测现象，原因是推测。

**版本线**：Khepri 在 3.13 是实验功能 → 4.0 正式支持 → 4.2 起新建集群默认使用 → **4.3 起是唯一选择**，Mnesia 及其分区处理策略被移除；配置里写了 `cluster_partition_handling` 也会被忽略。

#### 1.4.1 回头看：集群里的 classic 队列，和单机 broker 上的队列有什么不同

**结论：存储和可用性上，它就像那个节点上的一台单机 broker——只有一个进程、一份数据、没有副本；但它的"定义"属于整个集群，任何节点都能访问它，所在节点宕机时别的节点上的客户端看到的也和单机不一样。**

讲完 1.1～1.4 之后，可以把集群里的 classic 队列和单机 broker 上的队列放在一起对比：

| | 单机 broker 上的队列 | 集群里的 classic 队列 |
|---|---|---|
| 消息存在哪 | 这台 broker | 只在队列所在的那个节点：一个 Erlang 进程、一份文件、没有副本（1.1）——**这一点和单机一样** |
| 节点宕机、磁盘损坏 | 队列不可用 / 消息丢失 | 一样：不可用 / 丢失，不会转移到别的节点（1.2） |
| 谁能用它 | 必须连到这台 broker | 连在任何节点上都能用：请求经节点间连接转给队列所在节点的进程（1.1） |
| 它的定义（名字、参数、绑定） | 只在本机 | 是元数据，每个节点一份；修改要元数据多数派（1.4）。只剩少数派时，哪怕在它所在的节点上声明，也会 30 s 后 541 |
| 所在节点宕机时，其他节点上的客户端看到什么 | 不存在"其他节点"，连接直接断开 | 定义还在、队列用不了：开 confirm 的发布收到 nack，不开 confirm 时消息直接没了，查询 / 消费约 64 s 后 404（1.2 实测） |
| 建在哪 | 只有一台 | 由放置策略决定：`x-queue-leader-locator`（或 policy 的 `queue-leader-locator`），默认 `client-local`——声明它的那条连接所在的节点；`balanced` 尽量分散（源码 `rabbit_queue_location.erl`，classic 与 quorum 共用这套规则） |

| 错误理解 | 正确理解 |
|---|---|
| 集群里的 classic 队列 = 某台单机 broker 上的队列 | 存储和可用性像单机；但它的定义依赖整个集群的元数据多数派，并且能从任何节点访问 |
| 节点宕机后，classic 队列会转移到别的节点继续用 | 不会转移，只能等那个节点回来；宕机期间要继续收发，用 quorum 队列 |
| 我在 r1 上启动的应用，队列一定在 r1 | 在声明它的那条连接所在的节点；应用连接被负载均衡到哪，队列就可能建在哪 |

### 1.5 网络分区：要可用还是要一致

**结论：分区发生时，一个系统只能在"两边都继续读写（可用）"和"所有节点看到的数据一致（一致）"之间选一个。4.3 起，RabbitMQ 对元数据和 quorum 队列选择一致；classic 队列只在它所在节点那一侧可用。**

这个取舍叫 **CAP**：网络分区（P）发生时，一致性（C）和可用性（A）不能兼得。

![网络分区：3.x 两边都能改，4.3 起只有多数派一侧能改](./images/t08-partition.svg)

把集群分成 {r1} 和 {r2, r3} 两块，各类对象的表现：

| 对象 | 多数派一侧 {r2, r3} | 少数派一侧 {r1} | 依据 |
|---|---|---|---|
| 元数据 | 照常读写 | 能读，改了超时失败 | 1.4 实测 |
| quorum 队列（成员 r1、r2、r3） | 选出 leader，照常收发 | 写入不提交，发布等不到 confirm | 专题 7 实测 |
| classic 队列（在 r1 上） | 访问不到 | r1 上的客户端可以用 | 推论：队列进程在 r1，另一侧连不过来 |

**对比已学的 Redis Sentinel**：Redis 主从是异步复制。分区时旧主如果落在少数派一侧，它还会继续接受写入；Sentinel 在多数派一侧选出新主后，旧主回来降为从，**分区期间写进旧主的数据就丢了**（除非用 `min-replicas-to-write` 让旧主在连不上从节点时拒绝写入）。quorum 队列在少数派一侧根本提交不了，所以不会出现"写进去了又丢掉"。

### 1.6 客户端怎么发现连接断了：TCP 与心跳

**结论：节点进程没了，操作系统会关闭连接，客户端立刻报错；节点卡住或网络静默中断时，TCP 什么都察觉不到，只能靠心跳超时。心跳设为 0 等于放弃检测。**

两类故障：

| 故障 | TCP 层面 | 客户端多久发现 |
|---|---|---|
| 节点进程被杀、机器重启 | 对方操作系统发出断开（RST / FIN） | 立刻（1.7 的实验里 0.03 s） |
| 节点卡住、虚拟机被暂停、网线断了、防火墙悄悄丢包 | 没有任何断开信号，连接"看起来还在" | 只能靠心跳超时 |

**心跳**：连接空闲时，双方定期发一个很小的心跳帧；任何数据都算"对方还活着"。规则（官方文档）：

- 双方协商一个超时值：取两边**较小的非 0 值**；只有两边都填 0 才关闭心跳。
- 空闲时每隔"超时 / 2"发一次；连续约 2 次没收到，就认为对方没了，关闭 TCP 连接。
- 服务端默认 60 s；官方建议 5～20 s。太大发现得慢，太小容易在负载高、GC 停顿时误判。

![心跳检测：4 s 时 18 s 发现，0 时一直发现不了](./images/t08-heartbeat.svg)

**实测**：客户端连在 r1，然后暂停 r1（kill -STOP），继续用这条连接：

```text
heartbeat = 4 秒：暂停 r1（kill -STOP）后继续用这条连接
   18.0s 后客户端判定连接断开：AMQPHeartbeatTimeout
heartbeat = 0（0 = 关闭心跳）：暂停 r1（kill -STOP）后继续用这条连接
   40 秒内没有发现连接已经没用了
```

为什么心跳 4 s 却要 18 s？看 pika 源码（`pika/heartbeat.py`）：它每隔"超时 + 5 s"（这里是 9 s）检查一次"这段时间里收到过数据没有"，一次没收到就断开。暂停刚发生时，第一次检查还能看到暂停前收到的数据，第二次检查才判定——所以在 9～18 s 之间，本次正好 18 s。别的客户端库检查方式不同，以各自文档为准。

心跳为 0 时，只能等到下一次写入失败，或者 TCP 自己的保活机制（默认不开启，开启了间隔也很长）。对消费者来说，这意味着它可能**永远**挂在一个已经没用的连接上，收不到任何消息，也不报错。

**心跳由谁来发**也要留意：pika 的 `BlockingConnection` 只在客户端代码调用它的时候才处理心跳，消费者回调里处理一条消息太久，心跳就发不出去，broker 会以为客户端死了而断开连接（pika 1.5 的弃用提示里也提到了这一点）。Java 客户端用单独的线程发心跳，不受业务处理时长影响。

### 1.7 客户端恢复：重连、重建、重发

**结论：恢复 = 换节点重连 → 重建 channel 设置 → 重建拓扑 → 重新订阅 → 生产者重发未确认的消息、消费者接收重新投递。恢复只保证"不丢"，重复要靠消费端幂等。**

![客户端恢复的七步](./images/t08-recovery.svg)

**实测**：生产者的地址列表是 [r1, r2, r3]，逐条等 confirm 发 60 条；第 20 条确认后 kill -9 它连着的 r1。

```text
[ 0.01s] 连上 r1
[ 0.54s] 第 20 条已确认，kill -9 当前连接的 r1
[ 0.57s] 连接断开（StreamLostError），第 21 条没收到 ack，换下一个节点
[ 1.58s] 连上 r2
队列： ['t8.rq\t60'] （发了 60 条）
r1@vm up
```

- kill 之后 0.03 s 就发现了（TCP 立刻断开）。
- 第 21 条没有 ack，重连后重发。队列里正好 60 条：这次第 21 条在断开前没进 broker，所以没有重复；如果它已经存进去、只是 ack 丢了，重发就会多出一条。
- 队列是 quorum 队列，r1 宕机不影响它（专题 7）。如果是建在 r1 上的 classic 队列，换到 r2 也用不了它（1.2）。

**每一步的要点**：

1. **换节点重连**：地址列表或负载均衡器都行。重试之间要**退避并加随机抖动**：几百个实例在同一秒断开，又在同一秒一起重连，会把刚恢复的节点再压垮（重连风暴）。这和已学 MQTT 的"断线重连退避加随机"是同一个道理。
2. **重建 channel 设置**：confirm 模式、prefetch 都是 channel 级的设置，新 channel 要重新打开。
3. **重建拓扑**：重新声明交换机、队列、绑定。持久的会在 broker 上留着，重新声明只是确认一下；**非持久、独占、自动删除的队列已经随旧连接没了**，里面的消息也没了。声明需要元数据多数派（1.4）。
4. **重新订阅**：delivery tag 在新 channel 上从 1 重新编号，旧 channel 的 tag 不能拿来 ack（专题 5）。
5. **生产者重发**：专题 4 的未确认表里的消息全部重发。客户端库不会替你做：Java 客户端文档明确写着，连接断开期间用 `basicPublish` 发的消息会丢失，要用 confirm 自己跟踪、重发。
6. **消费者收到重新投递**：旧连接上没 ack 的消息，broker 已经退回队列，再投时 redelivered=true（专题 5）。
7. **幂等**（专题 6）把 5、6 带来的重复挡住。

**自动恢复能替你做多少**：

| 客户端 | 自动做的 | 不做的 |
|---|---|---|
| Java 客户端（4.0 起默认开启） | 重连（默认每 5 s 重试）；恢复 channel 的 prefetch、confirm 模式；重新声明交换机、队列、绑定；恢复消费者 | 不重发断开期间和未确认的消息 |
| Spring AMQP | 关闭 Java 客户端的自动恢复，用自己的：监听容器按 `recovery-interval` 重启消费者，`RabbitAdmin` 重新声明拓扑 bean | 同样不替你重发；confirm 没回来时合成 nack，交给你的回调处理 |
| pika（本实验） | 不自动恢复 | 全部自己写（实验脚本就是一个最简单的写法） |

**连哪个节点**：

**结论：连接落到哪个节点，只由客户端这一侧决定（地址列表或负载均衡器）；RabbitMQ 集群不重定向连接，节点恢复后也不会把连接重新摊开。连上之后，消息从队列所在的地方来（classic 是它所在的节点，quorum 是 leader），和连接落在哪里无关。**

![连接落在哪个节点 ≠ 消息从哪个节点来](./images/t08-locality.svg)

决定连接落点的只有两种方式：

- **地址列表**：客户端自己轮着试。注意 Spring Boot 的 `address-shuffle-mode` 默认 `none`，所有实例都先连第一个地址，连接会集中在一个节点上——等于不知不觉都"指定"了第一个节点。想分散就设成 `random`。
- **负载均衡器**：客户端只配一个地址，由负载均衡器分发并做健康检查。注意负载均衡器自己的空闲超时：如果它比心跳间隔还短，会把空闲连接切断。

连上之后：

- classic 队列的消息只在它所在的节点；消费者连在别的节点上，每条消息都经节点间连接转过来。
- quorum 队列的投递由 leader 决定；消费者连在 follower 节点上，也不会从"本地副本"收消息，同样由 leader 那边转过来（专题 7 的 1.7.1 节是发布方向的同一回事）。

**能不能"指定节点"**：能，三种做法各有代价：

| 做法 | 效果 | 代价 |
|---|---|---|
| 地址列表只写这一个节点 | 一定连它 | 它宕机时连不上别的节点 |
| 把它排在地址列表第一、shuffle 设 `none` | 平时连它，宕机时往后试 | 所有实例挤在同一个节点上 |
| 按队列位置选节点（连 classic 队列所在节点或 quorum leader） | 省掉一次节点间转发 | quorum 的 leader 会因故障、rebalance 搬走；classic 队列所在节点宕机时换节点也没用 |

一般做法是用随机地址或负载均衡器把连接分散开，不按队列位置钉死：省下的一跳通常不如"连接分散、故障时能换节点"重要。

### 1.8 计划内停机：维护模式与滚动重启

**结论：升级或改配置要一个节点一个节点地做：先确认停掉它不会让 quorum 队列失去多数派，再用 drain 把连接和 leader 挪走，重启，等它追上，最后重新平衡 leader。**

![滚动重启的六步](./images/t08-drain.svg)

**实测**（3 个 quorum 队列都经 r1 声明，默认 `client-local`，leader 都在 r1）：

```text
drain 前： [['t8.d1', 'r1@vm'], ['t8.d0', 'r1@vm'], ['t8.d2', 'r1@vm']]
检查 r1 是否 quorum 关键： Node r1@vm reported no queues/streams with minimum quorum
rabbitmq-upgrade drain r1： ['Will put node r1@vm into maintenance mode. The node will no longer serve any client traffic!']
drain 后： [['t8.d1', 'r2@vm'], ['t8.d0', 'r2@vm'], ['t8.d2', 'r3@vm']]
drain 后连 r1：失败（不再接受客户端连接） AMQPConnectionError
rabbitmq-upgrade revive r1： ['Will put node r1@vm back into regular operating mode. The node will again serve client traffic and host primary queue replicas.']
revive 后（leader 不会自己搬回来）： [['t8.d1', 'r2@vm'], ['t8.d0', 'r2@vm'], ['t8.d2', 'r3@vm']]
rabbitmq-queues rebalance quorum 之后： [['t8.d1', 'r2@vm'], ['t8.d2', 'r3@vm'], ['t8.d0', 'r1@vm']]
```

要点（官方 Upgrade 文档）：

- **`check_if_node_is_quorum_critical`**：如果停掉这个节点会让某个 quorum 队列、stream 或内部组件失去多数派，它以非 0 退出并列出受影响的对象。r1 上虽然有 leader，但停掉它还剩 2/3，所以通过。
- **`drain`**：停止接受新的客户端连接、关闭已有的客户端连接（客户端应该重连到别的节点）、把 quorum 队列的 leader 移走并且不再参加选举、把节点标记为维护中。
- **重启会自动退出维护模式**；决定不重启了，才需要 `revive`。
- **leader 不会自己搬回来**：实测 revive 后仍全在 r2、r3。官方建议升级后执行 `rabbitmq-queues rebalance all`（本实验用的 `rebalance quorum` 只平衡 quorum 队列）。
- 维护模式只适合短时间（官方说大约 5～30 分钟）。3 节点集群里，升级过程中任何时刻都要有 2 个节点在线；自动化脚本可以用 `rabbitmq-upgrade await_online_quorum_plus_one` 在停机前等待。
- 客户端在 drain 时被断开，走 1.7 的恢复流程——这也是为什么"重连 + 重发 + 幂等"不是可选项：**每一次滚动升级都会触发它**。

### 1.9 串联图

![从集群复制到客户端恢复的因果链](./images/t08-chain.svg)

### 1.10 局限与适用边界

- **实验是单机 3 节点**：kill / 暂停进程模拟了宕机和卡死，但没有真实的网络分区（节点都活着、只是连不上）；1.5 节表格里多数派一侧的行为来自官方文档和专题 7 的实验，少数派一侧来自"只剩 r1"的实验。
- **超时数字随环境而变**：64 s、30 s、18 s 都是 4.4.1 默认配置、本机环境下的值，用来说明量级。
- **集群不跨数据中心**：节点之间需要低延迟、稳定的网络。跨机房的复制用 Federation、Shovel 或商业版的 Warm Standby Replication（速览 17）。
- **Spring 遇到 classic 队列 404 时的行为没有实测**（0.5 节）。
- **元数据残留的原因是推测**（1.4 节）；遇到"声明卡住后 404"，先用 `list_queues --local` 看有没有残留。

### 1.11 版本差异

| 版本 | 变化 |
|---|---|
| 3.x | 元数据存储是 Mnesia；分区处理策略 `ignore`（默认）、`pause_minority`、`autoheal`；镜像队列可用 |
| 3.13 | Khepri 作为实验功能出现 |
| 4.0 | 镜像队列移除；Khepri 正式支持 |
| 4.2 | 新建集群默认用 Khepri |
| **4.3** | **Khepri 成为唯一的元数据存储**，Mnesia 及其分区处理策略移除，`cluster_partition_handling` 被忽略 |
| 4.4 | 本篇实验所用版本 |

3.x 的分区处理策略只需要知道"它是什么、为什么被替代"：它们是在"两边都能改"的前提下，事后决定丢哪一边；Khepri 从源头上不让少数派改，就不需要事后收拾。

## 二、易混淆 / 易错点

| 易混淆点 | 说明 |
|---|---|
| 集群 ≠ 消息复制 | 集群只复制元数据；classic 队列的消息只在一个节点 |
| 持久的 classic 队列 ≠ 高可用 | 能扛重启，宕机期间整个队列不可用 |
| 宕机时发布"没报错" ≠ 成功 | 不开 confirm 时，classic 队列所在节点宕机，消息没了也没有任何信号 |
| 能连上节点 ≠ 能用队列 | 连在 r1 上，r2 上的 classic 队列照样不可用 |
| 集群里的 classic 队列 ≠ 完全等于单机 | 存储和可用性像单机；定义靠集群元数据（要多数派），且任何节点都能访问 |
| 连接落在哪 ≠ 消息从哪来 | 连接由客户端决定落点；消息来自 classic 队列所在节点或 quorum 的 leader |
| 集群 ≠ 连接负载均衡器 | 集群不重定向、不重新摊开连接；分散连接靠地址随机或负载均衡器 |
| 少数派 ≠ 完全不可用 | 能读元数据；不能改元数据，quorum 队列不提交 |
| 541 ≠ channel 错误 | 541 关闭的是整个连接，其他 channel 一起断 |
| kill -9 ≠ 卡死 | 前者 TCP 立刻断开；后者只能靠心跳超时 |
| 心跳 0 ≠ "更省资源的长连接" | 等于放弃检测死连接，消费者可能永远挂在死连接上 |
| 心跳 4 s ≠ 4 s 发现 | 实测 18 s；具体多久取决于客户端库的检查方式 |
| 自动恢复 ≠ 自动重发 | 客户端库只恢复连接和拓扑，未确认的消息要自己重发 |
| drain ≠ 关机 | drain 只是挪走连接和 leader；之后还要重启，重启后自动退出维护模式 |
| 重启完成 ≠ leader 均衡 | leader 不会自己搬回来，要 rebalance |
| Spring 的 Boot 默认 ≠ Spring AMQP 默认 | 地址选择：Boot 属性默认 `none`，`CachingConnectionFactory` 自身默认随机 |

## 三、诊断实践

### 3.1 实验汇总（云端 4.4.1，单机 3 节点集群）

1. 元数据复制：r1 上声明，r3 上可见；classic 队列只在 r1（1.1 节）。
2. classic 队列所在节点宕机：nack / 无信号 / 64 s 后 404 / 恢复后数据还在（1.2 节）。
3. 不等 confirm 发布后马上 kill：写缓冲里的消息丢失（1.2 节，对照专题 3）。
4. quorum 队列 leader 宕机：消费者不受影响（1.3 节）。
5. 只剩少数派：读元数据照常，声明队列 30 s 后 541；恢复后的残留与清理（1.4 节）。
6. 心跳 4 s 与 0：18 s 发现 / 40 s 未发现（1.6 节）。
7. 地址列表重连 + 重发未确认的消息（1.7 节）。
8. 维护模式：drain、revive、rebalance（1.8 节）。

### 3.2 出问题时看哪里

常用命令：

```bash
rabbitmqctl cluster_status                                   # 有哪些节点、哪些在运行、有没有节点在维护模式
rabbitmqctl list_queues name type leader members online state # 队列在哪、成员是否齐全
rabbitmqctl list_queues --local name                         # 只列本节点的队列（排查残留记录）
rabbitmqctl list_connections name peer_host timeout          # 连接分布在哪些节点、协商的心跳值
rabbitmq-diagnostics check_if_node_is_quorum_critical         # 停机前检查
rabbitmq-upgrade drain / revive                              # 维护模式
rabbitmq-queues rebalance all                                # 重新平衡 leader
```

| 现象 | 先看什么 | 可能原因 |
|---|---|---|
| 某个队列突然发布全是 nack | `list_queues name type leader`：它是不是 classic、在哪个节点；该节点是否在运行 | classic 队列所在节点宕机 |
| 声明队列卡一分钟后 404 | 队列所在节点是否在运行；`list_queues --local` 有没有残留记录 | 所在节点宕机；或元数据残留（1.4） |
| 连接被关闭，错误码 541，提到 metadata store | `cluster_status`：在线节点是否过半 | 元数据存储失去多数派（少数派一侧） |
| 消费者"还连着"却很久收不到消息 | 协商的心跳值（`list_connections ... timeout`）；broker 那边还有没有这个连接 | 心跳为 0 或太大，连接早已失效 |
| 节点恢复后连接都挤在一个节点 | `list_connections` 的分布；客户端的地址选择方式 | Boot 默认 `none`；只配了一个地址 |
| 滚动升级后某个节点特别忙 | `list_queues name leader` 的分布 | leader 没有 rebalance |
| 节点刚恢复，大量重复消息 | 生产者重发日志、消费者 redelivered 比例 | 断线重发 + 重新投递，是正常现象；检查幂等是否生效 |
| 重启时所有实例同时报连接错误、节点负载飙升 | 客户端重连间隔是否有退避和随机抖动 | 重连风暴 |

### 3.3 本地复现

与专题 7 用同一个容器（步骤见专题 7 的 3.3 节），进入容器后：

```bash
./cluster.sh form            # 已经起过就不用再起
python3 t08.py meta          # 也可以：classic_down / classic_noconfirm / buffer / qq_consumer / khepri / heartbeat / reconnect / drain
```

脚本：<a href="/xbb-notes/rabbitmq/cluster.sh" target="_blank">cluster.sh</a>、<a href="/xbb-notes/rabbitmq/t08.py" target="_blank">t08.py</a>（会删除并重建同名测试队列；会 kill、暂停、重启容器里的节点）。`classic_down` 和 `khepri` 各要等几次一分钟左右的超时，整体需要几分钟。

## 四、与其他章节的关联

| 专题 | 关联 |
|---|---|
| 专题 3 持久化 | classic 队列只防重启；不等 confirm 的消息可能还在写缓冲里（本篇 1.2 再次验证） |
| 专题 4 生产确认 | 节点宕机时的 nack、断线时没回来的 confirm、未确认表与重发 |
| 专题 5 消费确认 | 连接断开后未确认的消息退回队列、redelivered；delivery tag 按 channel 编号 |
| 专题 6 幂等 | 故障切换、重连重发、重新投递都是重复的来源 |
| 专题 7 quorum 队列 | 本篇的 Khepri 用的是同一套 Raft 机制；quorum 队列在节点宕机时继续服务 |
| 专题 12 综合 | 故障演练：kill leader 节点、滚动重启 |
| 速览 15 部署与升级 | 集群的组建方式、feature flags、升级路径 |
| 速览 16 监控 | 节点、连接、leader 分布的监控项 |
| 速览 17 跨集群 | Federation、Shovel、跨数据中心容灾 |
| 已学 Redis | Sentinel / Cluster 的故障转移：异步复制下旧主的写入会丢；quorum 队列少数派一侧不提交 |
| 已学 MQTT | 断线重连的退避加随机、会话恢复后的重发与去重 |

## 五、复习 checklist

- [ ] 能说出集群里哪些东西复制到所有节点、哪些只在一个节点、哪些在成员之间复制
- [ ] 能说出 classic 队列所在节点宕机时，开 / 不开 confirm 的发布、声明、消费各自的表现
- [ ] 能解释为什么 quorum 队列 leader 宕机时，连在别的节点上的消费者不受影响
- [ ] 能说出 Mnesia 的三种分区处理策略各自的代价，以及 Khepri 为什么不需要它们
- [ ] 知道少数派一侧能做什么、不能做什么，以及 541 为什么会断掉整个连接
- [ ] 能用 CAP 说明 RabbitMQ 4.3 在分区时的选择，并和 Redis Sentinel 对比
- [ ] 能区分"进程没了"和"进程卡住"两类故障的发现方式
- [ ] 能说出心跳的协商规则，以及为什么心跳 4 s 实测 18 s 才发现
- [ ] 能按顺序说出客户端恢复的七步，并指出哪一步会带来重复
- [ ] 知道 Java 客户端、Spring AMQP 的自动恢复各管什么、不管什么
- [ ] 知道 Spring Boot 的 `address-shuffle-mode` 默认值带来的问题
- [ ] 能说出集群里的 classic 队列和单机 broker 上的队列哪里一样、哪里不一样
- [ ] 能说出谁决定连接落在哪个节点，以及连接位置和消息来源的关系
- [ ] 能说出滚动重启的六步，以及为什么最后要 rebalance

> 依据：官方文档（4.4）Clustering、Khepri、Network Partitions（4.x 与 3.13 两版）、Heartbeats、Upgrade（维护模式、重新平衡）、Java Client API Guide（自动恢复）；Spring AMQP 参考文档 Connection and Resource Management、Message Listener Container Configuration；Spring Integration 文档 Outbound Endpoints（channel 关闭时合成 nack）；Spring Boot 属性表；pika 1.5.0 源码 `pika/heartbeat.py`；其余为云端 4.4.1 实测。
