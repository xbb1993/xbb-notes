# 复制：ISR、高水位与 leader 选举

专题 3 留下了一个悬念：Kafka 写入时不逐条刷盘（fsync），数据先停在操作系统的页缓存里，那机器断电时靠什么不丢？答案是复制：同一个分区在多台 broker 上各有一份，只要不是所有副本同时出事，数据就还在。这一篇讲复制怎么工作，"写成功"到底意味着什么，以及负责读写的那份副本（下文叫 leader）宕机时谁来接替、接替时会不会丢数据。它对应吞吐来源的第 ④ 条"不逐条刷盘、靠复制保安全"，也是可靠性的主体。

文中"实测"来自云端 Kafka 4.4.0，1 个控制器 + 3 个 broker 跑在同一台 2 核机器上，用 `kill -9`、暂停进程（SIGSTOP）模拟宕机和卡顿；每个实验跑一次，时间数字看量级。程序见 <a href="/xbb-notes/kafka/ReplExp.java" target="_blank">ReplExp.java</a> 和 <a href="/xbb-notes/kafka/t11.sh" target="_blank">t11.sh</a>；副本状态的变化可以在 <a href="/xbb-notes/kafka-t11-replication.html" target="_blank">动画</a> 里逐步回放。

## 先放下三个直觉

**直觉一：生产者设 `acks=all`，就是"写到所有副本才确认"。** `acks` 是生产者的确认级别（专题 4），`all` 等的其实是"当前 ISR 里的所有副本"。ISR（in-sync replicas，同步副本集合）是此刻跟得上 leader 的那些副本，它会随故障缩小，最坏缩到只剩 leader 自己——这时 `acks=all` 和只等 leader 写入的 `acks=1` 没有区别。真正给出"至少几份"下限的是另一个参数 `min.insync.replicas`（最少同步副本数）。

**直觉二：生产者没收到确认，就说明没写进去。** 实测里有 1103 条记录在生产者那边超时报错，事后却都好好地躺在主题里。确认丢在路上、超时时间到了，都会出现这种情况。"没确认"只意味着"不知道"，重试时就可能写出重复（下一篇的主题）。

**直觉三：复制和 Raft 差不多，过半副本写到就算成功。** Raft 是一种多数派共识协议，很多分布式系统用它复制数据。Kafka 的数据复制不是多数派投票。3 个副本时，Raft 要 2 份才算成功、只能容忍 1 个故障；Kafka 可以配置成 1 份、2 份或 3 份才算成功，规则由 ISR 决定。RabbitMQ 的仲裁队列走的是 Raft 加刷盘，两者的取舍不同，文末再对比。

## 前提：副本、leader 与拉取

创建主题时指定**副本数**（replication factor），每个分区就在这么多台 broker 上各有一份**副本**。其中一个是 **leader**，所有读写请求都由它处理；其余是 **follower**，它们像消费者一样不断向 leader 发拉取请求，把新数据追加到自己的日志里。谁是 leader 由集群的控制器决定并记录在元数据里（控制器本身在速览 14 讲）。

每个副本的日志末端位置叫 **LEO**（log end offset，下一条要写的偏移量）。leader 从 follower 的拉取请求里知道每个 follower 拉到了哪里。

用电表场景的一个分区来走：`meter.readings` 的分区 0 有 3 个副本，在 broker 1、2、3 上，leader 是 broker 1。

## 推导一：等谁写到才算数

一条读数写进 leader，什么时候能告诉生产者"成功了"？

最朴素的答案是"所有副本都写到"。问题在于：只要有一个副本所在的 broker 宕机或卡住，所有写入都要一直等下去。实测：持续以 `acks=all` 写入时 `kill -9` 掉 broker 3，接下来约 10 秒里一条确认都没有，正在途中的 1103 条记录在生产者那边超时。

所以"所有副本"必须是一个会变的集合：把跟得上的副本放进去，跟不上的踢出去。这个集合就是开头提到的 **ISR**。一个 follower 在两种情况下被移出 ISR：

- 它所在的 broker 和控制器失去联系：broker 每 2 秒向控制器发一次心跳，超过 broker 会话超时 `broker.session.timeout.ms`（默认 9 秒）没有心跳，控制器把它标记为失效，并把它从所有分区的 ISR 中移除。上面那 10 秒的停顿正是这段等待。
- 它还活着，但持续追不上 leader：超过副本最大落后时间 `replica.lag.time.max.ms`（默认 30 秒）没有追到 leader 的末尾，由 leader 申请把它移出。

follower 重新追上 leader 后，会被加回 ISR。实测里被 kill 的 broker 重启后十几秒就回到了 ISR。

ISR 的变化由控制器记录在元数据里，`kafka-topics.sh --describe` 能看到每个分区当前的 Leader 和 Isr 列。

## 推导二：消费者能读到哪里——高水位

有了 ISR，就能定义"已提交"：一条记录被 ISR 中所有副本都写到了，才算**已提交**。已提交的边界叫**高水位**（high watermark，HW），等于 ISR 中各副本 LEO 的最小值。消费者只能读到高水位之前的记录。

为什么要拦住消费者？设想 leader 上有一条记录，只有它自己有。消费者读走了，接着 leader 宕机，新 leader 没有这条——消费者看到了一条"不存在"的数据，下游据此算出的结果再也对不上。高水位保证消费者读到的东西在 leader 切换之后依然存在。

注意区分"写进 leader"和"已提交"，它们在实测里能差出好几秒。暂停 broker 3 的进程（模拟卡顿，而不是宕机），生产者用 `acks=1` 持续写：生产者每秒照常收到 200 条确认，但高水位停在 1391 不动，持续约 9 秒；直到 broker 3 因心跳超时被移出 ISR，高水位一下子跳到 3331。这 9 秒里，已经"确认成功"的数据对消费者是不可见的。

![副本的 LEO、高水位，以及 acks 与 min.insync.replicas 的组合](./images/t11-isr-hw-acks.svg)

## 推导三：acks 和 min.insync.replicas

生产者的 `acks`（专题 4 讲过默认值）决定在哪一刻收到确认：

- `acks=1`：写进 leader 的日志就确认。
- `acks=all`：等到这条记录被 ISR 里所有副本写到，也就是已提交，才确认。

`acks=all` 的承诺随 ISR 缩小而变弱：ISR 只剩 leader 时，它等于 `acks=1`。为此主题（或 broker）上有 `min.insync.replicas`（默认 1）：ISR 小于这个数时，`acks=all` 的写入直接被拒绝（错误 `NotEnoughReplicas`，副本不足），宁可不可写，也不在副本不足时假装安全。这个数包括 leader 自己。

`acks` 只有 0、1、all 三个取值，没有"等几份"这样的数字，份数交给了主题上的 `min.insync.replicas`。这样分工有两个好处：数据至少要几份才算安全是主题的属性，不该由每个生产者各自声明；`acks=all` 跟着 ISR 自动伸缩，坏一台照常写，`min.insync.replicas` 给这种伸缩设了下限，ISR 低于它时 broker 立即拒绝，生产者不必等到超时才知道写不进去。

实测（3 副本、`min.insync.replicas=2`）：kill broker 3 后，停顿 10 秒，ISR 缩为 {1, 2}，写入恢复；再 kill broker 2，ISR 只剩 {1}，此后一条写入都不再确认，生产者的请求不断重试，直到超时；把两台 broker 拉起来，十几秒后它们回到 ISR，写入恢复。事后核对：所有收到确认的记录一条不少。

4.x 在这里还多了一条规则（出自 KIP-966，KIP 是 Kafka 改进提案的编号；4.1 起新集群默认启用）：ISR 小于 `min.insync.replicas` 时，高水位不再前进——不论数据是用什么 `acks` 写进来的。实测：`min.insync.replicas=2`、ISR 只剩 leader，用 `acks=1` 写入 800 条全部收到确认，高水位却始终是 0；启动一个 follower、ISR 恢复到 2 后，高水位才变成 800。所以在 4.x 里，`min.insync.replicas` 同时是"可见"的门槛，`acks=1` 也绕不过去。

于是常用的组合是：副本数 3、`min.insync.replicas=2`、`acks=all`。它容忍 1 台 broker 故障仍可写；2 台故障时停写但不丢已确认的数据。副本数 3 而 `min.insync.replicas=3` 则是任何一台故障都停写，很少这样配；副本数 2 时，`min.insync.replicas=2` 让任何一台故障都停写，`=1` 又回到单份，这也是生产上一般用 3 副本的原因。

## 推导四：leader 宕机，谁来接替

leader 宕机时，控制器要从剩下的副本里选一个新 leader。默认只从 ISR 里选，叫 clean（干净）选举。规则很简单：按分区的副本列表（`--describe` 里的 Replicas 列）的顺序，选第一个还活着、并且在 ISR 里的副本。它不比较哪个副本的数据更新。

不比较也不会丢已提交的数据：已提交的定义就是 ISR 里所有副本都写到了，所以 ISR 的每个成员都有全部已提交数据，选谁都一样安全。这和 Raft 不同：Raft 只要多数派写到就算提交，少数派可能缺数据，所以选举时必须比较日志，只投给日志至少和自己一样新的候选者。Kafka 的承诺只到"不丢已提交的数据"为止，高水位之后的那一段，新 leader 有没有全看运气。

实测（3 副本，leader 是 broker 1）：把 broker 2 暂停 3 秒，它还在 ISR 里但没跟上，期间用 `acks=1` 写入的数据只有 broker 3 拿到；然后 kill leader。副本列表是 1,2,3 时，控制器选了排在前面的 broker 2，broker 3 随后按它截断，已确认的 3010 条全部丢失；副本列表换成 1,3,2 重做一遍，选中的是 broker 3，一条不丢。

副本列表的第一个副本叫首选 leader。broker 默认会定期检查（`auto.leader.rebalance.enable=true`，每 300 秒一次），把 leader 迁回首选副本，让各台 broker 上的 leader 数量均衡。所以副本列表的顺序既决定平时谁是 leader，也决定故障时谁先接替。

这也说明"已确认"不等于"已提交"：`acks=1` 的记录在 leader 上一写进去就确认了，如果 follower 还没来得及拉，leader 就宕机，这些记录不会出现在新 leader 上。

实测：持续以每秒 1000 条写入，先暂停两个 follower 3 秒（它们仍在 ISR 里，因为心跳超时要 9 秒），再 `kill -9` leader、恢复两个 follower。`acks=1` 时，生产者收到确认的 18,878 条里有 3004 条不在主题里，正好是 follower 落后的那 3 秒；`acks=all` 时，确认的 16,687 条一条不少，另有 5 条没确认却写进去了。没有人为制造落后时，`acks=1` 在 leader 被 kill 时一条也没丢——同一台机器上的 follower 几乎实时跟上——这说明 `acks=1` 的丢失窗口平时很小，但一遇到网络抖动、磁盘慢、GC（垃圾回收）停顿就会变大，而且无从察觉。

**新 leader 上任后，其他副本怎么对齐。** 每次换 leader，分区的 **leader epoch**（leader 任期号）加 1，每个副本都记录了每个任期从哪个偏移量开始。旧 leader 或落后的 follower 回来时，先问新 leader"我最后那个任期在你那里结束于哪里"，从这个分歧点截断自己多出来的部分，再重新拉取。这保证所有副本最终和 leader 一致，代价是旧 leader 上那些"只有它有"的记录被丢弃。

**ISR 里一个都不剩时。** 假设 3 个副本都宕机，只有一个不在 ISR 里的副本先回来。默认（`unclean.leader.election.enable=false`）不让它当 leader，分区一直没有 leader，不可读写，等到 ISR 里的副本回来。打开这个开关，就允许它当 leader（**unclean 选举**），用丢数据换可用性。

实测（3 副本、`min.insync.replicas=1`）：先写 1000 条（3 个副本都有），停掉 broker 2、3，再写 1000 条（只有 broker 1 有，`min.insync.replicas=1` 照常确认），再停掉 broker 1，只启动落后的 broker 3：分区没有 leader。在主题上打开 unclean 选举后，控制器没有立刻选它（实测 24 秒后才发生，恰好在另外两台 broker 重新启动的时候；触发时机文档没写清，这里只记录现象），选出 broker 3 为 leader；broker 1 回来后日志里出现 `Truncating ... to offset 1000 below high watermark 1460`，后写的 1000 条已确认数据全部消失。

## ELR：最后一个副本靠不住时

上面那个场景还藏着一个问题，与 Kafka 不刷盘有关。设想 `min.insync.replicas=2`，ISR 从 {1,2,3} 一路缩到只剩 {1}（broker 2、3 先后宕机），最后 broker 1 也宕机。旧规则下，ISR 里永远保留最后一个成员，只有 broker 1 能当 leader。可如果 broker 1 是断电宕机，页缓存里没刷盘的数据就丢了；它回来当 leader，就带着一段缺失的日志，其他副本再跟它对齐、截断——已提交的数据从所有副本上消失。

4.x 的 **ELR**（eligible leader replicas，可当选 leader 的副本，KIP-966；4.0 引入，4.1 起新集群默认启用）补上了这一点。它基于一个观察：ISR 缩到小于 `min.insync.replicas` 之后，`acks=all` 的写入都被拒绝，高水位也不前进，所以在这之后被移出 ISR 的副本，手里仍然有全部已提交数据。控制器把它们记在 ELR 里；ISR 空了时，优先从 ELR 里选 leader。另一方面，一个 broker 如果是非正常关闭（被 `kill -9`、断电）后重新注册，控制器会把它从 ELR 移除——它的页缓存可能丢了。

两次实测对比了这两条规则：

- 正常关闭（发送 SIGTERM 信号，broker 会先刷盘、迁走 leader 再退出）：依次关掉 broker 3、2，此时 ISR={1}、ELR={2}；再关掉 broker 1，只启动 broker 2，它直接当选 leader，核对数据一条不少。不过 ISR 只有 {2}，仍小于 2，写入照旧被拒绝，要等第二个副本回来。
- `kill -9`：同样的顺序，broker 2 被 kill 后重新注册时就被移出了 ELR，分区停在没有 leader 的状态，直到 broker 1 回来。

`kafka-topics.sh --describe` 在 4.x 里多了 Elr 和 LastKnownElr 两列，就是这里的状态。

## 和 RabbitMQ 仲裁队列对比

RabbitMQ 的仲裁队列用 Raft：多数派副本写到并刷盘后才确认，3 副本容忍 1 个故障，5 副本容忍 2 个。Kafka 的复制有三点不同：

- **不靠刷盘，靠多份内存加异步刷盘。** 只要不是 ISR 所有副本同时断电，已提交的数据就在。这是吞吐来源 ④ 的代价：同时断电（同一机房掉电）的风险要靠跨机架、跨可用区放副本来降低（`broker.rack` 让副本分散到不同机架）。确实需要逐条刷盘时，主题上有 `flush.messages`、`flush.ms`（每写多少条、每隔多少毫秒强制刷盘一次），但会大幅降低吞吐，很少使用。
- **成功的门槛可调。** Kafka 用 `acks` 和 `min.insync.replicas` 在"3 份都写到""至少 2 份""1 份就行"之间选择；Raft 固定是多数派。
- **容忍的故障数。** 3 副本、`min.insync.replicas=2` 时，Kafka 和 Raft 一样容忍 1 台故障仍可写；但 ISR 规则下，即使只剩 1 个副本，已提交的数据也仍在，读可以继续。

另外要分清：Kafka 的**元数据**复制用的就是 Raft（KRaft，即 Kafka 自己基于 Raft 的元数据管理，速览 14），只是**数据**复制用 ISR。

## 观察与诊断

日常要盯的是三类分区：

- **副本不足**（under-replicated）：ISR 比副本数少。`kafka-topics.sh --describe --under-replicated-partitions`，指标 `kafka.server:type=ReplicaManager,name=UnderReplicatedPartitions`。偶尔出现可能是 broker 重启；持续存在说明某台 broker 跟不上（磁盘、网络、GC）。
- **低于最少同步副本数**（under-min-isr，ISR 小于 `min.insync.replicas`）：这些分区已经不接受 `acks=all` 写入。`--under-min-isr-partitions`，指标 `UnderMinIsrPartitionCount`；`--at-min-isr-partitions` 是"再坏一台就停写"的预警。
- **不可用**（没有 leader）：`--unavailable-partitions`，控制器指标 `OfflinePartitionsCount`。

ISR 频繁地缩小又扩大（指标 `IsrShrinksPerSec`、`IsrExpandsPerSec`），通常是某台 broker 时快时慢；生产者那边对应的现象是 `acks=all` 的延迟周期性飙高。出过 leader 切换的分区，到 broker 日志里搜 `Truncating`，"below high watermark" 字样意味着丢过已提交的数据，几乎只在 unclean 选举后出现。
