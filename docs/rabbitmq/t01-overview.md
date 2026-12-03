# RabbitMQ 全景：一条消息的完整旅程

> **在主线里的位置**：核心模块一的第一篇。先把"一条电表读数从网关到 receiver"的全过程走一遍，画出后面 11 个核心专题都要挂上去的地图——**一条消息的八个丢失点**。
> **本篇回答**：为什么要在网关和 receiver 之间放一个 broker；broker 里的队列、交换机、绑定、连接、channel、vhost 各自从哪个缺口推出来；出问题时从哪里看。
> **版本**：基线 RabbitMQ 4.4.x；实验为**云端 4.4.1 实测**（Erlang/OTP 27.3.4.6，Python 客户端 pika 1.5.0）。
> **说明**：本笔记公开发布，例子中的名称、字段、数据全部虚构，不对应任何真实系统。

## 一、核心概念

### 1.1 先数清角色

本篇只有三个角色，后面所有专题都沿用：

| 角色 | 做什么 |
|---|---|
| 网关 | 从电表收到读数，往外发 |
| receiver | 拿到读数，用"上一条读数"算出本区间增量，写进数据库 |
| 数据库 | 存结果 |

贯穿例子里的第一条消息：

```
reading-1 = { meter: "m1", ts: "2026-12-01T00:15:00Z", energy_kwh: 1000.5 }
含义：电表 m1 在 00:15 的累计电量读数（只增不减）
```

### 1.2 问题：网关直接调用 receiver 会怎样

最朴素的做法：网关收到 reading-1，直接调 receiver 的接口。逐个看三种情况（输入 → 发生什么 → 结果）：

| 情况 | 发生什么 | 结果 |
|---|---|---|
| receiver 正在重启，30 秒不可用 | 网关调用失败 | 这 30 秒的读数要么网关自己存着，要么丢掉 |
| 网关断网 1 小时后恢复，一次性补传 10 万条 | 10 万次调用同时打到 receiver | receiver 和数据库被压垮 |
| receiver 写库失败 | 网关得知失败 | 网关要自己实现重试、退避、记录失败 |

**朴素补救**：在网关进程里加一个内存缓冲，失败的先放着慢慢重发。

**它的缺陷**：
- 网关进程一重启，缓冲里的读数就没了；
- 每个发消息的服务都要自己实现一遍缓冲、重试、限速；
- 以后"告警服务"也要读数，网关还得再管一份缓冲、再调一个接口。

**推出设计**：把"代为保管、按需转交"从网关里拿出来，做成一个独立的服务。这个服务叫 **broker**（消息中间件服务器）。发消息的一方叫**生产者**（producer，这里是网关），收消息的一方叫**消费者**（consumer，这里是 receiver）。

> **类比（全篇沿用）：快递分拣中心。** 网关是寄件人，receiver 是收件人，broker 是分拣中心。寄件人把包裹交给分拣中心就可以走了，收件人不在家时包裹在中心的货架上等着。

### 1.3 第一个结构：队列（货架）

**缺口**：broker 收下 reading-1 之后，总得有个地方放着，等 receiver 来拿。

**设计**：broker 里开一块按先后顺序排队的存储区，叫**队列**（queue）。例子里的队列名是 `meter.readings`。官方文档的说法是：队列存放消息，直到应用把它消费掉。

| 四要素 | 队列 |
|---|---|
| 归属与生命周期 | 属于某个 vhost（1.8 节）。被**声明**（declare）时创建，被删除时销毁；声明时可以设置 durable（broker 重启后队列定义还在，细节在专题 3） |
| 数据来源 | 生产者发布的消息，经交换机分配进来（1.4 节） |
| 操作主体与对象 | 消费者从队列取消息；队列记录每条消息现在处于什么状态 |
| 与相邻概念的配合 | 只负责"存"和"按顺序交出去"，不负责"决定消息该进哪个队列" |

**receiver 怎么取**：有两种方式。
- **推送**：receiver 先向队列注册"我要消费"（AMQP 方法 `basic.consume`），之后 broker 有消息就主动推过来。注册后的这个身份叫**消费者**，broker 给它一个**消费者标签**（consumer tag）用来区分。
- **拉取**：receiver 每次主动问一句"有没有消息"（`basic.get`）。

官方文档推荐推送；拉取（轮询）效率很低，尤其在队列经常为空时，除集成测试外都不建议用。

**推出去就删吗？** 不能。如果 broker 推出 reading-1 就删掉，而 receiver 写库前崩溃了，这条读数就永远丢了（这是后面的**丢失点 ⑥**）。所以 broker 推出去以后先留着，等 receiver 回一句"处理完了"才删。这句回话叫**确认**（acknowledgement，简称 ack，细节在专题 5）。

于是队列里的消息分成两种状态：

```
            推给消费者            消费者回 ack
  ready  ────────────────▶  unacked  ──────────────▶  删除
（等着被推送）          （已推出、等确认）
```

- **ready**：还在队列里排队、没推给任何消费者；
- **unacked**：已经推给某个消费者、还没收到确认。

> **易混淆（"现在的状态"）**：管理界面里"队列消息数"= ready + unacked。ready 为 0 不代表都处理完了，unacked 的消息还在 broker 手里。

### 1.4 第二个结构：交换机（分拣台）

**缺口**：现在网关直接把读数放进 `meter.readings`。告警服务也要读数，就得再建一个队列 `meter.alerts`。网关怎么办？
- 网关必须知道所有下游队列的名字，每加一个下游就改一次网关代码；
- 生产者和消费者又绑在一起了，这正是 1.2 节想解开的耦合。

**设计**：网关不再自己挑队列，而是把消息交给一个**分拣台**，并在消息上贴一个**地址标签**。分拣台按规则表决定这条消息放进哪些队列。分拣台叫**交换机**（exchange），地址标签叫 **routing key**（路由键）。

| 四要素 | 交换机 |
|---|---|
| 归属与生命周期 | 属于某个 vhost。声明时创建，删除时销毁 |
| 数据来源 | 它自己**不存消息**。官方文档的描述是：刚声明的交换机就是一张有名字的、空的路由表，由绑定（1.5 节）填进规则 |
| 操作主体与对象 | 每条消息发布时，交换机拿消息的 routing key 去对照自己的规则表，算出要进的队列（零个或多个） |
| 与相邻概念的配合 | 交换机只"分"，队列只"存"。网关只认交换机，receiver 只认队列，两边互不知道对方 |

> **错误理解**：交换机里会缓存一些消息。
> **正确理解**：交换机不存消息，算完去向就结束了。如果一个队列都没算出来，这条消息就没地方去——这是**丢失点 ③**，专题 2 专门讲。

### 1.5 第三个结构：绑定（规则表里的一行）

**缺口**：交换机的规则表里，一条规则长什么样？

**设计**：一条规则 = （哪个交换机，送到哪个队列，匹配什么键），叫**绑定**（binding）。绑定上的那个键叫 **binding key**。

从最小的情况开始——**一条绑定**：

```
绑定：meter ──(binding key = "reading")──▶ meter.readings
```

一条消息进来时的判断（以最简单的"键完全相等"规则为例；交换机还有别的匹配规则，专题 2 讲）：

| 输入 | 规则 | 输出 |
|---|---|---|
| reading-1，routing key = `reading` | `reading` = `reading` | 放进 `meter.readings` |
| 另一条消息，routing key = `alarm` | `alarm` ≠ `reading` | 没有队列匹配 → 消息没地方去 |

| 四要素 | 绑定 |
|---|---|
| 归属与生命周期 | 属于交换机所在的 vhost；`queue.bind` 创建，`queue.unbind` 或交换机/队列被删时销毁 |
| 数据来源 | 由应用（或运维）声明，broker 作为元数据保存 |
| 操作主体与对象 | 交换机拿**消息的 routing key** 和**每条绑定的 binding key** 比较；比较的是**发布那一刻**的绑定表 |
| 与相邻概念的配合 | 绑定把交换机和队列连起来；增删绑定不需要改网关代码 |

> **易混淆①（同名不同义）**：`rabbitmqctl list_bindings` 输出里有一列叫 `routing_key`，它其实是**绑定上的 binding key**，不是某条消息的 routing key。很多资料两者都叫 routing key。
> **易混淆②（某一时刻的状态）**：去向在**发布那一刻**按当时的绑定表决定。先发一条 `alarm`，再补上 `alarm` 的绑定，之前那条也不会补进来（专题 2 实验 4 实测：补绑定后队列为 0 条）。

### 1.6 默认交换机：看起来像"直接发给队列"

实验里列出交换机时，第一行是一个**名字为空字符串**的 direct 交换机；列出绑定时，有一条从它指向 `meter.readings`、键就等于队列名的绑定（见第三节输出 A1、A2）。

这是**默认交换机**。官方文档的规则：broker 预先声明好它，每个队列一创建就自动以"队列名"为键绑定上去；不允许对它手动增删绑定（专题 2 实验 7 实测：返回 `403 ACCESS_REFUSED`）。

> **错误理解**："发消息时 exchange 填空、routing key 填队列名"就是绕过交换机直接发到队列。
> **正确理解**：消息仍然经过交换机，只是经过的是默认交换机，并且靠那条自动绑定送到同名队列。

### 1.7 第四个结构：连接与 channel（去分拣中心的路和窗口）

**缺口**：receiver 有 4 个线程，各自要收消息；网关也有好几个线程在发。如果每个线程都开一条 TCP 连接，连接数会很多。官方文档给的理由是：大量 TCP 连接会消耗系统资源，也让防火墙配置更难。

**设计**：一个进程只开一条长期存在的 TCP 连接，叫 **connection**；在这条连接里再开多条轻量的逻辑会话，叫 **channel**（通道），官方文档称之为"共享同一条 TCP 连接的轻量连接"。几乎所有协议操作（声明、发布、消费、确认）都发生在某个 channel 上。

| 四要素 | connection | channel |
|---|---|---|
| 归属与生命周期 | 属于一个客户端进程；经过认证后建立，应长期保持，用完应正常关闭 | 属于一个 connection；没有 connection 就没有 channel，**关闭 connection 会关闭它的所有 channel** |
| 出错时 | 严重错误会关闭整条连接 | 可恢复的错误（如重复声明参数不一致的 `406 PRECONDITION_FAILED`、`403`、`404`、`405`）只关闭这个 channel，应用可以新开一个 channel 再试 |
| 操作主体 | 负责认证、心跳（默认 60 秒，专题 8） | 发布、消费、确认都在 channel 上进行 |

两个和 channel 绑死的东西，第一次出现就要分清：
- **delivery tag**：broker 每推出一条消息，给它一个编号。官方文档说明：这个编号在 **channel 内**唯一、单调递增；确认必须在**收到它的那个 channel** 上做，在别的 channel 上确认会触发 "unknown delivery tag" 错误并关闭该 channel。
- **未确认消息的归属**：手动确认模式下，channel 或 connection 一关，它手里所有 unacked 的消息都会自动回到队列，下次投递时带上 `redelivered = true`。

使用建议（官方文档）：每个线程/进程/协程用自己的 channel，不要共享；每条连接上的 channel 数量控制在个位数。

> **易错点（文档与实测不一致）**：官方 Limits 文档表格写"每条连接最多 channel 数"默认 2047；但 4.4.1 安装包里的默认值是 **256**（源码 `deps/rabbit/Makefile` 中 `{channel_max, 256}`），云端实测协商值也是 256（第三节输出 C2）。以实际版本为准。默认值从哪个版本起改为 256，未核实。

### 1.8 第五个结构：vhost（同一栋楼里隔开的几家分拣中心）

**缺口**：测试环境和正式环境想共用一台 broker，但两边都有叫 `meter.readings` 的队列，权限也要分开。

**设计**：在一个 broker 里划出多个互相隔离的逻辑空间，叫**虚拟主机**（virtual host，简称 vhost），类似 Web 服务器里的虚拟主机。客户端在建立连接时指定要进哪个 vhost。

| 四要素 | vhost |
|---|---|
| 归属与生命周期 | 属于整个 broker（集群）。默认有一个名为 `/` 的 vhost；可以增删 |
| 隔离什么 | 连接、交换机、队列、绑定、用户权限、策略等 |
| 不隔离什么 | 官方文档强调这是"软隔离"：各 vhost 共享节点的内存、CPU、磁盘和元数据存储，只防误操作，不防恶意 |
| 与相邻概念的配合 | 可以给 vhost 设"默认队列类型"：`rabbitmqctl add_vhost <名字> --default-queue-type quorum`；`rabbitmq.conf` 里的 `default_queue_type` 是节点级默认；两者都设时 vhost 的优先。云端实测：未设置时 `/` 的默认队列类型为 `classic` |

### 1.9 消息本身：属性 + 消息体

一条 AMQP 0-9-1 消息由两部分组成：
- **消息体**（body）：官方文档说明 broker 把它当作不透明的字节数组，不解析、不修改。reading-1 的 JSON 就在这里。
- **属性**（properties）：发布时设置，例如 content type、content encoding、delivery mode（是否持久化）、priority、timestamp、expiration、message id、app id，以及自定义的 headers。其中少数被 broker 使用（如 delivery mode、priority、expiration），大部分只给接收方的应用看。

接收方在一次投递里能看到的信息，来源各不相同。这里区分"单独记录的"和"broker 生成的"：

| 收到时看到的字段 | 来自哪里 | 能否由别的信息推出 |
|---|---|---|
| `message_id` | 生产者自己设置；broker 不会帮你生成 | **不能**。要做去重（专题 6）就必须由生产者单独记录，例如用"电表 + 时间戳"拼出来 |
| `delivery_mode` | 生产者设置；2 = 持久，1 或不设 = 非持久 | 不能。**不设就是非持久**（下面的易错点） |
| `exchange`、`routing_key` | 发布时的参数，broker 投递时原样带回 | 是发布时的输入，不是消息属性 |
| `delivery_tag` | broker 在**推送时**按 channel 编号 | 每次投递都会变，不是消息的身份 |
| `redelivered` | broker 维护：这条消息之前是否投递过 | 由 broker 推出 |

> **易错点（pika 等客户端的默认值）**：不设置 `delivery_mode` 时消息是非持久的。专题 3 的实验里，专题 2 用默认属性发的几条消息，在 broker 被 `kill -9` 并重启后全部消失，而设置了 `delivery_mode=2` 的消息都还在。

### 1.10 一个队列由一个 Erlang 进程负责（○ 了解即可）

RabbitMQ 用 Erlang 语言实现。**Erlang 进程**是 Erlang 虚拟机里的轻量执行单元，不是操作系统进程，一台机器上可以有几十万个。实测输出 E 中，`meter.readings` 的 `pid` 是 `<rabbit@vm.1796203035.988.0>`，这就是负责这个队列的 Erlang 进程。

后果：官方文档写明，单个队列副本（不论 leader 还是 follower）在热路径上只能用一个 CPU 核；只用一个队列被视为反模式，系统通常应该用多个队列。这也解释了专题 5、11 里"想提高吞吐就要分多个队列"的原因。

### 1.11 串联图：reading-1 的完整旅程与八个丢失点

```
 网关进程                          Broker（vhost "/"）                                    receiver 进程
┌────────┐  TCP connection   ┌─────────────────────────────────────────────────────┐  connection  ┌──────────┐
│ channel├──────────────────▶│ 交换机 meter ──绑定(reading)──▶ 队列 meter.readings │─────────────▶│ channel  │
└────────┘  basic.publish    │  (只算去向)                      ready ──▶ unacked  │  basic.deliver│ (消费者) │
   ▲        routing key=     │                                     ▲       │      │◀─────────────┤  写库后  │
   │        reading          └─────────────────────────────────────┼───────┼──────┘   basic.ack  │  回 ack  │
   │                                                               │       └─ 收到 ack 后删除      └──────────┘
   │                                                     磁盘 / 副本（专题 3、7）

 八个丢失点：
 ① 网关在消息发出前崩溃（如业务已写库、消息未发）       → 专题 6（outbox）
 ② 消息在网络上，连接断了                               → 专题 4（publisher confirm + 重发）
 ③ 交换机算不出任何队列（不可路由）                     → 专题 2（mandatory / 备用交换机）
 ④ 进了队列但没落盘，broker 崩溃                        → 专题 3（持久化）
 ⑤ 落了盘，但整台机器坏了                               → 专题 7、8（复制与故障转移）
 ⑥ 推给 receiver 后 receiver 崩溃（自动确认时直接丢）   → 专题 5（手动 ack）
 ⑦ 一直处理失败，超过投递上限被丢弃                     → 专题 9（死信与重试）
 ⑧ 积压太多被长度上限挤掉、或过期被丢                   → 专题 9、11
```

动画：<a href="/xbb-notes/rabbitmq-t01-journey.html" target="_blank">reading-1 的旅程（逐步演示 ready / unacked 变化与八个丢失点）</a>

### 1.12 概念归属总表

| 概念 | 属于谁 | 何时创建 / 销毁 | 内容由谁维护 |
|---|---|---|---|
| vhost | broker（集群） | 管理员创建 / 删除 | 管理员 |
| 交换机 | vhost | 声明 / 删除 | 应用声明；内容是绑定表 |
| 绑定 | 交换机与队列之间 | bind / unbind，或任一端被删 | 应用声明 |
| 队列 | vhost | 声明 / 删除 | 应用声明；消息由生产者经交换机放入 |
| connection | 客户端进程 | 建连 / 断开 | 客户端与 broker |
| channel | connection | 打开 / 关闭（或出错被 broker 关闭） | 客户端 |
| 消费者 | channel | `basic.consume` / 取消或 channel 关闭 | 客户端注册，broker 推送 |
| delivery tag | channel | 每次投递时 broker 分配 | broker |
| 消息 | 所在队列 | 发布进入 / 被确认后删除 | 生产者写内容，broker 维护状态 |

### 1.13 版本差异（4.4 与 3.13 对照）

| 项 | 4.4（基线） | 3.13 |
|---|---|---|
| 核心协议 | AMQP 0-9-1 与 AMQP 1.0 并列为核心协议（4.0 起），本系列默认讲 0-9-1 | AMQP 1.0 通过插件提供 |
| 交换机、队列、绑定等元数据存在哪 | Khepri（基于 Raft 的元数据库，4.3 起是唯一选择） | 默认 Mnesia，Khepri 为实验特性 |
| 非持久且非独占的 classic 队列 | 4.3 起默认禁止声明（云端实测：返回 `541 INTERNAL_ERROR`，提示特性 `transient_nonexcl_queues` 已弃用，并且**整条连接被关闭**） | 可以声明 |
| 非持久交换机等"临时实体" | 官方文档：在 Khepri 成为唯一元数据存储后将被移除 | 可用 |
| 每条连接的 channel 上限默认值 | 4.4.1 安装包为 256（与官方表格 2047 不一致，见 1.7 节） | 未核实 |
| 默认队列类型 | 开源版为 classic，可按 vhost 设置 | classic |

## 二、易混淆 / 易错点

| 错误理解 | 正确理解 |
|---|---|
| 交换机会存消息 | 交换机只按绑定表算去向，不存消息；算不出去向的消息没有地方放（丢失点 ③） |
| exchange 填空就是"直接发到队列" | 经过的是默认交换机，靠"队列名 = 键"的自动绑定送到同名队列；默认交换机不能手动加绑定 |
| `list_bindings` 的 `routing_key` 列是消息的 routing key | 那是绑定上的 binding key |
| 后加的绑定能把之前发的消息补进去 | 去向在发布那一刻决定，之后加绑定只影响之后的消息 |
| 队列 ready 为 0 就是都处理完了 | 还要看 unacked；消息数 = ready + unacked |
| broker 推出消息就删除 | 手动确认时，收到 ack 才删除；推出后到 ack 前处于 unacked |
| delivery tag 可以当消息 ID 用 | delivery tag 是 channel 内的投递编号，每次投递都不同；消息 ID 要生产者自己设 `message_id` |
| 可以在 A channel 收消息、在 B channel 确认 | 必须在收到它的那个 channel 上确认，否则该 channel 被关闭 |
| 出错只会关 channel | 可恢复错误只关 channel；有些错误会关掉整条连接（如 4.4 声明非持久非独占队列，实测 541） |
| 每个线程开一条连接最稳妥 | 一个进程一条长连接，每个线程各用一个 channel |
| 多个线程共享一个 channel 更省资源 | 官方建议每个线程用自己的 channel |
| 不设 delivery_mode 消息也会落盘保存 | 不设就是非持久，broker 重启后丢失（专题 3 实测） |
| vhost 之间互不影响 | 只是软隔离，共享 CPU、内存、磁盘；一个 vhost 堆积可以拖垮整个节点 |
| 拉取（basic.get）更可控，可以代替订阅 | 官方强烈不建议轮询，用长期存在的消费者 + 推送 |
| 一个队列配更多消费者，吞吐就能无限提高 | 一个队列由一个 Erlang 进程负责，热路径只用一个 CPU 核，要横向扩展得分多个队列 |

## 三、诊断实践

### 3.1 实验：把 reading-1 的旅程在 broker 里逐步看出来（云端 4.4.1 实测）

做法：网关、receiver 各开一条连接和一个 channel；声明交换机 `meter`（键完全相等的规则）、队列 `meter.readings`、绑定 `reading`；网关发布 reading-1；receiver 以推送方式订阅、手动确认，在确认前后分别用 `rabbitmqctl` 查看状态。脚本见 3.3 节。

**A：声明完拓扑后**

```
--- A1 交换机: rabbitmqctl list_exchanges name type durable
name	type	durable
	direct	true          ← 名字为空：默认交换机
amq.direct	direct	true      ← amq. 开头的是 broker 预建的交换机
...（amq.fanout / amq.headers / amq.match / amq.rabbitmq.log / amq.rabbitmq.trace / amq.topic）
meter	direct	true          ← 我们声明的交换机

--- A2 绑定: rabbitmqctl list_bindings source_name destination_name routing_key
source_name	destination_name	routing_key
	meter.readings	meter.readings      ← 来源为空=默认交换机，键=队列名（自动绑定）
meter	meter.readings	reading                ← 我们声明的绑定

--- A3 队列
name	type	durable	messages_ready	messages_unacknowledged	consumers
meter.readings	classic	true	0	0	0      ← 未指定类型时是 classic
```

这几行说明：交换机和绑定都是元数据，声明完就能查到；队列创建后自动多了一条来自默认交换机的绑定。

**B：网关发布后、还没有消费者**

```
name	messages_ready	messages_unacknowledged	consumers
meter.readings	1	0	0
```

说明：交换机按绑定把 reading-1 放进了队列，状态是 ready。

**C：已推给 receiver、尚未确认**

```
>>> receiver 收到： {"meter": "m1", "ts": "2026-12-01T00:15:00Z", "energy_kwh": 1000.5}
>>> routing_key = reading | exchange = meter | delivery_tag = 1 | redelivered = False
>>> 属性：content_type = application/json | delivery_mode = 2 | message_id = m1-20261201T0015

name	messages_ready	messages_unacknowledged	consumers
meter.readings	0	1	1                       ← 从 ready 变成 unacked

--- C2 连接: list_connections name channels channel_max
127.0.0.1:36358 -> 127.0.0.1:5672	1	256   ← 每条连接 1 个 channel；channel 上限协商为 256
127.0.0.1:36352 -> 127.0.0.1:5672	1	256

--- C3 channel: list_channels name consumer_count messages_unacknowledged prefetch_count
127.0.0.1:36352 -> 127.0.0.1:5672 (1)	0	0	0   ← 网关的 channel：没有消费者
127.0.0.1:36358 -> 127.0.0.1:5672 (1)	1	1	0   ← receiver 的 channel：1 个消费者、手里 1 条未确认

--- C4 消费者: list_consumers queue_name consumer_tag ack_required prefetch_count
meter.readings	ctag1.282e7bd57cd340f88bba222e285e298b	true	0   ← ack_required=true 即手动确认
```

说明：
- `delivery_tag = 1` 是这个 channel 上的第 1 次投递；`redelivered = False` 表示第一次投递。
- unacked 的那条消息既算在队列上（C 行），也算在 receiver 的 channel 上（C3 行）——它"属于队列，暂时借给了这个 channel"。
- `prefetch_count = 0` 表示没有限制一次推多少条（专题 5 会讲为什么要设）。

**D：确认之后**

```
meter.readings	0	0	1      ← 收到 ack，消息被删除；消费者仍在
```

**E：负责队列的 Erlang 进程**

```
name	pid
meter.readings	<rabbit@vm.1796203035.988.0>
```

### 3.2 出问题时看哪里

| 现象 | 先看什么 | 可能原因 |
|---|---|---|
| receiver 一条都收不到 | `list_bindings`：交换机到队列的绑定在不在、键对不对；`list_queues ... messages_ready`：消息进队列了吗 | 绑定缺失或键写错 → 消息被静默丢弃（专题 2）；或 receiver 订阅了别的队列 / 别的 vhost |
| ready 一直涨 | `list_queues ... consumers`；`list_consumers` | 没有消费者，或消费太慢（专题 11） |
| unacked 一直不降 | `list_channels ... messages_unacknowledged` 找到是哪个 channel 拿着 | 消费者卡住或忘了 ack（专题 5） |
| 连接上的 channel 数一直涨 | 管理界面 channel 总数、`list_connections name channels` | channel 泄漏：开了不关（官方文档列出的症状：channel 数持续上涨、打开速率持续高于关闭速率，最终耗尽内存和 CPU） |
| 声明队列时报 `406 PRECONDITION_FAILED` | 现有队列的参数（durable、arguments） | 同名队列已存在且参数不同；只有这个 channel 被关闭 |
| 声明队列时整条连接被关，报 `541` | 错误文本里的特性名 | 4.3+ 默认禁止的已弃用特性，如非持久非独占队列 |
| 发了消息，重启后没了 | 发布时的 `delivery_mode`；队列是否 durable | 消息没设持久化（专题 3） |

管理界面（management 插件，默认端口 15672）里能看到同样的信息：Exchanges、Queues（Ready / Unacked / Total）、Connections、Channels 几个标签页。

### 3.3 本地复现

```bash
# 1) 启动 RabbitMQ 4.4（官方镜像按"主版本.次版本-management"命名；4.4 标签未直接核实，先 pull 确认）
docker run -d --name rmq -p 5672:5672 -p 15672:15672 rabbitmq:4.4-management
# 2) 安装客户端
pip install pika
# 3) 运行脚本（rabbitmqctl 走容器）
RMQCTL="docker exec rmq rabbitmqctl" python3 demo.py
```

`demo.py`：

```python
"""专题 1 演示：一条电表读数从网关到 receiver 的完整旅程（RabbitMQ 4.4.1 + pika）。名称与数据均为虚构。"""
import json, subprocess, time, os, shlex
import pika

# 云端：直接调用解压目录里的 rabbitmqctl；本地 Docker：RMQCTL="docker exec rmq rabbitmqctl"
CTL = shlex.split(os.environ.get("RMQCTL", "/tmp/rmq/rabbitmq_server-4.4.1/sbin/rabbitmqctl"))


def ctl(title, *args):
    out = subprocess.run([*CTL, "-q", *args], capture_output=True, text=True).stdout
    print(f"\n--- {title}: rabbitmqctl {' '.join(args)}")
    print(out.rstrip())


def connect(name):
    params = pika.ConnectionParameters("localhost", client_properties={"connection_name": name})
    return pika.BlockingConnection(params)


c = connect("setup"); ch = c.channel()                      # 0. 清理上次残留
ch.queue_delete("meter.readings"); ch.exchange_delete("meter"); c.close()

gw_conn = connect("gateway"); gw_ch = gw_conn.channel()     # 1. 网关与 receiver 各一条连接、一个 channel
rc_conn = connect("receiver"); rc_ch = rc_conn.channel()

gw_ch.exchange_declare("meter", exchange_type="direct", durable=True)   # 2. 拓扑
gw_ch.queue_declare("meter.readings", durable=True)
gw_ch.queue_bind("meter.readings", "meter", routing_key="reading")
ctl("A1 交换机", "list_exchanges", "name", "type", "durable")
ctl("A2 绑定", "list_bindings", "source_name", "destination_name", "routing_key")
ctl("A3 队列", "list_queues", "name", "type", "durable", "messages_ready", "messages_unacknowledged", "consumers")

reading = {"meter": "m1", "ts": "2026-12-01T00:15:00Z", "energy_kwh": 1000.5}   # 3. 发布 reading-1
props = pika.BasicProperties(content_type="application/json", delivery_mode=2,
                             message_id="m1-20261201T0015", timestamp=int(time.time()))
gw_ch.basic_publish(exchange="meter", routing_key="reading", body=json.dumps(reading), properties=props)
time.sleep(0.5)
ctl("B 发布后、还没有消费者", "list_queues", "name", "messages_ready", "messages_unacknowledged", "consumers")

state = {"done": False}                                      # 4. 推送订阅 + 手动确认


def on_message(ch, method, properties, body):
    print("\n>>> receiver 收到：", body.decode())
    print(">>> routing_key =", method.routing_key, "| exchange =", method.exchange,
          "| delivery_tag =", method.delivery_tag, "| redelivered =", method.redelivered)
    print(">>> 属性：content_type =", properties.content_type, "| delivery_mode =", properties.delivery_mode,
          "| message_id =", properties.message_id)
    ctl("C 已推给 receiver、尚未确认", "list_queues", "name", "messages_ready", "messages_unacknowledged", "consumers")
    ctl("C2 连接", "list_connections", "name", "channels", "channel_max")
    ctl("C3 channel", "list_channels", "name", "consumer_count", "messages_unacknowledged", "prefetch_count")
    ctl("C4 消费者", "list_consumers", "queue_name", "consumer_tag", "ack_required", "prefetch_count")
    ch.basic_ack(method.delivery_tag)        # 写库成功后才确认（这里省略写库）
    state["done"] = True


rc_ch.basic_consume("meter.readings", on_message, auto_ack=False)
while not state["done"]:
    rc_conn.process_data_events(time_limit=1)
time.sleep(0.5)
ctl("D 确认之后", "list_queues", "name", "messages_ready", "messages_unacknowledged", "consumers")
ctl("E 队列由哪个 Erlang 进程负责", "list_queues", "name", "pid")
gw_conn.close(); rc_conn.close()
```

## 四、与其他章节的关联

| 专题 | 关联 |
|---|---|
| 专题 2 路由 | 1.4～1.6 节只用了"键完全相等"的规则；其他交换机类型、丢失点 ③ 的补救在专题 2 |
| 专题 3 持久化 | 队列的 durable、消息的 delivery_mode 只在本篇点到；它们在磁盘上怎么存在专题 3 |
| 专题 4 publisher confirm | 网关怎么知道 broker 收好了 reading-1（丢失点 ②） |
| 专题 5 消费确认 | ready / unacked、delivery tag、prefetch、redelivered 的完整机制（丢失点 ⑥） |
| 专题 6 幂等 | `message_id` 必须由生产者单独记录，用于去重 |
| 专题 7、8 复制与故障 | 队列放在哪个节点、节点坏了怎么办（丢失点 ⑤）；心跳 |
| 专题 11 积压 | 一个队列一个 Erlang 进程 → 单队列吞吐上限 |
| 已学 MQTT | MQTT broker 用主题过滤器把消息直接匹配给订阅；RabbitMQ 把"算去向"（交换机 + 绑定）和"存消息"（队列）拆成两层。MQTT 的一个 TCP 连接只对应一个会话，没有 channel 这一层 |
| 已学 Redis Streams | 消费组里"已读未确认"的待确认列表，对应这里的 unacked |

## 五、复习 checklist

- [ ] 能说出网关直接调用 receiver 的三个缺陷，以及"网关内加缓冲"为什么不够
- [ ] 能按"队列 → 交换机 → 绑定 → connection/channel → vhost"的顺序，说出每一步补的是哪个缺口
- [ ] 能解释交换机为什么不存消息，以及这带来的丢失点 ③
- [ ] 能区分 routing key 与 binding key，知道 `list_bindings` 的 `routing_key` 列指哪个
- [ ] 能解释默认交换机，以及"直接发到队列"的真实路径
- [ ] 能画出 ready → unacked → 删除 的状态变化，说明消息数 = ready + unacked
- [ ] 知道 delivery tag 的作用范围（channel 内），以及 channel 关闭时 unacked 消息的去向
- [ ] 知道哪些错误只关 channel、哪些会关整条连接
- [ ] 能说出 vhost 隔离什么、不隔离什么，以及默认队列类型怎么设置
- [ ] 能区分消息的哪些字段由生产者单独记录（message_id、delivery_mode）、哪些由 broker 生成（delivery_tag、redelivered）
- [ ] 知道不设 delivery_mode 的后果
- [ ] 能画出八个丢失点地图，并说出各由哪个专题处理
- [ ] 遇到"收不到 / 堆积 / unacked 不降 / channel 泄漏"能说出先看哪条命令

> 依据：官方文档（4.4）AMQP 0-9-1 Model Explained、Queues、Exchanges、Channels、Virtual Hosts、Consumers、Consumer Acknowledgements and Publisher Confirms、Configurable Limits；源码 `deps/rabbit/Makefile`（4.4.1）；其余为云端 4.4.1 实测。
