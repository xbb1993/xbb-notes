# 配置体系与关键参数

> 模块八 · 专题 37（☆ 实际应用）｜版本基线 1.13.2｜无专门实验（默认值全部取自 1.13.2 源码）
> 依据：1.13.2 源码 `cmd/influxd/run/config.go`（顶层结构）、`cmd/influxd/run/command.go`（配置文件查找顺序、未匹配环境变量提示）、`toml/toml.go`（环境变量覆盖规则）、各服务的 `config.go`（`tsdb`、`coordinator`、`services/httpd`、`services/retention`、`services/precreator`、`monitor`、`services/continuous_querier`、`services/meta`、`logger`）；v1 官方文档 [Configure InfluxDB OSS](https://docs.influxdata.com/influxdb/v1/administration/config/)。

**主线位置**：前面各专题讲到的参数（Cache 上限、压实、索引类型、查询保护、写入限流……）散落在各处。本专题把它们收拢成一张地图：参数从哪来、谁覆盖谁、什么时候生效、按目标该先看哪几个。它属于"运维与诊断"主线（O）的起点：排查任何问题，第一步都是确认"实际生效的配置是什么"。

---

## 1. 核心概念

### 1.1 问题：同一个参数可能有三个来源

一个参数（比如 `cache-max-memory-size`）在进程里最终是什么值，可能来自三处：

```
① 内置默认值        源码里每个服务的 NewConfig()        例：1 GB
② 配置文件          influxdb.conf 里写了就覆盖 ①          例：2g
③ 环境变量          INFLUXDB_DATA_CACHE_MAX_MEMORY_SIZE   例：4g   ← 最终生效
```

优先级：**环境变量 > 配置文件 > 内置默认值**。三者在 `influxd` 启动时合并一次，之后整个进程生命周期内不变。

**归属与生命周期**：配置属于进程（全局），启动时读取、合并，进程退出即消失；绝大多数参数**改了必须重启**才生效。1.13.2 中的例外只有 TLS 证书：1.12.3 起收到 `SIGHUP` 会重新加载证书（专题 38）。

**错误理解 vs 正确理解**

| 错误理解 | 正确理解 |
|---|---|
| 改完配置文件，InfluxDB 会自动读取 | 不会；除 TLS 证书外都要重启 |
| 配置文件里被注释掉的参数等于"关闭" | 注释掉等于"用内置默认值"，默认值可能是开启的（如 `pprof-enabled = true`） |
| 改了 `index-version` 重启后所有 shard 都换索引 | 只影响**新建**的 shard（专题 15 的 1.9 节） |

### 1.2 配置文件从哪里找

`influxd` 按以下顺序找配置文件，找到第一个就停（`command.go` 的 `ParseConfig`）：

```
1. 命令行 -config /path/to/influxdb.conf
2. 环境变量 INFLUXDB_CONFIG_PATH
3. ~/.influxdb/influxdb.conf
4. /etc/influxdb/influxdb.conf
5. 都没有 → 只用内置默认值（日志：No configuration provided, using default settings）
```

启动日志开头会打印 `Loading configuration file` 及路径，这是确认用了哪个文件最快的办法。

易错：用 systemd 启动时，服务文件里通常写了 `-config`；手动在命令行运行 `influxd` 排查问题时如果忘了加，用的是另一套配置（甚至是默认值），数据目录都可能不同。

### 1.3 环境变量的命名规则

规则（`toml.go` 的 `applyEnvOverrides`）：前缀 `INFLUXDB_` + 段名 + 参数名，全部大写，**连字符换成下划线**。

| 配置文件写法 | 环境变量 |
|---|---|
| `[data]` 段 `cache-max-memory-size` | `INFLUXDB_DATA_CACHE_MAX_MEMORY_SIZE` |
| `[http]` 段 `auth-enabled` | `INFLUXDB_HTTP_AUTH_ENABLED` |
| `[coordinator]` 段 `query-timeout` | `INFLUXDB_COORDINATOR_QUERY_TIMEOUT` |
| 顶层 `reporting-disabled` | `INFLUXDB_REPORTING_DISABLED` |
| 数组段 `[[graphite]]` 的第 1 个 | `INFLUXDB_GRAPHITE_0_ENABLED`（下标从 0 开始） |

1.13.2 启动时会把**带 `INFLUXDB_` 前缀但没有匹配到任何参数**的环境变量记进日志（`UnmatchedEnvVars`），专门用来发现拼写错误。容器部署时，第一次启动后看一眼这条日志很有用。

### 1.4 配置文件的段落地图

`influxdb.conf` 由顶层参数和若干段组成，每段对应一个服务（`config.go` 中的 `Config` 结构）：

```
influxdb.conf
├─ 顶层          reporting-disabled、bind-address（8088，备份恢复用）、hardening-enabled
├─ [meta]        元数据：库、RP、用户、CQ、shard 组的记录（专题 4）
├─ [data]        存储引擎：WAL、Cache、TSM、压实、索引、基数上限（模块三、四）
├─ [coordinator] 写入分发与查询执行：超时、并发、查询保护（专题 24、25、32）
├─ [retention]   过期 shard 组的删除（专题 27）
├─ [shard-precreation] 提前创建下一个 shard 组（专题 13）
├─ [monitor]     自监控写入 _internal（专题 40）
├─ [http]        HTTP API：端口、认证、HTTPS、限流、调试接口（专题 32、38）
├─ [logging]     日志格式与级别
├─ [subscriber]  订阅（把写入转发给 Kapacitor 等）
├─ [[graphite]] [[collectd]] [[opentsdb]] [[udp]]  其他写入协议（专题 34）
├─ [continuous_queries]  CQ 调度（专题 28）
├─ [tls]         全局 TLS 版本与加密套件（专题 38）
└─ [flux-controller]     Flux 查询的并发与内存（专题 26）
```

### 1.5 按目标分组的关键参数（1.13.2 源码默认值）

**稳定性：内存与基数**

| 参数 | 默认值 | 作用 | 关联 |
|---|---|---|---|
| `[data] index-version` | `inmem` | 新建 shard 的索引类型 | 专题 15、16、18 |
| `cache-max-memory-size` | 1 GB | **单个 shard** 的 Cache 上限，超过即拒绝写入 | 专题 8 |
| `cache-snapshot-memory-size` | 25 MB | Cache 达到此大小就快照成 TSM | 专题 8、11 |
| `max-series-per-database` | 1000000 | 每库 series 上限（**只对 inmem 生效**） | 专题 15、17 |
| `max-values-per-tag` | 100000 | 每个 tag key 的取值上限（只对 inmem 生效） | 专题 15、17 |
| `max-index-log-file-size` | 1 MB | TSI log file 压实阈值 | 专题 16 |
| `series-id-set-cache-size` | 100 | TSI 的 tag 过滤结果缓存条数；1.13.1 起可配自适应上限 | 专题 16 |

**写入**

| 参数 | 默认值 | 作用 | 关联 |
|---|---|---|---|
| `[data] wal-fsync-delay` | 0s | 每次写入立即 fsync；调大可合并 fsync（机械盘时有用） | 专题 8 |
| `[coordinator] write-timeout` | 10s | 写入各 shard 的超时，超时返回 500 | 专题 32 |
| `[http] max-body-size` | 25000000 字节 | 单个请求体上限，超过返回 413 | 专题 32 |
| `max-concurrent-write-limit` / `max-enqueued-write-limit` | 0（不限） | 写入限流，满了返回 503 | 专题 32 |

**查询保护**（全部默认 0 = 不限制，专题 25）

| 参数 | 默认值 | 建议 |
|---|---|---|
| `[coordinator] query-timeout` | 0s | 设一个上限，如 60s |
| `log-queries-after` | 0s | 设为慢查询阈值，如 10s |
| `max-select-point` / `max-select-series` / `max-select-buckets` | 0 | 按业务最大合理值设置；`max-select-series` 按单个 shard 计 |
| `max-concurrent-queries` | 0 | 防止并发查询打满内存 |
| `[http] max-row-limit` | 0 | 非分块响应的最大行数 |

**磁盘与压实**

| 参数 | 默认值 | 作用 | 关联 |
|---|---|---|---|
| `[data] cache-snapshot-write-cold-duration` | 10m | shard 没有写入多久后把 Cache 写成 TSM | 专题 11 |
| `compact-full-write-cold-duration` | 4h | shard 没有写入多久后做 full compaction | 专题 11 |
| `max-concurrent-compactions` | 0（= CPU 核数的一半） | 同时进行的压实数 | 专题 11 |
| `compact-throughput` / `-burst` | 48 MB/s | 压实写盘限速 | 专题 11 |
| `aggressive-points-per-block` | 10000 | 1.12.2 起：难以完全压实的 shard 用更大的块 | 专题 11 |
| `[retention] check-interval` | 30m | 多久检查一次过期 shard 组 | 专题 27 |
| `[shard-precreation] check-interval` / `advance-period` | 10m / 30m | 提前创建下一个 shard 组 | 专题 13 |

**安全与暴露面**（专题 38）

| 参数 | 默认值 | 说明 |
|---|---|---|
| `[http] auth-enabled` | false | 默认不认证 |
| `pprof-enabled` | true | `/debug/pprof` 默认开启 |
| `pprof-auth-enabled` | false | 默认调试接口不认证 |
| `ping-auth-enabled` | false | `/ping`、`/health`、`/metrics` 默认不认证 |
| `https-enabled` | false | 默认明文 HTTP |
| 顶层 `bind-address` | `127.0.0.1:8088` | 备份恢复的 RPC 端口，**没有认证**，不要改成对外监听 |

**可观测性**

| 参数 | 默认值 | 说明 |
|---|---|---|
| `[monitor] store-enabled` | true | 写入 `_internal`；官方建议生产关闭，改用外部采集（专题 40） |
| `store-interval` | 10s | 写入间隔 |
| `[data] query-log-enabled` | true | 记录每条查询 |
| `[http] log-enabled` | true | HTTP 访问日志；`suppress-write-log` 可只关写入日志 |
| `[continuous_queries] log-enabled` / `query-stats-enabled` | true / false | CQ 执行日志 / 把 CQ 统计写进 `_internal` |
| `[logging] level` | info | 排查时可临时调为 debug |

### 1.6 怎么确认"实际生效的配置"

| 方法 | 能看到什么 | 注意 |
|---|---|---|
| `influxd config -config /etc/influxdb/influxdb.conf` | 默认值 + 配置文件 + 环境变量合并后的完整配置 | 要在**与服务相同的环境变量**下执行，否则看不到环境变量覆盖 |
| `SHOW DIAGNOSTICS` | 运行中进程的部分配置（各服务的关键项）、版本、运行时信息 | 只覆盖部分参数 |
| `/debug/vars` | 1.12.3 起包含配置统计 | — |
| 启动日志 | 未匹配的环境变量（1.13.2）、各服务打开时打印的关键参数 | — |

### 1.7 修改配置的流程

```
① 用 influxd config 导出当前生效配置，留存一份
② 修改配置文件（或环境变量）
③ influxd config 再导出一份，diff 确认只改了想改的
④ 重启 influxd
⑤ 看启动日志 + SHOW DIAGNOSTICS 确认生效；观察 _internal 或外部监控 15~30 分钟
```

特别注意 inmem 索引的实例：重启要重建索引（专题 15），大库重启可能需要很久，改配置要安排在可接受的停机窗口。

### 1.8 串联图

```
内置默认值（NewConfig）
      │ 被覆盖
配置文件（-config → INFLUXDB_CONFIG_PATH → ~/.influxdb → /etc/influxdb）
      │ 被覆盖
环境变量 INFLUXDB_段_参数（连字符→下划线；未匹配的记日志）
      │ 启动时合并一次
进程内生效配置 ──▶ 各服务按段读取：meta / data / coordinator / http / ...
      │                       │
      │                       └─ 部分参数只对"新建对象"生效（index-version → 新 shard）
      │
确认：influxd config（同环境）/ SHOW DIAGNOSTICS / 启动日志
修改：除 TLS 证书（SIGHUP 重载）外，必须重启
```

---

## 2. 易混淆/易错点

| 易混淆点 | 说明 |
|---|---|
| 顶层 `bind-address` 与 `[http] bind-address` | 前者是 8088 备份 RPC，后者是 8086 HTTP API |
| `cache-max-memory-size` 是全局还是每个 shard | **每个 shard** 一个 Cache，各自受这个上限约束；总内存要乘以同时在写的 shard 数 |
| `max-series-per-database` 能限制 TSI 库 | 不能，只对 inmem shard 生效 |
| `pprof-enabled = false` 就关闭了所有调试接口 | `/debug/vars`、`/debug/requests` 仍然可访问（源码 `ServeHTTP`） |
| 环境变量写成 `INFLUXDB_DATA_CACHE-MAX-MEMORY-SIZE` | 连字符要换成下划线；写错不会报错，只会在 1.13.2 启动日志中被列为未匹配 |
| `influxd config` 看到的就是服务的配置 | 只有在同一配置文件、同一环境变量下执行才是 |
| `max-concurrent-compactions = 0` 表示不压实 | 表示"自动"：CPU 核数的一半 |

---

## 3. 与其他章节的关联

| 章节 | 关联 |
|---|---|
| 专题 8、11 | Cache、快照、压实相关参数的机制 |
| 专题 15～18 | 索引类型与基数上限；`index-version` 只影响新 shard |
| 专题 25 | 查询保护参数默认全为 0 |
| 专题 32、33 | 写入相关参数 |
| 专题 38 | 认证、HTTPS 与调试接口的暴露面 |
| 专题 40 | `[monitor]` 与可观测性参数 |
| 专题 42 | 升级时对比新旧版本配置 |

---

## 4. 复习 checklist

- [ ] 能说出三种配置来源的优先级，以及哪些参数改了不需要重启
- [ ] 能说出 `influxd` 查找配置文件的顺序
- [ ] 能把任意一个配置项写成对应的环境变量
- [ ] 能画出配置文件的段落地图，并说出每段对应哪个专题
- [ ] 能按"内存、写入、查询保护、压实、安全、可观测性"各说出 2～3 个关键参数及默认值
- [ ] 能说出确认生效配置的三种方法及各自的局限
- [ ] 能说出两个"默认开启但生产需要注意"的参数

---

## 5. 诊断实践

| 现象 | 先查什么 | 常见原因 |
|---|---|---|
| 改了配置没效果 | 是否重启；`influxd config` 在服务环境下的输出 | 没重启；改错了文件；被环境变量覆盖 |
| 容器里设置的环境变量没生效 | 1.13.2 启动日志中的未匹配环境变量 | 拼写、连字符未替换、段名错误 |
| 改成 tsi1 后内存没降 | `SHOW SHARDS` + 各 shard 目录是否有 `index/` | 只有新 shard 用 tsi1，旧 shard 需 buildtsi（专题 18） |
| 写入报 `cache-max-memory-size exceeded` | 是否在集中回填同一个 shard | 单 shard Cache 写满（专题 8） |
| 手动运行 influxd 看到的库是空的 | 是否带了 `-config` | 用了默认配置，数据目录不同 |

本地确认生效配置（1.13.2）：

```bash
# 与服务相同的配置文件；如服务有环境变量，先导出同样的变量
influxd config -config /etc/influxdb/influxdb.conf > effective.toml
grep -A3 '^\[data\]' effective.toml
influx -execute "SHOW DIAGNOSTICS" | head -60
```
