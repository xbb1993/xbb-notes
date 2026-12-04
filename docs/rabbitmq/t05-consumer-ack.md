# 消费端可靠：ack、prefetch、重新投递与顺序

> **在主线里的位置**：核心模块二第三篇，处理八个丢失点中的 **⑥ 推给消费者后，消费者崩溃**。专题 4 让生产者确认了"broker 收好了"；本篇回答：消息交给 receiver 之后，broker 什么时候才能删它；receiver 崩溃时消息去哪；一次推几条合适；多个 receiver 同时消费时，同一块表的读数为什么会乱序。
> **前置**：专题 2（队列、一个队列多个消费者是竞争消费）、专题 3（持久化）、专题 4（connection 与 channel、按 channel 计的编号）。本篇新出现的概念都在本篇定义。
> **读法**：先读第〇节"先看模型"，再读正文的推导和实测。配套演示：<a href="/xbb-notes/rabbitmq-t05-consumer.html" target="_blank">消息在消费端的去向（可单步播放）</a>。
> **版本**：基线 4.4.x；实验为**云端 4.4.1 实测**（pika 1.5.0）；依据见文末。
> **说明**：本笔记公开发布，名称与数据均为虚构。

## 〇、先看模型（读正文之前）

### 0.1 例子里的角色

| 例子里的叫法 | 在消息系统里的角色 | 是谁的东西 |
|---|---|---|
| **receiver** | **消费者**：从队列收消息的一方 | 我们自己写的业务服务（取出读数、算增量、写库），不是 RabbitMQ 的组件 |
| **网关** | **生产者** | 我们自己写的业务服务；本篇只负责把读数发进队列 |
| **数据库** | receiver 写结果的地方 | 和 RabbitMQ 无关 |
| **broker** | RabbitMQ 服务端 | 队列、投递、确认的记账都在它这边 |

正文讲机制时一律说"消费者""broker"，"receiver"只在举例时出现。

### 0.2 本篇的概念：一句话 + 在哪一侧 + 谁来写

| 概念 | 一句话 | 在哪一侧 | 谁创建 / 谁维护 |
|---|---|---|---|
| **消费者**（consumer） | 在某个 channel 上对某个队列的一次订阅；broker 往它身上推消息 | broker 记录，属于消费端的 channel | 消费端用 `basic.consume` 注册 |
| **consumer tag** | 消费者的名字，用来取消订阅、区分回调 | 消费端 ↔ broker | 消费端指定或 broker 生成 |
| **推送 / 拉取** | `basic.consume` 注册后 broker 主动推；`basic.get` 是每次去取一条 | — | 消费端选择 |
| **ready** | 队列里等待投递的消息 | broker，队列内 | broker 维护 |
| **unacked** | 已经投递给某个消费者、还没被确认的消息；仍属于队列 | broker，队列内 | broker 维护 |
| **delivery tag**（消费端） | broker 在这个 channel 上投递的第几条，从 1 开始；确认时用它指明是哪条 | 按 channel | broker 编号，消费端引用 |
| **自动确认 / 手动确认** | 自动：发出即算确认；手动：消费者处理完显式确认 | 订阅时选定 | 消费端 |
| **ack / nack / reject** | 消费者告诉 broker：处理完了 / 没处理成（可批量）/ 没处理成（单条） | 消费者 → broker | 消费端发出 |
| **requeue** | nack、reject 的参数：放回队列重新投递，还是不要了 | 消费者 → broker | 消费端决定 |
| **redelivered** | 投递上的标志：这条以前投递过（不一定处理过） | broker → 消费者 | broker 设置 |
| **prefetch** | 每个消费者手里最多有几条 unacked | 按消费者 | 消费端用 `basic.qos` 设置 |
| **consumer timeout** | 消费者拿着消息太久不确认时 broker 的处理；4.3 起只对 quorum 队列（4.x 的多副本队列类型，专题 7 详讲）生效 | broker | 节点配置或队列参数 |
| **单活消费者**（SAC） | 队列同时只把消息给一个消费者，其他人待命 | 队列属性 | 声明队列时用参数开启 |

### 0.3 一张图：消息交给消费者之后

![队列里的 ready 与 unacked、prefetch 窗口、ack 与退回](./images/t05-model.svg)

### 0.4 先给结论

| 问题 | 结论 | 正文 |
|---|---|---|
| broker 什么时候删消息？ | 自动确认：发出去就删；手动确认：收到 ack 才删 | 1.3 |
| receiver 崩溃，消息丢吗？ | 自动确认会丢；手动确认不丢，未确认的回到队列重新投递 | 1.3、1.5 |
| 重新投递的消息怎么识别？ | 带 `redelivered = true`；但它只是提示，不能代替幂等 | 1.5 |
| 一次推几条？ | 由 prefetch 决定；不限会造成忙闲不均，1 太慢，常用几十到几百 | 1.6 |
| receiver 拿着消息不确认会怎样？ | 4.3 起只有 quorum 队列会超时取消消费者；classic 队列一直等 | 1.7 |
| 多个 receiver 时顺序还在吗？ | 不在。并行处理、失败重投都会打乱同一块表的顺序 | 1.8 |
| 想要按表有序怎么办？ | 单活消费者；或按电表分到多个队列、每个队列单活消费 | 1.9 |

### 0.5 对照 Spring 写法

| 本篇机制 | Spring AMQP / Spring Boot 里的对应 |
|---|---|
| 自动确认（broker 发出即删） | `spring.rabbitmq.listener.simple.acknowledge-mode: none` |
| 手动确认，由框架代劳 | `acknowledge-mode: auto`（**默认**）：监听方法正常返回后容器发 ack；抛异常则 reject |
| 手动确认，自己调 | `acknowledge-mode: manual`，在方法里调用 `channel.basicAck(deliveryTag, false)` |
| reject 时是否放回队列 | `spring.rabbitmq.listener.simple.default-requeue-rejected`，**默认 true**：抛异常就放回队列，可能无限重投（专题 9） |
| prefetch | `spring.rabbitmq.listener.simple.prefetch`，Spring AMQP 2.0 起默认 **250** |
| 消费者个数 | `@RabbitListener(concurrency = "N")` 或 `spring.rabbitmq.listener.simple.concurrency`：N 个消费者竞争同一个队列，N > 1 时同一块表不再有序 |
| 单活消费者 | 声明队列时加参数 `x-single-active-consumer = true` |

> **易混淆（同名不同义）**：Spring 的 `AUTO` 不是 AMQP 的"自动确认"。Spring 的 `AUTO` 在 AMQP 层是**手动确认**，只是框架替你在方法返回后发 ack；AMQP 的自动确认在 Spring 里叫 `NONE`。

### 0.6 正文怎么展开

1.1 问题 → 1.2 消费者怎么拿到消息 → 1.3 两种确认模式 → 1.4 ack、nack、reject → 1.5 未确认消息归谁、redelivered → 1.6 prefetch → 1.7 consumer timeout → 1.8 竞争消费为什么乱序 → 1.9 保序的几种做法 → 1.10 串联图 → 1.11 局限 → 1.12 版本差异。

## 一、核心概念

### 1.1 问题：读数推给 receiver 之后，broker 什么时候可以删它

**结论：broker 必须等消费者明确说"处理完了"才能删；在那之前，消息要有一个"借出去了"的状态。**

receiver 拿到读数后要做三件事：算增量、写数据库、完成。broker 删除消息的时机有三种选择：

| 什么时候删 | 后果 |
|---|---|
| 发给 receiver 时就删 | receiver 处理到一半崩溃 → 这条消息谁也没有了（丢失点 ⑥） |
| 永远不删 | 队列只增不减 |
| receiver 处理完告诉 broker 再删 | 不丢；但要解决"处理期间消息算什么状态""receiver 崩溃了怎么办""一次给几条" |

第三种就是本篇的主线。我们一步步补齐它需要的东西：先看消息怎么到消费者手里（1.2），再看"处理完了"怎么告诉 broker（1.3、1.4），再看没说之前崩溃了怎么办（1.5），最后看一次给几条（1.6）。

### 1.2 消费者怎么拿到消息：推送与拉取

**结论：正常用推送——消费者注册一次，broker 有消息就推；拉取每次一个往返，效率低，只适合偶尔取一条。**

- **拉取**（`basic.get`）：消费者每次问一句"有消息吗"，broker 给一条或回答"没有"。没有消息时也在空转；每条消息一个往返。官方 Consumers 文档：逐条拉取非常低效，强烈不推荐。
- **推送**（`basic.consume`）：消费者在某个 channel 上对某个队列**注册**一次，broker 记下这个订阅（叫**消费者**），之后有消息就主动推过去（`basic.deliver`）。

消费者的四要素：

| 要素 | 内容 |
|---|---|
| 归属与生命周期 | 属于消费端的某个 channel；`basic.consume` 注册时创建；消费端取消订阅、channel 或连接关闭时消失；quorum 队列上还可能被 broker 超时取消（1.7） |
| 数据来源 | broker 记录：订阅的队列、所在 channel、consumer tag、确认模式、prefetch |
| 操作主体与对象 | broker 从队列取 ready 消息推给它；它在同一个 channel 上回确认 |
| 与相邻概念 | 一个 channel 上可以有多个消费者；一个队列上可以有多个消费者（竞争消费，1.8） |

consumer tag 是消费者的名字。客户端库按它把推来的消息交给对应的回调，取消订阅时也用它。

### 1.3 两种确认模式：自动与手动

**结论：自动确认是"发出即删"，消费者崩溃就丢；手动确认是"说了才删"，在那之前消息处于 unacked 状态。**

订阅时就要选定确认模式：

- **自动确认**（auto-ack）：broker 把消息写进网络就算确认，立即删除。
- **手动确认**：broker 把消息标记为 **unacked**（已投递、未确认），等消费者发 ack 才删除。

于是队列里的消息有两种状态：

| 状态 | 含义 | 由谁改变 |
|---|---|---|
| ready | 在队列里等待投递 | broker 投递后变成 unacked |
| unacked | 已投递给某个消费者、还没确认；**仍属于队列**，只是借给了那个消费者的 channel | 消费者确认后删除；消费者断开后退回 ready |

`rabbitmqctl list_queues` 里的 `messages_ready`、`messages_unacknowledged` 就是这两个数。

**实验 1（自动确认）**：发 10 条，receiver 用自动确认订阅，处理第 1 条时崩溃。

```
发布 10 条后： meter.readings: ready=10 unacked=0
  receiver 处理第 1 条，处理到一半崩溃
receiver 崩溃后： meter.readings: ready=0 unacked=0  ← 10 条全没了，只有 1 条被处理过
```

自动确认又没设 prefetch，broker 一口气把 10 条都推了过去并删除；它们只存在于 receiver 进程的内存里，进程一崩全部丢失。官方文档的评价是：自动确认应当视为**不安全**。

**实验 2（手动确认，prefetch = 4）**：同样 10 条，receiver 处理并确认 3 条后，在第 4 条上卡住，然后崩溃。

```
  receiver 处理完第 1 条并确认（delivery tag = 1）
  receiver 处理完第 2 条并确认（delivery tag = 2）
  receiver 处理完第 3 条并确认（delivery tag = 3）
  receiver 收到第 4 条（delivery tag = 4），还没确认就卡住
崩溃前： meter.readings: ready=3 unacked=4
崩溃后： meter.readings: ready=7 unacked=0
新的 receiver 取到 (seq, redelivered)： [(4, True), (5, True), (6, True), (7, True), (8, False), (9, False), (10, False)]
```

- "崩溃前 ready=3 unacked=4"：已确认的 3 条删了；receiver 手里 4 条（第 4～7 条，prefetch 满了）；队列里剩 3 条。
- "崩溃后 ready=7"：receiver 的连接一断，手里的 4 条全部退回 ready。
- 新 receiver 收到的第 4～7 条带 `redelivered = True`；第 8～10 条从没投递过，是 False。

**一条读数也没丢**。代价是第 4 条可能已经写过一半库，会被再处理一次——这就是专题 6 要解决的重复。

### 1.4 ack、nack、reject 与 requeue

**结论：成功用 ack；失败用 nack 或 reject，并用 requeue 决定"放回队列重试"还是"不要了"。**

| 动作 | 含义 | 一次能处理几条 | 消息去向 |
|---|---|---|---|
| `basic.ack` | 处理完了 | 一条；`multiple = true` 时到这个编号为止的全部 | 删除 |
| `basic.nack` | 没处理成 | 一条或一批（`multiple`） | `requeue = true`：回到 ready；`false`：丢弃，或转进"死信交换机"（专门接收被拒、过期消息的交换机，专题 9） |
| `basic.reject` | 没处理成 | 只能一条（AMQP 原生方法；nack 是 RabbitMQ 的扩展） | 同上 |

**确认时怎么指明是哪条**：用 delivery tag。它是 broker 在**这个 channel 上**投递的第几条，从 1 开始（实验 2 输出里的 tag 1、2、3、4）。由此有两条硬规则（官方 Confirms 文档）：

- 必须在**收到消息的那个 channel 上**确认。换一个 channel 确认，或者同一条确认两次，broker 会报 `unknown delivery tag` 并**关闭这个 channel**——channel 一关，上面所有 unacked 的消息都会退回队列。
- 编号只在本 channel 内有意义。两个 channel 上都有 tag = 1，互不相干。

> **易混淆**：消费端的 delivery tag 和专题 4 生产端的编号同名，都按 channel 计，但一个是"broker 投给我第几条"，一个是"我发了第几条"。

**requeue 的坑**：如果失败原因是持续性的（例如数据格式错误，永远写不进库），`requeue = true` 会让这条消息立刻再投回来、再失败、再投回来，形成死循环，白白消耗网络和 CPU。官方文档的建议是：跟踪重投次数、彻底拒绝，或者延后再重试——这些在专题 9（死信与重试）展开。

> **Spring 里的同一个坑**：默认 `acknowledge-mode: auto` + `default-requeue-rejected: true`，监听方法一抛异常，消息就放回队列马上重投。遇到"永远处理不了"的消息就是无限循环。

### 1.5 未确认的消息归谁：退回与 redelivered

**结论：unacked 消息始终属于队列；消费者的 channel 或连接一关，它们自动退回 ready，再投递时带 redelivered 标志。这个标志只能当提示用。**

**退回的时机**（官方文档）：channel 关闭或连接关闭——包括客户端 TCP 断开、消费者进程崩溃——这个 channel 上所有 unacked 的消息自动退回队列。broker 不需要知道消费者"为什么"消失。

**退回到哪里**：官方文档说尽量回到原来的位置；做不到时（有其他消费者在并发投递、确认），放到更靠近队头的位置。实验 2 中第 4～7 条退回后又排在了第 8 条前面。

**redelivered 能说明什么**（官方 Reliability Guide）：

- 为 true：这条消息**以前投递过**，消费者**可能**处理过——也可能没有，比如上次投递根本没送到任何消费者手里。
- 为 false：保证这条消息**以前没有投递过**。

所以：

> **错误理解**：redelivered = true 的消息跳过就行，反正处理过了。
> **正确理解**：它只说明"投递过"，不说明"处理完了"。跳过可能丢数据，照常处理可能重复，唯一可靠的做法是让处理本身幂等（专题 6）。

而且 redelivered 只覆盖 broker 内部的重投。生产者重发造成的重复（专题 4）在 broker 看来是两条不同的消息，两条的 redelivered 都是 false。

### 1.6 prefetch：一次推几条

**结论：prefetch 是每个消费者手里 unacked 的上限。不限会把消息全压给先来的或慢的消费者；1 最公平但最慢；常用几十到几百。**

**推导**：推送模式下，broker 一次该推几条？

- **不限**：broker 有多少推多少。实验 1 已经看到，消息全压在消费者内存里；再加上多个消费者时，broker 按轮流的方式分发，**不看谁忙**。
- **一次一条**：消费者确认一条，broker 才推下一条。每条之间都有一个"确认 → 推送"的往返，消费者常常空等。
- **折中**：允许每个消费者手里最多有 N 条未确认。确认一条，broker 补一条，窗口始终是满的。这个 N 就是 **prefetch**（用 `basic.qos` 设置）。

prefetch 的四要素：

| 要素 | 内容 |
|---|---|
| 归属与生命周期 | 在 channel 上设置，作用于之后在这个 channel 上注册的**每个消费者**；消费者消失即失效 |
| 数据来源 | 消费端设置；不设就是 0 = 不限 |
| 操作主体与对象 | broker 每次投递前检查：这个消费者手里的 unacked 是否已达上限，达到就跳过它 |
| 与相邻概念 | 只对手动确认有意义；对 `basic.get` 拉取无效；quorum 队列把上限封顶在 2000（官方文档：防止 quorum 队列的复制日志失控增长，专题 7） |

> **易混淆（规范与实现不同）**：AMQP 0-9-1 规范里，prefetch 是整个 channel 上所有消费者共享的；RabbitMQ 改成了**每个消费者各自一份**。规范意义上的"整个 channel 共享"（`global = true`）在 RabbitMQ 4.3 起**已弃用并默认禁用**，quorum 队列从来不支持。

![prefetch 不限与 prefetch = 1 时两个快慢不同的消费者](./images/t05-prefetch.svg)

**实验 3（忙闲不均）**：两个消费者，A 处理一条 5 毫秒，B 处理一条 100 毫秒，共 60 条。

```
A、B 都连上后再发 60 条，prefetch=0（0 表示不限）：快的 A 处理 30 条，慢的 B 处理 30 条，全部处理完用时 3.01s
A、B 都连上后再发 60 条，prefetch=1（0 表示不限）：快的 A 处理 56 条，慢的 B 处理 4 条，全部处理完用时 0.40s
60 条先进队列、A 先连上，prefetch=0（0 表示不限）：快的 A 处理 60 条，慢的 B 处理 0 条
60 条先进队列、A 先连上，prefetch=1（0 表示不限）：快的 A 处理 58 条，慢的 B 处理 2 条
```

- 前两行：不限时 broker 平均分配，慢的 B 拖住一半消息，总用时由 B 决定；prefetch = 1 时谁空了给谁，快 7 倍多。
- 第三行：消息先积压、消费者后到（比如服务重启），不限时**先连上的那个把积压全部拿走**，后来的消费者无事可做。

**实验 4（吞吐）**：单个消费者逐条确认 2 万条小消息。

```
prefetch=1   （0 表示不限）：逐条确认消费 20000 条，用时  3.00s，   6664 条/秒
prefetch=10  （0 表示不限）：逐条确认消费 20000 条，用时  1.26s，  15923 条/秒
prefetch=100 （0 表示不限）：逐条确认消费 20000 条，用时  1.13s，  17698 条/秒
prefetch=250 （0 表示不限）：逐条确认消费 20000 条，用时  1.02s，  19572 条/秒
prefetch=0   （0 表示不限）：逐条确认消费 20000 条，用时  0.94s，  21320 条/秒
```

从 1 到 10 吞吐翻了一倍多，10 以后增长就很平缓了。这是本机回环网络的结果；跨网络时往返更长，prefetch = 1 的损失更大。

**怎么选**：

| 取值 | 适合 | 代价 |
|---|---|---|
| 1 | 每条处理很慢、各消费者速度差别大、要求严格公平 | 吞吐最低 |
| 几十到几百 | 一般业务。官方文档：100～300 通常能取得较好的吞吐；Spring 默认 250 | 消费者崩溃时退回、重投的消息更多；慢消费者手里会压一批 |
| 0（不限） | 不推荐 | 消费者内存不受控；忙闲不均；积压时先连上的拿走全部 |

### 1.7 消费者拿着消息不确认：consumer timeout

**结论：消费者既不确认、也不断开时，消息会一直卡在 unacked。4.3 起只有 quorum 队列会在超时后取消这个消费者并退回消息；classic 队列不检查。**

场景：receiver 写库时卡在一个永远不返回的调用上，连接和心跳都正常。这条读数一直是 unacked，别的消费者拿不到。

broker 的处理是**确认超时**（consumer timeout）：

- 默认 30 分钟（官方 Consumers 文档；云端实测应用参数 `consumer_timeout = 1800000` 毫秒）；可以在节点配置里改，也可以用队列参数 `x-consumer-timeout` 或 policy 的 `consumer-timeout` 按队列设置（3.12 起支持按队列）。
- **4.3 起只对 quorum 队列生效**。超时后，客户端支持"消费者取消通知"时，broker 只取消这个消费者，消息退回队列；不支持时关闭 channel（`PRECONDITION_FAILED`）。

**实验 7**：

```
① 给 classic 队列加每队列参数 x-consumer-timeout：
  声明失败： 406 PRECONDITION_FAILED - invalid arg 'x-consumer-timeout' for queue 't5.timeout.classic' in vhost '/' of queue type rabbit_classic_queue
② 把节点级 consumer_timeout 临时改成 5 秒；classic 队列不带参数，quorum 队列带 x-consumer-timeout=5000
   ok
  [  0.5s] 还在的消费者：['t5.timeout.classic', 't5.timeout.quorum'] | t5.timeout.classic: ready=0 unacked=1 | t5.timeout.quorum: ready=0 unacked=0
  [  5.0s] 收到 broker 的 basic.cancel：t5.timeout.quorum 上的消费者被取消
  [  5.4s] 还在的消费者：['t5.timeout.classic'] | t5.timeout.classic: ready=0 unacked=1 | t5.timeout.quorum: ready=0 unacked=1
  [ 22.0s] 还在的消费者：['t5.timeout.classic'] | t5.timeout.classic: ready=0 unacked=1 | t5.timeout.quorum: ready=1 unacked=0
  [ 38.4s] 还在的消费者：['t5.timeout.classic'] | t5.timeout.classic: ready=0 unacked=1 | t5.timeout.quorum: ready=1 unacked=0
  [ 54.9s] 还在的消费者：['t5.timeout.classic'] | t5.timeout.classic: ready=0 unacked=1 | t5.timeout.quorum: ready=1 unacked=0
  各 channel 是否还开着： {'classic': True, 'quorum': True}
```

- ①：4.4.1 里 classic 队列**连这个参数都不接受**，声明直接被拒（406）。
- quorum 队列：5 秒时 broker 发来 `basic.cancel`，消费者被取消；随后消息回到 ready（表里的计数有几秒延迟）。channel 没有被关。
- classic 队列：节点级超时已经改成 5 秒，55 秒后消费者还在，消息仍是 unacked。

**结论落到设计上**：

- classic 队列上，"卡死但没断开"的消费者会一直占着消息，要靠应用自己的处理超时（例如写库设超时）或监控 unacked 长时间不变来发现。
- 处理时间可能很长的任务（例如超过 30 分钟），用 quorum 队列时要调大超时，否则会被反复取消、重投。

### 1.8 竞争消费：同一块表的读数为什么会乱序

**结论：一个队列本身是先进先出的，但多个消费者并行处理、失败重投，都会让"处理完成的顺序"不同于"发布顺序"。**

receiver 算增量要用"上一条读数"，所以同一块表的读数必须按顺序处理。专题 2 讲过，一个队列上挂多个消费者是**竞争消费**：每条消息只给其中一个。问题出在这里：

**原因一：多个消费者并行**。实验 6：两个 receiver（prefetch = 1），B 处理它的第一条时慢了 0.3 秒。

```
两个 receiver（prefetch=1）竞争消费 m1 的 6 条读数，按处理完成的时间排序：
   0.00s  receiver A 处理完 seq=1（1000.7 kWh）
   0.01s  receiver A 处理完 seq=3（1002.1 kWh），用"上一条处理完的读数"算增量 = +1.4
   0.01s  receiver A 处理完 seq=4（1002.8 kWh），用"上一条处理完的读数"算增量 = +0.7
   0.02s  receiver A 处理完 seq=5（1003.5 kWh），用"上一条处理完的读数"算增量 = +0.7
   0.02s  receiver A 处理完 seq=6（1004.2 kWh），用"上一条处理完的读数"算增量 = +0.7
   0.30s  receiver B 处理完 seq=2（1001.4 kWh），用"上一条处理完的读数"算增量 = -2.8
  正确的增量应该每段都是 +0.7
```

![两个 receiver 竞争消费时，同一块表的处理完成顺序](./images/t05-order.svg)

broker 按 1→A、2→B 投递，之后 B 手里满了，3～6 都给了 A。A 早早处理完，B 的 2 号最后才完成。broker 的投递顺序没错，乱在**处理完成的顺序**。

**原因二：失败重投**。实验 5：单个 receiver，第 2 条第一次处理失败，nack 并放回队列。

```
classic 队列，prefetch=1 ：处理顺序 1 → 2✗ → 2(重投) → 3 → 4 → 5 → 6
classic 队列，prefetch=10：处理顺序 1 → 2✗ → 3 → 4 → 5 → 6 → 2(重投)
 quorum 队列，prefetch=1 ：处理顺序 1 → 2✗ → 2(重投) → 3 → 4 → 5 → 6
 quorum 队列，prefetch=10：处理顺序 1 → 2✗ → 3 → 4 → 5 → 6 → 2(重投)
```

prefetch = 10 时，2 号放回队列的时候，3～6 已经在 receiver 手里了；2 号虽然回到了队头，也只能排在它们后面。prefetch = 1 时手里只有 2 号自己，放回后马上再投，顺序不乱。两种队列在这个实验里表现一致。

> **错误理解**：RabbitMQ 的队列是先进先出的，所以消费也是有序的。
> **正确理解**：先进先出的是**投递**顺序。只有"一个消费者、一次一条、失败不重投到别处"时，处理顺序才等于发布顺序。官方文档：没有单活消费者时，消息轮流投给所有消费者；需要按队列顺序处理时，推荐单活消费者。

单个消费者内部也要注意：客户端库按收到的顺序把消息交给回调，但如果回调里再把消息丢进线程池并发处理，顺序同样会乱（官方文档：Java、.NET 客户端在一个 channel 上按顺序分发，分发之后的并发由应用负责）。

### 1.9 保序的几种做法

**结论：保序的本质是"同一块表的读数，同一时刻只有一个地方在处理"。可以整个队列只有一个活跃消费者，也可以按表分成多个队列、每个队列一个活跃消费者。**

**做法一：只有一个消费者**。最简单；但这个消费者挂了就没人消费，要靠外部重启；吞吐也只有一个消费者的量。

**做法二：单活消费者**（SAC，single active consumer）。声明队列时加参数 `x-single-active-consumer = true`。可以挂多个消费者，但 broker 同时只把消息给其中一个，其他待命；活跃的那个取消或断开，自动切到下一个。classic 和 quorum 队列都支持；只能在声明时用参数开启，不能用 policy。实验 8：

```
queue_name	consumer_tag	active
meter.readings	B	false
meter.readings	A	true
发布 6 条后： [('A', 1), ('A', 2), ('A', 3), ('A', 4), ('A', 5), ('A', 6)]
关闭 A 的连接后：
queue_name	consumer_tag	active
meter.readings	B	true
再发布 3 条后： [('A', 1), ('A', 2), ('A', 3), ('A', 4), ('A', 5), ('A', 6), ('B', 7), ('B', 8), ('B', 9)]
```

A 活跃、B 待命，6 条都给 A；A 断开后 B 自动接手。它解决了"挂了没人接"，但吞吐仍是一个消费者的量。注意切换的那一刻：A 手里 unacked 的消息会退回队列，由 B 重新处理，所以**仍会有重复**。

**做法三：按电表分区 + 每个分区单活消费**。用交换机按 routing key（电表编号）的哈希把读数分到 N 个队列，每个队列开单活消费者：同一块表永远进同一个队列、只被一个消费者处理；不同表并行。

![按电表分到两个队列，每个队列一个活跃消费者](./images/t05-partition.svg)

两种按哈希分发的交换机：

| | x-modulus-hash | x-consistent-hash |
|---|---|---|
| 来源 | 4.3 起内置（此前由 sharding 插件提供） | 随包自带的插件 `rabbitmq_consistent_hash_exchange`，要先启用 |
| 算法 | 哈希值对绑定的队列数取余 | 一致性哈希环，绑定时用 binding key 写权重 |
| 加减队列时 | 几乎所有电表都换队列 | 只有一部分电表换队列 |
| 官方建议 | 拓扑固定、要求严格有序时用它 | 拓扑经常变化时用它 |

实验 9（x-modulus-hash，两个队列，6 块表各发 3 条）：

```
  m1: [('p1', 1), ('p1', 2), ('p1', 3)]
  m2: [('p1', 1), ('p1', 2), ('p1', 3)]
  m3: [('p1', 1), ('p1', 2), ('p1', 3)]
  m4: [('p0', 1), ('p0', 2), ('p0', 3)]
  m5: [('p0', 1), ('p0', 2), ('p0', 3)]
  m6: [('p1', 1), ('p1', 2), ('p1', 3)]
```

每块表的 3 条都进了同一个队列，顺序也对；但 6 块表分成了 2 : 4，键少时分布不一定均匀。

三种做法的取舍：

| 做法 | 有序范围 | 吞吐 | 故障接管 | 代价 |
|---|---|---|---|---|
| 单消费者 | 整个队列 | 一个消费者 | 无，要外部重启 | 最简单 |
| 单活消费者 | 整个队列 | 一个消费者 | 自动切换 | 切换时有重投 |
| 分区 + 单活 | 每块表 | N 个分区并行 | 每个分区自动切换 | 分区数固定；改分区数时有短暂乱序；热点表会压在一个分区上 |

即使保了序，失败重投和故障切换仍会带来重复。所以保序之外，receiver 的增量计算还要不依赖"上一条处理的是谁"——专题 6 给出按时间戳计算的幂等做法，它在顺序乱了的时候也能算对。

### 1.10 串联图：一条消息在消费端的状态变化

![ready、unacked、删除、丢弃之间的转换](./images/t05-states.svg)

读图顺序：投递让消息从 ready 变成 unacked（自动确认则直接删除）；ack 让它删除；nack/reject 加 requeue 决定它回到 ready 还是被丢弃；channel 或连接关闭、quorum 队列的确认超时，都会把它退回 ready 并标记 redelivered。

### 1.11 局限与适用边界

- **手动确认只能做到"至少一次"**：确认之前崩溃就会重投，重复不可避免。
- **redelivered 不可靠**：只能当提示；生产者重发造成的重复它完全看不到。
- **prefetch 不能解决处理慢**：它只决定"压在谁手里"，处理能力不够时积压照样增长（专题 11）。
- **classic 队列没有确认超时**：卡死但没断开的消费者要靠应用自己发现。
- **保序会限制并行度**：有序的粒度越大，能并行的越少；分区数一改就会短暂乱序。
- **实验条件**：单机、本地回环网络；吞吐数字看趋势，不看绝对值。

### 1.12 版本差异

| 项 | 4.4 | 3.13 及以前 |
|---|---|---|
| 确认超时 | 4.3 起只对 quorum 队列生效；超时取消消费者（客户端支持取消通知时），不再关闭整个 channel；4.4.1 的 classic 队列不接受 `x-consumer-timeout` 参数（实测） | classic、quorum 都检查，超时关闭 channel；按队列设置超时从 3.12 起支持；默认 30 分钟最早从哪个 3.x 版本开始未核实 |
| 整个 channel 共享的 prefetch（`global`） | 4.3 起弃用并默认禁用 | 可用（quorum 队列除外） |
| quorum 队列 prefetch 上限 | 2000（官方文档） | 未核实 |
| 按哈希分区的交换机 | `x-modulus-hash` 4.3 起内置 | 需要 sharding 插件；一致性哈希插件一直随包提供 |
| 单活消费者 | classic、quorum 都支持 | 3.8 引入（未核实具体小版本） |
| quorum 队列重投计数 | 4.3 起 reject 计入投递上限、nack 不计入（专题 9） | 都计入 |

## 二、易混淆 / 易错点

| 易混淆点 | 说明 |
|---|---|
| Spring `AUTO` ≠ AMQP 自动确认 | Spring `AUTO` 是框架代发 ack 的手动确认；AMQP 自动确认在 Spring 叫 `NONE` |
| unacked ≠ 已删除 | unacked 仍属于队列，断开就退回 |
| 消费端编号 ≠ 生产端编号 | 都叫 delivery tag、都按 channel 计，方向相反 |
| 在别的 channel 上确认 | 报 unknown delivery tag，channel 被关，上面的 unacked 全部退回 |
| redelivered = true ≠ 处理过 | 只说明投递过 |
| redelivered = false ≠ 不是重复 | 生产者重发的重复，标志都是 false |
| prefetch 是每个消费者的 | 不是整个 channel 的（RabbitMQ 与规范不同；`global` 4.3 起默认禁用） |
| prefetch 对 `basic.get` 无效 | 拉取不受它限制 |
| requeue = true 不一定好 | 持续性失败会无限重投 |
| 队列先进先出 ≠ 处理有序 | 多消费者、并发处理、失败重投都会打乱 |
| 单活消费者 ≠ 不重复 | 切换时 unacked 的消息会重投 |
| classic 队列 ≠ 有确认超时 | 4.3 起只有 quorum 队列检查 |

## 三、诊断实践

### 3.1 实验汇总（云端 4.4.1 实测）

1. 自动确认下 receiver 崩溃，10 条全丢（1.3 节）。
2. 手动确认 + prefetch 4，崩溃后未确认的退回并带 redelivered（1.3、1.5 节）。
3. 快慢两个消费者在 prefetch 不限 / 1 时的分配与用时（1.6 节）。
4. prefetch 1 / 10 / 100 / 250 / 不限时的消费吞吐（1.6 节）。
5. nack 放回队列后的处理顺序，classic 与 quorum 对比（1.8 节）。
6. 两个 receiver 竞争消费，同一块表增量算错（1.8 节）。
7. 确认超时：classic 不接受参数也不检查，quorum 超时取消消费者（1.7 节）。
8. 单活消费者的分配与切换（1.9 节）。
9. x-modulus-hash 按电表分区（1.9 节）。

### 3.2 出问题时看哪里

| 现象 | 先看什么 | 可能原因 |
|---|---|---|
| 消费者重启后少了数据 | 订阅用的确认模式（Spring 是否配了 `none`） | 自动确认，崩溃时手里的消息丢了 |
| 队列里 unacked 很多、长时间不降 | `list_consumers`：哪个消费者、prefetch 多大；消费者线程堆栈 | 消费者卡死但连接没断；classic 队列不会超时 |
| ready 积压但有消费者"闲着" | 各消费者的 unacked 数；消费者何时连上的 | prefetch 不限，积压被先连上的那个全部拿走 |
| 同一条消息被处理很多次 | 日志里 redelivered；是否 `requeue = true`；Spring `default-requeue-rejected` | 持续失败 + 放回队列 = 无限重投（专题 9） |
| channel 突然被关，报 unknown delivery tag | 是否跨 channel 确认、重复确认 | 确认用错了 channel 或确认了两次 |
| 消费者被 broker 取消（日志里有 cancel） | 队列类型、`consumer_timeout`、处理耗时 | quorum 队列确认超时 |
| 同一块表的增量偶尔为负或翻倍 | 消费者个数、并发设置、是否有重投 | 竞争消费或失败重投打乱了顺序 |
| 加了消费者吞吐也不涨 | 是否开了单活消费者；单个队列的处理能力 | 单活消费者只有一个在干活；单队列只用一个核（专题 11） |

常用命令：

```bash
rabbitmqctl list_queues name messages_ready messages_unacknowledged consumers
rabbitmqctl list_consumers queue_name channel_pid consumer_tag ack_required prefetch_count active
```

`ack_required = false` 说明这个消费者用的是自动确认；`active` 在单活消费者队列上表示谁在干活。

### 3.3 本地复现

```bash
docker run -d --name rmq -p 5672:5672 -p 15672:15672 rabbitmq:4.4-management   # 标签先 pull 确认
pip install pika
export RMQCTL="docker exec rmq rabbitmqctl"
python3 t05.py autoack    # 实验 1（使用 fork，需 Linux 或 macOS）
python3 t05.py manual     # 实验 2（同上）
python3 t05.py fair       # 实验 3
python3 t05.py prefetch   # 实验 4
python3 t05.py requeue    # 实验 5
python3 t05.py compete    # 实验 6
python3 t05.py timeout    # 实验 7（约 1 分钟；会临时修改节点的 consumer_timeout，结束时改回 30 分钟）
python3 t05.py sac        # 实验 8
python3 t05.py hash       # 实验 9
```

脚本：<a href="/xbb-notes/rabbitmq/t05.py" target="_blank">t05.py</a>（会删除并重建同名测试队列）。

## 四、与其他章节的关联

| 专题 | 关联 |
|---|---|
| 专题 2 路由 | 一个队列多个消费者是竞争消费；按电表分区又用到了交换机 |
| 专题 3 持久化 | 确认之后索引才标记已确认、空间才可能回收 |
| 专题 4 生产确认 | 同名的 delivery tag、同样按 channel 计；生产者重发的重复，redelivered 看不到 |
| 专题 6 幂等 | 至少一次投递必然重复；增量计算要不依赖处理顺序 |
| 专题 7 quorum 队列 | 确认超时只在 quorum 队列上生效；prefetch 上限 2000 |
| 专题 8 故障 | 节点宕机、连接断开时 unacked 的去向 |
| 专题 9 死信与重试 | requeue 死循环的出路：投递上限、死信、延迟重试 |
| 专题 11 积压 | prefetch 决定积压压在 broker 还是消费者；单队列只用一个核 |
| 已学 Redis | Streams 消费组的待确认列表（PEL）与这里的 unacked 是同一个思路；不同的是 Redis 要消费者自己认领超时消息，RabbitMQ 在连接断开时自动退回 |
| 已学 MQTT | 共享订阅也是竞争消费，同样不保证一个主题内的顺序 |

## 五、复习 checklist

- [ ] 能从"什么时候删消息"的三种选择推出手动确认和 unacked 状态
- [ ] 能说出推送和拉取的区别，以及为什么推荐推送
- [ ] 能解释自动确认为什么会丢消息，并读懂实验 1、2 的输出
- [ ] 能区分 ack、nack、reject，以及 requeue 的两种取值
- [ ] 知道必须在同一个 channel 上确认，以及确认错了的后果
- [ ] 能说出 unacked 消息什么时候退回、退回到哪
- [ ] 能说清 redelivered 能说明什么、不能说明什么
- [ ] 能从"不限"和"一次一条"的缺陷推出 prefetch，并说出常用取值
- [ ] 知道 RabbitMQ 的 prefetch 按消费者计，`global` 4.3 起默认禁用
- [ ] 知道确认超时 4.3 起只对 quorum 队列生效，以及超时后发生什么
- [ ] 能用实验 5、6 解释同一块表为什么会乱序
- [ ] 能比较单消费者、单活消费者、分区 + 单活三种保序做法
- [ ] 能对照 Spring 的 `acknowledge-mode`、`prefetch`、`default-requeue-rejected`、`concurrency`

> 依据：官方文档（4.4）Consumers、Consumer Acknowledgements and Publisher Confirms、Consumer Prefetch、Reliability Guide、Quorum Queues、Modulus Hash Exchange、Plugins；Amazon MQ 的 RabbitMQ 4.3 说明（x-modulus-hash 并入核心）；Spring AMQP 参考文档 Message Listener Container Configuration；其余为云端 4.4.1 实测。
