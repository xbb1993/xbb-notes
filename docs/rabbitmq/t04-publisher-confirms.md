# 生产端可靠：publisher confirm、事务与重发

> **在主线里的位置**：核心模块二第二篇，处理八个丢失点中的 **② 消息在网络上，连接断了**。专题 3 说明了消息在 broker 里什么时候写进文件、什么时候才真正到磁盘；本篇回答：生产者怎么知道"broker 已经收好了"，没收到回音时该怎么办。
> **前置**：专题 2（交换机、队列、mandatory 退回、备用交换机，1.11 节简单提过 channel）、专题 3（persistent、durable、写缓冲、写进文件与 fsync 的区别）。本篇新出现的概念都在本篇定义。
> **修订（2026-12-04）**：初版把"持久消息进 durable classic 队列"的 ack 时机写成了"fsync 之后"，有误。正确说法是"写进文件（交给操作系统）之后"，classic 队列回 ack 前不做 fsync（专题 3 的 1.9 节）。本版已更正 1.5、1.7 节和相关图。
> **读法**：先读第〇节"先看模型"，把角色和结论看清楚，再读正文的推导和实测。
> **版本**：基线 4.4.x；实验为**云端 4.4.1 实测**（pika 1.5.0，Python 客户端）；依据见文末。
> **说明**：本笔记公开发布，名称与数据均为虚构。

## 〇、先看模型（读正文之前）

### 0.1 例子里的角色

| 例子里的叫法 | 在消息系统里的角色 | 是谁的东西 |
|---|---|---|
| **网关** | **生产者**：发消息的一方 | 我们自己写的业务服务（从电表收读数再发给 RabbitMQ），不是 RabbitMQ 的组件，也不是 API 网关 |
| **receiver** | **消费者**：收消息的一方 | 我们自己写的业务服务；本篇只在讲"重复"时出现 |
| **broker** | RabbitMQ 服务端 | 交换机、队列、确认都由它处理 |

正文讲机制时一律说"生产者""broker"。本篇几乎只发生在生产者和 broker 之间。

### 0.2 本篇的概念：一句话 + 在哪一侧 + 谁来写

| 概念 | 一句话 | 在哪一侧 | 谁创建 / 谁维护 |
|---|---|---|---|
| **connection**（连接） | 生产者和 broker 之间的一条 TCP 连接 | 两端之间 | 生产者打开，长期复用 |
| **channel**（通道） | 一条连接里的一条逻辑通道；发布、确认都在某个 channel 上进行 | 连接内部 | 生产者在连接上打开，一个线程用一个 |
| **confirm 模式**（publisher confirm） | 在一个 channel 上打开后，broker 对这个 channel 上发布的每一条消息都给一个结果 | 按 channel | 生产者发 `confirm.select` 开启 |
| **ack / nack**（发布确认） | broker 给生产者的结果：ack = 这条我负责了；nack = 这条没被接收 | broker → 生产者 | broker 发出 |
| **delivery tag**（编号） | 这个 channel 开启 confirm 后发布的第几条，从 1 开始；ack / nack 用它指明是哪条 | 按 channel | 双方各自数，数出来一样 |
| **multiple** | ack / nack 上的标志：为真表示"到这个编号为止的全部" | broker → 生产者 | broker 决定 |
| **未确认表** | 生产者自己记的"已发出、还没收到结果"的消息 | 生产者内存（或库） | 生产者自己维护，RabbitMQ 不管 |
| **事务**（`tx.select` / `tx.commit`） | 另一种确认方式：一批消息提交后，broker 回一个 commit-ok | 按 channel | 生产者开启 |
| **重发** | 等不到结果时把消息再发一遍 | 生产者 | 生产者决定；会带来重复（专题 6） |

两个已学概念会再次出现：**mandatory / basic.return**（专题 2：路由不到时退回）、**写进文件与 fsync**（专题 3：write 之后数据先在操作系统缓存里，fsync 才强制写到磁盘；classic 队列回 confirm 前不做 fsync）。

### 0.3 一张图：生产者怎么知道"broker 收好了"

![生产者、连接、channel 与 broker 之间的发布和确认](./images/t04-model.svg)

### 0.4 先给结论

| 问题 | 结论 | 正文 |
|---|---|---|
| 发布调用成功返回，消息就到了吗？ | 不一定。它只表示写进了本机的发送缓冲，broker 收没收到不知道 | 1.1 |
| 怎么知道 broker 收好了？ | 在 channel 上开 confirm 模式，等 broker 的 ack | 1.4 |
| broker 什么时候回 ack？ | 所有目标队列都接收之后；持久消息进 durable classic 队列要等写进文件（不 fsync），quorum 队列要等多数副本 fsync | 1.5 |
| 逐条等太慢怎么办？ | 批量等或异步回调；实测异步比逐条快 11 倍以上 | 1.6、1.7 |
| 一直等不到 ack 怎么办？ | 当成没送到，重连后重发；代价是可能重复 | 1.8 |
| 事务呢？ | 能用，但只是"一批一确认"，逐条提交和逐条等确认一样慢 | 1.3 |

### 0.5 对照 Spring 写法

| 本篇机制 | Spring AMQP / Spring Boot 里的对应 |
|---|---|
| 连接与 channel | `CachingConnectionFactory` 默认共用一条连接，channel 从缓存里取用 |
| 不开 confirm（发完不管） | 只写了连接信息、没配下面两项时就是这种：`convertAndSend` 返回不代表 broker 收到了 |
| 开 confirm、异步回调 | `spring.rabbitmq.publisher-confirm-type: correlated`，再给 `RabbitTemplate` 设 `ConfirmCallback`；回调参数 `(CorrelationData, ack, cause)`，`CorrelationData` 的 id 就是你的"未确认表"的键 |
| 开 confirm、同步等 | `publisher-confirm-type: simple`，在 `template.invoke(...)` 里发完调用 `waitForConfirmsOrDie(超时)` |
| mandatory 退回（专题 2） | `spring.rabbitmq.publisher-returns: true` + `spring.rabbitmq.template.mandatory: true`，再设 `ReturnsCallback` |
| 连接关闭时还没确认的消息 | Spring 会以 nack 回调通知，`cause` 里带原因（broker 发的 nack 不带原因） |

### 0.6 正文怎么展开

1.1 问题 → 1.2 先补 connection 与 channel → 1.3 朴素方案：事务 → 1.4 confirm 的编号与批量确认 → 1.5 broker 什么时候回 ack / nack → 1.6 三种等待方式 → 1.7 确认延迟 → 1.8 等不到结果：重发与重复 → 1.9 生产端完整做法 → 1.10 串联图 → 1.11 局限 → 1.12 版本差异。

## 一、核心概念

### 1.1 问题：网关发出去的读数，broker 收到了吗

**结论：发布调用返回，只说明数据写进了本机；要知道 broker 有没有收好，必须让 broker 回话。**

网关调用一次发布（`basic.publish`），客户端库把这条消息编码后写进 TCP 连接的发送缓冲，调用就返回了。之后还有很多环节可能出事：

- 数据还在本机或网络里，连接断了；
- broker 收到了，但路由不到任何队列（专题 2 的丢失点 ③）；
- 进了队列，但还在 broker 进程内存里、没写进文件，broker 崩溃（专题 3 的丢失点 ④）。

官方 Publishers 文档原话：客户端把消息写进 socket 后，"不能假定消息已经到达服务端"。AMQP 0-9-1 的 `basic.publish` 本身**没有任何回应**——broker 收好了不说，丢了也不说。这就是丢失点 ②：**网关不知道哪些读数需要重发**。

朴素想法是"网关发完等一会儿，没报错就算成功"，但"没报错"什么也证明不了。我们需要 broker 对每条消息给一个明确结果。要讲清这个结果怎么回来，先得补上消息走的"路"：connection 和 channel。

### 1.2 先补上 connection 与 channel

**结论：一条 TCP 连接里可以开很多 channel；发布、确认、错误都以 channel 为单位，只有严重错误才会关掉整条连接。**

**从问题推出来**：网关有多个线程同时发读数。

- 朴素方案一：每个线程开一条 TCP 连接。连接建立要握手、认证，broker 要为每条连接分配资源，线程一多就是成百上千条连接。
- 朴素方案二：所有线程共用一条连接，直接往里写。帧会交错，broker 分不清哪个响应属于谁；官方文档也明确说，客户端库不支持在一个 channel 上并发发布。

折中：**一条连接里开多条逻辑通道，每帧数据都带上通道编号**。这就是 channel。

![一条连接里的多个 channel，以及两类错误的影响范围](./images/t04-conn.svg)

channel 的四要素：

| 要素 | 内容 |
|---|---|
| 归属与生命周期 | 属于某一条连接；连接打开后由客户端打开，用完关闭；连接关闭时，它上面的所有 channel 一起关闭；也会被 broker 因协议错误关闭 |
| 数据来源 | channel 编号由客户端在打开时分配（实测第一、二个分别是 1、2）；每个 channel 有自己的状态：是否开了 confirm、发了几条、prefetch（专题 5） |
| 操作主体与对象 | 生产者在某个 channel 上发布；broker 按帧里的 channel 编号区分；确认结果也回到同一个 channel |
| 与相邻概念 | 连接负责网络与认证，channel 负责"一次会话"；后面的 confirm、事务、消费确认都按 channel 计 |

**两类错误，影响范围不同**（官方 Channels 文档 + 实验 1）：

- **channel 级错误**：406（声明参数和已有的不一致）、403（没有权限）、404（交换机或队列不存在）、405（独占队列被别的连接访问）。broker 只关这一个 channel，同一连接上的其他 channel 照常工作。实验 1 中 channel 1 因 406 被关闭，channel 2 仍能发布。
- **连接级错误**：channel 数超过上限、心跳超时（心跳是连接两端定期互发的小包，用来发现已经断掉的连接，专题 8）、内部错误 541（专题 3 实验：声明非持久非独占队列）等。整条连接连同所有 channel 一起关闭。

**channel 数的上限**：连接建立时双方协商，取较小值。官方 Limits 文档的表格写默认 2047，但 4.4.1 源码 `deps/rabbit/Makefile` 中是 256，实验 1 实测协商结果也是 256（这个默认值从哪个版本改的未核实）。超过上限是连接级错误。

**用法上的结论**：

- 连接长期复用，不要"发一条开一次"。官方文档：为发一条消息去开连接或 channel 不划算。
- 一个线程用自己的 channel，不跨线程共享。
- channel 要关。只开不关是"channel 泄漏"，表现为某条连接上的 channel 数一直涨，最终撞上上限。

> **易混淆**：channel 不是线程，也不是 TCP 连接。它只是连接里的一个编号和一份会话状态。

### 1.3 朴素方案：AMQP 事务

**结论：事务能告诉生产者"这一批 broker 负责了"，但它更像"批量确认"，不是数据库那种 ACID；逐条提交和逐条等确认一样慢。**

AMQP 0-9-1 自带事务：在 channel 上发 `tx.select` 开启，之后发布的消息先挂起，发 `tx.commit` 时一起生效，broker 回 `tx.commit-ok`。

- **它保证什么**（官方 Semantics 文档）：收到 commit-ok 表示 broker 已经对这一批消息负责。
- **它不保证什么**：跨多个队列不保证原子；broker 在提交中途故障，可能只有部分队列看到这批消息。官方的说法是，这个特性更接近"批量"，而不是数据库意义上的 ACID。
- **代价**：每次提交都要等一次往返。实验 4 实测（1 KB 持久消息，各 1 万条）：

| 方式 | 吞吐 |
|---|---|
| 事务，每条提交一次 | 约 2,800 条/秒 |
| 事务，每 100 条提交一次 | 约 26,000 条/秒 |

官方文档说事务会让吞吐下降约 250 倍，这是和"不等任何结果"比的老数据。实测里逐条提交和逐条等确认（下一节）几乎一样慢；真正的差别在于确认模式可以不阻塞地异步处理，而事务每次提交都必须停下来等。

还有两点限制：开了事务的 channel 不能再开 confirm 模式；事务失败时没有"哪一条出了问题"的信息。所以官方引入了 publisher confirm。

### 1.4 publisher confirm：编号与批量确认

**结论：在 channel 上开启 confirm 后，broker 对每条消息都给一个结果；结果用"这个 channel 上第几条"来指认，可以一次确认一批。**

**推导**：要让 broker 对每条消息回话，得先解决"回话时怎么指明是哪条"。

- 朴素方案：每条消息带一个全局唯一 id，broker 回话时带上 id。可是 `basic.publish` 没有放 id 的位置（消息属性里的 `message_id` 是给应用用的，broker 不看）。
- 实际做法：**按顺序数**。在一个 channel 上开启 confirm 后，双方都从 1 开始数这个 channel 上发布了几条。broker 回 ack 时说"第 3 条"，生产者对照自己的计数就知道是哪条。编号不需要传输，因为双方数出来的一样。
- 再进一步：broker 往往是一批一批写文件的（专题 3），一条条回太浪费，于是加一个 **multiple** 标志：为真时表示"到第 3 条为止的都确认了"。

![confirm 模式下的编号、批量 ack 与 nack](./images/t04-seq.svg)

编号（delivery tag）的四要素：

| 要素 | 内容 |
|---|---|
| 归属与生命周期 | 属于开启了 confirm 的那个 channel；从 1 开始，channel 关闭后作废；新 channel 重新从 1 数 |
| 数据来源 | 不在帧里传，由双方各自计数得出（推导出来的，不需要单独记录） |
| 操作主体与对象 | broker 在 ack / nack 里写编号；生产者用它在自己的未确认表里查找、删除 |
| 与相邻概念 | 消费端也有同名的 delivery tag（专题 5），方向相反：那是 broker 投递给消费者的第几条。名字一样，含义不同 |

> **易混淆**：生产端的编号是"我在这个 channel 上发了第几条"，消费端的编号是"broker 在这个 channel 上投给我第几条"。两者都按 channel 计，但互不相干。

实验 2 实测：

```
发布 1000 条持久消息，broker 一共回了 10 个 ack 帧，其中 multiple=True 的 7 个
前 8 个 ack 帧 (delivery_tag, multiple, 是ack吗)： [(3, True, True), (6, True, True), (7, False, True), (8, False, True),
                                               (10, True, True), (11, False, True), (13, True, True), (39, True, True)]
最后一个 ack 帧： (1000, True, True)
在途最多 1 条时，5 条消息的 ack 帧： [(1, False, True), (2, False, True), (3, False, True), (4, False, True), (5, False, True)]
```

- 第一行：1000 条只回了 10 个 ack，最后一个 `(1000, True)` 一次确认了几百条。broker 每写完一批文件就回一个。
- 最后一行：生产者收到上一条的结果才发下一条时，每条各回一个，multiple 都是 False。
- **生产者的处理规则**：收到 `multiple = true` 的 ack，就把未确认表里编号不大于它的全部删掉；否则只删这一条。

两点保证（官方 Confirms 文档）：每条消息**恰好**得到一次结果（ack 或 nack）；结果的顺序通常和发布顺序一致，但**不保证**，生产者不应依赖顺序。

### 1.5 broker 什么时候回 ack，什么时候回 nack

**结论：ack 表示"所有目标队列都接收了"；接收的含义取决于消息和队列——持久消息进 durable classic 队列要写进文件才算，但不等 fsync。**

![broker 回 ack / nack / return 的判断过程](./images/t04-when.svg)

按官方 Confirms 文档逐条看：

1. **路由不到任何队列**：交换机一确定没有去处就回 ack。设了 mandatory 的话，先回 `basic.return` 再回 ack（专题 2）。所以 **ack 不代表进了队列**，不可路由要靠 mandatory 或备用交换机发现。
2. **路由到了**：所有目标队列都接收后才回 ack。"接收"的含义：
   - 非持久消息：进了队列就算；
   - 持久消息 + durable classic 队列：**写进文件之后**，即从 broker 进程内存交给了操作系统；classic 队列回 ack 前不做 fsync，所以 broker 进程崩溃不丢、断电可能丢（专题 3 的 1.9 节）；
   - quorum 队列（4.x 的多副本队列类型，专题 7 详讲）：**多数副本**都写入并 fsync 之后。
   - 一条消息进多个队列：等最慢的那个也接收了才回。
3. **nack**：文档写明，broker 只在负责队列的内部进程出错时回 nack；另外，队列设了长度上限且溢出策略为 `reject-publish` 时，新消息被拒，也回 nack（官方 Queue Length Limit 文档）。实验 3：

```
第 1 条：收到 ack
第 2 条：收到 ack
第 3 条：收到 nack（队列已满，溢出策略为 reject-publish）
队列消息数： meter.readings 有 2 条
```

收到 nack 表示 broker 没有接收，生产者可以重发，也可以记录并告警（队列满时立刻重发通常还是被拒，长度上限在专题 11）。

> **错误理解**：收到 ack，就说明消息已经进了队列、而且被持久化了。
> **正确理解**：ack 只表示"broker 按这条消息和目标队列的设置负责了"。路由不到也回 ack；非持久消息的 ack 只代表进了 broker 的内存缓冲；classic 队列上持久消息的 ack 也不代表已经在物理磁盘上。

### 1.6 三种等待方式

**结论：逐条等最简单也最慢；批量等简单且快；异步回调最快但要自己维护未确认表。**

确认已经能回来了，生产者还要决定：发完一条之后，是停下来等，还是接着发？

![三种等待方式的时间线与实测吞吐](./images/t04-modes.svg)

| 方式 | 做法 | 优点 | 缺点 |
|---|---|---|---|
| 逐条等待 | 发一条，等到结果再发下一条 | 代码最简单；失败时确切知道是哪条 | 每条都要等一次往返和一次写文件，最慢 |
| 批量等待 | 发一批（如 100 条），等这批全部有结果 | 代码仍简单；吞吐大幅提升 | 一批里有一条失败，往往整批重发（带来更多重复）；批越大延迟越高 |
| 异步回调 | 一直发，结果到了在回调里删未确认表 | 最快 | 要自己维护未确认表、超时扫描、重发，代码复杂；未确认表要限制大小，否则 broker 变慢时内存会涨 |

实验 4 实测（各发 1 万条到 durable classic 队列，3 次取中位数，单位：条/秒）：

| 方式 | 1 KB 持久消息 | 8 KB 持久消息 |
|---|---|---|
| 不开 confirm（只写进 socket） | 107,734 | 41,780 |
| 事务，每条提交 | 2,835 | 3,714 |
| 事务，每 100 条提交 | 26,063 | 15,089 |
| confirm，逐条等 | 2,787 | 4,108 |
| confirm，每 100 条等一次 | 19,708 | 12,408 |
| confirm，异步回调 | 32,294 | 18,903 |

读这张表：

- "不开 confirm"的数字最大，但它只代表写进了 socket，**不能**和别的行直接比——它不知道 broker 收没收到。
- 逐条等和逐条事务几乎一样慢（约 2,800 条/秒）：瓶颈都是"每条等一次"。
- 异步回调比逐条等快 11 倍以上（1 KB）。
- **局限**：classic 队列不做 fsync，磁盘快慢对这些数字影响不大；生产者和 broker 在同一台机器上（往返时间几乎为零）。跨网络时，"每条等一次"的代价更大，差距会更明显。绝对数字不要照搬，看比例。

### 1.7 确认延迟：为什么有时 1 毫秒，有时几百毫秒

**结论：队列有空闲时立即把写缓冲写进文件，确认很快；队列一直忙时要等攒批写文件，再加上排队，确认延迟可达几百毫秒。**

专题 3 讲过：有消息等 confirm 时，队列和共享存储最多攒 200 毫秒就把写缓冲写进文件，队列空闲时立刻写（都不 fsync）。这对生产者意味着什么？实验 5 实测：

```
每条约 1000 字节， 500 条/秒 持续 4 秒：确认延迟 p50=   1.4ms p99=   5.2ms，共 797 个 ack 帧
每条约 1000 字节，2000 条/秒 持续 4 秒：确认延迟 p50=   1.6ms p99=   5.6ms，共 798 个 ack 帧
每条约 8000 字节， 500 条/秒 持续 4 秒：确认延迟 p50=   1.0ms p99=   3.9ms，共 843 个 ack 帧
每条约 8000 字节，2000 条/秒 持续 4 秒：确认延迟 p50=   1.7ms p99=   4.8ms，共 934 个 ack 帧
每条约 1000 字节，异步一口气发 10000 条（0.40s 发完）：确认延迟 p50= 202.8ms p99= 262.7ms，共 53 个 ack 帧
每条约 8000 字节，异步一口气发 10000 条（0.74s 发完）：确认延迟 p50= 444.1ms p99= 461.2ms，共 80 个 ack 帧
```

- 前四行：每 10 毫秒发一小批，没有把 broker 压满。队列在两批之间有空闲，空闲时立即写文件，确认延迟 1～2 毫秒（p50 是中位数，p99 是最慢的 1%）。
- 后两行：一口气发 1 万条，broker 一直忙。消息先排队等处理，再等攒批写文件，确认延迟到了几百毫秒，ack 帧也少得多（一次确认一大批）。8 KB 消息走共享存储，延迟更高。
- 官方文档的说法与此一致：持续负载下，确认延迟可以到几百毫秒，所以应当异步处理确认或批量发布。

这也说明**等待超时不能设得太短**：在压力大的时候，几百毫秒等不到 ack 是正常现象，不代表消息丢了。

### 1.8 一直等不到结果：重连、重发与重复

**结论：等不到结果时只能当成没送到并重发；生产者分不清"消息丢了"和"只是 ack 丢了"，所以重发必然可能带来重复。**

什么时候会等不到结果？连接断了（网络故障、broker 重启、心跳超时），或者生产者自己崩溃后重启。这时未确认表里的消息有两种可能：

1. 消息根本没到 broker；
2. 消息到了，也进了队列，只是 ack 在回来的路上丢了。

生产者无法区分这两种情况。为了不丢，只能把它们都重发。官方 Reliability Guide 原话：连接故障后，生产者应当重发没有收到确认的消息，**这里有重复的可能**，因为 broker 可能已经发出了确认、只是没到达生产者。

![ack 丢失 → 重发 → 队列里同一条读数两份](./images/t04-retry.svg)

实验 6 实测（生产者把消息写进 socket 后、读到 ack 之前崩溃，重启后重发）：

```
生产者崩溃前没有收到 ack，按规则视为"未确认"。此时队列： meter.readings 有 1 条
重启后重发这条并收到 ack。此时队列： meter.readings 有 2 条
  取出：message_id = m1-2 | body = {"meter": "m1", "seq": 2, "energy_kwh": 1001.4}
  取出：message_id = m1-2 | body = {"meter": "m1", "seq": 2, "energy_kwh": 1001.4}
```

- 第一行说明：消息其实已经进了队列，但生产者不知道。
- 后三行说明：重发后队列里有两份一模一样的读数。

由此得到三条设计要求：

- **每条消息带上业务可识别的 id**，比如消息属性 `message_id` 设成"电表 + 时间戳"。broker 不看它，但消费端可以用它识别重复（专题 6）。
- **未确认表要能跨重启保留**，才能在崩溃后知道哪些要重发。只放内存的话，生产者崩溃时这些消息就丢了——这一段正是专题 6 的 outbox 要解决的。
- **重发要有上限和退避**：broker 持续拒绝（nack）时，无限快速重发只会加重负担。

> **错误理解**：开了 confirm、做了重发，就能做到每条消息恰好投递一次。
> **正确理解**：confirm + 重发只能做到"至少一次"。"不丢"和"不重复"在生产端不能同时保证，重复要交给消费端处理。

### 1.9 生产端的完整做法

**结论：把本篇和前两篇的手段组合起来，生产端才算闭环。**

| 环节 | 做法 | 防的是什么 | 来自 |
|---|---|---|---|
| 消息 | `delivery_mode = 2`（持久），带 `message_id` | broker 重启丢消息；消费端无法识别重复 | 专题 3、本篇 |
| 队列 | durable（或 quorum 队列） | 重启后队列消失 | 专题 3、7 |
| 路由 | 关键消息设 mandatory，或给交换机配备用交换机 | 不可路由被静默丢弃 | 专题 2 |
| 发布 | channel 开 confirm，异步回调或批量等待 | 丢失点 ②：不知道 broker 有没有收好 | 本篇 |
| 未确认表 | 记下已发未确认的消息；ack 删除、nack 或超时重发 | 结果丢了就不知道该重发哪些 | 本篇 |
| 连接 | 长连接；一个线程一个 channel；用完关 channel | 连接数、channel 泄漏 | 本篇 |
| 重发 | 有上限、有退避；接受"可能重复" | 重试风暴 | 本篇、专题 6 |

### 1.10 串联图：一条读数在生产端的一生

![一条读数从发布到得到结果的完整过程](./images/t04-chain.svg)

### 1.11 局限与适用边界

- **confirm 只覆盖"生产者 → broker"这一段**。消息被消费者处理了没有，生产者不知道，那是专题 5 的消费确认。
- **ack 的含义随队列设置变化**：非持久消息的 ack 只代表进了内存缓冲；classic 队列上持久消息的 ack 代表写进了一台机器上的文件，但没有 fsync，断电可能丢，机器坏了更会丢（丢失点 ⑤ 要靠专题 7 的多副本）。
- **确认延迟受 broker 负载影响**，压力大时会到几百毫秒，超时阈值要留余量。
- **未确认表本身会丢**：只在内存里时，生产者崩溃就无从知道该重发什么；要么接受，要么把待发消息先写进本地数据库（专题 6）。
- **吞吐实验的条件**：单机、本地回环网络、云端磁盘；跨网络时各方式的差距会拉大。

### 1.12 版本差异

| 项 | 4.4 | 3.13 及以前 |
|---|---|---|
| AMQP 0-9-1 的 confirm 语义 | 与 3.x 一致（编号、multiple、ack 时机） | 相同 |
| 回 ack 的时机 | classic 队列：持久消息写进文件后（不 fsync）；quorum 队列：多数副本写入并 fsync 后；镜像队列已在 4.0 移除 | 镜像队列要所有镜像都接收后才 ack（3.x 才有，专题 7 讲） |
| channel 上限默认值 | 4.4.1 源码与实测为 256；官方 Limits 表格仍写 2047 | 文档写 2047；改为 256 的起始版本未核实 |
| AMQP 1.0（4.0 起为核心协议） | 用"结算 / 结果"表达同一件事：broker 接受、拒绝或释放一条消息；4.3 起拒绝时会带上被拒的队列名和原因 | 3.13 的 AMQP 1.0 是插件 |

## 二、易混淆 / 易错点

| 易混淆点 | 说明 |
|---|---|
| 发布调用返回 ≠ broker 收到 | 只说明写进了本机的发送缓冲 |
| ack ≠ 进了队列 | 不可路由的消息照样 ack（专题 2 实验 1） |
| ack ≠ 已经在物理磁盘上 | 持久消息 + durable classic 队列只等写进文件，不等 fsync；quorum 队列才等 fsync |
| ack ≠ 被消费了 | 生产端确认和消费端确认是两件事（专题 5） |
| 生产端编号 ≠ 消费端编号 | 都叫 delivery tag、都按 channel 计，方向相反 |
| `message_id` ≠ 编号 | `message_id` 是应用自己设的属性，broker 不看；编号是 confirm 的计数 |
| multiple = true | 确认的是"到这个编号为止的全部"，不是"只有这一条" |
| 事务 ≠ 数据库事务 | 跨队列不保证原子，更接近"批量确认" |
| 逐条事务和逐条 confirm 都慢 | 慢在"每条等一次"，不在机制本身 |
| 等不到 ack ≠ 消息丢了 | 可能只是 ack 丢了；重发后可能重复 |
| channel 级错误 ≠ 连接断了 | 406/403/404/405 只关一个 channel |
| Spring 不配 confirm | `convertAndSend` 返回后，broker 收没收到不知道 |

## 三、诊断实践

### 3.1 实验汇总（云端 4.4.1 实测）

1. 一条连接开两个 channel，在 channel 1 上用不同参数重复声明队列（1.2 节）：

```
一条连接上开了两个 channel，编号： 1 2
协商出的 channel 上限 channel_max = 256
connection	number	confirm
<rabbit@vm.1796368475.1407.0>	1	false
<rabbit@vm.1796368475.1407.0>	2	false

在 channel 1 上用不同参数重复声明队列（durable=False）→
  channel 1 被 broker 关闭： 406 PRECONDITION_FAILED - inequivalent arg 'durable' for queue '
channel 1 is_open = False | channel 2 is_open = True | 连接 is_open = True
channel 2 照样能发布；队列消息数： meter.readings 有 1 条
```

2. 编号与 multiple（1.4 节）。
3. 队列满、溢出策略为 reject-publish 时收到 nack（1.5 节）。
4. 六种发布方式的吞吐（1.3、1.6 节）。
5. 稳定负载与一口气发完时的确认延迟（1.7 节）。
6. 生产者在收到 ack 前崩溃，重启后重发，队列里出现两份（1.8 节）。

### 3.2 出问题时看哪里

| 现象 | 先看什么 | 可能原因 |
|---|---|---|
| 下游少了消息，生产者日志全是"发送成功" | 生产者有没有开 confirm、有没有处理 nack 和超时 | 没开 confirm，只知道写进了 socket；或收到 nack 没处理 |
| 下游收到重复消息 | 生产者是否在连接断开后重发；broker 日志里连接关闭的时间 | ack 丢失后重发（正常现象，消费端要幂等） |
| 发布吞吐上不去 | 是否逐条等确认；每条消息开关一次 channel | 逐条同步等待；channel 频繁开关 |
| 确认延迟到几百毫秒 | broker 是否持续饱和；消息大小 | 持续负载下的攒批写文件 + 排队 |
| 报 "channel error" 后部分功能失效 | 错误码：406/403/404/405 | channel 级错误，只关了一个 channel，要重新打开 |
| 连接被关，所有 channel 失效 | 错误码与 broker 日志 | channel 数超上限、心跳超时、内部错误 |
| 某连接 channel 数一直涨 | 管理界面里各连接的 channel 数，channel 打开 / 关闭速率 | channel 泄漏 |
| 生产者内存一直涨 | 未确认表的大小 | broker 变慢、确认积压；未确认表没有上限 |

常用命令：

```bash
rabbitmqctl list_connections name channels state          # 每条连接上有几个 channel
rabbitmqctl list_channels connection number confirm messages_unconfirmed   # 哪些 channel 开了 confirm、还有几条没确认
```

`messages_unconfirmed` 一直很大，说明 broker 迟迟给不出结果（队列忙、写文件跟不上），或者生产者发得太快。

### 3.3 本地复现

```bash
docker run -d --name rmq -p 5672:5672 -p 15672:15672 rabbitmq:4.4-management   # 标签先 pull 确认
pip install pika
export RMQCTL="docker exec rmq rabbitmqctl"
python3 t04.py channels   # 实验 1：channel 级错误
python3 t04.py tags       # 实验 2：编号与 multiple
python3 t04.py nack       # 实验 3：reject-publish 时的 nack
python3 t04.py bench      # 实验 4：吞吐对比（约 1 分钟）
python3 t04.py latency    # 实验 5：确认延迟
python3 t04.py lost       # 实验 6：ack 前崩溃 → 重发 → 重复（使用 fork，需 Linux 或 macOS）
```

脚本：<a href="/xbb-notes/rabbitmq/t04.py" target="_blank">t04.py</a>（会删除并重建队列 `meter.readings`）。

## 四、与其他章节的关联

| 专题 | 关联 |
|---|---|
| 专题 2 路由 | 不可路由也回 ack；mandatory 的退回先于 ack |
| 专题 3 持久化 | 持久消息写进文件后才 ack（classic 队列不 fsync）；攒批写文件决定了确认延迟 |
| 专题 5 消费确认 | 同名的 delivery tag、同样按 channel 计，方向相反；channel 断开对消费者的影响 |
| 专题 6 幂等与 outbox | 重发带来重复；未确认表跨重启保存 → outbox |
| 专题 7 quorum 队列 | ack 要等多数副本写入 |
| 专题 8 集群与故障 | 心跳超时断开连接、客户端自动重连后的重发 |
| 专题 11 流控与积压 | 队列满时 reject-publish 回 nack；broker 告警时发布被阻塞 |
| 已学 MQTT | QoS 1 的 PUBACK + 重发 = 至少一次，同样会重复；PUBACK 不代表落盘；这里的 ack 对持久消息等到写进文件，但 classic 队列同样不保证已在物理磁盘上 |
| 已学 Redis | 管道（pipeline）批量发送、批量读回复，与"批量等待确认"是同一种以批换吞吐的思路 |

## 五、复习 checklist

- [ ] 能说出为什么发布调用返回不代表 broker 收到了
- [ ] 能从"每线程一条连接"和"共用一条连接"的缺陷推出 channel
- [ ] 能说出 channel 级错误和连接级错误各有哪些、影响范围
- [ ] 知道 4.4.1 实测的 channel 上限是 256，以及文档与源码不一致
- [ ] 能说出事务保证什么、不保证什么，为什么逐条提交慢
- [ ] 能解释 confirm 的编号为什么不需要在帧里传输
- [ ] 能解释 multiple 的含义，以及生产者收到它时怎么处理未确认表
- [ ] 能说出 broker 回 ack 的时机（不可路由、非持久、持久 + durable、quorum、多队列）
- [ ] 知道 nack 的两种来源（内部错误、reject-publish）
- [ ] 能比较三种等待方式的吞吐与复杂度，并读懂实测表
- [ ] 能解释确认延迟为什么有时 1 毫秒、有时几百毫秒
- [ ] 能说明为什么"不丢"在生产端必然以"可能重复"为代价
- [ ] 能对照 Spring 的 `publisher-confirm-type`、`publisher-returns`、`template.mandatory` 配置

> 依据：官方文档（4.4）Consumer Acknowledgements and Publisher Confirms、Publishers、Channels、Reliability Guide、Semantics（事务）、Queue Length Limit、Limits；源码（4.4.1）`deps/rabbit/Makefile`；Spring AMQP 参考文档 Publisher Confirms and Returns、Transactions；其余为云端 4.4.1 实测。
