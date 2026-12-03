# 路由：交换机类型、绑定与不可路由消息

> **在主线里的位置**：核心模块一第二篇，处理八个丢失点中的 **③ 交换机算不出任何队列**。专题 1 只用了"键完全相等"一种规则、一条绑定；本篇让需求一个个变复杂，推出四种交换机，再处理"一个队列都没命中"时消息去了哪里。
> **前置**：专题 1（交换机不存消息、绑定、routing key 与 binding key、默认交换机）。
> **版本**：基线 4.4.x；实验为**云端 4.4.1 实测**（pika 1.5.0）。
> **说明**：本笔记公开发布，名称与数据均为虚构。

## 一、核心概念

### 1.1 起点：专题 1 的那条规则

专题 1 里交换机 `meter` 只有一条绑定、一种规则：

| 输入（消息的 routing key） | 规则 | 输出 |
|---|---|---|
| `reading` | 和绑定上的 binding key **完全相等** | 进 `meter.readings` |

这种"routing key 与 binding key 完全相等才命中"的交换机，类型叫 **direct**。下面每加一个需求，看这条规则够不够用。

### 1.2 需求一：同一条读数，入库和告警都要一份

**第一个办法（仍用 direct）**：给告警队列也加一条 binding key 为 `reading` 的绑定。

```
meter (direct) ──reading──▶ meter.readings
               ──reading──▶ meter.alerts
```

| 输入 | 规则 | 输出 |
|---|---|---|
| reading-1，routing key = `reading` | 两条绑定的键都等于 `reading` | 两个队列**各得一份** |

所以 direct 交换机也能"一条消息进多个队列"，只要多条绑定用同一个键。

**一条消息进多个队列后，这几份是什么关系？** 实验 5（第三节）：fanout 一条消息进 `q.copy1`、`q.copy2`，消费掉 `q.copy1` 里那份之后，`q.copy2` 里那份还在。也就是说，**逻辑上每个队列各有一份、各自独立被消费、各自确认**。物理上是否只存一份，取决于队列类型和消息大小——专题 3 实测：classic 队列里大于 4 KB 的持久消息，进 3 个队列只在共享存储里存一份。

### 1.3 需求二：所有下游都要，根本不看键——fanout

**direct 的缺陷**：每加一个下游，都要知道并写对生产者用的那个键；生产者改了键，所有绑定都得跟着改。

**设计**：一种完全不看 routing key、把消息复制给所有绑定目标的交换机，类型叫 **fanout**（扇出）。官方文档的描述：fanout 把每条消息复制给每个绑定的队列（或 stream、交换机），并忽略 routing key。

| 输入 | 规则 | 输出 |
|---|---|---|
| routing key 随便填（甚至为空） | 不比较 | 每个绑定的队列各一份 |

适用：广播型需求（所有订阅方都要全量）。代价：不能挑选。

### 1.4 需求三：按维度挑选——topic

需求变成：
- 入库服务：所有电表的读数；
- 电表 m1 的专项排查：只要 m1 的消息，不管是读数还是告警；
- 审计：`meter` 开头的所有消息。

**direct 的缺陷**：只能完全相等，要么为每块表、每种类型各绑一次（电表上万块就是上万条绑定），要么做不到"m1 的所有类型"。

**第一步：把键做成有层次的。** routing key 改成用 `.` 分隔的几段：`meter.<电表>.<类型>`，例如 `meter.m1.reading`。

**第二步：binding key 里允许通配。** 这种交换机叫 **topic**。官方文档规定的匹配规则：
- routing key 按 `.` 切成若干段；
- `*` 恰好匹配**一段**；
- `#` 匹配**零段或多段**；
- 只写 `#` 的绑定匹配任意键，这时等同于 fanout。

从一条绑定开始逐条加（实验 6 实测）：

```
meter.topic (topic)
  ├─ meter.#           ──▶ q.all
  ├─ meter.*.reading   ──▶ q.reading
  └─ meter.m1.*        ──▶ q.m1
```

| 输入 routing key | 逐条比较 | 输出（实测） |
|---|---|---|
| `meter.m1.reading` | `meter.#` ✓；`meter.*.reading`：`*`=m1 ✓；`meter.m1.*`：`*`=reading ✓ | q.all、q.reading、q.m1 |
| `meter.reading` | `meter.#` ✓；`meter.*.reading` 需要 3 段，只有 2 段 ✗；`meter.m1.*` ✗ | q.all |
| `meter.m1.reading.raw` | `meter.#` ✓；另两条都要求恰好 3 段，这里 4 段 ✗ | q.all |
| `meter` | `#` 可以匹配零段 → `meter.#` ✓ | q.all |

> **易错**：`*` 不能匹配零段。`meter.*.reading` 不匹配 `meter.reading`；同理官方文档的例子 `regions.na.cities.*` 不匹配 `regions.na.cities`，而 `audit.events.#` 匹配 `audit.events`。

### 1.5 需求四：按多个属性挑选——headers（○ 了解即可）

如果挑选条件是几个互相独立的属性（例如"区域 = east 且 类型 = reading"），又不想把它们拼进 routing key，可以用 **headers** 交换机：不看 routing key，而是拿消息属性里的 headers 去和绑定上的参数比较，绑定参数 `x-match` 决定"全部匹配（all）"还是"任一匹配（any）"。

官方 4.4 交换机页面只列出了 headers 类型，没有展开匹配规则；`x-match` 还有 `all-with-x`、`any-with-x` 两个取值（是否把 `x-` 开头的头也纳入比较），此处依据记忆，**未核实**。实际中 topic 已能覆盖大多数需求，headers 用得少。

### 1.6 四种交换机的取舍

| 类型 | 比较什么 | 典型用途 | 代价 / 局限 |
|---|---|---|---|
| direct | routing key 与 binding key 完全相等 | 按"类别"点对点分发 | 不能通配，维度一多绑定数爆炸 |
| fanout | 不比较 | 广播给所有订阅方 | 不能挑选 |
| topic | 分段 + `*` / `#` 通配 | 按层次化的键挑选，最常用 | 键的设计要先想清楚，改结构代价大 |
| headers | 消息 headers 与绑定参数 | 多个独立属性组合挑选 | 规则不直观，用得少 |

除此之外，官方文档还列出了插件或新版本提供的类型：local random（4.0 起，速览 14）、一致性哈希（专题 5 讲按电表分队列时用）等。

### 1.7 默认交换机的规则（复习并补全）

专题 1 已经见过：名字为空字符串的 direct 交换机，broker 预先声明，每个队列自动以队列名为键绑定上去。补充三条：
- 不允许对它手动增删绑定：实验 7 实测返回 `403 ACCESS_REFUSED - operation not permitted on the default exchange`；
- 官方建议不要在默认交换机上做自定义路由，需要 direct 路由就自己声明一个 direct 交换机；
- 默认交换机**不能配置备用交换机**（见 1.9）。

### 1.8 丢失点 ③：一个队列都没命中时

**默认行为**：官方文档（Publishers）写明，路由不到的消息会被丢弃，或者转给备用交换机（如果配置了）。实验 1：routing key 写成 `raeding`，队列消息数仍为 0。

**最反直觉的一点：开了 publisher confirm 也照样收到确认。**

publisher confirm 是 broker 告诉生产者"这条消息我处理完了"的机制（专题 4 细讲）。官方文档写明：对不可路由的消息，交换机一旦确认它不会进入任何队列，broker 就发出确认。实验 1 实测：开启 confirm、不设 mandatory，发一条写错键的消息，生产者正常收到 ack，而消息已经没了。

> **错误理解**：收到 confirm = 消息进了队列。
> **正确理解**：confirm 只表示"broker 处理完这条发布了"。对不可路由的消息，"处理完"就是"丢掉了"。要发现它，必须再配合下面两种办法之一。

### 1.9 补救一：mandatory——退回给生产者

**设计**：发布时带上 `mandatory = true`，意思是"这条消息必须进至少一个队列，进不去就退给我"。broker 用 `basic.return` 把消息原样退回，附带原因。

| 四要素 | mandatory |
|---|---|
| 归属与生命周期 | 是**每次发布**的一个参数，只对这一条消息有效 |
| 数据来源 | 生产者设置 |
| 操作主体与对象 | 交换机算完去向为空时，broker 检查这条消息的 mandatory；为 true 就退回给**发布它的那个 channel** |
| 与相邻概念的配合 | 和 confirm 同时开时，官方文档写明顺序：先发 `basic.return`，再发 `basic.ack`。所以生产者收到 ack 时，已经能知道这条是否被退回 |

实验 2 实测：退回的原因是 `reply_code = 312`、`reply_text = NO_ROUTE`。

**局限**：
- 生产者必须注册"退回处理"逻辑（记日志、告警、换个交换机重发），否则退回也没人管；
- 退回的消息只在生产者进程内存里，生产者此时崩溃仍然会丢；
- 每个生产者都要实现一遍。

### 1.10 补救二：备用交换机（alternate exchange，AE）——broker 端兜底

**设计**：给交换机指定一个"备用交换机"。这个交换机路由不到时，broker 把消息转给备用交换机再路由一次，通常由备用交换机把这些消息收进一个专门的队列，供人查看或补处理。

配置方式（官方文档）：
- **推荐用 policy**：`rabbitmqctl set_policy AE "^meter$" '{"alternate-exchange":"meter.unrouted"}' --apply-to exchanges`。policy 是按名字匹配、批量给交换机或队列设参数的规则，可以随时改，不用改代码；
- 也可以在声明交换机时用参数 `alternate-exchange` 指定（官方不推荐，且需要额外权限）；两者都有时，**声明参数优先于 policy**；
- 默认交换机不能配 AE；
- 备用交换机自己也路由不到时，沿着备用链继续找，直到被路由、链结束，或回到已经试过的交换机为止；
- 官方示例把备用交换机声明为 fanout，这样不管原来的键是什么都能收下。

**和 mandatory 的关系**：官方文档说明，经备用交换机路由成功的消息，对 mandatory 来说**也算已路由**。实验 3 实测：配好 AE 后发写错键的消息并设 mandatory，没有被退回，消息进了 `meter.unrouted.q`。

| 四要素 | 备用交换机 |
|---|---|
| 归属与生命周期 | 是另一个普通交换机，属于同一 vhost；通过 policy 或声明参数挂到原交换机上，policy 删除即失效 |
| 数据来源 | 原交换机路由失败的消息 |
| 操作主体与对象 | 原交换机算不出去向时，broker 把消息交给备用交换机，按**备用交换机自己的**绑定再算一次 |
| 与相邻概念的配合 | 与 mandatory 可以同时用：AE 收下了就不退回；AE 也收不下才退回 |

### 1.11 两种补救怎么选

| | mandatory | 备用交换机 | 两者都用 |
|---|---|---|---|
| 谁发现 | 生产者 | 运维 / 补处理程序 | AE 先兜底，兜不住再退回 |
| 消息落在哪 | 生产者内存 | broker 的队列里（可持久化） | 优先在 broker |
| 生产者要做什么 | 实现退回处理 | 什么都不用做 | 实现退回处理（作为最后一道） |
| 适合 | 发错了要立即让生产者知道 | 集中收集、事后排查 | 对"不丢"要求高的链路 |

对本系列的主问题"不丢"，推荐：**配 AE 兜底 + AE 队列持久化并配告警**；生产者再开 mandatory 作为最后一道。

> **注意（某一时刻的状态）**：去向在发布那一刻决定。实验 4：先发 `alarm`，再补 `alarm` 的绑定，补完后队列里是 0 条。路由失败后再修绑定，丢掉的消息回不来；配了 AE 的话，可以从 AE 队列里把它们取出来重新发布。

### 1.12 声明的幂等与冲突（☆）

应用通常在启动时声明自己需要的交换机、队列、绑定。官方文档对队列的规定：用完全相同的参数重复声明没有任何效果；参数不同则报 `406 PRECONDITION_FAILED`。交换机同理，实验 8 实测：
- 同名同参数重复声明：成功；
- 已有 direct 的 `meter`，又以 fanout 声明：`406 PRECONDITION_FAILED - inequivalent arg 'type' ...`，**只关闭这个 channel**，连接仍在；
- **被动声明**（passive，只检查是否存在、不创建）一个不存在的交换机：`404 NOT_FOUND`。

交换机的其他属性（官方文档）：durable（重启后是否还在）；auto-delete（最后一条绑定被删除时自动删除，从没绑定过的不会删）；可选参数（推荐用 policy 设置；客户端声明的参数优先于普通 policy，运维用的 operator policy 又优先于两者，数值型参数取较小值）。

### 1.13 交换机到交换机的绑定（○ 了解即可）

绑定的目标除了队列，也可以是另一个交换机。官方文档说明：消息只路由**一次**，用源交换机和目标交换机的绑定合起来计算，不是"转发后再发布一次"；目标交换机的流入速率指标不会更新，最终队列的指标会更新。

### 1.14 routing key 的设计（☆）

以电表为例，键用 `meter.<电表>.<类型>`：
- **从粗到细排列**：前面的段是大类，越往后越细，这样 `meter.#`、`meter.*.reading` 这类模式才好写；
- **只放用来挑选的维度**：时间戳、读数值这类每条都不同、不会用来挑选的信息放消息体，不放键；
- **段数固定**：`*` 要求恰好一段，段数不固定会让模式难写也容易漏；
- **先设计、后上线**：键的结构一旦有很多绑定依赖它，再改就要所有消费方一起改。

### 1.15 串联图：一条消息的路由决策

```
 生产者 basic.publish(exchange, routing key, mandatory?)
        │
        ▼
 交换机按自己的类型逐条比较绑定（发布那一刻的绑定表）
   direct: 键完全相等 │ fanout: 不比较 │ topic: 分段 + * / # │ headers: 比较消息 headers
        │
        ├── 命中 ≥1 个队列 ──▶ 每个队列各一份（逻辑上独立）──▶ confirm 开启时，等各队列都接受后发 ack（专题 4）
        │
        └── 命中 0 个
              │
              ├── 配了备用交换机？──是──▶ 按备用交换机的绑定再算一次（可沿备用链继续）
              │                              ├── 命中 ──▶ 进 AE 队列（对 mandatory 算"已路由"）
              │                              └── 仍未命中 ──▶ 往下走
              │
              ├── mandatory = true ──▶ basic.return（312 NO_ROUTE）──▶ 然后 basic.ack
              └── mandatory = false ──▶ 静默丢弃 ──▶ 照样 basic.ack   ← 丢失点 ③
```

交互演示：<a href="/xbb-notes/rabbitmq-t02-routing.html" target="_blank">交换机路由模拟器（可切换 direct / fanout / topic、改 routing key、开关 mandatory 与备用交换机）</a>

### 1.16 版本差异

| 项 | 4.4（基线） | 3.13 |
|---|---|---|
| direct / fanout / topic / headers、默认交换机、AE、mandatory | 行为一致 | 行为一致 |
| local random exchange | 4.0 新增（速览 14） | 无 |
| 非持久交换机、半持久绑定 | 官方文档：将在 Khepri 成为唯一元数据存储后移除 | 可用 |
| 交换机、绑定这些元数据存在哪 | Khepri（4.3 起唯一） | 默认 Mnesia |

## 二、易混淆 / 易错点

| 错误理解 | 正确理解 |
|---|---|
| 一条消息只能进一个队列 | 命中几条绑定就进几个队列（direct 多条同键绑定、fanout、topic 都可以） |
| 进多个队列时大家共用一份，一个消费掉其他也没了 | 逻辑上每个队列各一份、各自确认（实验 5）；物理上是否共享是存储层的事（专题 3） |
| `*` 能匹配零段 | `*` 恰好一段，`#` 才能匹配零段或多段 |
| `meter.#` 不匹配 `meter` | 匹配，`#` 可以是零段（实验 6） |
| 收到 confirm 就说明消息进了队列 | 不可路由的消息也会收到 ack（实验 1） |
| mandatory 退回就安全了 | 退回的消息在生产者内存里，生产者要处理它，否则还是丢 |
| 配了 AE 就再也不会丢 | AE 自己也可能路由不到；AE 队列没人看也等于丢；AE 队列要持久化、要监控 |
| AE 和 mandatory 同时开，路由失败时会既进 AE 又被退回 | AE 收下就算已路由，不再退回（实验 3） |
| 修好绑定后，之前路由失败的消息会补进来 | 去向在发布时决定，之前的已经没了（实验 4） |
| 默认交换机也可以加绑定、配 AE | 都不行（实验 7：403） |
| 重复声明交换机会报错 | 参数相同没有影响；参数不同才 406，且只关当前 channel |
| 交换机类型声明后可以改 | 不能改；只能删掉重建（会丢失它的绑定） |

## 三、诊断实践

### 3.1 实验输出（云端 4.4.1 实测）

拓扑：direct 交换机 `meter`，绑定 `reading → meter.readings`，channel 开启 publisher confirm。脚本见 3.3 节。

```
== 实验 1：routing key 写错（raeding），不设 mandatory，开启 confirm
basic_publish 正常返回（收到 ack）；队列消息数： {'meter.readings': '0'}
```
说明：消息没进任何队列，但生产者照样收到 ack——丢失点 ③ 不会被 confirm 发现。

```
== 实验 2：同样写错，设 mandatory=True
被退回：reply_code = 312 | reply_text = NO_ROUTE | routing_key = raeding
```
说明：broker 把消息退回给生产者，原因 312 NO_ROUTE。

```
== 实验 3：用 policy 给 meter 配备用交换机（AE），再发写错的消息（mandatory=True）
没有被退回；队列消息数： {'meter.readings': '0', 'meter.unrouted.q': '1'}
```
说明：消息被 AE 收进 `meter.unrouted.q`；AE 收下算"已路由"，所以 mandatory 不触发退回。

```
== 实验 4：去向在发布那一刻决定——先发 alarm，再补绑定
补绑定后 q.alarm 消息数： {'q.alarm': '0'}
```

```
== 实验 5：fanout 一条消息进两个队列，消费掉其中一份，另一份还在
消费 q.copy1 后： {'q.copy1': '0', 'q.copy2': '1'}
```

```
== 实验 6：topic 通配符
routing key 'meter.m1.reading'       -> ['q.all(meter.#)', 'q.reading(meter.*.reading)', 'q.m1(meter.m1.*)']
routing key 'meter.reading'          -> ['q.all(meter.#)']
routing key 'meter.m1.reading.raw'   -> ['q.all(meter.#)']
routing key 'meter'                  -> ['q.all(meter.#)']
```
说明：`*` 恰好一段；`#` 可以是零段（最后一行）。

```
== 实验 7：默认交换机
发给默认交换机、routing key=队列名，队列消息数： {'meter.readings': '1'}
尝试在默认交换机上加绑定： 403 ACCESS_REFUSED - operation not permitted on the default exchange
```

```
== 实验 8：声明的幂等与冲突
同名交换机换类型 fanout -> 406 PRECONDITION_FAILED - inequivalent arg 'type' for exchange 'meter' in vhost '/': received 'fanout' but current is 'direct' | 连接仍打开: True
同名同参数重复声明 -> 成功；channel 仍打开: True
被动声明一个不存在的交换机 -> 404 NOT_FOUND - no exchange 'nope' in vhost '/' | 连接仍打开: True
```

### 3.2 "消息发了，下游没收到"的排查顺序

```
1. 生产者收到 confirm 了吗？
   └─ 没收到 → 问题在网络或 broker（专题 4）
2. 收到了 → 消息进队列了吗？（list_queues 看消息数 / 管理界面看队列的入队速率）
   └─ 没进 → 不可路由：
        a. list_exchanges 确认交换机名字、类型
        b. list_bindings 看有没有能匹配这个 routing key 的绑定（注意 * 与 # 的区别、大小写、段数）
        c. 有 AE 的话，看 AE 队列里有没有这条
        d. 生产者开了 mandatory 的话，看退回处理的日志
3. 进了队列 → 消费端的问题（专题 5）
```

常用命令：

```bash
rabbitmqctl list_exchanges name type durable
rabbitmqctl list_bindings source_name destination_name routing_key
rabbitmqctl list_queues name messages
rabbitmqctl list_policies                  # 看 AE 是否通过 policy 配上了
```

预防措施：
- 生产环境的业务交换机都配 AE，AE 队列持久化，并对 AE 队列"消息数 > 0"告警；
- 生产者对关键消息开 mandatory，退回时记日志并告警；
- 应用启动时声明拓扑：同名同参数重复声明没有副作用，能防止"交换机或绑定被误删"导致的静默丢弃。

### 3.3 本地复现

```bash
docker run -d --name rmq -p 5672:5672 -p 15672:15672 rabbitmq:4.4-management   # 标签先 pull 确认
pip install pika
RMQCTL="docker exec rmq rabbitmqctl" python3 t02.py
```

脚本：<a href="/xbb-notes/rabbitmq/t02.py" target="_blank">t02.py</a>（8 个实验依次运行；开头会删除同名的测试交换机和队列）。

## 四、与其他章节的关联

| 专题 | 关联 |
|---|---|
| 专题 1 全景 | 交换机不存消息 → 本篇的丢失点 ③ |
| 专题 3 持久化 | 一条消息进多个队列时物理上存几份；AE 队列要持久化 |
| 专题 4 publisher confirm | 本篇已看到"不可路由也会 ack"；confirm 什么时候发、怎么等，在专题 4 |
| 专题 5 消费确认与保序 | 按电表分到多个队列，要用一致性哈希交换机 |
| 专题 9 死信 | 死信交换机（DLX）本身也是一个普通交换机，死信消息同样要经过路由，也可能路由不到 |
| 专题 12 综合 | 生产拓扑：业务交换机 + AE + 告警 |
| 已学 MQTT | MQTT 的主题过滤器用 `/` 分层，`+` 匹配一层、`#` 匹配多层（且只能放末尾）；RabbitMQ topic 用 `.` 分段，`*` 对应 `+`。MQTT 5 的 PUBACK 原因码 16（无匹配订阅者）能告诉发布者"没人收"，RabbitMQ 0-9-1 要靠 mandatory |

## 五、复习 checklist

- [ ] 能从"入库和告警都要一份"推出 direct 多绑定，再推出 fanout
- [ ] 能从"按电表、按类型挑选"推出层次化 routing key 与 topic 交换机
- [ ] 能逐条判断一个 routing key 命中哪些 topic 绑定（特别是 `*` 不匹配零段、`#` 匹配零段）
- [ ] 知道一条消息进多个队列后，逻辑上各自独立
- [ ] 能说出不可路由消息的默认去向，以及"confirm 了也可能丢"
- [ ] 能说出 mandatory 的作用、退回原因码、与 confirm 的先后顺序、局限
- [ ] 能用 policy 配置备用交换机，知道参数与 policy 的优先级、默认交换机不能配
- [ ] 知道 AE 收下的消息对 mandatory 算已路由
- [ ] 能给出"消息发了下游没收到"的排查顺序
- [ ] 知道重复声明什么时候没事、什么时候 406、被动声明的作用
- [ ] 能按"从粗到细、只放挑选维度、段数固定"设计 routing key

> 依据：官方文档（4.4）Exchanges、Publishers、Alternate Exchanges、Consumer Acknowledgements and Publisher Confirms、Queues；其余为云端 4.4.1 实测。
