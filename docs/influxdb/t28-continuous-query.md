# 降采样：Continuous Query 原理与陷阱

> 模块六 · 专题 28（★ 兼顾）｜版本基线 1.13.2｜实验：云端 1.6.7（真实时间，约 8 分钟）
> 依据：v1 官方文档 [Continuous Queries](https://docs.influxdata.com/influxdb/v1/query_language/continuous_queries/)；1.13.2 源码 `services/continuous_querier/service.go`（`ExecuteContinuousQuery`、`shouldRunContinuousQuery`、`lastRuns`）、`config.go`。
> 实验：迟到点、RESAMPLE FOR、停机加补传对降采样结果的影响。

**主线位置**：专题 27 设计了多层 RP，本专题讲谁把数据写进降采样 RP。CQ 本质上是**定时执行的 SELECT INTO**（专题 22），所以 SELECT INTO 的陷阱它全都有，另外还有"只算一次"的问题。

交互动画：<a href="/xbb-notes/influxdb-t28-cq-timeline.html" target="_blank">CQ 执行时间线：基础 CQ vs RESAMPLE FOR，迟到点与停机补传</a>

---

## 1. 核心概念

### 1.1 基本语法

```sql
CREATE CONTINUOUS QUERY cq_1m ON cq28
BEGIN
  SELECT sum(diff) AS usage, count(diff) AS n
  INTO cq28.autogen.m_1m
  FROM m
  GROUP BY time(1m), *
END
```

必须有：一个函数（聚合或选择器）、INTO、`GROUP BY time()`（官方文档）。`GROUP BY *` 保留 tag（不加的后果见专题 22：tag 变 field，同一时刻的点相互覆盖）。

### 1.2 什么时候执行、算哪个窗口

**基础 CQ**（官方文档 + 源码）：

- 每到一个窗口边界（`GROUP BY time` 的间隔，按纪元对齐，可加 offset），执行一次。
- 每次只算**刚刚结束的那一个窗口**：`[now - 间隔, now)`。

```
GROUP BY time(1m)：
  06:14:00 执行 → 算 [06:13, 06:14)
  06:15:00 执行 → 算 [06:14, 06:15)
  ……每个窗口只算一次，之后不再回头
```

检查频率由 `[continuous_queries] run-interval` 决定（默认 1 秒，源码 `config.go`）；`enabled` 默认 true，`log-enabled` 默认 true，`query-stats-enabled` 默认 false。

**RESAMPLE EVERY / FOR**：

```sql
CREATE CONTINUOUS QUERY cq_rs ON cq28 RESAMPLE EVERY 1m FOR 3m BEGIN ... GROUP BY time(1m), * END
```

| 参数 | 含义 | 约束 |
|---|---|---|
| `EVERY` | 多久执行一次 | 默认等于 GROUP BY 间隔 |
| `FOR` | 每次往回算多长时间 | 必须 ≥ GROUP BY 间隔（或 ≥ EVERY），否则报 `FOR duration must be >= GROUP BY time duration` |

`FOR 3m` 意味着每个 1 分钟窗口会被算 3 次（在它结束后的第 1、2、3 分钟），后两次的结果覆盖前一次（同一时间戳覆盖写，专题 5）。

**时区**：文档没有提，源码 `ExecuteContinuousQuery` 会使用 CQ 语句中的 `tz()`，按本地时间对齐窗口。

### 1.3 CQ 的"记忆"只在内存中

源码：每个 CQ 上一次执行的时间记录在服务的内存表 `lastRuns` 中；没有执行过（`HasRun = false`，包括**进程重启后**）时，"按当前时间执行"。推论：

- **停机期间应该执行的那些窗口，重启后不会补算。**
- 如果停机期间的数据之后被补传进来，基础 CQ 永远不会计算这些窗口。

### 1.4 实验：迟到点、停机、补传

场景（真实时间）：表 m1 每 10 秒上报一次，diff=1；两个 CQ：基础 `cq_basic`、`cq_rs`（RESAMPLE FOR 3m）。

```
开始：06:13:17
迟到点：时间 06:13:33 diff=100，写入时刻 06:15:47      ← 晚到 2 分 14 秒
停机：06:16:17
恢复：06:18:17
补传：12 个点（06:16:20 ~ 06:18:16）                  ← 设备缓存的数据集中上传

                原始数据            cq_basic           cq_rs（FOR 3m）
06:13         105  6               5    5     ✗       105  6
06:14           6  6               6    6               6  6
06:15           6  6               6    6               6  6
06:16           5  5               （无）      ✗         5  5
06:17           6  6               （无）      ✗         6  6
06:18           7  7               7    7               7  7
06:19           6  6               6    6               6  6
```

逐行解读：

- **06:13**：迟到点在 06:15:47 才写入，基础 CQ 已经在 06:14:00 算过这个窗口，结果停留在 5。RESAMPLE FOR 3m 在 06:16:00 第三次计算这个窗口时把它算了进去，得到 105。
- **06:16、06:17**：这两个窗口的执行时刻（06:17:00、06:18:00）进程正在停机。恢复后基础 CQ 只从"当前"开始，**两个窗口永远空缺**。RESAMPLE FOR 3m 在恢复后的执行中仍然覆盖了这两个窗口，加上补传的数据，结果完整。
- 原始数据中 06:20 显示的 1 是因为对照查询的上界截到了 now-1m，不是数据问题。

**结论**：基础 CQ = 每个窗口只算一次，任何晚于那一刻到达的数据都会丢失；RESAMPLE FOR 能覆盖"晚到时间 < FOR"的数据，代价是每个窗口重复计算 FOR / EVERY 次。

### 1.5 FOR 怎么选

```
FOR ≥ （正常的最大迟到时间）+ 一个窗口
```

- 电表经 MQTT 上报的迟到通常在秒到分钟级（MQTT 专题 41 的断网补传可能是小时级）。
- FOR 越长，每次执行重复计算的窗口越多：1 分钟窗口 FOR 1h，每次执行算 60 个窗口。
- 补传时间超过 FOR 的数据（长时间断网），无论如何都要**手工用 SELECT INTO 重算**（专题 29）。

### 1.6 CQ 的其他陷阱

| 陷阱 | 说明 | 依据 |
|---|---|---|
| 不能修改 | 只能 DROP 后重新 CREATE；重建期间没有执行 | 官方文档 |
| 不回填历史 | 新建的 CQ 只计算之后的窗口；历史数据要手工 SELECT INTO | 官方文档 |
| 基础语法忽略 fill() | 需要 fill 时用 RESAMPLE FOR | 官方文档 |
| 空窗口不写 | 没有数据的窗口不产生结果 | 官方文档 |
| 失败没有告警 | 执行失败只写日志；需要开启 `query-stats-enabled` 后在 `_internal` 中监控，1.13.1 起也可以用 `SHOW STATS` 查看 CQ 统计 | 官方文档、发布说明 |
| 选错函数 | 对 raw 用 mean 会把用量错误地分到相邻窗口（专题 30 实测） | 实测 |
| INTO 未写全 RP | 写到默认 RP | 专题 27 |
| 未加 GROUP BY * | tag 变 field，数据相互覆盖 | 专题 22 |

### 1.7 替代方案

| 方案 | 优点 | 缺点 |
|---|---|---|
| CQ + RESAMPLE FOR | 内置，零运维 | 内存记忆、长迟到无能为力、不能改、失败难发现 |
| 外部定时任务（脚本或应用中的 SELECT INTO） | 可以记录进度、重试、补算任意范围，可以对接告警 | 需要自己维护 |
| Kapacitor | 流式与批处理都支持 | 额外组件，1.x 生态中逐渐边缘化 |
| 查询时直接读原始数据 | 无需降采样 | 长范围查询代价高（专题 31） |

对你们的 raw + diff 场景：如果补传常态化、迟到可能达到小时级，**外部任务按"最近 N 小时滚动重算 + 记录已确认的进度"** 比 CQ 更可靠。

### 1.8 串联图

```
CQ = 定时 SELECT INTO（继承专题 22 的所有陷阱：GROUP BY *、INTO 写全 RP）
   ▼
执行时刻：窗口边界（按纪元，可 offset，可 tz）；run-interval 默认 1s 检查
计算范围：基础 = [now-间隔, now) 只算一次；RESAMPLE EVERY x FOR y = 每 x 算最近 y
   ▼
记忆：lastRuns 只在内存 → 重启后停机期间的窗口不补算
   ▼
实验：迟到 2m14s → 基础丢、FOR 3m 补上；停机 2 分钟 + 补传 → 基础两个窗口永久空缺，FOR 3m 完整
   ▼
FOR ≥ 最大迟到 + 一个窗口；超过 FOR 的补传 → 手工 / 外部任务 SELECT INTO 重算（专题 29）
```

---

## 2. 易混淆/易错点

| 错误理解 | 正确理解 |
|---|---|
| CQ 会持续更新已经算过的窗口 | 基础 CQ 每个窗口只算一次 |
| 迟到的数据最终会反映到降采样结果中 | 只有晚到时间小于 FOR 的才会；基础 CQ 一律不会 |
| 重启后 CQ 会补算停机期间的窗口 | 执行记录在内存中，不补算 |
| 新建 CQ 会处理历史数据 | 只处理之后的窗口，历史要手工 SELECT INTO |
| 可以 ALTER CQ | 只能删除后重建 |
| CQ 失败会报警 | 只写日志，需要自己监控 |
| FOR 越长越保险 | 重复计算的窗口数 = FOR / EVERY，代价线性增长 |
| CQ 不支持时区 | 源码支持 `tz()` |

---

## 3. 与其他章节的关联

| 章节 | 关联 |
|---|---|
| 专题 5 | RESAMPLE 重复计算靠同时间戳覆盖写 |
| 专题 20 | 窗口对齐、offset、tz |
| 专题 21 | CQ 中函数的选择 |
| 专题 22 | CQ 继承 SELECT INTO 的陷阱 |
| 专题 27 | CQ 写入的目标 RP |
| 专题 29 | 超出 FOR 的迟到与补传如何重算 |
| 专题 30 | 计数器降采样用 last(raw) / sum(diff)，不要用 mean(raw) |
| 专题 40 | `_internal` 中 CQ 执行统计 |
| MQTT 专题 41 | 断网补传是迟到数据的主要来源 |

---

## 4. 复习 checklist

- [ ] 能说出基础 CQ 的执行时刻和计算范围
- [ ] 能写出 RESAMPLE EVERY / FOR，并说出约束和重复计算次数
- [ ] 能根据源码说明重启后为什么不补算
- [ ] 能逐行解释实验中基础 CQ 与 RESAMPLE CQ 的差异
- [ ] 能给出 FOR 的选择方法，以及超过 FOR 时的处理
- [ ] 能列出 CQ 的八个陷阱和三种替代方案

---

## 5. 诊断实践

| 现象 | 原因 | 处理 |
|---|---|---|
| 降采样结果比原始数据少 | 迟到数据（基础 CQ）或超过 FOR | RESAMPLE FOR；超出部分手工重算 |
| 降采样数据有整段空缺 | 那段时间 influxd 停机或重启 | 手工 SELECT INTO 补算该时段 |
| 降采样表里 tag 变成了 field、点数变少 | CQ 中缺 `GROUP BY *` | 重建 CQ，清理并重算目标表 |
| 降采样数据写到了意外的 RP | INTO 没写全 RP | 重建 CQ |
| 不知道 CQ 是否在执行 | 默认无统计 | 开启 `query-stats-enabled`，或看日志、`SHOW STATS`（1.13.1+） |
| 修改了 CQ 后有一段数据缺失 | 删除到重建之间没有执行 | 重建后手工补算 |

本地复现（1.13.2，迟到点与 RESAMPLE）：

```bash
curl -XPOST localhost:8086/query --data-urlencode "q=CREATE DATABASE cq28"
curl -XPOST localhost:8086/query --data-urlencode "db=cq28" --data-urlencode \
 "q=CREATE CONTINUOUS QUERY cq_basic ON cq28 BEGIN SELECT sum(diff) AS usage INTO cq28.autogen.m_1m FROM m GROUP BY time(1m), * END"
curl -XPOST localhost:8086/query --data-urlencode "db=cq28" --data-urlencode \
 "q=CREATE CONTINUOUS QUERY cq_rs ON cq28 RESAMPLE EVERY 1m FOR 3m BEGIN SELECT sum(diff) AS usage INTO cq28.autogen.m_1m_r FROM m GROUP BY time(1m), * END"
for i in $(seq 1 18); do curl -s -XPOST "localhost:8086/write?db=cq28&precision=s" --data-binary "m,meter_id=m1 diff=1 $(date +%s)"; sleep 10; done
LATE=$(( ($(date +%s) - 150) / 60 * 60 + 30 ))
curl -s -XPOST "localhost:8086/write?db=cq28&precision=s" --data-binary "m,meter_id=m1 diff=100 $LATE"
sleep 200
for m in m_1m m_1m_r; do curl -s -G localhost:8086/query --data-urlencode db=cq28 --data-urlencode "q=SELECT usage FROM $m"; echo; done
```
