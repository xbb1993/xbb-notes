# 速览：部署、配置、安全与升级

> **这是速览篇**：直接输出、压缩写法。每个知识点只写"是什么 → 解决什么问题 → 什么时候用 / 不用 → 一个坑 → 版本差异"；☆ 写清楚，○ 几行带过。读时有疑问再讨论。
> **建议阅读时机**：专题 12 之前。专题 12 设计电表数据链路时，要用到这里的生产检查清单、vhost 默认队列类型和 policy。
> **前置**：专题 3（持久化）、专题 7（quorum 队列）、专题 8（集群、Khepri）、专题 9（死信用 policy 配）、专题 11（内存水位、磁盘下限）。
> **版本**：以 4.4 为准；实验为**云端 4.4.1 实测**（单节点），客户端 pika 1.5.0。
> **说明**：本笔记公开发布，名称与数据均为虚构；文中不出现任何真实密码，实验脚本里的密码随机生成且不打印。

## 〇、先看模型

### 0.1 角色

| 角色 | 是谁 | 本篇里做什么 |
|---|---|---|
| **运维** | 人（或部署脚本） | 写配置文件、建 vhost 和用户、设 operator policy、做升级 |
| **开发者 / 应用** | 我们自己的业务服务（网关、receiver） | 用分配到的用户连接，声明队列时带参数，或写普通 policy |
| **broker** | RabbitMQ 节点（集群） | 读配置、存元数据、按规则合并出每个队列最终的设置 |

### 0.2 本篇的概念

| 概念 | 一句话 | 谁来写 |
|---|---|---|
| **rabbitmq.conf / advanced.config** | 节点的配置文件；后者用 Erlang 项格式写前者写不出来的设置 | 运维；每个节点各一份，重启生效 |
| **环境变量 / rabbitmq-env.conf** | 节点名、目录、Erlang 运行时参数 | 运维；启动前读取 |
| **运行时参数**（runtime parameter） | 存在元数据库里、全集群共享、可随时改的设置 | rabbitmqctl / HTTP API |
| **policy**（策略） | 按名字正则匹配一批队列或交换机，给它们统一加可选参数 | 有 policymaker 权限的人 |
| **operator policy**（运维策略） | 运维兜底用的 policy，只能设少数几个上限类参数，只能收紧 | 运维 |
| **vhost**（虚拟主机） | broker 里的逻辑分区：队列、交换机、权限都属于某个 vhost | 运维 |
| **用户标签**（tag） | 决定能不能登录管理界面、能做什么：management、policymaker、monitoring、administrator | 运维 |
| **权限三元组** | 用户在某个 vhost 里的 configure / write / read 三个正则 | 运维 |
| **feature flag**（特性开关） | 集群所有节点协商"能不能启用某个新特性"的开关，滚动升级靠它 | 升级后由运维打开 |
| **definitions**（定义） | 拓扑和配置的 JSON 导出：vhost、用户、队列、交换机、绑定、policy | 导出 / 导入命令 |

### 0.3 一张图

![配置分层：写在哪、谁来写、什么时候生效、管多大范围](./images/t15-model.svg)

### 0.4 先给结论

| 问题 | 结论 |
|---|---|
| 同一个设置写在两个地方，听谁的？ | advanced.config 覆盖 rabbitmq.conf（实测）；运行时命令立即生效但重启丢失（实测） |
| 队列参数和 policy 都设了 max-length？ | 取较小的；operator policy 再取较小，只能收紧（实测）。不同的键规则不同 |
| policy 能把队列改成 quorum 吗？ | 不能，设置时直接报"not recognised policy settings"（实测）。队列类型只能声明时定 |
| guest 能不能远程登录？ | 不能，只能从本机（实测 403）；生产环境删掉它 |
| 生产环境最该改的几个默认值？ | 磁盘下限（默认 50 MB）、文件句柄上限、默认队列类型、删 guest、关匿名登录 |
| 3.13 能直接升 4.4 吗？ | 不能：3.13 → 4.2 → 4.4，每步之后打开全部稳定 feature flag；或者蓝绿部署 |
| definitions 能当备份吗？ | 只能备份拓扑和配置，不含消息（实测）；文件里有密码哈希，要当机密保管 |

### 0.5 对照 Spring 写法

| 本篇 | Spring 里 |
|---|---|
| vhost、用户 | `spring.rabbitmq.virtual-host`、`spring.rabbitmq.username` / `password`（密码放密钥管理或环境变量，不进代码仓库） |
| 声明队列时的参数 | `QueueBuilder.quorum()` / `.maxLength()` 等，就是第 ⑥ 层的 x-arguments；改了参数要删队列重建，否则启动时 406 |
| policy | Spring 不管 policy；死信、TTL、长度上限这类会变的参数更适合交给运维用 policy 配，代码里只声明队列类型 |
| 权限不够 | 应用自动声明队列需要 configure 权限；只给 write / read 时，要把 `RabbitAdmin` 的自动声明关掉，由运维预先建好队列 |

## 一、核心概念

### 1.1 ☆ 配置体系：六层，各管一段

**是什么**：见 0.3 的图。按"什么时候读、改了何时生效"分：

| 层 | 什么时候生效 | 典型内容 |
|---|---|---|
| 环境变量 / `rabbitmq-env.conf` | 启动前 | 节点名、目录 |
| `rabbitmq.conf` | 重启 | 监听、TLS、内存水位、磁盘下限、认证、`default_queue_type` |
| `advanced.config` | 重启 | LDAP 查询之类 rabbitmq.conf 表达不了的设置 |
| 运行时命令 | 立即，重启丢失 | `set_vm_memory_high_watermark`、`set_disk_free_limit` |
| 元数据库里的对象 | 立即，集群共享，持久 | vhost、用户、权限、运行时参数、policy |
| 客户端声明参数 | 声明时 | `x-queue-type`、`x-max-length` |

**解决什么问题**：节点自身的事（端口、内存）每个节点自己配；跨节点要一致、还要随时改的事（policy、权限）放进元数据库，由集群同步。

**实测**（脚本 `t15-config.sh`）：

```text
== ① 只有 rabbitmq.conf：vm_memory_high_watermark.relative = 0.5
生效值：0.5
== ② 再加 advanced.config：同一个键写 0.55
生效值：0.55
status 里的 Config files：
Config files

 * /tmp/rmq/rabbitmq_server-4.4.1/etc/rabbitmq/advanced.config
 * /tmp/rmq/rabbitmq_server-4.4.1/etc/rabbitmq/rabbitmq.conf

== ③ 运行时命令改成 0.4（不写文件），再重启
改完：0.4
重启后：0.55
== 清理：删掉两个配置文件并重启
恢复默认：0.6
```

- 两个文件写同一个键，advanced.config 赢（官方文档只说"合并"，没写谁赢，这里是实测）。
- 运行时命令只改内存里的值，重启就回去了。临时救火可以用，事后一定要写回配置文件。

**一个坑**：官方安装包不会自动创建这两个文件，要自己建；写错文件名或位置时节点照样启动、用默认值。上线后用 `rabbitmq-diagnostics status` 看 "Config files" 一节，确认文件真的被读到；`rabbitmq-diagnostics environment` 能打印最终生效的全部设置。

### 1.2 ☆ policy 与 operator policy

**是什么**：policy 用正则按名字匹配一批队列（或交换机），给它们加可选参数，比如死信交换机、TTL、长度上限、delivery-limit。operator policy 是运维用的另一套，只能设上限类参数：classic 队列是 expires、max-length、max-length-bytes、message-ttl、overflow；quorum 队列再加 delivery-limit、target-group-size 等。

**解决什么问题**：参数写在声明里，改一次就要删队列重建；写在 policy 里，改 policy 立即对所有匹配的队列生效，不用改代码、不用重建。operator policy 让运维在开发者自己写的 policy 之上再加一道"不许超过"的限制。

**规则**：

- 一个队列最多套用一个普通 policy：匹配的里面 priority 最大的那个；priority 相同时选哪个不确定，要避免。operator policy 另算一个。
- 三处都设了同一个键时，规则**按键不同**（源码 `rabbit_amqqueue_process.erl` 第 522～535 行、`rabbit_quorum_queue.erl` 第 445～451 行）：

![同一个队列上三处都设了 max-length 时的实测结果与规则](./images/t15-policy.svg)

**实测**（`t15.py policy`）：

```text
① 只有客户端参数 x-max-length=10：t15.args 发 12 条后剩 10
② 再加用户 policy max-length=5：t15.args（有参数 10）剩 5 ；t15.noargs（无参数）剩 5
③ 再加 operator policy max-length=3：t15.args 剩 3 ；t15.noargs 剩 3
name	policy	operator_policy	effective_policy_definition
t15.args	t15-len	t15-op	[{<<"max-length">>, 3}]
t15.noargs	t15-len	t15-op	[{<<"max-length">>, 3}]
④ 把 operator policy 改成 100（比用户 policy 的 5 大）：t15.noargs 剩 5 ；t15.args 剩 5
name	effective_policy_definition
t15.args	[{<<"max-length">>, 5}]
t15.noargs	[{<<"max-length">>, 5}]
```

注意 `effective_policy_definition` 只显示 policy 合并后的结果，不包含客户端参数；队列最终的上限要把客户端参数也算进去。

**policy 不能改队列类型**（`t15.py qtype`）：

```text
设置含 queue-type 的 policy： Error:
Validation failed

[{<<"queue-type">>,<<"quorum">>}] are not recognised policy settings
name	type	policy
t15.typed	classic
```

**什么时候用**：死信交换机、TTL、长度上限、delivery-limit 这类"运维会调"的参数，用 policy；队列类型、"一定要有"的业务语义参数，在声明时写。

**一个坑**：官方文档的说法是"客户端参数通常优先"，但实测数值上限取的是两者中较小的——客户端写 10、policy 写 5，生效的是 5。以为"代码里写了 10 就是 10"会被 policy 悄悄收紧。

### 1.3 ☆ vhost、用户与权限

**是什么**：

- **vhost**：broker 里的逻辑分区。队列名只在 vhost 内唯一，权限按 vhost 授予。官方生产清单：单个系统独占集群时用默认的 `/` 就行；多租户、多环境时每个租户每个环境一个 vhost；互不信任的租户用不同集群（vhost 只是软隔离）。
- **用户标签**：management（能登录管理界面看自己的东西）、policymaker（还能管 policy）、monitoring（还能看所有连接和节点信息）、administrator（全部）。新用户默认没有标签，只能走消息协议。
- **权限三元组**：在某个 vhost 里的三个正则——configure（声明、删除队列和交换机）、write（往交换机发布、绑定时写队列）、read（从队列消费、绑定时读交换机）。

**实测**（`t15.py guest`、`t15.py perm`）：

```text
guest 从 127.0.0.1 登录：连接成功
guest 从本机另一个地址（非 loopback）登录：失败 → ProbableAuthenticationError: ConnectionClosedByBroker: (403) 'ACCESS_REFUSED - Login was refused using authentication mechanism PLAIN. For details se
新用户 t15-app 从同一个非 loopback 地址登录：连接成功
loopback_users = {ok,[<<"guest">>]}
```

```text
权限： vhost	configure	write	read
/	^$	^(amq\.default)?$	^meter\.
声明队列 meter.new：失败 → ChannelClosedByBroker: (403, "ACCESS_REFUSED - configure access to queue 'meter.new' in vhost '/' refused for user 't15-app'")
发布到默认交换机（routing key = meter.readings）：成功
    取到： b'{}'
从 meter.readings 取一条：成功
从 other.q 取一条（被动声明后读）：失败 → ChannelClosedByBroker: (403, "ACCESS_REFUSED - read access to queue 'other.q' in vhost '/' refused for user 't15-app'")
```

- guest 只能从本机登录（`loopback_users` 默认就是 guest）；别的地址用同一个密码也是 403。生产环境的做法是删掉 guest，为每个应用建单独的用户。
- configure 给空（`^$`）的用户不能声明任何队列——权限不足只关 channel（403），不关连接。

**vhost 限额**（`t15.py limits`）：

```text
限额： {"max-queues":2}
声明第 1 个队列：成功
声明第 2 个队列：成功
声明第 3 个队列：失败 → ChannelClosedByBroker: (406, "PRECONDITION_FAILED - cannot declare queue 't15.q3': queue limit in vhost 't15' (2) is reached")
```

vhost 还能限制最大连接数（`max-connections`），防止某个应用的连接泄漏拖垮整个集群。

**匿名登录**：4.4.1 运行时默认的认证机制里有 `ANONYMOUS`，匿名连接以 `anonymous_login_user`（默认 guest）的身份登录——所以同样只能本机。官方生产清单建议直接关掉：

```ini
auth_mechanisms.1 = PLAIN
auth_mechanisms.2 = AMQPLAIN
anonymous_login_user = none
```

**一个坑**：Spring Boot 应用默认会自动声明它用到的队列和交换机，需要 configure 权限。按"最小权限"只给 write / read 时，应用启动会报 403——要么关掉自动声明、由运维预建，要么给 configure 权限但用正则限定名字前缀。

### 1.4 ☆ 生产检查清单

官方 4.4 生产部署指南里，与本主题关系最大的几项：

| 项 | 默认 | 建议（官方） | 为什么（关联专题） |
|---|---|---|---|
| 内存水位 | 0.6 | 0.4～0.7；超过 0.7 要小心，给操作系统和文件缓存留至少 30% | 专题 11：内存告警阻塞全集群发布 |
| 磁盘下限 | 50 MB | 大约等于内存水位对应的内存量；例：水位 4 GB 时 `disk_free_limit.absolute = 4G` | 50 MB 只适合开发；quorum 队列的 WAL、classic 的消息文件都要空间 |
| 文件句柄上限 | 操作系统决定 | 至少 5 万；约等于"连接数峰值 × 2 + 队列总数"，最多 50 万 | 每个连接、每个队列文件都占句柄（云端实测 `ulimit -n` 只有 20000） |
| 每节点资源 | — | 至少 4 核、4 GiB 内存，不和其他数据服务混部 | 专题 11：quorum 队列还要按 WAL 大小留内存 |
| 节点数 | — | 奇数：3、5、7；3 个节点能容忍坏 1 个 | 专题 7、8：多数派 |
| guest | 存在，只能本机 | 删掉；每个应用一个用户 | 1.3 |
| 匿名登录 | 开启（本机） | 关闭 | 1.3 |
| TLS | 关 | 建议开，并校验对端证书 | ○ 1.6 |
| Erlang cookie | 安装时生成 | 安全生成、只让运行 RabbitMQ 和命令行工具的系统用户可读；不要从一个节点生成后拷来拷去 | 节点间互信靠它 |

清单里没有直接写、但这个主题建议加上的两项：

- **默认队列类型**：4.4.1 默认仍是 classic（专题 1 实测 `default_queue_type` 为 undefined）。要求不丢的场景，在 rabbitmq.conf 写 `default_queue_type = quorum`，或建 vhost 时 `rabbitmqctl add_vhost <名字> --default-queue-type quorum`，防止有人忘了写 `x-queue-type`。
- **数据要不要加密**：RabbitMQ 不加密磁盘上的数据，官方建议加密存储卷，或者在应用层端到端加密。

**一个坑**：磁盘下限照清单设成和内存水位一样大之后，小磁盘的测试机一启动就可能进入磁盘告警（剩余空间本来就比内存小），表现为"所有发布都卡住"。测试环境和生产环境用不同的配置文件。

### 1.5 ☆ 升级：feature flag、滚动升级与蓝绿部署

**是什么**：

- **滚动升级**：一次升一个节点（停 → 换版本 → 启动 → 等它追上），集群一直在线。官方推荐的方式。
- **feature flag**：集群里所有节点协商"能不能启用某个新特性"的开关。新旧版本节点混跑时，新特性先关着；所有节点都升级完，运维执行 `rabbitmqctl enable_feature_flag all` 才打开。
- **蓝绿部署**：另建一个新版本集群（绿），导入旧集群（蓝）的 definitions，用 Shovel / Federation 把剩余消息搬过去，客户端逐步切换。最安全、能跨任意版本，代价是临时多一套机器。

**解决什么问题**：升级不停服；新特性在所有节点都能理解之前不启用，避免新旧节点对数据的理解不一致。

**路径**（官方 4.4 升级文档）：

![从 3.13 升到 4.4 的两步路径与蓝绿部署](./images/t15-upgrade.svg)

- 4.4.x 只能从 4.2.x 或 4.3.x 原地升级；3.13.x、4.0.x、4.1.x 都要先升到 4.2.x。
- **升级前**必须打开当前版本的全部稳定 feature flag，否则升级可能失败。
- 4.2 起 `khepri_db` 是稳定 flag，`enable_feature_flag all` 会把元数据从 Mnesia 迁到 Khepri；4.3 起 Mnesia 被彻底移除，只能用 Khepri（专题 8）。迁移要求所有节点在线。
- 3.13 上打开过**实验性** Khepri 的集群，不能原地升到任何 4.x，只能蓝绿部署。
- 经典镜像队列 4.0 已移除：3.13 上还在用镜像的，升级前先迁到 quorum 队列。

**实测**：4.4.1 一共 35 个 feature flag，全部为 enabled（新装的节点默认全开），部分已是 required（不能再关）。

**一个坑**：每次升级完不打开新的 feature flag，下一次升级就会卡住——"升级完成"的最后一步是 `enable_feature_flag all`，不是"节点都起来了"。

### 1.6 ○ TLS、mTLS 与认证后端

- **TLS**：AMQP 端口 5671、管理界面 15671 是常用的 TLS 端口。mTLS（双向 TLS）要求客户端也出示证书，可以配合 `rabbitmq_auth_mechanism_ssl` 用证书里的名字当用户名。
- **认证后端**：默认用内部数据库（用户存在元数据库）；4.4.1 随包附带 `rabbitmq_auth_backend_ldap`（公司目录统一管账号）和 `rabbitmq_auth_backend_oauth2`（用 OAuth 2.0 令牌登录），按需启用。
- **坑**：开了 TLS 之后忘了关掉明文 5672，等于没开；用 `rabbitmq-diagnostics listeners` 检查实际监听的端口。

### 1.7 ○ definitions：备份的是拓扑，不是消息

```text
顶层键： ['bindings', 'exchanges', 'global_parameters', 'parameters', 'permissions', 'policies', 'queues', 'rabbit_version', 'rabbitmq_version', 'topic_permissions', 'users', 'vhosts']
t15.defs 在文件里的样子： {"arguments": {"x-queue-type": "quorum"}, "auto_delete": false, "durable": true, "name": "t15.defs", "type": "quorum", "vhost": "/"}
文件里有没有消息内容（搜 "seq"）： False
用户条目里的字段： ['hashing_algorithm', 'limits', 'name', 'password_hash', 'tags']
```

- `rabbitmqctl export_definitions <文件>` 导出、`import_definitions` 导入；也可以在 rabbitmq.conf 里用 `definitions.import_backend = local_filesystem` 和 `definitions.local.path` 让节点启动时自动导入。
- 队列里有 3 条消息，导出文件里一条都没有：它是拓扑备份，不是数据备份。
- 文件里有每个用户的 `password_hash`：要当机密文件保管，不要提交到代码仓库。

### 1.8 ○ Kubernetes 上部署

- 官方提供 RabbitMQ Cluster Operator（Kubernetes 上的控制器）：声明一个集群资源，它负责建 StatefulSet、服务、配置和滚动升级；节点之间靠随包附带的 `rabbitmq_peer_discovery_k8s` 插件互相发现。
- 官方 Monitoring 文档提到：Operator 只用"AMQP 端口能否建立 TCP 连接"做就绪探针，不设存活探针，并称这是最佳实践——原因在速览 16 的健康检查一节。
- **坑**：内存水位是"识别到的总内存 × 0.6"。容器里如果识别成了宿主机的内存，水位会算得比容器上限还大，broker 先被内核杀掉、来不及触发告警。上线后看 `rabbitmq-diagnostics status` 里 "Memory high watermark setting: … computed to: …" 那一行确认（云端实测这一行是 `0.6 of available memory, computed to: 5.0481 gb`）；拿不准时直接用 `vm_memory_high_watermark.absolute` 写死。另外按专题 11 的结论给 quorum 队列的 WAL 留出内存。

## 二、易混淆 / 易错点

| 易混淆点 | 说明 |
|---|---|
| 运行时命令改了 ≠ 永久改了 | `set_vm_memory_high_watermark` 等重启就丢，要写回配置文件 |
| 两个配置文件都写 ≠ 后读的赢 | 实测 advanced.config 覆盖 rabbitmq.conf |
| 客户端参数优先 ≠ 永远听代码的 | 数值上限取较小；死信交换机听客户端；quorum 的 overflow 听 policy |
| operator policy ≠ 更高优先级的普通 policy | 它和普通 policy 合并，只能收紧（实测 100 没能放宽 5） |
| `effective_policy_definition` ≠ 队列最终设置 | 它不含客户端声明参数 |
| policy 什么都能改 ≠ 能改队列类型 | queue-type 只能声明时定 |
| guest 有密码 ≠ 能远程用 | 默认只能本机登录 |
| vhost ≠ 安全隔离 | 只是软隔离，互不信任的租户用不同集群 |
| 节点都起来了 ≠ 升级完成 | 还要 `enable_feature_flag all` |
| definitions 导出 ≠ 数据备份 | 不含消息，含密码哈希 |

## 三、与其他章节的关联

| 专题 | 关联 |
|---|---|
| 专题 1 | `default_queue_type` 默认 classic |
| 专题 3、7 | 为什么默认队列类型建议设成 quorum |
| 专题 8 | Khepri 需要多数派；升级路径里的 Mnesia → Khepri |
| 专题 9 | 死信交换机、delivery-limit 建议用 policy 配 |
| 专题 11 | 内存水位、磁盘下限的生产取值；quorum 队列的 WAL 内存 |
| 专题 12 | 设计链路时的 vhost、用户、权限、policy 规划 |
| 速览 16 | 健康检查与 Kubernetes 探针 |

## 四、复习 checklist

- [ ] 能说出六层配置各自什么时候生效，以及 advanced.config 与 rabbitmq.conf 冲突时谁赢
- [ ] 能说出客户端参数、普通 policy、operator policy 三者冲突时，max-length 和死信交换机分别听谁的
- [ ] 知道 policy 不能改队列类型，改队列类型只能删了重建
- [ ] 能解释 guest 为什么不能远程登录，以及生产环境怎么处理 guest 和匿名登录
- [ ] 能写出一个应用用户的最小权限三元组，并说出 Spring 自动声明需要哪个权限
- [ ] 能说出磁盘下限、内存水位、文件句柄的生产建议值
- [ ] 能画出 3.13 → 4.4 的升级路径，说出每一步之后要做什么
- [ ] 知道 definitions 里有什么、没有什么，以及为什么要当机密保管

**本地复现**：脚本 <a href="/xbb-notes/rabbitmq/t15.py" target="_blank">t15.py</a>（guest / perm / policy / qtype / limits / defs）、<a href="/xbb-notes/rabbitmq/t15-config.sh" target="_blank">t15-config.sh</a>（配置文件优先级，会重启节点）。Docker 下设 `RMQCTL="docker exec rmq rabbitmqctl"`；guest 实验需要用环境变量 `RMQ_REMOTE_HOST` 指定一个不是 127.0.0.1 的本机地址。

> 依据：官方文档（4.4）Configuration、Policies、Runtime Parameters、Access Control、Production Deployment Guidelines、Upgrading RabbitMQ、Blue-Green Deployment、Definitions；Khepri FAQ 与 How to Enable Khepri；4.3.0 发布说明；官方博客"The Roadmap for Making Khepri the Default Metadata Store"（2025-09-01）；RabbitMQ 4.4.1 源码 `rabbit_amqqueue_process.erl`、`rabbit_quorum_queue.erl`、`priv/schema/rabbit.schema`；其余为云端 4.4.1 实测。
