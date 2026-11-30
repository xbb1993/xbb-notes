# 查询性能与保护机制

> 模块五 · 专题 25（★ 实际应用）｜版本基线 1.13.2｜实验：云端 1.6.7
> 依据：1.13.2 源码 `coordinator/config.go`（默认值）、`query/compile.go`（`max-select-buckets`）、`query/monitor.go`（`PointLimitMonitor`）、`tsdb/shard.go`、`tsdb/engine/tsm1/engine.go`（`max-select-series`）、`services/httpd/config.go`；v1 官方文档 [Configure](https://docs.influxdata.com/influxdb/v1/administration/config/)、[Query management](https://docs.influxdata.com/influxdb/v1/troubleshooting/query_management/)。
> 实验：series 与 buckets 两道限制的报错、无下界时 buckets 的行为、慢查询日志、SHOW QUERIES。

**主线位置**：专题 24 的代价模型告诉我们哪些查询危险，本专题讲如何在服务端设防、如何发现和终止危险查询，以及常见的改写。

---

## 1. 核心概念

### 1.1 问题：一条查询拖垮整个实例

专题 17 实测：一条元数据查询能让 RSS 增加约 1 GB；专题 24 推出：不写时间范围、宽泛的 tag 条件、`SELECT *` 都会把 cursor 数放大几个数量级。而 InfluxDB 的查询和写入在同一个进程里，查询把内存耗尽，写入也会一起失败。所以需要在服务端设置"保险丝"。

### 1.2 保护参数（`[coordinator]`，1.13.2 源码默认值）

| 参数 | 默认 | 限制什么 | 在哪个阶段检查（专题 24） |
|---|---|---|---|
| `max-select-series` | 0（不限） | 一条查询**在单个 shard 内**命中的 series 数（源码在每个 shard 建迭代器时各自检查，不跨 shard 累加） | ③ 建迭代器时，**读数据之前** |
| `max-select-buckets` | 0 | GROUP BY time 的窗口数 | ① 编译时 |
| `max-select-point` | 0 | 一条查询处理的点数 | 执行中，**每秒检查一次** |
| `query-timeout` | 0s（不限） | 单条查询的执行时间 | 执行中 |
| `max-concurrent-queries` | 0 | 同时运行的查询数 | 提交时 |
| `log-queries-after` | 0s（不记录） | 超过这个时间的查询写入慢查询日志 | 执行中 |
| `log-timedout-queries` | false | 是否记录超时被终止的查询 | — |
| `termination-query-log` | false | 进程收到终止信号时是否记录正在运行的查询 | — |

另外 `[http]` 下的 `max-row-limit` 默认 0（不限），限制返回的行数。

**所有限制默认都是关闭的。**生产环境需要按自己的数据规模设置。

### 1.3 实验：限制生效时的表现

配置 `max-select-series = 1`、`max-select-buckets = 100`、`log-queries-after = "1ns"`：

```
▶ SELECT raw FROM energy WHERE <两天>                              → ERR: max-select-series limit exceeded: (2/1)
▶ SELECT raw FROM energy WHERE meter_id='e1' AND <两天> LIMIT 1     → 正常返回
▶ SELECT mean(raw) ... AND meter_id='e1' GROUP BY time(1m)         → ERR: max-select-buckets limit exceeded: (2880/100)
▶ SELECT mean(raw) ... WHERE meter_id='e1' AND time < '...' GROUP BY time(1d)（没有下界）
                                                                    → 正常返回两天的结果
慢查询日志：lvl=warn msg="Detected slow query: SELECT raw FROM energy WHERE ... (qid: 1, database: q20, threshold: 1ns)"
▶ SHOW QUERIES   → qid  query  database  duration  status
```

逐行解读：

- series 超限：在读数据之前就报错，代价很小。报错中的 `(2/1)` 是"实际命中 / 上限"。
- 加上 tag 条件后命中 1 条，通过。**这个参数会迫使使用者写 tag 条件**。
- buckets 超限：两天 × 1 分钟窗口 = 2880 个，编译时报错。
- **没有下界的 GROUP BY time 不报错**：源码 `compile.go` 的处理是把用于选 shard 的时间范围限制为"最后 N 个窗口"，而不是拒绝查询。也就是说，无下界的查询会被悄悄截短，不会报错。
- 慢查询日志会记录完整的语句、qid、库名和阈值，可以直接据此定位是谁发出的查询。

### 1.4 max-select-point 为什么不可靠

源码 `PointLimitMonitor`：**每秒**检查一次已处理的点数（`DefaultStatsInterval = 1s`）。所以：

- 一秒内完成的查询，无论处理了多少点都不会被拦截。
- 超限的查询要等到下一次检查时才会被终止，在此之前已经消耗了资源。

因此它只能作为兜底，主要的防线是 `max-select-series` 和 `query-timeout`。

### 1.5 发现与终止：SHOW QUERIES / KILL QUERY

```sql
SHOW QUERIES                 -- qid、语句、库、已运行时间、状态
KILL QUERY 36                -- 终止指定查询
KILL QUERY 36 ON "host:8088" -- 集群版指定节点
```

`query-timeout` 相当于自动执行 KILL。超时被终止的查询，开启 `log-timedout-queries` 后会写日志。

### 1.6 如何设置（思路，不是固定值）

| 参数 | 设置思路 |
|---|---|
| `max-select-series` | 取"正常查询在单个 shard 内命中的 series 数"的若干倍。EXPLAIN 的 SERIES 是各 shard 之和，要除以 SHARDS 估算。device_data 这类按设备查询的场景，正常查询通常只命中几条 series |
| `max-select-buckets` | 面板最细粒度 × 最长时间范围，例如 1 分钟窗口看 7 天 = 10080 |
| `query-timeout` | 略大于最慢的正常报表查询，例如 30～60 秒；离线导出任务要另行处理 |
| `log-queries-after` | 例如 1～5 秒，用于发现慢查询 |
| `max-concurrent-queries` | 防止突发并发；设得太小会让正常查询排队失败 |

设置后要观察一段时间日志中的报错，确认没有误伤正常查询，再逐步收紧。

### 1.7 常见慢写法与改写

| 慢写法 | 问题（专题 24 代价模型） | 改写 |
|---|---|---|
| 不写时间范围 | 打开全部 shard | 总是写明时间上下界 |
| 只有 field 条件 | 读全部 series | 加 tag 条件 |
| `SELECT *` 宽表 | field 数爆炸 | 写明字段 |
| 原始查询画长时间曲线 | 返回大量点 | `GROUP BY time()` 配合聚合 |
| 1 分钟窗口看一年 | 窗口数多 | 按时间范围自动选择窗口（Grafana 的 `$__interval`），或查询降采样 RP |
| 取每块表的最新值用 `ORDER BY time DESC LIMIT 1` 加 GROUP BY | 每条 series 都要排序 | 不带 GROUP BY time 的 `last()`（只读 1 个点） |
| 高基数下 `SHOW TAG VALUES` 做 Grafana 变量 | 遍历 series | 加 FROM、WHERE、LIMIT，或改为固定列表 |
| 正则或 `!=` 筛 tag | 遍历全部取值 | 改用 `=` 或 `IN` 式的多个 OR（tag 条件可以 OR） |

注意：时间条件不能用 OR，但 **tag 条件可以用 OR**（`meter_id='m1' OR meter_id='m2'`），走索引求并集（专题 14）。

### 1.8 串联图

```
危险查询（无时间 / 宽 tag / field 条件 / SELECT * / 细窗口长范围 / 高基数 SHOW）
   ▼ 专题 24 的阶段
① 编译 ── max-select-buckets（有下界：报错；无下界：悄悄截短 shard 范围）
② 选 shard
③ 建迭代器 ── max-select-series（读数据前报错，最便宜的防线）
④⑤ 执行 ── max-select-point（每秒检查，可能超出）
         ── query-timeout（自动 KILL）── log-queries-after（慢查询日志：语句 + qid）
提交 ── max-concurrent-queries；输出 ── [http] max-row-limit
人工 ── SHOW QUERIES → KILL QUERY <qid>
默认全部关闭 → 用 EXPLAIN 测出正常查询的规模，再设置并观察日志
```

---

## 2. 易混淆/易错点

| 错误理解 | 正确理解 |
|---|---|
| 默认有保护 | 所有限制默认都是 0（关闭） |
| `max-select-point` 能精确限制点数 | 每秒检查一次，一秒内完成的查询不受限，超限的也要等到下次检查 |
| 无下界的 GROUP BY time 超过窗口限制会报错 | 不报错，用于选 shard 的时间范围被截短为最后 N 个窗口 |
| `max-select-series` 限制整条查询的 series 总数 | 按单个 shard 检查；跨很多 shard 的查询（如不写时间范围）每个 shard 都不超限时照样放行，所以它防不住"时间范围过大"，要配合 `query-timeout` 和 `max-select-buckets` |
| 查询超时只影响那一条查询 | 超时前已经占用了内存和 IO，可能已经影响到写入 |
| tag 条件也不能用 OR | 只有时间条件不能 OR，tag 条件可以 |
| 限制设得越严越好 | 会误伤正常的报表和导出；要根据测量设置并观察 |

---

## 3. 与其他章节的关联

| 章节 | 关联 |
|---|---|
| 专题 14 | tag 条件的 OR 是求并集；`!=`、正则遍历取值 |
| 专题 17 | 元数据查询的内存代价；Grafana 变量 |
| 专题 19 | 无时间范围、`SELECT *` |
| 专题 20 | 窗口数 = 时间范围 / 窗口长度 |
| 专题 21 | 无窗口 `last()` 的优化 |
| 专题 24 | 各参数在执行路径中的检查位置 |
| 专题 27、28 | 长时间范围查询降采样 RP |
| 专题 40 | `_internal` 中的 queryExecutor 统计 |
| 专题 43 | 内存耗尽、慢查询的故障诊断 |

---

## 4. 复习 checklist

- [ ] 能说出八个保护参数的作用和默认值（全部关闭）
- [ ] 能说出每个参数在执行路径中的检查位置
- [ ] 能解释无下界 GROUP BY time 与 `max-select-buckets` 的交互
- [ ] 能解释 `max-select-point` 不可靠的原因
- [ ] 能使用慢查询日志、SHOW QUERIES、KILL QUERY 定位和终止查询
- [ ] 能说出设置限制的思路，以及七种以上慢写法的改写

---

## 5. 诊断实践

| 现象 | 观察点 | 处理 |
|---|---|---|
| 内存突然冲高、写入失败 | `SHOW QUERIES` 中运行时间长的查询；慢查询日志 | `KILL QUERY`；设置 `query-timeout` 和 `max-select-series` |
| 报 `max-select-series limit exceeded (n/limit)` | 语句的 tag 条件 | 补 tag 条件；确认是否误伤正常查询 |
| 报 `max-select-buckets limit exceeded` | 窗口长度与时间范围 | 加大窗口或缩短范围 |
| 无下界的面板查询结果"变短了" | 是否设置了 `max-select-buckets` | 正常行为；写明下界 |
| 找不到是谁发出了慢查询 | `log-queries-after` 日志中的语句、库名 | 对照应用和面板 |
| Grafana 打开面板时内存毛刺 | 变量查询 | 见 1.7 |

本地配置示例（1.13.2，数值需按自己的环境测量后调整）：

```toml
[coordinator]
  query-timeout = "60s"
  log-queries-after = "5s"
  log-timedout-queries = true
  max-select-series = 10000
  max-select-buckets = 10080
  max-concurrent-queries = 0
```
