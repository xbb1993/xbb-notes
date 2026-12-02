# 自监控：`_internal`、SHOW STATS 与调试接口

> 模块八 · 专题 40（★ 实际应用）｜版本基线 1.13.2｜实验：云端 1.6.7
> 依据：1.13.2 源码 `monitor/service.go`（统计收集与写入 `_internal`、`monitor` RP 7 天）、`monitor/config.go`、`services/httpd/handler.go`（`/debug/vars`、`/debug/requests`、`/debug/pprof`）、各服务的 `Statistics()` 实现（`coordinator/points_writer.go`、`tsdb/shard.go`、`tsdb/store.go`、`tsdb/engine/tsm1/*.go`）；v1 官方文档 [InfluxDB _internal measurements and fields](https://docs.influxdata.com/influxdb/v1/administration/monitor/measurements-internal/)、[Considerations for monitoring the 1.x TICK stack](https://docs.influxdata.com/influxdb/v1/administration/monitor/internal-vs-external/)、[Configure a watcher of watchers](https://docs.influxdata.com/influxdb/v1/administration/monitor/external-monitor-setup/)。
> 实验：`_internal` 的 measurement 与字段清单；`store-enabled = false` 时 `/debug/vars` 是否仍可用；计数器在重启后的行为。

**主线位置**：前面每个专题的"诊断实践"都在说"看 Cache 大小、看压实队列、看 series 数"。本专题回答这些数从哪来、怎么取、取到后怎么算、阈值怎么定。它和专题 43（故障诊断）是一对：本专题建立观测能力，专题 43 用它定位问题。

---

## 1. 核心概念

### 1.1 问题：想知道 InfluxDB 内部在做什么

运维时最常问的问题：

```
写入：每秒写进来多少点？有没有失败、丢弃、超时？
存储：Cache 涨到多大了？压实跟得上吗？磁盘占多少？
索引：series 数在涨吗？涨得多快？
查询：有多少查询在跑？平均多慢？
进程：堆内存多大？goroutine 多少？GC 停顿多久？
```

1.x 用三类信息回答它们：

| 类别 | 是什么 | 例子 | 入口 |
|---|---|---|---|
| 统计 Statistics | 各服务自己维护的计数器和当前值 | 写入点数、Cache 字节数 | `SHOW STATS`、`/debug/vars`、`_internal` |
| 诊断 Diagnostics | 静态或缓慢变化的信息 | 版本、配置、主机名、启动时间 | `SHOW DIAGNOSTICS` |
| 剖析 Profile | 运行时的调用栈与内存分配 | 堆、CPU、goroutine | `/debug/pprof/*` |

### 1.2 统计从哪来：各服务自己记账

**数据来源**：每个服务（httpd、写入协调器、每个 shard、每个 shard 的 Cache/WAL/文件库、查询执行器……）实现一个 `Statistics()` 方法，返回"名字 + 标签 + 一组字段"。monitor 服务被调用时向所有服务收集一遍。

**归属与生命周期**：

```
计数器属于进程内的某个对象（例如某个 shard 的 Cache）
   创建：对象创建时（进程启动、shard 打开）
   更新：每次相关操作时原子递增（写入一次 writeOk +1）
   销毁：进程退出或 shard 关闭时消失 —— 重启后从 0 开始
```

**两类字段，算法不同**：

| 类型 | 含义 | 例子 | 用法 |
|---|---|---|---|
| 累计计数器 | 从进程启动开始累加 | `pointReq`、`writeOk`、`queriesExecuted` | 看速率：`non_negative_derivative(max(...), 1s)`；重启归零不会产生负值 |
| 当前值 | 此刻的状态 | `memBytes`、`numSeries`、`HeapInUse`、`queriesActive` | 直接看值或取 `max`、`mean` |

这和专题 30 的累计型计数器是同一个问题：**累计值要用差值算速率，重启（归零）要用 non_negative 处理**。

实验（云端 1.6.7）：本进程启动后写入了 1,382,400 + 345,600 个点，`SHOW STATS FOR 'write'` 的 `pointReq` 恰好是两者之和 1728000；重启之前写入的点不计入：

```
name: write
pointReq pointReqLocal req subWriteDrop subWriteOk writeDrop writeError writeOk writeTimeout
1728000  1728000       90  0            90         0         0          90      0
```

### 1.3 三个入口，同一份数据

```
              各服务的 Statistics()
                       │ 被调用时收集
          ┌────────────┼──────────────────────┐
          ▼            ▼                      ▼
     SHOW STATS     /debug/vars          monitor 服务每 10 s 写一次
     （InfluxQL，   （JSON，另含 Go        （store-enabled = true）
      即时快照）     memstats、cmdline）           │
                       │                         ▼
              Telegraf inputs.influxdb      _internal 库
              拉取后写到另一个实例           RP "monitor"：保留 7 天，shard 1 天
```

**实验**：把 `store-enabled` 改为 `false` 重启，`/debug/vars` 仍返回 36 个条目，覆盖全部 12 类统计（`cq`、`database`、`httpd`、`queryExecutor`、`runtime`、`shard`、`subscriber`、`tsm1_cache`、`tsm1_engine`、`tsm1_filestore`、`tsm1_wal`、`write`）。`store-enabled` 只控制"是否写入 `_internal`"，不影响统计本身。

### 1.4 `_internal` 的 measurement 地图

实测 1.6.7 有以下 12 个 measurement；1.13.2 源码中名称与主要字段相同，并有少量新增（如 shard 的 `writeValuesOk`、1.13.1 的 `tsi1_cache`）。

| measurement | 粒度（tag） | 关键字段 | 回答的问题 |
|---|---|---|---|
| `httpd` | 进程 | `writeReq`、`queryReq`、`pointsWrittenOK`、`pointsWrittenFail`、`clientError`、`serverError`、`authFail`、`reqActive`、`writeReqDurationNs` | HTTP 层收到多少请求、多少失败 |
| `write` | 进程 | `pointReq`、`writeOk`、`writeError`、`writeDrop`、`writeTimeout` | 写入协调器分发到 shard 的结果 |
| `shard` | 每个 shard（`id`、`database`、`retentionPolicy`、`path`） | `writePointsOk`、`writePointsErr`、`writePointsDropped`、`seriesCreate`、`fieldsCreate`、`diskBytes` | 哪个 shard 在被写、在创建 series |
| `tsm1_cache` | 每个 shard | `memBytes`、`diskBytes`、`snapshotCount`、`cacheAgeMs`、`writeDropped`、`writeErr` | Cache 多大、多久没快照 |
| `tsm1_wal` | 每个 shard | `currentSegmentDiskBytes`、`oldSegmentsDiskBytes`、`writeErr` | WAL 积压 |
| `tsm1_engine` | 每个 shard | 各级压实的 `*Compactions`、`*CompactionsActive`、`*CompactionQueue`、`*CompactionErr`、`*CompactionDuration` | 压实跟不跟得上 |
| `tsm1_filestore` | 每个 shard | `diskBytes`、`numFiles` | TSM 文件数与大小 |
| `database` | 每个库 | `numSeries`、`numMeasurements` | 基数增长（专题 17） |
| `queryExecutor` | 进程 | `queriesActive`、`queriesExecuted`、`queriesFinished`、`queryDurationNs`、`recoveredPanics` | 查询负载 |
| `runtime` | 进程 | `HeapAlloc`、`HeapInUse`、`HeapIdle`、`HeapReleased`、`Sys`、`NumGoroutine`、`NumGC`、`PauseTotalNs` | Go 运行时内存与 GC |
| `cq` | 进程 | `queryOk`、`queryFail` | CQ 成败（专题 28 提到 CQ 失败没有告警，这里就是唯一的计数） |
| `subscriber` | 进程 | `pointsWritten`、`writeFailures`、`createFailures` | 订阅转发 |

注意 `shard`、`tsm1_*` 按 shard 打标签：shard 越多，`_internal` 自己的 series 越多，每 10 秒写入的点也越多。

### 1.5 核心指标与查询写法

以下查询都针对 `_internal`（或外部监控实例中 Telegraf 写入的同名数据，Telegraf 的 measurement 带 `influxdb_` 前缀，如 `influxdb_write`）。

**写入速率与失败**

```sql
SELECT non_negative_derivative(max("pointReq"), 1s) AS points_per_s,
       non_negative_derivative(max("writeError"), 1s) AS err_per_s,
       non_negative_derivative(max("writeDrop"), 1s)  AS drop_per_s,
       non_negative_derivative(max("writeTimeout"), 1s) AS timeout_per_s
FROM "_internal".."write" WHERE time > now() - 1h GROUP BY time(1m)
```

**Cache 是否逼近上限**（单个 shard 的 Cache 上限 = `cache-max-memory-size`，专题 8）

```sql
SELECT max("memBytes") FROM "_internal".."tsm1_cache"
WHERE time > now() - 1h GROUP BY time(1m), "database", "id"
```

**压实积压**

```sql
SELECT max("tsmLevel1CompactionQueue"), max("tsmLevel2CompactionQueue"),
       max("tsmLevel3CompactionQueue"), max("tsmFullCompactionQueue")
FROM "_internal".."tsm1_engine" WHERE time > now() - 6h GROUP BY time(5m), "id"
```

**基数增长**

```sql
SELECT last("numSeries") FROM "_internal".."database"
WHERE time > now() - 7d GROUP BY time(1h), "database"
```

**平均查询耗时**（只能算平均，没有分位数）

```sql
SELECT non_negative_derivative(max("queryDurationNs"), 1s)
     / non_negative_derivative(max("queriesFinished"), 1s) / 1000000 AS avg_ms
FROM "_internal".."queryExecutor" WHERE time > now() - 1h GROUP BY time(1m)
```

云端 1.6.7 实测此写法可用；某个窗口没有完成的查询时分母为 0，结果显示为 0。

**堆内存与 GC**

```sql
SELECT max("HeapInUse") / 1048576 AS heap_mb, max("NumGoroutine")
FROM "_internal".."runtime" WHERE time > now() - 6h GROUP BY time(1m)
```

### 1.6 告警思路：看趋势与比例，不看绝对值

| 指标 | 告警条件（思路） | 背后的机制 |
|---|---|---|
| `write` 的 `writeError`、`writeDrop`、`writeTimeout` 速率 | 持续 > 0 | 专题 32 的 500 / 部分写入 / 超时 |
| `tsm1_cache.memBytes` | 某 shard > `cache-max-memory-size` 的 70% | 到 100% 拒绝写入（专题 8） |
| `tsm1_cache.cacheAgeMs` | 热 shard 长时间不归零 | 快照没发生或失败 |
| `*CompactionQueue` | 持续 > 0 且上升 | 压实跟不上写入（专题 11） |
| `*CompactionErr` | 增加 | 压实失败，文件数会持续上涨 |
| `tsm1_filestore.numFiles` | 冷 shard 文件数不下降 | full compaction 未完成（专题 11；1.12.2 起可用 `aggressive-points-per-block` 缓解） |
| `database.numSeries` | 日增量突然变大 | 新的高基数写入（专题 17） |
| `runtime.HeapInUse` | > 机器内存的 60%～70% | inmem 索引、大查询（专题 15、25） |
| `httpd.serverError` 速率 | 持续 > 0 | 服务端问题 |
| `cq.queryFail` | 增加 | CQ 失败（专题 28） |
| `queryExecutor.queriesActive` | 持续高位 | 慢查询堆积（专题 25） |

除了 InfluxDB 自身的统计，还要采集主机指标：CPU、内存、磁盘使用率、磁盘 IO 利用率与延迟、文件句柄数。很多问题（磁盘满、IO 打满）在 `_internal` 里只体现为结果（超时、压实慢），原因要看主机指标。

### 1.7 生产推荐：用外部实例监控，而不是自己监控自己

官方文档的建议：生产环境**不建议使用 `_internal`**，改为在每台 InfluxDB 主机上运行 Telegraf，用 `inputs.influxdb` 插件拉取本机 `/debug/vars`，写到**另一个** InfluxDB 实例（官方称"watcher of watchers"）。

为什么：

```
① 被监控对象出问题时，监控也跟着不可用
   InfluxDB 卡死或宕机 → _internal 写不进去、查不出来 → 恰好在最需要时看不到
② _internal 本身是负载
   每 10 s 按 shard 写一批点；shard 多时 series 与写入量都不小
③ 保留期短
   monitor RP 默认 7 天，长期趋势要另外保存
```

推荐结构：

```
生产 InfluxDB 主机
  ├─ influxd（[monitor] store-enabled = false）
  └─ telegraf
       ├─ inputs.influxdb  ← http://localhost:8086/debug/vars（开了 pprof-auth 时要配管理员凭据）
       ├─ inputs.cpu / mem / disk / diskio / procstat
       └─ outputs.influxdb → 监控实例（独立机器）
                                  └─ Grafana 面板 + 告警（Kapacitor 或 Grafana Alerting）
```

`store-enabled = false` 不影响 `/debug/vars`（1.3 节实验），所以 Telegraf 方案照常工作。

### 1.8 诊断与调试接口

| 入口 | 内容 | 典型用途 |
|---|---|---|
| `SHOW DIAGNOSTICS` | `build`（版本）、`config-*`（各服务关键配置）、`network`、`runtime`（GOMAXPROCS、Go 版本）、`system`（PID、启动时间） | 确认版本与生效配置（专题 37） |
| `SHOW QUERIES` / `KILL QUERY` | 正在执行的查询 | 处理慢查询（专题 25） |
| `/debug/requests?seconds=N` | N 秒内按客户端汇总的写入、查询次数（键为 IP；开认证时为"用户名:IP"）；默认 10 s，最长 6 h | 找出"谁在猛写或猛查" |
| `/debug/pprof/heap` | 堆分配剖析 | 内存涨的原因（inmem 索引、查询） |
| `/debug/pprof/profile?seconds=30` | CPU 剖析 | CPU 高的原因（解析、压缩、压实） |
| `/debug/pprof/goroutine?debug=1` | 所有 goroutine 栈 | 卡死、锁等待 |
| `/debug/pprof/all` | 打包各类剖析与当前查询 | 提交给社区或厂商排查 |

实验（`/debug/requests?seconds=2` 期间写 1 次、查 1 次）：

```
{ "127.0.0.1": {"writes":1,"queries":1} }
```

这些接口默认不认证（专题 38），生产要打开 `pprof-auth-enabled` 或限制网络访问。

### 1.9 日志里的监控信息

| 日志 | 开关 | 内容 |
|---|---|---|
| 查询日志 | `[data] query-log-enabled`（默认开） | 每条查询语句 |
| 慢查询日志 | `[coordinator] log-queries-after`（默认 0 = 关） | 超过阈值的查询（专题 25） |
| HTTP 访问日志 | `[http] log-enabled`（默认开）、`access-log-path`、`access-log-status-filters` | 每个请求的状态码、耗时；可只记录 4xx/5xx |
| 压实与快照 | 默认 info 级别 | `Cache snapshot`、`Compacting files`、`Finished compacting files` 等，可算出单次压实耗时 |
| 启动 | — | 各 shard 打开耗时；inmem 重建索引的时间（专题 15） |

### 1.10 串联图

```
各服务对象（httpd / 写协调器 / 每个 shard 的 Cache、WAL、文件库、压实 / 查询执行器 / Go 运行时）
   │ 每次操作原子更新计数器；进程重启归零
   ▼
Statistics()（按需收集）
   ├─▶ SHOW STATS（即时快照）
   ├─▶ /debug/vars（JSON）──▶ Telegraf inputs.influxdb ──▶ 外部监控实例（生产推荐）
   └─▶ monitor 服务每 10 s ──▶ _internal（monitor RP 7 天；store-enabled 控制）
   │
   ▼
计算：累计计数器 → non_negative_derivative 求速率；当前值 → max / last
   │
   ▼
告警：写入错误、Cache 占比、压实队列、series 增速、堆内存、CQ 失败 + 主机 CPU/IO/磁盘
   │
   ▼
深入：SHOW DIAGNOSTICS / SHOW QUERIES / /debug/requests / /debug/pprof / 日志
```

---

## 2. 易混淆/易错点

| 错误理解 | 正确理解 |
|---|---|
| `store-enabled = false` 就看不到内部指标了 | 只是不写 `_internal`；`SHOW STATS`、`/debug/vars` 照常 |
| `pointReq` 是每秒写入点数 | 是进程启动以来的累计值，要求导数 |
| 用 `derivative` 求速率就行 | 进程重启归零会出现巨大负值，要用 `non_negative_derivative` |
| `httpd.pointsWrittenOK` 与 `write.pointReq` 一样 | 前者是 HTTP 层解析成功的点，后者是写协调器收到的点；还有 `shard.writePointsOk` 是落到 shard 的点，三层对比可定位丢点发生在哪一层 |
| `_internal` 很轻，开着无所谓 | 按 shard 打标签，shard 多时开销明显；且与被监控对象同生共死 |
| `queryDurationNs` 能看出慢查询 | 只能算平均；具体慢查询看 `log-queries-after` 日志与 `SHOW QUERIES` |
| 监控只看 InfluxDB 指标就够 | 磁盘满、IO 打满要看主机指标 |

---

## 3. 与其他章节的关联

| 章节 | 关联 |
|---|---|
| 专题 8 | `tsm1_cache.memBytes` 对照 `cache-max-memory-size` |
| 专题 11 | `tsm1_engine` 各级压实计数与队列 |
| 专题 17 | `database.numSeries` 的 10 s 采样，保留 7 天 |
| 专题 25 | `queryExecutor`、`SHOW QUERIES`、慢查询日志 |
| 专题 28 | `cq.queryFail` 是 CQ 失败唯一的计数 |
| 专题 30 | 计数器求速率与归零处理是同一个问题 |
| 专题 34 | Telegraf `inputs.influxdb` |
| 专题 38 | 调试接口默认不认证 |
| 专题 43 | 故障诊断按"现象 → 指标"使用本专题 |

---

## 4. 复习 checklist

- [ ] 能区分统计、诊断、剖析三类信息及入口
- [ ] 能说出统计计数器的归属与生命周期，以及重启后的表现
- [ ] 能说出 `SHOW STATS`、`/debug/vars`、`_internal` 的关系，以及 `store-enabled` 控制的是什么
- [ ] 能说出 12 个 measurement 各回答什么问题，哪些按 shard 打标签
- [ ] 能写出写入速率、Cache 占用、压实队列、series 增长、平均查询耗时的查询
- [ ] 能给出至少 6 条告警思路并说出背后的机制
- [ ] 能画出 watcher of watchers 结构并说出不用 `_internal` 的三个理由
- [ ] 能说出 `/debug/requests` 与 `/debug/pprof` 的用途

---

## 5. 诊断实践

| 现象 | 看哪个指标 | 判断 |
|---|---|---|
| 写入方报 500 timeout | `write.writeTimeout` 速率、`tsm1_engine` 压实队列、主机磁盘 IO | IO 或压实拖慢写入（专题 33） |
| 写入方报部分写入 | `httpd.pointsWrittenFail`、`write.writeDrop` | 类型冲突或超出保留期（专题 32） |
| 内存持续上涨 | `runtime.HeapInUse`、`database.numSeries`、`queryExecutor.queriesActive` | series 增长（inmem）还是大查询 |
| 磁盘增长异常 | `tsm1_filestore.numFiles/diskBytes`、`*CompactionErr` | 压实失败或卡住 |
| 某个库突然变慢 | `/debug/requests` 找来源；`SHOW QUERIES` | 某个客户端的突发查询 |
| CPU 打满 | `/debug/pprof/profile` | 解析、压实、查询各自占比 |
| 想知道丢点在哪一层 | `httpd.pointsWrittenOK` → `write.pointReq` → `shard.writePointsOk` | 逐层对比差值 |

本地复现（1.13.2）：

```bash
influx -execute "SHOW STATS FOR 'write'"
influx -execute "SHOW DIAGNOSTICS" | grep -A3 '^name: build'
curl -s localhost:8086/debug/vars | python3 -c "import json,sys; d=json.load(sys.stdin); print(sorted({v['name'] for v in d.values() if isinstance(v,dict) and 'name' in v}))"
curl -s "localhost:8086/debug/requests?seconds=10"
curl -s -o heap.pb.gz localhost:8086/debug/pprof/heap && go tool pprof -top heap.pb.gz | head -20
```

Telegraf 外部监控最小配置：

```toml
[[inputs.influxdb]]
  urls = ["http://localhost:8086/debug/vars"]
  # 开了 pprof-auth-enabled 时：username / password 用管理员账号（从环境变量注入，不写进文件）
[[outputs.influxdb]]
  urls = ["http://monitor-host:8086"]
  database = "telegraf"
```
