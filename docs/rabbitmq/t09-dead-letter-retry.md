# 死信与重试：失败的消息去哪里

> **在主线里的位置**：核心模块四第一篇。前面的专题解决了"消息怎么安全地到达消费者"；本篇解决"到了但**处理失败**怎么办"。对应八个丢失点里的 **⑦ 超过投递上限被丢**，以及 **⑧ 积压被挤掉或过期**的去向（溢出和过期本身在专题 11、专题 10 展开）。
> **前置**：专题 2（交换机、绑定、routing key、默认交换机）、专题 5（ack、reject / nack、退回队列、redelivered、prefetch）、专题 6（重复与幂等）、专题 7（quorum 队列、delivery-limit 初见）。本篇新出现的概念都在本篇定义。
> **读法**：先读第〇节"先看模型"，再读正文的推导和实测。
> **版本**：以 4.4 为准，与 3.13 的差异见 1.13 节；实验为**云端 4.4.1 实测**（单节点），客户端 pika 1.5.0；Spring 的结论来自 Spring AMQP、Spring Boot 的源码与文档。
> **说明**：本笔记公开发布，名称与数据均为虚构。
> **修订（2026-12-10）**：读者问"等待队列里的消息是不是由消费者转发、此后再也不回主队列""死信队列、停车场是不是 broker 的特殊类型"。补充：1.4 节说明"死信"是源队列的动作、死信交换机和死信队列都是普通对象；1.7 节加"谁动手"逐步表、配图和 `x-death` 读法；新增 1.9.1 节"broker 内置的零件 vs 我们拼的方案"；易混淆表、checklist 相应补充。

## 〇、先看模型（读正文之前）

### 0.1 例子里的角色

| 例子里的叫法 | 在消息系统里的角色 | 是谁的东西 |
|---|---|---|
| **网关** | **生产者** | 我们自己写的业务服务：发布电表读数。不是 RabbitMQ 的组件，也不是 API 网关 |
| **receiver** | **消费者** | 我们自己写的业务服务：取读数、算增量、写数据库 |
| **数据库** | receiver 的下游存储 | 不是 RabbitMQ 的东西。本篇的"暂时性失败"就是它不可用 |
| **值班的人 / 修复脚本** | 处理停车场里的消息 | 我们这边的人和工具 |

正文讲机制时一律说"生产者""消费者""broker"。

### 0.2 本篇的概念：一句话 + 在哪一侧 + 谁来写

按正文出现的顺序排列。

| 概念 | 一句话 | 在哪一侧 | 谁创建 / 谁写 |
|---|---|---|---|
| **毒消息**（poison message） | 无论试多少次都处理不了的消息，比如格式错误的读数 | 队列里 | 生产者发出的坏数据 |
| **立即重回** | 消费者 `reject` / `nack` 时带 `requeue=true`，消息马上回到队列再投（专题 5） | 消费者发起，broker 执行 | 消费者 |
| **投递计数**（`x-delivery-count`） | quorum 队列记的"这条消息被失败退回过几次" | broker，记在消息上 | broker |
| **投递上限**（delivery-limit） | 投递计数超过它，消息就被丢弃或转去死信；4.0 起默认 20 | quorum 队列的参数 | 声明队列或 policy |
| **死信**（dead letter） | 因为某种原因被队列"开除"的消息 | broker | broker 判定 |
| **死信交换机**（DLX，dead letter exchange） | 队列把死信重新发布到的那个交换机，本身就是一个普通交换机 | broker | 我们声明，并在源队列上配置 |
| **死信队列** | 绑定在死信交换机上、接收死信的普通队列 | broker | 我们声明 |
| **`x-death` 头** | broker 写在死信上的"履历"：从哪个队列、因为什么、第几次 | 消息头 | broker 写 |
| **死信策略** | 转发死信时要不要等确认：at-most-once（默认）/ at-least-once | quorum 队列参数 | 声明队列或 policy |
| **退避**（backoff） | 重试之间等待一段时间，而且可以越等越久 | 设计 | 我们 |
| **等待队列** | 只用来"放一会儿"的队列：设 TTL，过期后死信回主队列 | broker | 我们声明 |
| **延迟重试**（delayed retry） | 4.3 起 quorum 队列自带：退回的消息先在队列里等一段时间再投 | quorum 队列参数 | 声明队列或 policy |
| **停车场队列**（parking lot） | 存放"再试也没用"的消息，等人处理 | broker | 我们声明，消费者转存进去 |
| **重放**（replay） | 把停车场里修好的消息重新发回主队列 | 我们的工具 | 人或脚本 |

### 0.3 一张图：失败之后的几条路

![处理失败后的几条路：重试、停车场，以及不该走的立即重回](./images/t09-model.svg)

### 0.4 先给结论

| 问题 | 结论 | 正文 |
|---|---|---|
| 失败了直接退回队列（requeue=true）行不行？ | 不行。退回的消息回到**队头**马上再投：classic 队列 3 秒空转 1 万多次，后面的读数一条也处理不了；quorum 队列第 21 次投递后把它删掉 | 1.2 |
| 哪种退回会计入投递上限？ | `basic.reject` 会；4.3 起 `basic.nack` **不会**（实测 25 次都还在）。Spring AMQP 4.0.6 / 4.1.2 之前在异常时用的是 nack，配上 4.3+ 的 quorum 队列就是无限重投 | 1.3 |
| 死信交换机是什么？ | 队列在四种情况下（拒绝不重回、过期、超长、超投递上限）把消息重新发布到它；没配就直接丢 | 1.4 |
| `x-death` 里记了什么？ | 按（队列, 原因）记次数、时间、交换机、routing key；可以用来算"第几次重试" | 1.5 |
| 死信会不会丢？ | 默认会：转发死信不等确认，路由不到就没了。quorum 队列可以开 at-least-once：目标确认前一直留在源队列（实测每 180 秒重试一次） | 1.6 |
| 重试怎么做？ | 一定要带延迟。通用做法：TTL 等待队列 + 死信回流；4.3 起 quorum 队列自带延迟重试（实测 1 s → 2 s → 3 s） | 1.7、1.8 |
| 最后还失败呢？ | 转进停车场队列，带上错误原因，对原消息 ack；人工修复后重放。重试意味着重复处理，消费端要幂等 | 1.9 |

### 0.5 对照 Spring 写法

| 本篇机制 | Spring 里的对应与注意点 |
|---|---|
| 监听方法抛异常时 | 容器默认把消息**退回队列**（`default-requeue-rejected` 默认 true）——就是 1.2 的立即重回 |
| 不要重回 | 抛 `AmqpRejectAndDontRequeueException`（无论 `default-requeue-rejected` 怎么设都不重回），或者把 `default-requeue-rejected` 设为 false。不重回时，队列配了死信交换机就进死信，没配就丢 |
| 一定要重回 | 抛 `ImmediateRequeueAmqpException`（2.1 起） |
| 退回时用 reject 还是 nack | **看 Spring AMQP 版本**，见 1.3 节的对照表。旧版本用累计 nack，在 4.3+ 的 quorum 队列上不计入投递上限 |
| 客户端重试 | `spring.rabbitmq.listener.simple.retry.enabled: true`（默认关闭）：在监听线程里原地重试，初始间隔 1000 ms、乘数 1、最大间隔 10000 ms；次数属性在 Boot 4.x 叫 `max-retries`（默认 3），较早版本的属性名不同，以所用版本的属性表为准。重试期间这条消息一直占着消费者，进程重启后计数清零 |
| 客户端重试用完之后 | Spring Boot 默认装的是 `RejectAndDontRequeueRecoverer`（源码 `AbstractRabbitListenerContainerFactoryConfigurer`）：拒绝且不重回 → 进死信。注意：不经过 Boot、直接用 Spring AMQP 时，默认的 recoverer 只打一条 WARN 日志并**确认**消息——消息就没了。要转停车场可以用 `RepublishMessageRecoverer` |
| 声明 | `QueueBuilder.durable("meter.readings").quorum().deadLetterExchange("meter.parking").deliveryLimit(10)`；`overflow(...)` 有专门方法；死信策略、延迟重试没有专门方法，用 `withArgument("x-dead-letter-strategy", "at-least-once")`、`withArgument("x-delayed-retry-type", "failed")` 等。官方更推荐用 policy 配这些，改起来不用重新声明队列 |

### 0.6 正文怎么展开

1.1 问题 → 1.2 朴素做法：立即重回 → 1.3 投递上限与计数 → 1.4 死信交换机 → 1.5 `x-death` → 1.6 死信本身会不会丢 → 1.7 等待队列 → 1.8 4.3 的延迟重试 → 1.9 停车场与重放 → 1.10 一套推荐配置 → 1.11 串联图 → 1.12 局限 → 1.13 版本差异。

## 一、核心概念

### 1.1 问题：处理失败的消息怎么办？

**结论：失败分两种。暂时性失败过一会儿再试就能成功；永久性失败再试多少次都没用。两种失败需要不同的去处，而 RabbitMQ 自己分不清是哪一种，只能由消费者告诉它。**

从最小的例子开始，两条读数：

| 读数 | 情况 | 失败类型 |
|---|---|---|
| seq 1：`{"meter": "m1", "seq": 1, "energy_kwh": 1000.1}` | 数据库正在重启，写不进去 | 暂时性：几秒后就好 |
| seq 2：`{"meter": "m1", "seq": 2, "energy_kwh": "坏数据"}` | 读数格式错误 | 永久性：再试也没用 |

消费者手里只有三个动作（专题 5）：

| 动作 | 结果 | 问题 |
|---|---|---|
| ack | 消息删除 | 读数丢了 |
| 一直不确认 | 消息占着 prefetch 名额，最终触发消费者超时（专题 5） | 消费者被堵住 |
| reject / nack | 退回队列，或者不退回 | 退回去会怎样？不退回又去了哪？——本篇要回答的 |

### 1.2 朴素做法：失败就立即重回队列

**结论：退回的消息回到它原来的位置——队头，下一个投递的还是它。毒消息因此无限循环，并且堵住后面所有的消息；quorum 队列靠投递上限止住循环，代价是把它删掉。**

![毒消息立即重回：classic 无限循环，quorum 第 21 次后丢弃](./images/t09-poison.svg)

**实测**：队列里依次是毒消息 P、正常读数 m2、m3；一个消费者，prefetch 1；P 每次都 `reject(requeue=True)`，其他读数正常 ack，跑 3 秒：

```text
classic：3 秒内毒消息被投递 12556 次；正常读数在何时被处理：一条也没有；队列剩余 3 条
quorum：3 秒内毒消息被投递 21 次；正常读数在何时被处理：[(0.032, 2, '第 22 次投递'), (0.033, 3, '第 23 次投递')]；队列剩余 0 条
```

- **classic**：P 3 秒内被投递一万多次（三次运行分别是 6,963、15,139、12,556 次），m2、m3 一次都没轮上。prefetch 是 1，P 占着唯一的名额；退回后它又排在最前面，再投给同一个消费者。
- **quorum**：P 同样回到队头，但 quorum 队列给它计数，第 21 次投递后再被退回时把它删除（没配死信，所以是直接丢弃），之后 m2、m3 才被处理。
- prefetch 大于 1 时情况类似：消费者手里的空位被同一条消息反复占用，其他消息只能分到剩下的名额。

所以"失败就退回"只适合**偶发、马上重试就可能成功**的情况。对暂时性失败，它太快了（数据库几秒内不会恢复，一秒几千次重试只是空转）；对永久性失败，它永远不会成功。

### 1.3 投递上限与计数：哪种退回会计数

**结论：quorum 队列给每条消息记"失败退回的次数"，超过上限就丢弃或转去死信。4.3 起只有 `basic.reject`、连接断开这类"失败"才计数，`basic.nack` 退回不计数——用 nack 退回的毒消息会无限重投。**

**问题**：1.2 里 classic 队列停不下来，是因为没人记次数。那就让 broker 给每条消息记一个数。

**投递计数**的四要素：

| 要素 | 投递计数（`x-delivery-count`） |
|---|---|
| 归属与生命周期 | 每条消息一个，随消息存在 quorum 队列里；消息被确认或删除时一起消失 |
| 数据来源 | broker 在消息被"失败地"退回时加 1：`basic.reject`、AMQP 1.0 的 rejected、连接或 channel 断开时手里未确认的消息 |
| 操作主体与对象 | broker 拿它和队列的投递上限比：超过就不再投递，转去死信或丢弃 |
| 与相邻概念的配合 | 再次投递时写在消息头 `x-delivery-count` 里给消费者看；专题 5 的 `redelivered` 只是个"是否投递过"的真假标记，数不出次数 |

**推导出来的，还是单独记录的？** 必须单独记录：`redelivered` 只有真假两种值，推不出"第几次"；消费者自己记也不可靠（换了消费者、进程重启就没了）。所以 broker 把次数记在队列里，随日志一起复制（专题 7）。

**实测**：同一条消息取出后退回 25 次，分别用三种方式：

```text
reject        ：投递 21 次；最后一次投递的 x-delivery-count=20、x-acquired-count=20；之后队列里已经没有这条消息
nack          ：投递 25 次；最后一次投递的 x-delivery-count=None、x-acquired-count=24；之后队列里还有这条消息
nack_multiple ：投递 25 次；最后一次投递的 x-delivery-count=None、x-acquired-count=24；之后队列里还有这条消息
```

- `reject`：投递计数涨到 20，第 21 次投递后再被拒绝，消息被删除。
- `nack`（单条或 `multiple=True`）：投递计数根本没出现，25 次后消息还在——**永远不会触发上限**。
- `x-acquired-count`（4.3 新增）：不管哪种退回，只要消息被分配给消费者就加 1。上限看的是投递计数，不是它。

官方文档列出的规则：会加投递计数的有 AMQP 0-9-1 的 `basic.reject`、AMQP 1.0 的 rejected 和 `delivery-failed=true` 的 modified、客户端崩溃或连接断开；不会加的有 `basic.nack`、AMQP 1.0 的 released 和 `delivery-failed=false` 的 modified、集群内部分区、消费者超时。从 4.2 升级上来、靠 `basic.nack` 退回来触发上限的用户，官方建议改用 `basic.reject`，否则消息可能被无限重投。

**这对 Spring 意味着什么**：监听方法抛异常、需要退回时，Spring AMQP 的两种监听容器用的是什么方法？查源码（`BlockingQueueConsumer`、`DirectMessageListenerContainer`）的各个发布版本：

| Spring AMQP 版本 | 异常时退回用的方法 | 配 4.3+ 的 quorum 队列 |
|---|---|---|
| 3.2.x（查到 3.2.12）、4.0.0～4.0.5、4.1.0～4.1.1 | 累计 nack（`basicNack(最大 tag, multiple=true, requeue)`） | **不计数，毒消息无限重投** |
| 4.0.6、4.1.2、4.2.0 及以后 | 只有一条未确认且监听方法不会自己确认时，改用逐条 `basicReject`；其他情况仍是累计 nack | 计数，到上限后进死信 |

这个改动是 2026 年 8 月的提交 GH-3507（"Reject deliveries individually"），提交说明写的正是这个问题。Spring Boot 3.4、3.5 带的是 Spring AMQP 3.2.x，Boot 4.0 带的是 4.0.x。所以用旧版本时，要么升级，要么不依赖投递上限：在代码里按 `x-delivery-count` / `x-death` 自己判断次数，或者改用 1.7、1.8 的带延迟重试。

另外两种情况不受影响：classic 队列本来就没有投递上限；监听方法有 `Channel` 参数、可能自己确认时，Spring 仍用累计 nack（避免重复确认导致 channel 被关）。

### 1.4 死信交换机：给失败的消息一个去处

**结论：给队列配一个死信交换机后，被"开除"的消息不再消失，而是被 broker 重新发布到这个交换机，由它路由到死信队列。被开除的原因有四种。**

**问题**：1.3 的上限防住了死循环，可超限的消息被直接删了。要让它有个去处。

**做法**：在源队列上配置**死信交换机**（DLX）。它就是一个普通的交换机（专题 2），由我们自己声明、自己绑定队列。

四种原因（官方文档），以及 `x-death` 里对应的 `reason`：

| `reason` | 什么时候发生 |
|---|---|
| `rejected` | 消费者 `basic.reject` / `basic.nack` 且 `requeue=false` |
| `expired` | 单条消息的 TTL 到期（专题 10） |
| `maxlen` | 队列超过长度上限，消息被挤掉（专题 11） |
| `delivery_limit` | quorum 队列里投递计数超过上限 |

整个队列因为 `x-expires` 过期被删除时，里面的消息**不会**变成死信。

**怎么配**：

- policy 的 `dead-letter-exchange`、`dead-letter-routing-key`，或者队列参数 `x-dead-letter-exchange`、`x-dead-letter-routing-key`。两者都配了，**队列参数优先**。官方强烈推荐用 policy：随时能改，不用删队列重建。
- 死信交换机在声明队列时可以还不存在；但真到要转发死信时它还不存在，死信就被**悄悄丢弃**。
- **routing key**：队列配了死信 routing key 就用它；没配就沿用消息原来的 routing key（包括 `CC`、`BCC` 头带来的）。

**"死信"是谁的动作**：一条消息变成死信，broker 内部分两段——

| 段 | 谁做 | 做什么 | 特殊吗 |
|---|---|---|---|
| ① 死信 | **源队列**（消息原来所在的队列） | 发现消息满足上面四种原因之一，且自己配了死信交换机，就把消息**重新发布**到那个交换机：加上 `x-death` 履历（1.5），routing key 按上一条的规则定 | 特殊：本篇说的"死信"指的就是这一步 |
| ② 路由 | 死信交换机 | 按自己的类型和绑定投进队列 | 不特殊：和生产者发来的消息一样处理，交换机分不出这条是不是死信 |

由此推出三件事：

- **死信交换机、"死信队列"都是普通对象**：broker 里没有"死信队列"这种队列类型，这个名字只表示业务用途——"绑在死信交换机后面、用来接死信的队列"。同一个交换机可以既是某个队列的死信交换机，又是生产者平时发消息的主交换机（1.7 节的 `t9.main` 就是）。
- **配置写在源队列上**：想改失败消息的去处，改的是源队列的 `x-dead-letter-exchange` 或作用在它上面的 policy，不是去改死信交换机或死信队列。
- **`x-death` 是源队列写的**：所以里面记的 `queue` 是源队列的名字（下面实测里的 `t9.src.*`），不是接收死信的队列。死信会不会丢（1.6）也取决于源队列的死信策略。

![死信的路径，以及到达死信队列时消息上多了什么](./images/t09-xdeath.svg)

**实测**：四个源队列各制造一种死信，死信交换机 `t9.dlx`（fanout）绑定死信队列 `t9.dlq`：

```text
seq 1：到达时 exchange='t9.dlx' routing_key='t9.src.rejected'；x-first-death-reason=rejected，expiration=None
    x-death： {'count': 1, 'reason': 'rejected', 'queue': 't9.src.rejected', 'exchange': '', 'routing-keys': ['t9.src.rejected']}
seq 3：到达时 exchange='t9.dlx' routing_key='t9.src.maxlen'；x-first-death-reason=maxlen，expiration=None
    x-death： {'count': 1, 'reason': 'maxlen', 'queue': 't9.src.maxlen', 'exchange': '', 'routing-keys': ['t9.src.maxlen']}
seq 5：到达时 exchange='t9.dlx' routing_key='t9.src.limit'；x-first-death-reason=delivery_limit，expiration=None
    x-death： {'count': 1, 'reason': 'delivery_limit', 'queue': 't9.src.limit', 'exchange': '', 'routing-keys': ['t9.src.limit']}
seq 2：到达时 exchange='t9.dlx' routing_key='t9.src.expired'；x-first-death-reason=expired，expiration=None
    x-death： {'original-expiration': '100', 'count': 1, 'reason': 'expired', 'queue': 't9.src.expired', 'exchange': '', 'routing-keys': ['t9.src.expired']}
```

- 到达时的交换机变成了 `t9.dlx`，routing key 还是原来的（发布时用默认交换机、routing key = 队列名）。
- `x-death` 里的 `exchange` 是**原来**发布到的交换机（这里是空串，即默认交换机）。
- 长度上限设为 1，先发 seq 3、再发 seq 4：默认溢出策略挤掉队头，所以变成死信的是 seq 3。
- 过期的那条：原来的 TTL（100 ms）被移除，记在 `original-expiration` 里，到了死信队列不会再过期。它最后才到，是因为 classic 队列检查过期有时间差（专题 10 细讲）。

### 1.5 `x-death`：死信的履历

**结论：`x-death` 是一个数组，按（队列, 原因）合并，每项记次数；最新的在最前。用它可以知道一条消息"在哪个队列、因为什么、被开除过几次"，重试设计就靠它数次数。**

字段（官方文档）：`queue`、`reason`、`count`、`time`、`exchange`、`routing-keys`，过期的另有 `original-expiration`。另外两组头：

| 头 | 含义 |
|---|---|
| `x-first-death-queue / -reason / -exchange` | 第一次变成死信时的情况，写一次、之后不再改 |
| `x-last-death-queue / -reason / -exchange` | 最近一次的情况，每次死信都更新 |

**为什么要按（队列, 原因）合并**：消息在"主队列 → 等待队列 → 主队列"之间来回转时，每转一圈多一次死信。如果每次追加一项，消息头会越来越长；合并后，同一对（队列, 原因）只占一项，`count` 加 1。1.7 节的实验里，停车场里的消息有两项：（`t9.work`, rejected）count = 3、（`t9.wait.2s`, expired）count = 3。

**错误理解 vs 正确理解**：

- ✗ "`x-death` 的 count 就是重试次数。" ✓ 它只记**死信**事件。立即重回（requeue=true）不是死信，不会出现在 `x-death` 里；那种情况要看 `x-delivery-count`（仅 quorum 队列）。
- ✗ "死信循环一定会无限转下去。" ✓ broker 会检测循环：一条消息转了一圈又回到同一个队列，而这一圈里**没有任何一次是被拒绝的**（比如只靠过期来回转），broker 就丢弃它。1.7 的等待队列每一圈都有一次拒绝，所以不会被当成循环丢掉。

### 1.6 死信本身会不会丢：两种死信策略

**结论：默认（at-most-once）转发死信时不等确认，发出去就从源队列删掉，路由不到、目标不可用都会丢。quorum 队列可以开 at-least-once：目标确认前一直留在源队列里，定期重试。**

![两种死信策略：路由不到时的表现](./images/t09-strategy.svg)

**实测**：quorum 源队列拒绝 1 条消息（不重回），死信交换机此时没有任何绑定；6 秒后补上绑定：

```text
at-most-once：拒绝后 6 秒，源队列 messages / ready / unacked = ['0', '0', '0']
   补上绑定后：目标队列 30 秒内什么也没收到；源队列 messages = 0
at-least-once：拒绝后 6 秒，源队列 messages / ready / unacked = ['1', '0', '0']
   补上绑定后：目标队列在 173.3 秒后收到这条死信；源队列 messages = 0
```

- **at-most-once**：死信发出去就算完，没有任何队列接收，消息消失。classic 队列只有这一种。
- **at-least-once**：消息留在源队列里，算在 `messages` 里，但既不是 ready 也不是 unacked——诊断时看到"总数比 ready + unacked 多"，可能就是滞留的死信。
- **重试间隔**：负责转发的死信进程每隔 `dead_letter_worker_publisher_confirm_timeout` 重试一次，4.4.1 的默认值是 180000 ms（源码 `deps/rabbit/Makefile`，运行时 `application:get_env` 也是这个值）。所以补上绑定后要等将近 3 分钟。

开启 at-least-once 的条件（官方文档）：`dead-letter-strategy = at-least-once`；`overflow = reject-publish`（默认的 `drop-head` 会让它退回 at-most-once）；配置了死信交换机；特性开关 `stream_queue` 已开启。代价：每个队列一个死信进程，跑在 leader 节点上，消息体放在内存里；没送出去的死信占着源队列的长度上限；重试可能让目标收到重复的死信；从 at-least-once 改回 at-most-once 时，还没被目标确认的死信会被删除。

### 1.7 重试要带延迟：等待队列

**结论：暂时性失败要"过一会儿"再试。通用做法是用一个带 TTL 的等待队列：失败的消息拒绝（不重回）→ 死信进等待队列 → TTL 到期 → 再死信回主交换机。第几次重试靠 `x-death` 数。**

一步一步搭：

1. 主队列 `t9.work` 配死信交换机 `t9.retry`：消费者失败时 `reject(requeue=false)`，消息进 `t9.retry`。
2. `t9.retry` 绑定等待队列 `t9.wait.2s`：这个队列设 `x-message-ttl = 2000`，**不挂任何消费者**，消息只在里面"放着"。
3. 等待队列配死信交换机 `t9.main`（主交换机）：2 秒后消息过期，变成死信回到主交换机，沿用原来的 routing key `reading`，重新进主队列。
4. 消费者数 `x-death` 里（`t9.work`, rejected）那一项的 `count`，加 1 就是第几次尝试；到了上限就转停车场（1.9 节）并 ack。

![等待队列的拓扑与实验时间线](./images/t09-retry.svg)

上面四步是**配置**。换成跟着一条失败的读数走一圈，看每一步是谁在动手：

![一条失败的读数绕一圈：每一步是谁在动手](./images/t09-who.svg)

| 步 | 消息在哪 | 谁动手 | 做了什么 | 消息去哪 |
|---|---|---|---|---|
| ① | 主队列 `t9.work` | 消费者 | 处理失败，调用 `reject(requeue=false)`——只拒绝，不发布任何消息 | — |
| ② | 主队列 | broker（主队列自己） | 按 1.4 节的规则执行死信：重新发布到 `t9.retry`，`x-death` 记（`t9.work`, rejected） | `t9.retry` |
| ③ | `t9.retry` | broker（路由） | 按绑定投递 | 等待队列 `t9.wait.2s` |
| ④ | 等待队列 | 没人动它 | 没有消费者，放着等 2 秒 | — |
| ⑤ | 等待队列 | broker（等待队列自己） | 过期，执行死信：发布到 `t9.main`，`x-death` 记（`t9.wait.2s`, expired） | `t9.main` |
| ⑥ | `t9.main` | broker（路由） | 用原来的 routing key `reading` 路由 | **回到主队列 `t9.work`** |
| ⑦ | 主队列 | 消费者 | 再处理一次：成功就 ack；失败且没到上限回到 ①；到了上限，自己把消息发进停车场，再 ack 原消息 | 结束或停车场 |

消费者只在 ① 和 ⑦ 出手；② 到 ⑥ 全是 broker 按两个队列的参数自动完成。消息在"主队列 ↔ 等待队列"之间来回，每一圈都回到主队列由消费者重新处理。

| 错误理解 | 正确理解 |
|---|---|
| 失败的消息由消费者转发到等待队列 | 消费者只调用 reject(requeue=false)；转发是主队列按死信配置自动做的 |
| 进了等待队列就再也不回主队列 | TTL 到期后死信回主交换机，重新进主队列，由消费者再处理 |
| 消息在"等待队列和死信队列"之间轮转 | 在"主队列和等待队列"之间轮转；`t9.retry`、`t9.main` 是交换机，不存消息 |

**实测**：数据库前 5 秒不可用；seq 2 是格式错误的读数；最多试 4 次：

```text
[ 0.00s] seq 1 第 1 次尝试：数据库不可用 → reject（不重回），进等待队列 2 秒
[ 0.00s] seq 2 第 1 次尝试：读数格式错误 → reject（不重回），进等待队列 2 秒
[ 2.01s] seq 1 第 2 次尝试：数据库不可用 → reject（不重回），进等待队列 2 秒
[ 2.01s] seq 2 第 2 次尝试：读数格式错误 → reject（不重回），进等待队列 2 秒
[ 4.01s] seq 1 第 3 次尝试：数据库不可用 → reject（不重回），进等待队列 2 秒
[ 4.01s] seq 2 第 3 次尝试：读数格式错误 → reject（不重回），进等待队列 2 秒
[ 6.01s] seq 1 第 4 次尝试：写库成功 → ack
[ 6.01s] seq 2 第 4 次尝试：读数格式错误 → 已达 4 次，转入停车场并 ack
停车场里： {"meter": "m1", "seq": 2, "energy_kwh": "坏数据"} | 头： {'x-attempts': 4, 'x-error': '读数格式错误'}
    x-death： {'count': 3, 'reason': 'expired', 'queue': 't9.wait.2s', 'exchange': 't9.retry', 'routing-keys': ['reading']}
    x-death： {'count': 3, 'reason': 'rejected', 'queue': 't9.work', 'exchange': 't9.main', 'routing-keys': ['reading']}
```

- **从 `x-death` 读出"转了几圈"**：停车场里那条 seq 2 的两行 `x-death`——（`t9.work`, rejected）count 3 说明它**在主队列被拒绝了 3 次**，（`t9.wait.2s`, expired）count 3 说明在等待队列里过期了 3 次。如果消息离开主队列后不再回来，第一项只能是 1。合起来就是"主队列 → 等待队列 → 主队列"转了 3 圈，第 4 次在主队列处理时到了上限。
- 等待期间，主队列里的其他读数照常处理——失败的消息不在主队列里。
- seq 2 本来第一次就可以判定为永久失败，直接转停车场；这里让它也重试，是为了展示"次数用完"的路径。实际代码里，**能识别的永久失败应该立即进停车场**，不浪费重试。
- 转停车场时，把原来的消息头（含 `x-death`）带过去，再加上错误原因：处理的人能看到完整的历史。

**几个设计要点**：

- **用队列级 TTL，不用单条消息 TTL**：单条消息 TTL 只在消息到达队头时才检查，不同 TTL 的消息放在同一个队列里会互相耽误（专题 10 的队头阻塞）。等待队列用 `x-message-ttl`，所有消息等一样久，就不存在这个问题。
- **想要越等越久**：建几个档位的等待队列（比如 1 s、10 s、60 s），按 `x-death` 里的次数决定发往哪一档。这时消费者要自己把消息发到对应档位的交换机，再 ack 原消息，而不是简单地 reject——源队列的死信配置只能指向一个固定的交换机，表达不了"第几次去哪一档"。这是唯一由消费者自己"转发"的情形；注意这时主队列里没有发生死信（消费者是 ack 不是 reject），`x-death` 里不会再有新的（`t9.work`, rejected）记录，次数要自己写在消息头里（比如 1.7 实验里的 `x-attempts`）。
- **顺序会被打乱**：失败的读数绕了一圈回来，排到了后来的读数后面。累计读数算增量对顺序敏感（专题 5、专题 6），receiver 要按时间戳处理，而不是按到达顺序。

### 1.8 4.3 起：quorum 队列自带的延迟重试

**结论：4.3 起 quorum 队列可以让退回的消息先在队列里等一段时间再投，等待时间随失败次数增加；不需要等待队列，也不堵住后面的消息。**

队列参数（或 policy 的同名去掉 `x-` 前缀的键）：

| 参数 | 含义 |
|---|---|
| `x-delayed-retry-type` | `disabled`（默认）/ `all`（所有退回都延迟）/ `failed`（只延迟计入投递计数的退回，如 reject、连接断开）/ `returned`（只延迟不计数的退回，如 nack） |
| `x-delayed-retry-min` | 最小延迟（毫秒），开启时必填 |
| `x-delayed-retry-max` | 最大延迟（毫秒），可选 |

延迟的算法（官方文档）：`min(最小延迟 × 投递计数, 最大延迟)`。

![4.3 延迟重试：毒消息按 1 s、2 s、3 s 退避，正常读数不受影响](./images/t09-delayed.svg)

**实测**：`failed`、最小 1000 ms、最大 3000 ms；毒消息每次 `reject(requeue=True)`：

```text
[ 0.00s] 毒消息：x-delivery-count=None → reject(requeue=True)
[ 0.00s] 正常读数 seq 2 → ack
[ 0.01s] 正常读数 seq 3 → ack
[ 1.01s] 毒消息：x-delivery-count=1，距上次退回 1.00 s → reject(requeue=True)
[ 3.01s] 毒消息：x-delivery-count=2，距上次退回 2.00 s → reject(requeue=True)
[ 6.01s] 毒消息：x-delivery-count=3，距上次退回 3.00 s → reject(requeue=True)
[ 9.02s] 毒消息：x-delivery-count=4，距上次退回 3.01 s → reject(requeue=True)
[12.02s] 毒消息：x-delivery-count=5，距上次退回 3.01 s → reject(requeue=True)
```

- 间隔 1 s → 2 s → 3 s → 3 s，与公式一致。官方文档里的示例表（最小 1000、最大 30000）把第 4 次写成 30000 ms，与公式算出的 4000 ms 对不上；按实测，以公式为准。
- 正常读数在 0.00 s、0.01 s 就被处理：等待中的毒消息不占队头。
- 投递上限照常生效：默认 20 次后丢弃或进死信。
- **和 Spring 的配合**：类型选 `failed` 时，只有计数的退回才会延迟。1.3 节里旧版 Spring 用 nack 退回、不计数，选 `failed` 就不会延迟——那时要么升级 Spring，要么选 `all`。

**和等待队列比**：

| | 等待队列（1.7） | 延迟重试（1.8） |
|---|---|---|
| 版本 | 任何版本，classic 和 quorum 都行 | 4.3+，只有 quorum 队列 |
| 额外的拓扑 | 重试交换机 + 等待队列（多档就更多） | 无，几个队列参数 |
| 等待中的消息在哪 | 等待队列里，主队列看不到 | 主队列里，计入长度，但不会投递 |
| 消费者要写的逻辑 | 数 `x-death`、转发到对应档位 | 只要 reject(requeue=true)；数 `x-delivery-count` 决定何时放弃 |
| 递增方式 | 想怎么分档都行 | 线性递增到最大值 |

### 1.9 兜底：停车场与重放

**结论：再试也没用的消息转进停车场队列，带上错误原因，然后对原消息 ack；由人或脚本查看、修复后重放回主队列。停车场的长度要报警。**

为什么不直接把死信队列当停车场用？可以，但分开更清楚：

| | 死信队列 | 停车场队列 |
|---|---|---|
| 谁放进去 | broker（四种原因自动转发） | 消费者主动转存 |
| 带了什么信息 | `x-death`：队列、原因、次数 | 可以加上业务层面的错误信息（异常类型、校验失败的字段） |
| 用途 | 兜住"意外"：超限、过期、挤掉 | 存放"确认需要人处理"的消息 |

两者也可以合并：让 delivery-limit 超限、永久失败都死信到同一个交换机，绑定同一个停车场队列（1.10 节就是这么配的），再用 `x-death` 的 `reason` 区分。

**重放**：修好数据或代码后，把停车场里的消息重新发布到主交换机。可以写个小脚本（取出、发布并等 confirm、再 ack 停车场里的那条），也可以用 Shovel 插件（速览 17）。重放的消息会被再处理一次，**消费端必须幂等**（专题 6）——那条读数可能在失败前已经写进去了一半。

**报警**：停车场里有消息，就意味着有读数没有入库。报警阈值可以是"长度 > 0"，并带上最早一条的时间。

#### 1.9.1 回头看：broker 内置的零件 vs 我们拼的方案

**结论：broker 没有"死信队列""等待队列""停车场队列"这些类型——它们都是普通队列，名字只表示业务用途。broker 内置的是一组挂在普通队列参数上的机制（零件）；"重试 → 兜底 → 重放"这条链路是我们用零件拼出来的方案，所以同一个目标有不同拼法。**

broker 内置的零件（消费者自己做不到：它看不到队列里每条消息被投递了几次、什么时候过期，也没法在 broker 删掉消息之前插手）：

| 零件 | 是什么 | 本篇 |
|---|---|---|
| 死信动作 | 源队列在四种情况下把消息重新发布到 `x-dead-letter-exchange` | 1.4 |
| `x-death` 履历 | 死信时自动写进消息头 | 1.5 |
| 投递计数与上限 | quorum 队列记投递次数，超过 `delivery-limit` 就死信或丢弃 | 1.3 |
| 过期（TTL） | 消息或队列到时自动过期 | 1.7、专题 10 |
| at-least-once 死信 | 转发死信时等目标确认 | 1.6 |
| 延迟重试（4.3 起） | quorum 队列退回的消息先等一段时间再投 | 1.8 |

我们拼的方案：

| 方案 | 用到的零件 + 我们自己的部分 |
|---|---|
| 等待队列重试（1.7） | 死信动作 + TTL + `x-death`；我们声明一个不挂消费者的普通队列，消费者自己数次数 |
| 停车场（1.9） | 一个不挂消费者的普通队列；消息由消费者转存，或由死信动作送来 |
| 重放（1.9） | 我们的脚本，或 Shovel 插件 |
| 什么算永久失败、试几次、最后放哪 | 全由我们决定，broker 不知道 |

同一个目标的不同拼法：3.13～4.2 用"等待队列 + `x-death` 计数"，4.3+ 可以直接用"延迟重试 + `delivery-limit`"（1.10 的对照表）。停车场队列一般也建成 quorum 队列——在 broker 里唯一真正的"类型"是 `x-queue-type`（classic / quorum / stream），里面放的是还没入库的读数，丢了就真没了。

### 1.10 一套推荐配置（以电表读数为例）

**结论：4.3+ 用 quorum 队列 + 延迟重试 + 投递上限 + at-least-once 死信到停车场；更早的版本用等待队列。** 这是根据本篇的实验和文档给出的建议，不是唯一答案。

| 项 | 4.3+ | 3.13～4.2 |
|---|---|---|
| 主队列 | quorum 队列 `meter.readings` | quorum 队列（3.13 要显式设投递上限） |
| 暂时性失败 | 消费者 `reject(requeue=true)`；队列 `delayed-retry-type = failed`、`min = 1000`、`max = 60000` | 消费者 `reject(requeue=false)`；等待队列 + 死信回流（1.7） |
| 放弃条件 | `delivery-limit = 10`：前后约 1 分钟（1+2+…+10 秒）后放弃 | 消费者数 `x-death` 次数，达到上限转停车场 |
| 永久性失败 | 消费者 `reject(requeue=false)` → 直接进死信 | 消费者转停车场并 ack |
| 死信去处 | `dead-letter-exchange = meter.parking` → 停车场队列 | 同左 |
| 死信策略 | `dead-letter-strategy = at-least-once`，`overflow = reject-publish`，设 `max-length` | 同左（需要主队列是 quorum） |
| 消费端 | 幂等写库；按时间戳处理乱序（专题 6） | 同左 |
| Spring | Spring AMQP ≥ 4.0.6 / 4.1.2，或在代码里显式 reject | 同左 |

这些都用 **policy** 配，不写进代码里的队列参数：以后调整次数、延迟，不用删队列重建。

### 1.11 串联图

![从处理失败到停车场的因果链](./images/t09-chain.svg)

### 1.12 局限与适用边界

- **RabbitMQ 分不清失败类型**：哪种失败该重试、哪种该直接放弃，只能由消费者判断。判断错了，要么把永久失败重试到上限，要么把暂时失败过早放进停车场。
- **死信默认会丢**：at-least-once 只有 quorum 队列支持，而且有内存、CPU 和"源队列被死信塞满"的代价。
- **重试打乱顺序**：无论哪种重试方式，失败的消息都会排到后来的消息后面。
- **at-least-once 的重试间隔很长**：默认 180 秒，目标恢复后要等最多 3 分钟。可以在 `advanced.config` 里调，本篇没有测试调小后的影响。
- **实验条件**：单节点、本机；毒消息的投递次数随机器性能变化，只说明量级。
- **本篇没覆盖**：消费者超时（专题 5）；溢出策略的细节（专题 11）；单条消息 TTL 的队头阻塞（专题 10）。

### 1.13 版本差异

| 版本 | 变化 |
|---|---|
| 3.10 | quorum 队列支持 at-least-once 死信、支持消息 TTL；新增死信相关的 Prometheus 指标 |
| 3.13 | quorum 队列默认**没有**投递上限，要显式设置 |
| **4.0** | quorum 队列默认投递上限 20 |
| **4.3** | `basic.nack` 退回不再计入投递计数；新增 `x-acquired-count`；新增延迟重试；全局 QoS 移除 |
| 4.4 | quorum 队列原生延迟消息（专题 10） |
| Spring AMQP 4.0.6 / 4.1.2 / 4.2.0 | 单条消息异常时改用 `basicReject` 退回（GH-3507） |

从 3.13 升到 4.x 要特别留意：以前"无限重试"的 quorum 队列，升级后第 21 次投递就会把消息丢掉——升级前先配好死信。从 4.2 升到 4.3+ 要留意反方向的变化：靠 nack 触发上限的消费者，升级后会无限重投。

## 二、易混淆 / 易错点

| 易混淆点 | 说明 |
|---|---|
| requeue=true ≠ 稍后重试 | 回到队头**马上**再投 |
| reject ≠ nack（在 4.3+ 的 quorum 队列上） | reject 计入投递上限，nack 不计 |
| `redelivered` ≠ 投递次数 | 前者只是真假标记；次数看 `x-delivery-count`（仅 quorum） |
| `x-death` 的 count ≠ 所有重试次数 | 只记死信事件；立即重回不算 |
| 死信交换机 ≠ 特殊的交换机 | 就是普通交换机，只是被源队列"指定"了 |
| "死信" ≠ 交换机的路由方式 | 是源队列把消息加上履历后重新发布；交换机照常路由 |
| 死信队列、等待队列、停车场 ≠ 队列类型 | 都是普通队列，名字只表示业务用途 |
| 等待队列重试 ≠ 消费者转发 | 消费者只 reject；搬运由 broker 完成（分档退避除外） |
| 进了等待队列 ≠ 离开主队列 | 每一圈都回到主队列，由消费者重新处理 |
| 配了死信 ≠ 死信不会丢 | 默认 at-most-once，路由不到就没了 |
| 整个队列过期 ≠ 消息变死信 | `x-expires` 删队列时，消息不会被死信 |
| at-least-once ≠ 不重复 | 重试可能让目标收到重复的死信 |
| Spring 默认 recoverer ≠ 进死信 | 纯 Spring AMQP 默认只打日志并确认；Boot 默认才是拒绝不重回 |
| 停车场 ≠ 垃圾桶 | 里面每条都是没入库的读数，要报警、要处理 |

## 三、诊断实践

### 3.1 实验汇总（云端 4.4.1，单节点）

1. 毒消息立即重回：classic 3 秒空转一万多次、堵住后面的消息；quorum 第 21 次后丢弃（1.2 节）。
2. reject / nack 计数：nack 不计入投递上限（1.3 节）。
3. 四种死信原因与 `x-death`（1.4、1.5 节）。
4. 两种死信策略：路由不到时丢失 / 滞留并每 180 秒重试（1.6 节）。
5. 等待队列重试 + 停车场（1.7 节）。
6. 4.3 延迟重试：1 s → 2 s → 3 s（1.8 节）。

### 3.2 出问题时看哪里

| 现象 | 先看什么 | 可能原因 |
|---|---|---|
| 消费者 CPU 高、日志里同一条消息反复报错、其他消息不动 | 消息的 `redelivered`；管理界面里该队列的重投速率（redeliver） | 毒消息立即重回（1.2） |
| quorum 队列里的消息"凭空消失" | 队列有没有死信配置；消息头 `x-delivery-count` | 超过投递上限被丢弃 |
| 升级到 4.3 后毒消息停不下来 | 消费者用的是 nack 还是 reject；Spring AMQP 版本 | nack 不计数（1.3） |
| 死信队列里少了消息 | 死信交换机是否存在、绑定是否正确；死信策略 | at-most-once 下路由不到就丢 |
| 队列 messages 比 ready + unacked 多 | 死信策略是否 at-least-once；死信目标是否可达 | 滞留的死信（1.6） |
| 主队列不再接收发布（reject-publish） | 队列长度、滞留的死信数量 | at-least-once 的死信送不出去，把源队列塞满 |
| 重试的读数顺序乱了 | 消费端是否按时间戳处理 | 重试本来就会打乱顺序 |
| 停车场持续增长 | 停车场消息头里的 `x-error`、`x-death` 原因分布 | 上游数据格式变了，或下游长时间不可用 |

常用命令与指标：

```bash
rabbitmqctl list_queues name type messages messages_ready messages_unacknowledged   # 三个数对不上，可能有滞留的死信
rabbitmqctl list_policies                                                           # 死信、投递上限、延迟重试是不是由 policy 配置的
rabbitmqctl list_queues name arguments                                              # 队列参数（参数优先于 policy）
```

Prometheus 插件有按原因统计的死信计数（3.10 起），例如 `rabbitmq_global_messages_dead_lettered_delivery_limit_total` 记录因超过投递上限而被死信或丢弃的消息；完整的指标名放在速览 16。

### 3.3 本地复现

单节点即可：

```bash
docker run -d --name rmq -p 5672:5672 -p 15672:15672 rabbitmq:4.4-management   # 标签先 pull 确认
export RMQCTL="docker exec rmq rabbitmqctl"
pip install pika
python3 t09.py loop       # 也可以：count / xdeath / strategy / retry / delayed
```

脚本：<a href="/xbb-notes/rabbitmq/t09.py" target="_blank">t09.py</a>（会删除并重建以 `t9.` 开头的测试队列和交换机）。`strategy` 要等 3 分钟左右。

## 四、与其他章节的关联

| 专题 | 关联 |
|---|---|
| 专题 2 路由 | 死信交换机就是普通交换机；死信沿用原 routing key |
| 专题 5 消费确认 | reject / nack / requeue / redelivered；消费者超时；退回打乱顺序 |
| 专题 6 幂等 | 重试和重放都意味着重复处理 |
| 专题 7 quorum 队列 | 投递计数随日志复制；默认投递上限 |
| 专题 8 集群与故障 | 连接断开时未确认的消息退回，并计入投递计数 |
| 专题 10 延迟消息 | 单条消息 TTL 的队头阻塞；4.4 的原生延迟 |
| 专题 11 流控与积压 | 溢出策略 `drop-head` / `reject-publish` / `reject-publish-dlx` 与死信的关系 |
| 专题 12 综合 | 故障演练：制造毒消息 |
| 已学 MQTT | MQTT 没有死信概念，处理失败的消息由应用自己兜底 |
| 已学 Redis | Redis Streams 的待确认列表里，消息被认领的次数也要靠应用判断何时放弃 |

## 五、复习 checklist

- [ ] 能说出暂时性失败和永久性失败的区别，以及各自应该去哪
- [ ] 能解释立即重回为什么会无限循环并堵住后面的消息
- [ ] 能说出 quorum 队列的投递计数由谁记、什么时候加 1、为什么不能由 `redelivered` 推出来
- [ ] 知道 4.3 起 reject 和 nack 在投递上限上的区别，以及它对旧版 Spring 的影响
- [ ] 能说出死信的四种原因，以及死信交换机不存在时会怎样
- [ ] 能读懂 `x-death`：按什么合并、count 记的是什么、最新的在哪
- [ ] 能说出 at-most-once 和 at-least-once 的区别、开启条件和代价
- [ ] 能画出等待队列的拓扑，并说明为什么用队列级 TTL
- [ ] 能说出一条失败消息绕一圈时每一步是谁在动手，以及怎么从 `x-death` 读出转了几圈
- [ ] 能说出"死信"是谁的动作、配置写在哪
- [ ] 能区分 broker 内置的零件和我们拼出来的方案
- [ ] 能说出 4.3 延迟重试的参数和延迟算法，以及它和等待队列的取舍
- [ ] 能说出停车场和死信队列的分工，以及重放为什么要求幂等
- [ ] 知道 Spring 里 `default-requeue-rejected`、两种异常、客户端重试和 recoverer 的默认行为

> 依据：官方文档（4.4）Dead Letter Exchanges、Quorum Queues（Poison Message Handling、Delayed Retry、Dead Lettering）、Time-To-Live；官方博客 At-Least-Once Dead Lettering（2022）与 3.10 发布说明；RabbitMQ 4.4.1 源码 `deps/rabbit/Makefile`、`rabbit_fifo_dlx_worker.erl`；Spring AMQP 源码 `BlockingQueueConsumer`、`DirectMessageListenerContainer` 与提交 GH-3507，Spring AMQP 参考文档 Resilience 一节；Spring Boot 源码 `AbstractRabbitListenerContainerFactoryConfigurer`、`RabbitProperties` 与属性表；其余为云端 4.4.1 实测。
