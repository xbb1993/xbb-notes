# 速览：监控与诊断工具箱

> **这是速览篇**：直接输出、压缩写法。每个知识点只写"是什么 → 解决什么问题 → 什么时候用 / 不用 → 一个坑 → 版本差异"；☆ 写清楚，○ 几行带过。读时有疑问再讨论。
> **建议阅读时机**：专题 12 之前。专题 12 的故障演练按"现象 → 看哪里 → 原因 → 处置"写，"看哪里"用的就是本篇的工具。
> **前置**：专题 5（ready、unacked、prefetch）、专题 7（quorum 队列）、专题 9（死信、重投）、专题 11（告警、flow、consumer capacity）。
> **版本**：以 4.4 为准；实验为**云端 4.4.1 实测**（单节点，启用 `rabbitmq_management` 与 `rabbitmq_prometheus`），客户端 pika 1.5.0。
> **说明**：本笔记公开发布，名称与数据均为虚构。

## 〇、先看模型

### 0.1 角色

| 角色 | 是谁 | 本篇里做什么 |
|---|---|---|
| **broker** | RabbitMQ 节点 | 被观测的一方：内部每 5 秒采一次统计 |
| **监控系统** | Prometheus + Grafana（不是 RabbitMQ 的组件） | 定期抓取指标、保存、画图、按规则告警 |
| **运维 / 开发者** | 人 | 平时看面板；出问题时用命令行和管理界面现场排查 |
| **编排系统** | 比如 Kubernetes | 用健康检查决定"这个节点能不能接流量、要不要重启" |

### 0.2 本篇的概念

| 概念 | 一句话 | 在哪 |
|---|---|---|
| **管理插件** | 网页界面 + HTTP API，端口 15672 | broker 插件 |
| **统计采集间隔** `collect_statistics_interval` | broker 内部多久采一次统计，默认 5000 毫秒（4.4.1 运行时实测） | broker 配置 |
| **消息速率** | 管理界面里每秒发布、投递、确认、重投了多少条 | 由统计算出 |
| **Prometheus 插件** | 把指标以 Prometheus 文本格式暴露在端口 15692 | broker 插件 |
| **汇总指标 / 每对象指标** | 所有队列加总成一个数 / 每个队列一行 | `/metrics` / `/metrics/per-object`、`/metrics/detailed` |
| **rabbitmqctl / rabbitmq-diagnostics / rabbitmq-queues** | 管理与列表 / 健康检查与诊断 / quorum 队列相关 | 命令行工具 |
| **健康检查** | 一条或一组命令，回答"这个节点现在正常吗"，用退出码表示 | 命令行或 HTTP API |
| **就绪探针 / 存活探针** | 编排系统用来决定"能不能接流量" / "要不要重启" | 编排系统 |
| **Firehose** | 打开后每条发布和投递都复制一份到 `amq.rabbitmq.trace` 交换机 | broker 内置 |

### 0.3 一张图

![观测 RabbitMQ 的四类工具与健康检查分级](./images/t16-model.svg)

### 0.4 先给结论

| 问题 | 结论 |
|---|---|
| 生产环境用什么监控？ | Prometheus + Grafana（官方推荐）；管理界面只存最近几小时，适合现场排查 |
| `/metrics` 里的 ready 是哪个队列的？ | 都不是，是所有队列的总和；要按队列看，抓 `/metrics/detailed?family=queue_coarse_metrics`（实测） |
| 健康检查用哪个命令？ | 分五级；第 3 级的告警检查要用 `check_alarms`——4.4.1 的 `check_local_alarms` 已是空操作，告警时照样通过（实测） |
| 告警检查能做存活探针吗？ | 不能：告警是集群级的，一个节点告警会让所有节点的检查失败，重启也解决不了 |
| 连接被流控、被阻塞，Prometheus 里能看到吗？ | 看不到（4.4.1 端点里没有这类指标）；用 `list_connections name state` 或管理 API |
| 想看某条消息经过了哪里？ | 临时打开 Firehose：发布和投递各收到一份副本（实测），用完马上关 |

### 0.5 对照 Spring 写法

| 本篇 | Spring 里 |
|---|---|
| broker 的健康 | Spring Boot Actuator 的 `RabbitHealthIndicator` 只做一件事：通过 `RabbitTemplate` 开一个 channel、读出 broker 版本号（源码）。它回答的是"连不连得上"，不是"能不能发布"：资源告警时它的结果取决于用到的那条连接有没有被阻塞（未实测），不能拿它判断发布是否正常 |
| 应用这一侧的指标 | Spring Boot 给连接工厂装上 Java 客户端的 Micrometer 收集器，指标名以 `rabbitmq.` 开头（如 `rabbitmq.published`、`rabbitmq.consumed`）——这是"这个应用发了多少、收了多少"，和 broker 侧的指标互相印证 |
| 监听容器 | 消费耗时、异常次数靠应用自己的指标；broker 只能看到 unacked 和投递速率 |

## 一、核心概念

### 1.1 ☆ 管理界面与 HTTP API：各列数字的含义

**是什么**：管理插件提供网页（`http://<节点>:15672`）和同一套数据的 HTTP API（`/api/...`）。数据来自 broker 每 5 秒一次的内部统计。

**队列的几个数**（都是"现在"的值，专题 5 定义过）：

| 网页上 | API 字段 | 含义 |
|---|---|---|
| Ready | `messages_ready` | 等着投递的 |
| Unacked | `messages_unacknowledged` | 投出去了、还没确认的 |
| Total | `messages` | 两者之和 |
| Consumers | `consumers` | 当前的消费者数 |
| Consumer capacity | `consumer_capacity` | 专题 11：classic 队列有效，quorum 队列在 4.4.1 是 0 或空 |

**消息速率**（`message_stats`，每项都有一个 `_details.rate` 表示每秒多少条）：publish（发布进来）、deliver / deliver_no_ack（推给消费者，手动 / 自动确认）、get / get_no_ack / get_empty（轮询取到 / 取空）、ack（被确认）、redeliver（重新投递，带 redelivered 标志的那些）。

**实测**（`t16.py api`：一个 quorum 队列，53 条 ready、1 条用 basic.get 取走未确认）：

```text
队列字段： {"type": "quorum", "messages": 54, "messages_ready": 53, "messages_unacknowledged": 1, "consumers": 1, "consumer_capacity": 0.0, "state": "running", "leader": "rabbit@vm", "members": ["rabbit@vm"]}
message_stats 里有： ['ack', 'deliver', 'deliver_get', 'deliver_no_ack', 'get', 'get_empty', 'get_no_ack', 'publish', 'redeliver']
publish 速率： {'rate': 0.0}
overview 的 queue_totals： {'messages': 54, 'messages_ready': 53, 'messages_unacknowledged': 1, 'messages_details': {'rate': 10.8}, 'messages_unacknowledged_details': {'rate': 0.2}, 'messages_ready_details': {'rate': 10.6}}
overview 的 object_totals： {'channels': 2, 'consumers': 0, 'exchanges': 20, 'queues': 1, 'connections': 1}
```

- publish 速率是 0：发布发生在 12 秒前，速率是"最近一段时间"的平均，过了几个采集周期就归零。看速率要在事情发生的当下看。
- 队列的 `consumers` 是 1、全局 `object_totals.consumers` 是 0：这个 quorum 队列把 basic.get 取走未确认的那条也算进了队列的消费者数（实测现象，原因没查源码）。看消费者数以全局列表 `list_consumers` 为准。

**什么时候用**：开发环境、现场排查。官方 Monitoring 文档说它"只保存最近的数据（几小时，不是几天）"，不适合做长期监控和告警。

**用户标签**：只看不改的监控账号给 `monitoring` 标签；不要拿 administrator 账号去配监控系统。

**一个坑**：统计每 5 秒才采一次，quorum 队列的统计也是 5 秒一刷（专题 11 实测第 8、12 秒读到同一个 750）。刚发生的变化要等一两个周期才看得到；不要盯着页面以为"消息没进来"。

### 1.2 ☆ 命令行：三个工具各管一块

| 工具 | 管什么 | 常用 |
|---|---|---|
| `rabbitmqctl` | 管理与列表 | `list_queues name type messages_ready messages_unacknowledged consumers`、`list_connections name state`、`list_consumers`、`set_policy`、`add_user` |
| `rabbitmq-diagnostics` | 健康检查与诊断 | `status`、`alarms`、`memory_breakdown`、`environment`、`listeners`、`check_*` 系列、`log_tail` |
| `rabbitmq-queues` | quorum 队列与流 | `quorum_status <队列>`、`check_if_node_is_quorum_critical`、`grow` / `shrink`（加减副本）、`rebalance`（重新分布 leader） |
| `rabbitmq-plugins` | 插件 | `list`、`enable`、`disable` |

**实测**（`t16.py queues`，单节点）：

```text
rabbitmq-queues quorum_status t16.readings --formatter json：退出码 0
   [
   {"Node Name":"rabbit@vm","Raft State":"leader","Membership":"voter","Last Log Index":8,"Last Written":8,"Last Applied":8,"Commit Index":8,"Snapshot Index":-1,"Term":1,"Machine Version":9}
   ]
rabbitmq-queues check_if_node_is_quorum_critical：退出码 0
   Node rabbit@vm seems to be the only one in a single node cluster, the check does not apply
rabbitmq-queues check_if_node_is_mirror_sync_critical：退出码 0
   ok
```

- `quorum_status` 的各列在专题 7 讲过：Raft State、Commit Index 等；默认输出带框线字符，脚本里用 `--formatter json`。
- `check_if_node_is_quorum_critical`：停掉这个节点会不会让某个 quorum 队列失去多数派。**滚动升级、重启节点之前跑一次**；不通过就先别停。
- `check_if_node_is_mirror_sync_critical` 是经典镜像队列时代的检查，4.0 起已是空操作（源码注释），永远通过。

**一个坑**：每次执行命令行工具都要起一个 Erlang 虚拟机，实测每条约 0.6 秒；broker 很忙时一条要 3～10 秒（专题 11 实测）。高频轮询用 HTTP API 或 Prometheus，不要每几秒跑一次命令行。

### 1.3 ☆ Prometheus 插件与 Grafana 面板

**是什么**：`rabbitmq_prometheus` 插件在端口 15692 暴露指标，Prometheus 定期来抓，Grafana 画图。官方 Monitoring 文档称这个组合是"强烈推荐"的监控方案。

| 端点 | 返回什么 | 什么时候用 |
|---|---|---|
| `/metrics` | 汇总：所有队列加总成一个数 | 默认、日常监控 |
| `/metrics/per-object` | 每个对象（每个队列、每个连接）一行，所有指标都给 | 排查时临时用；对象多时很重 |
| `/metrics/detailed?family=...` | 只给你点名的指标族，每对象一行 | 生产上按队列看的推荐做法 |
| `/metrics/memory-breakdown` | 内存分类（遍历全部 Erlang 进程） | 大集群上少抓或不抓 |

**实测**（`t16.py prom`：一个 quorum 队列，ready 3、unacked 1）：

```text
/metrics：105 KB，881 个样本
    rabbitmq_queue_messages_ready 3
    rabbitmq_queue_messages_unacked 1
    rabbitmq_connections 1
    rabbitmq_alarms_memory_used_watermark 0
    rabbitmq_alarms_free_disk_space_watermark 0
    rabbitmq_process_resident_memory_bytes 144195584
    rabbitmq_resident_memory_limit_bytes 5048102092
    rabbitmq_disk_space_available_bytes 31352385536
   含 "blocked" 的样本： []
/metrics/per-object：108 KB
    rabbitmq_queue_messages_ready{vhost="/",queue="t16.readings"} 3
/metrics/detailed?family=queue_coarse_metrics：1.9 KB
    rabbitmq_detailed_queue_messages_ready{vhost="/",queue="t16.readings"} 3
    rabbitmq_detailed_queue_messages_unacked{vhost="/",queue="t16.readings"} 1
    rabbitmq_detailed_queue_messages{vhost="/",queue="t16.readings"} 4
    rabbitmq_detailed_queue_process_reductions_total{vhost="/",queue="t16.readings"} 21237
    rabbitmq_detailed_queue_info{vhost="/",queue="t16.readings",queue_type="rabbit_quorum_queue",membership="leader"} 1
/metrics/detailed 不带参数： 1149 字节
```

- `/metrics` 里的 `rabbitmq_queue_messages_ready 3` 没有 `queue` 标签：这是节点上所有队列的总和。只有一个队列时看不出区别，队列一多就分不清是谁在积压。
- `detailed?family=queue_coarse_metrics` 只有 1.9 KB，就把每个队列的 ready / unacked / total 给齐了；不带参数时几乎是空的（1149 字节，只有版本信息）。
- 没有任何名字里带 `blocked` 的指标：连接的 flow / blocked 状态在 Prometheus 里看不到。

前面各专题的问题，对应看哪个指标：

![各专题的问题在 Prometheus 里对应的指标](./images/t16-metrics.svg)

**抓取间隔**：官方建议 Prometheus 抓取间隔不小于 15 秒（broker 内部 5 秒才更新一次）；生产环境把 `collect_statistics_interval` 调到 10000 毫秒可以省 CPU；用 `rate()` 算速率时，时间窗取抓取间隔的 4 倍以上。

**Grafana 面板**：官方提供 RabbitMQ-Overview（对应管理界面首页的数字）、RabbitMQ-Raft（quorum 队列的复制情况）、Erlang-Distribution（节点之间的通信）等。

**一个坑**：`/metrics/per-object` 一次返回所有对象的所有指标，官方插件文档提到有节点 8 万个队列时一次要 58 秒、98 MB。生产上不要让 Prometheus 定期抓它，用 `detailed` 只要需要的指标族。

### 1.4 ☆ 健康检查：分级与误报

**是什么**：官方 Monitoring 文档把健康检查分五级，每一级在前一级的基础上多查一点；级别越高越有把握，也越容易误报。

| 级别 | 命令 | 查什么 |
|---|---|---|
| 1 | `rabbitmq-diagnostics -q ping` | Erlang 运行时活着、命令行能认证 |
| 2 | `rabbitmq-diagnostics -q status` | 能取回节点状态 |
| 3 | `check_running` + 告警检查 | RabbitMQ 应用没被停掉、没有资源告警 |
| 4 | `check_port_connectivity` | 每个监听端口都能建立 TCP 连接 |
| 5 | `check_virtual_hosts` | 所有 vhost 都在运行 |

**实测**（`t16.py health`：先正常跑一遍，再把内存水位临时调到 50 MB 触发告警跑一遍）：

```text
== 正常时
  阶段 1 ping                     退出码 0  用时  0.6 s  
  阶段 2 status                   退出码 0  用时  0.8 s  
  阶段 3 check_running            退出码 0  用时  0.6 s  
  阶段 3 check_local_alarms       退出码 0  用时  0.6 s  
  阶段 3 替代 check_alarms             退出码 0  用时  0.6 s  
  阶段 4 check_port_connectivity  退出码 0  用时  0.6 s  
  阶段 5 check_virtual_hosts      退出码 0  用时  0.6 s  
  HTTP /api/health/checks/alarms                 200  {"status":"ok"}
  HTTP /api/health/checks/local-alarms           200  {"status":"ok"}
  HTTP /api/health/checks/ready-to-serve-clients 200  {"status":"ok"}
== 内存告警时（水位临时调到 50 MB）
  阶段 1 ping                     退出码 0  用时  0.6 s  
  阶段 2 status                   退出码 0  用时  0.7 s  
  阶段 3 check_running            退出码 0  用时  0.6 s  
  阶段 3 check_local_alarms       退出码 0  用时  0.7 s  
  阶段 3 替代 check_alarms             退出码 69  用时  0.6 s  Memory alarm on node rabbit@vm
  阶段 4 check_port_connectivity  退出码 0  用时  0.6 s  
  阶段 5 check_virtual_hosts      退出码 0  用时  0.6 s  
  HTTP /api/health/checks/alarms                 503  {"reason":"There are alarms in effect in the cluster","status":"failed","alarms":[{"node":"rabbit@vm
  HTTP /api/health/checks/local-alarms           503  {"reason":"There are alarms in effect on the node","status":"failed","alarms":[{"node":"rabbit@vm","
  HTTP /api/health/checks/ready-to-serve-clients 200  {"status":"ok"}
恢复后 alarms： []
```

![健康检查实测：内存告警时哪些检查会失败](./images/t16-health.svg)

逐条解读：

- **`check_local_alarms` 告警时照样通过**。单独执行它，输出第一行就是 `This command is DEPRECATED and is a no-op. It will be removed in a future version.`；4.4.1 源码注释写着"本地告警（如文件句柄上限）已移除，所有告警都是集群级资源告警"。官方 Monitoring 文档第 3 级仍写的是它——照抄就永远检测不到告警。命令行改用 `check_alarms`；HTTP 的 `/api/health/checks/local-alarms` 仍然有效（实测 503）。改成空操作的起始版本未核实。
- **告警时只有告警检查失败**：节点本身活得好好的，其他级别都通过。

**做 Kubernetes 探针时的取舍**：

- 告警是集群级的：一个节点的磁盘告警会让**所有**节点的 `check_alarms` 失败。拿它做存活探针，编排系统会把全部节点轮流重启——重启解决不了磁盘满，还会让 quorum 队列反复选主。
- 官方文档提到：Kubernetes 上的官方 Operator 只用"AMQP 端口能否建立 TCP 连接"做就绪探针、不设存活探针，并称这是最佳实践。文档给的理由是：整个集群重启时，Khepri 要多数节点在线才能完成启动，这段时间里"要求节点完全启动"的检查都会失败；编排系统如果因此不把后面的节点放起来，集群就一直起不来。
- 告警、积压这类"能用但有问题"的状态，交给 Prometheus 告警规则通知人，不交给探针自动处理。

**一个坑**：文档里已弃用的 `node_health_check` 官方明确说"很耗资源、容易误报"，不要用；4.4.1 还提供 `check_if_any_deprecated_features_are_used`（升级前查有没有用到要被移除的特性）和 `check_for_quorum_queues_without_an_elected_leader`（有没有选不出 leader 的 quorum 队列），这两个对运维更有用。

### 1.5 ○ 日志、Firehose 与 rabbitmq_top

- **日志**：默认在节点日志目录（`rabbitmq-diagnostics status` 的 Log file(s) 一节给出路径）；`rabbitmq-diagnostics log_tail` 现场看最新几行。连接被拒、channel 被关（406 / 403）、告警出现和解除、quorum 队列选主，都会记日志。
- **Firehose**：`rabbitmqctl trace_on` 打开后，这个 vhost 里每条发布和投递都复制一份发到 `amq.rabbitmq.trace` 交换机，routing key 是 `publish.<交换机名>` 或 `deliver.<队列名>`。实测（`t16.py trace`）：

```text
Trace enabled for vhost /
追踪消息 routing key = publish.；头：exchange_name='' routing_keys=['t16.readings'] user=guest routed_queues=['t16.readings']；消息体 = {"meter": "m1", "seq": 1}
追踪消息 routing key = deliver.t16.readings；头：exchange_name='' routing_keys=['t16.readings'] user=guest routed_queues=None；消息体 = {"meter": "m1", "seq": 1}
Trace disabled for vhost /
```

  发布那一份的 routing key 是 `publish.`（默认交换机名字是空串），头里有发布用户和最终路由到的队列——专题 2"消息去哪了"的问题可以这样直接看。代价是每条消息多复制两份，只在排查时临时打开，用完 `trace_off`。随包的 `rabbitmq_tracing` 插件在此基础上提供网页界面，把追踪结果写进文件。
- **rabbitmq_top**：随包插件，在管理界面里按内存和 reductions（Erlang 记录的工作量计数，近似 CPU 消耗）给 Erlang 进程排序，用来找"哪个队列进程最忙"。

## 二、易混淆 / 易错点

| 易混淆点 | 说明 |
|---|---|
| `/metrics` 的 ready ≠ 某个队列的 ready | 是所有队列的总和；按队列看用 `detailed` |
| 速率为 0 ≠ 没发生过 | 速率是最近一段时间的平均，事后看会归零 |
| `check_local_alarms` 通过 ≠ 没告警 | 4.4.1 里它是空操作 |
| 告警检查失败 ≠ 该重启节点 | 告警是集群级的，重启解决不了 |
| Actuator 显示 UP ≠ 能发布 | Spring 的健康检查只看能不能开 channel、读版本号 |
| 管理界面 ≠ 监控系统 | 只存最近几小时；长期监控和告警用 Prometheus |
| `per-object` ≠ 生产推荐 | 太重；用 `detailed` 按指标族取 |
| 看不到 flow 指标 ≠ 没被流控 | Prometheus 没有这类指标，用 `list_connections` 看 |
| 命令行检查 ≠ 免费 | 每条约 0.6 秒，忙时更久 |

## 三、与其他章节的关联

| 专题 | 关联 |
|---|---|
| 专题 2 | 不可路由：`unroutable_dropped_total`；Firehose 看消息去了哪 |
| 专题 4 | confirm 速率：`messages_confirmed_total` |
| 专题 5 | ready、unacked、consumers 的含义 |
| 专题 7 | `quorum_status` 各列；RabbitMQ-Raft 面板 |
| 专题 8 | `check_if_node_is_quorum_critical`；Khepri 与就绪探针 |
| 专题 9 | 重投、死信按原因的计数 |
| 专题 11 | 告警指标、离水位多远；flow 只能用命令行看；consumer capacity |
| 速览 15 | 监控账号的用户标签 |
| 专题 12 | 故障演练里"看哪里"的工具 |

## 四、复习 checklist

- [ ] 能说出管理界面里 Ready、Unacked、Total 和几种速率的含义，以及为什么事后看速率会是 0
- [ ] 能说出三个命令行工具各管什么，以及为什么不要高频跑命令行
- [ ] 能说出 Prometheus 插件的几个端点区别，知道按队列看要用哪个
- [ ] 能为"积压、消费者满载、毒消息、不可路由、离告警多远"各说出一个指标
- [ ] 能说出健康检查五级，以及 4.4.1 里 `check_local_alarms` 的问题
- [ ] 能解释为什么告警检查不能做存活探针，Kubernetes 上官方推荐怎么做
- [ ] 知道 Spring Actuator 的 RabbitMQ 健康检查查的是什么、查不出什么
- [ ] 知道 Firehose 怎么开、追踪消息的 routing key 长什么样、代价是什么

**本地复现**：脚本 <a href="/xbb-notes/rabbitmq/t16.py" target="_blank">t16.py</a>（health / prom / api / queues / trace）。Docker 下设 `RMQCTL`、`RMQDIAG`、`RMQQUEUES` 三个环境变量指向 `docker exec rmq …`，容器映射 5672、15672、15692 端口，并启用 `rabbitmq_prometheus` 插件；`health` 会临时把内存水位调到 50 MB，结束时恢复。

> 依据：官方文档（4.4）Monitoring、Management Plugin、Monitoring with Prometheus and Grafana、rabbitmq-diagnostics(8)、Firehose Tracer；rabbitmq_prometheus 插件 README；RabbitMQ 4.4.1 源码 `rabbitmq_cli/.../check_local_alarms_command.ex`、`check_if_node_is_mirror_sync_critical_command.ex`、`rabbitmq_management/src/rabbit_mgmt_dispatcher.erl`；Spring Boot 源码 `RabbitHealthIndicator`、`RabbitMetrics`；其余为云端 4.4.1 实测。
