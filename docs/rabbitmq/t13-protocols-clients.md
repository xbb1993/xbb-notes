# 速览：协议与客户端

> **这是速览篇**：直接输出、压缩写法。每个知识点只写"是什么 → 解决什么问题 → 什么时候用 / 不用 → 一个坑 → 版本差异"；☆ 写清楚，○ 几行带过。读时有疑问再讨论。
> **建议阅读时机**：原定在核心模块一之后；补写于 12 个核心专题完成之后，所以这里可以直接引用后面专题的结论。
> **前置**：专题 2（交换机、队列、channel）、专题 4（confirm）、专题 5（ack、prefetch）、专题 9（投递上限、reject 与 nack 的计数差别）。
> **版本**：以 4.4 为准；实验为**云端 4.4.1 实测**（单节点），客户端 pika 1.5.0、rabbitmq-amqp-python-client 1.0.2。
> **说明**：本笔记公开发布，名称与数据均为虚构。

## 〇、先看模型

### 0.1 角色

| 叫法 | 是什么 | 是谁的东西 |
|---|---|---|
| **客户端库** | 应用里引入的依赖：pika、Java 客户端、Spring AMQP、Go 的 amqp091-go 等 | 生产者、消费者一侧（我们的业务服务） |
| **协议** | 客户端和 broker 之间说的"语言"：AMQP 0-9-1、AMQP 1.0、MQTT、STOMP、Stream 协议 | 双方的约定 |
| **协议插件** | broker 里负责某种协议的模块，比如 MQTT 插件 | RabbitMQ 的组件 |

### 0.2 本篇的概念

| 概念 | 一句话 | 在哪一侧 |
|---|---|---|
| **帧**（frame） | AMQP 0-9-1 在 TCP 上传输的最小单位，每帧以字节 0xCE 结尾 | 线路上 |
| **方法**（method） | 帧里装的"命令"，比如 `basic.publish`、`basic.ack`；按"类.方法"编号 | 双方都会发 |
| **channel 0** | 编号为 0 的 channel 留给连接本身（握手、心跳、关闭） | 连接级 |
| **frame-max** | 连接握手时协商的单帧上限，4.4.1 默认 131072 字节 | 连接级 |
| **地址**（address） | AMQP 1.0 用来指向交换机或队列的字符串，如 `/queues/meter.readings` | 客户端填写 |
| **结算结果**（outcome） | AMQP 1.0 里消费者处理完一条消息后的回复：accepted / rejected / released / modified | 消费者 → broker |
| **链路额度**（link credit） | AMQP 1.0 的流控：消费者告诉 broker"我还能收几条"，相当于 0-9-1 的 prefetch | 消费者 → broker |
| **MQTT 插件 / STOMP 插件 / Stream 插件** | 让 broker 能说这几种协议的模块，默认不启用 | broker |

### 0.3 一张图

![一个 broker、五种协议入口，最后都落到同一批队列](./images/t13-model.svg)

### 0.4 先给结论

| 问题 | 结论 | 正文 |
|---|---|---|
| 发一条消息在线路上是几帧？ | 至少 3 帧：方法帧 + 内容头帧 + 内容体帧；体大于 131064 字节就拆成多个内容体帧 | 1.1 |
| broker 回的 confirm 和消费确认是不是一回事？ | 用的是**同一个方法** `basic.ack`，但方向相反、编号各数各的 | 1.1 |
| AMQP 1.0 和 0-9-1 最大的不同？ | 协议里没有交换机、队列、绑定；用"地址"指向它们；ack/nack/reject 换成四种结算结果 | 1.2 |
| AMQP 1.0 的 released 会不会计入投递次数？ | 不会，和 nack 一样——毒消息照样会无限重投（实测）；要计数用 modified + delivery-failed | 1.2 |
| 连接和 channel 怎么用？ | 一个进程少量长连接；每个线程用自己的 channel；发布和消费分开连接 | 1.3 |
| 断线后会自动重连吗？ | 看客户端：Java 客户端默认会；pika 不会；Go 的 amqp091-go 长期不会 | 1.4 |

### 0.5 对照 Spring 写法

Spring AMQP 底层用的是 RabbitMQ 的 Java 客户端，说的是 AMQP 0-9-1。本系列前面讲的 confirm、手动确认、prefetch、退回，在 Spring 里的写法分别是：`publisher-confirm-type`、`acknowledge-mode`、`listener.simple.prefetch`、`publisher-returns`（专题 4、5）。连接与 channel 的管理交给 `CachingConnectionFactory`：它缓存 channel，默认缓存 25 个。

### 0.6 正文怎么展开

1.1 帧与方法 → 1.2 AMQP 1.0 → 1.3 连接与 channel 的规范 → 1.4 各语言客户端对照 → 1.5 MQTT 插件 → 1.6 STOMP 与 Stream 协议。

## 一、核心概念

### 1.1 ☆ AMQP 0-9-1 的帧与方法：只讲到能看懂日志和抓包

**是什么**：每一帧都是同一个格式——1 字节类型、2 字节 channel 编号、4 字节载荷长度、载荷、1 字节帧结束标记 0xCE。类型有四种：1 方法帧、2 内容头帧、3 内容体帧、8 心跳帧。发一条消息 = 一个 `basic.publish` 方法帧 + 一个内容头帧（消息大小与属性）+ 若干内容体帧（消息本身）。

**解决什么问题**：多个 channel 共用一条 TCP 连接时，靠帧头里的 channel 编号区分谁是谁；大消息拆成多个内容体帧，不会一直占着连接，别的 channel 的帧可以穿插进来。

**实测**：脚本在客户端和 broker 之间插了一个小代理，逐帧打印（`t13.py`）：

```text
[ 0.30s] 客户端→broker  协议头 b'AMQP\x00\x00\t\x01'
[ 0.31s] broker→客户端  方法帧  channel=0  connection.start
[ 0.31s] 客户端→broker  方法帧  channel=0  connection.start-ok
[ 0.31s] broker→客户端  方法帧  channel=0  connection.tune  channel-max=256 frame-max=131072 heartbeat=60
[ 0.31s] 客户端→broker  方法帧  channel=0  connection.tune-ok
[ 0.31s] 客户端→broker  方法帧  channel=0  connection.open
[ 0.31s] broker→客户端  方法帧  channel=0  connection.open-ok
[ 0.31s] 客户端→broker  方法帧  channel=1  channel.open
[ 0.31s] broker→客户端  方法帧  channel=1  channel.open-ok
[ 0.31s] 客户端→broker  方法帧  channel=1  confirm.select
[ 0.31s] broker→客户端  方法帧  channel=1  confirm.select-ok
……（queue.declare、queue.purge 两组往返）
---- 发一条 100 B 的消息
[ 0.31s] 客户端→broker  方法帧  channel=1  basic.publish
[ 0.31s] 客户端→broker  内容头帧  channel=1  body-size=100
           客户端→broker  内容体帧 ×1  channel=1  各帧载荷 [100] 字节
[ 0.36s] broker→客户端  方法帧  channel=1  basic.ack  delivery-tag=1 multiple=False
---- 发一条 300 KB 的消息
[ 0.36s] 客户端→broker  方法帧  channel=1  basic.publish
[ 0.36s] 客户端→broker  内容头帧  channel=1  body-size=307200
           客户端→broker  内容体帧 ×3  channel=1  各帧载荷 [131064, 131064, 45072] 字节
[ 0.40s] broker→客户端  方法帧  channel=1  basic.ack  delivery-tag=2 multiple=False
---- basic.get 取一条并确认
[ 0.40s] 客户端→broker  方法帧  channel=1  basic.get
[ 0.40s] broker→客户端  方法帧  channel=1  basic.get-ok
[ 0.40s] broker→客户端  内容头帧  channel=1  body-size=100
           broker→客户端  内容体帧 ×1  channel=1  各帧载荷 [100] 字节
[ 0.40s] 客户端→broker  方法帧  channel=1  basic.ack  delivery-tag=1 multiple=False
---- 关闭
[ 0.60s] 客户端→broker  方法帧  channel=1  channel.close
[ 0.60s] broker→客户端  方法帧  channel=1  channel.close-ok
[ 0.60s] 客户端→broker  方法帧  channel=0  connection.close
[ 0.60s] broker→客户端  方法帧  channel=0  connection.close-ok
```

- **握手三步**（channel 0）：start → tune → open。tune 里就是专题 2、8 用过的三个协商值：channel 上限 256、单帧上限 131072、心跳 60 秒。
- **300 KB 拆成 3 帧**：131072 − 8（7 字节帧头 + 1 字节结束标记）= 131064，正好是每个内容体帧的上限。
- **两个 `basic.ack`、两个 delivery-tag = 1**：broker 发来的是 confirm（这条 channel 上第 1 次发布），客户端发出的是消费确认（这条 channel 上第 1 次投递）。同一个方法名、同一个数字，意思完全不同。

![AMQP 0-9-1 一帧的结构，以及发一条 300 KB 消息的帧序列](./images/t13-frames.svg)

**什么时候用**：排查"连接被关了"之类的问题时，broker 日志里的 `channel_error`、`connection_closed_abruptly`，以及错误里的类名.方法名（如 `basic.publish`），都是这一层的名字。真要抓包，Wireshark 自带 AMQP 解析器，对照这张图就能看懂。

**一个坑**：日志里说"channel 1 上 406 PRECONDITION_FAILED"时，出问题的是那一条 channel，同一连接上的其他 channel 不受影响（专题 4）；说"connection_closed"时，整条连接上所有 channel 都没了。

**版本差异**：帧格式是协议规定，各版本不变；4.4.1 的 channel 上限默认 256（专题 2 有说明，官方 Limits 文档写的 2047 已过时）。

### 1.2 ☆ AMQP 1.0：4.0 起的核心协议

**是什么**：另一种协议，不是 0-9-1 的升级版。4.0 起由 broker 原生支持，官方建议新应用使用。和 0-9-1 的主要差异：

| | AMQP 0-9-1 | AMQP 1.0 |
|---|---|---|
| 交换机、队列、绑定 | 协议里的概念，客户端可以声明 | 协议里**没有**这些概念；RabbitMQ 用"地址"把它们映射进来，声明走单独的管理接口 |
| 发到哪 | 交换机名 + routing key | 目标地址：`/exchanges/交换机/routing-key` 或 `/queues/队列`；默认交换机不能写进第一种格式 |
| 从哪收 | 队列名 | 源地址，只能是 `/queues/队列`，队列必须已存在 |
| 流控 | prefetch | 链路额度（link credit），可以对每个队列分别动态调整 |
| 消费者回复 | ack / nack / reject | 四种结算结果（下表） |
| 生产者确认 | confirm 的 ack / nack | 同样用结算结果：accepted、rejected（如队列满）、released（路由不到任何队列） |

消费者的四种结算结果：

| 结算结果 | 消息去向 | 相当于 0-9-1 的 |
|---|---|---|
| accepted | 删除 | ack |
| rejected | 死信（没配死信就丢弃） | reject + requeue=false |
| released | 退回队列，可能给别的消费者 | nack + requeue=true |
| modified | `undeliverable-here = true` 时死信，`false` 时退回；还可以顺带修改消息注解（只有 quorum 队列支持） | 看参数 |

**实测**（`t13b.py`）：quorum 队列 `x-delivery-limit = 2`，配了死信队列，用 AMQP 1.0 消费者对同一条消息反复做同一种结算：

```text
== released：quorum 队列 x-delivery-limit = 2，发了 1 条
  第 1 次收到，消息注解 x-delivery-count = None
  第 2 次收到，消息注解 x-delivery-count = None
  第 3 次收到，消息注解 x-delivery-count = None
  第 4 次收到，消息注解 x-delivery-count = None
  4 秒内共收到 6323 次；源队列 1 条（含未确认），死信队列 0 条
== modified：quorum 队列 x-delivery-limit = 2，发了 1 条
  第 1 次收到，消息注解 x-delivery-count = None
  第 2 次收到，消息注解 x-delivery-count = 1
  第 3 次收到，消息注解 x-delivery-count = 2
  4 秒内共收到 3 次；源队列 0 条（含未确认），死信队列 1 条
== rejected：quorum 队列 x-delivery-limit = 2，发了 1 条
  第 1 次收到，消息注解 x-delivery-count = None
  4 秒内共收到 1 次；源队列 0 条（含未确认），死信队列 1 条
```

- **released 不计数**：4 秒空转 6,323 次，投递次数一直没涨，永远不会进死信——和专题 9 里 0-9-1 的 nack 完全一样。
- **modified（delivery-failed = true、可以在这里重投）计数**：第 3 次收到后超限进死信，相当于 0-9-1 的 reject + requeue。实验里这个组合是用底层接口拼出来的：官方 Python 客户端的 `requeue()` 发的是 released，`discard()` 发的是 rejected。
- **rejected**：直接进死信。

**解决什么问题**：AMQP 1.0 是 ISO/OASIS 标准，换 broker 时客户端可以不换；流控能细到每个队列，一条连接上的一个慢队列不会拖住别的队列；消息以原格式存储，用 1.0 收发时不需要格式转换。

**什么时候用 / 不用**：新项目、需要跨 broker 的标准协议、或要用 4.x 新特性（如 modified 时改注解）时用。现有 Spring AMQP 项目没必要迁移：0-9-1 的客户端生态更大，4.x 也没有放弃它。

**一个坑**：从 0-9-1 迁过来时，如果把 nack 换成 released，毒消息照样会无限重投；要让投递上限起作用，"这次失败了"要发 modified 并带 delivery-failed = true，或者直接 rejected。

**版本差异**：3.13 及以前，AMQP 1.0 通过插件转换成内部的 0-9-1 处理；4.0 起成为核心协议。旧的 v1 地址格式已弃用。

### 1.3 ☆ 连接与 channel 的使用规范

**是什么**：连接是一条 TCP 连接（握手要几次往返，代价大）；channel 是复用在连接上的轻量会话（专题 2）。

| 规范 | 原因 | 违反时的症状 |
|---|---|---|
| 一个进程少量长连接，不要每发一条消息开一次连接 | 每次连接都要 TCP 握手 + 上面那几步 AMQP 握手 | 连接数和连接创建速率居高不下，broker CPU 被握手吃掉 |
| channel 不跨线程共享，每个线程用自己的 | 同一 channel 上的帧必须按顺序，多线程交错写会把帧序打乱 | 偶发的协议错误、连接被关、confirm 编号对不上 |
| 用完关掉 channel，或交给连接池 | channel 是有上限的资源（4.4.1 每条连接 256 个） | channel 数持续上涨（泄漏），到上限后打开新 channel 失败 |
| 发布和消费分开连接 | 资源告警时 broker 会停读发布连接，同一连接上的消费确认也被卡住（专题 11） | 告警期间消费者也停了 |
| 在收到消息的那条 channel 上确认 | delivery tag 按 channel 编号 | 在别的 channel 上确认会报 unknown delivery tag，channel 被关（专题 5） |

**一个坑**：channel 级错误（406、403、404、405）只关这条 channel，但很多客户端在 channel 被关后不会自动重开。Spring 的 `CachingConnectionFactory` 会自动处理，自己用原生客户端时要留意。

**版本差异**：规范本身不变；channel 上限的默认值见 1.1。

### 1.4 ○ 各语言客户端对照

| 机制 | Java 客户端 | Spring AMQP | pika（Python） | amqp091-go（Go） |
|---|---|---|---|---|
| 发布确认 | `confirmSelect()` + 确认监听器 | `publisher-confirm-type: correlated` | `channel.confirm_delivery()` | `ch.Confirm(false)` + `NotifyPublish` |
| 手动确认 | `basicAck` / `basicNack` / `basicReject` | `acknowledge-mode: auto`（框架代发）或 `manual` | `basic_ack` / `basic_nack` / `basic_reject` | `d.Ack` / `d.Nack` / `d.Reject` |
| prefetch | `basicQos(n)` | `listener.simple.prefetch`（默认 250） | `basic_qos(prefetch_count=n)` | `ch.Qos(n, 0, false)` |
| 断线自动重连 | **默认开启**（客户端 4.0.0 起），还会恢复拓扑和消费者；但第一次连接失败不会重试 | 连接工厂和监听容器自己负责重连、重建消费者 | **没有**，要自己写重连循环（专题 12 的脚本就是这样） | 长期**没有**，项目把它列为不打算做的事，社区用封装库；主线上近期有加入自动恢复的提交，是否已经发布未核实 |

**一个坑**：自动重连只恢复连接、channel 和拓扑；重连那一刻还没拿到 confirm 的消息，是否重发仍要业务自己决定（专题 4、12）。

### 1.5 ○ MQTT 插件（与已学 MQTT 的衔接）

**是什么**：让 RabbitMQ 当 MQTT broker。MQTT 主题映射到 `amq.topic` 交换机的 routing key，`/` 换成 `.`，通配符 `+` 对应 `*`、`#` 对应 `#`；每个订阅背后是一个队列。

**什么时候用 / 不用**：设备数据既要走 MQTT 进来、又要被 AMQP 的后端服务按队列可靠消费时，一个 broker 就够了。纯物联网场景、需要 QoS 2 或海量连接时，专门的 MQTT broker 更合适（已学 MQTT 主题）。

**一个坑**：只支持 QoS 0 和 1。QoS 2 的订阅对 MQTT 3.x 客户端会被降为 1，对 MQTT 5 客户端会以原因码 155 断开（专题 6 的讨论）。

**版本差异**：3.12 起改为原生实现，不再借道内部 0-9-1，每连接内存大幅下降；3.13 起支持 MQTT 5。

### 1.6 ○ STOMP 与 Stream 协议

- **STOMP**：文本帧协议，默认端口 61613，常用于脚本和浏览器（Web STOMP）。4.4 起不再借道内部的 0-9-1 客户端。
- **Stream 协议**：专为 stream 队列设计的二进制协议，插件 `rabbitmq_stream`，默认端口 5552。0-9-1 和 1.0 也能读写 stream 队列，但 stream 的单活消费者、超级流、服务端记录消费位置这些能力要用 stream 协议的客户端（速览 14）。

## 二、易混淆 / 易错点

| 易混淆点 | 说明 |
|---|---|
| broker 发的 `basic.ack` ≠ 消费者发的 `basic.ack` | 前者是 confirm，后者是消费确认；方法相同，方向和编号序列不同 |
| delivery-tag 1 ≠ 同一条消息 | 发布序号和投递序号各数各的 |
| 一条消息 ≠ 一帧 | 至少 3 帧，大消息更多 |
| AMQP 1.0 ≠ 0-9-1 的新版本 | 两种不同的协议；1.0 里没有交换机和队列的概念 |
| released ≠ 失败一次 | released 不计投递次数，等于 nack；计数要用 modified + delivery-failed |
| 连接上限 ≠ channel 上限 | channel 上限是每条连接 256 个（4.4.1） |
| 客户端会重连 ≠ 消息不会丢 | 重连时未确认的发布要业务自己重发 |
| MQTT 插件 ≠ 完整的 MQTT broker | 没有 QoS 2 |

## 三、与其他章节的关联

| 章节 | 关联 |
|---|---|
| 专题 2 | channel、连接握手的协商值 |
| 专题 4 | confirm 在线路上就是 broker 发来的 `basic.ack` |
| 专题 5、9 | 消费确认的三种方法；reject 与 nack 的计数差别在 AMQP 1.0 里对应 modified 与 released |
| 专题 11 | 发布、消费分开连接的原因 |
| 专题 12 | pika 没有自动重连，演练脚本自己写了重连 |
| 速览 14 | stream 队列与 Stream 协议 |
| 已学 MQTT | QoS、会话、主题映射 |

## 四、复习 checklist

- [ ] 能说出 AMQP 0-9-1 一帧的五个部分，以及发一条消息至少要几帧
- [ ] 能解释为什么每个内容体帧最多 131064 字节
- [ ] 能区分线路上 broker 发的 `basic.ack` 和消费者发的 `basic.ack`
- [ ] 能说出 AMQP 1.0 和 0-9-1 在路由、流控、确认上的三处差异
- [ ] 能说出四种结算结果各自让消息去哪，以及哪些计入投递次数
- [ ] 能说出连接与 channel 的五条使用规范和违反时的症状
- [ ] 能说出自己用的客户端断线后会不会自动重连
- [ ] 能说出 MQTT 插件不支持什么、MQTT 主题怎样映射到交换机

脚本：<a href="/xbb-notes/rabbitmq/t13.py" target="_blank">t13.py</a>（逐帧打印，broker 在本机 5672）、<a href="/xbb-notes/rabbitmq/t13b.py" target="_blank">t13b.py</a>（AMQP 1.0 结算结果，需要 `pip install rabbitmq-amqp-python-client`；用法 `python3 t13b.py released|modified|rejected`）。

> 依据：AMQP 0-9-1 规范（帧格式与方法编号）；官方文档（4.4）AMQP 1.0、Channels、Connections、Client Libraries、MQTT Plugin、STOMP Plugin、Stream Plugin、Networking；RabbitMQ Java 客户端 4.0.0 发布说明（默认开启自动恢复）；amqp091-go 项目说明；rabbitmq-amqp-python-client 1.0.2 源码 `delivery_context.py`；其余为云端 4.4.1 实测。
