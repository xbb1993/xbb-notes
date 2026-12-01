# 累计型计数器的存储与计算

> 模块六 · 专题 30（★ 实际应用）｜版本基线 1.13.2｜实验：云端 1.6.7
> 依据：v1 官方文档 [InfluxQL functions](https://docs.influxdata.com/influxdb/v1/query_language/functions/)；专题 20、21 的实测结论；本专题新增实验：补点导致 diff 重复计数、降采样用 mean 与 last 的差异、换表处理。
> 性能侧的比较见专题 31。

**主线位置**：这是和你们 raw + diff 场景直接对应的专题，把专题 5（覆盖写）、20（窗口与时区）、21（函数）、28（降采样）、29（补传）的结论组合成一套完整的存储与计算方案。

---

## 1. 核心概念

### 1.1 两种量

| 量 | 含义 | 性质 |
|---|---|---|
| raw（累计值） | 表计读数，如累计电度 `EP_IMP_kWh` | 单调递增（除非归零、换表、回绕）；任意两点相减得到区间用量；**丢点不丢用量** |
| diff（区间增量） | 本次读数与上一次读数之差 | 求和得到区间用量；**丢一个点就丢那一段用量**；依赖"上一次"是谁 |

### 1.2 三种存储方案

| 方案 | 求区间用量 | 优点 | 缺点 |
|---|---|---|---|
| A. 只存 raw | 查询时用 `difference(last(raw))` 类写法 | 一份事实，没有一致性问题；丢点不丢量 | 查询更复杂；归零、换表要在查询中处理（专题 21）；不能直接 `sum` |
| B. raw + diff（你们当前） | `sum(diff)`，raw 用于对账 | 查询简单；归零可以在写入时处理成正确的 diff | 两份数据要保持一致：补点、修订必须同时改两者（专题 5、29） |
| C. 只存 diff | `sum(diff)` | 最简单 | 丢点即丢量，无法对账，无法纠错 |

结论：**raw 是事实，diff 是派生**。B 方案可以用，但 diff 必须由能看到完整序列的一方（入库服务）计算并负责修正；任何对 raw 的补写、修订，都要同时重算受影响的 diff。

### 1.3 diff 的语义：记在区间终点

```
时间   00:00  00:15  00:30
raw    100    102    105
diff     ?      2      3     ← 00:15 的 diff=2 表示 [00:00, 00:15] 这段的用量
```

而 `GROUP BY time(1d)` 的窗口是 **[起点, 终点)**（专题 20）。推论：

- 每天 00:00 那个点的 diff，代表的是**前一天** 23:45～00:00 的用量，却被分进了**当天**的窗口。
- 所以 `sum(diff) GROUP BY time(1d)` 得到的是"前一天 23:45 到当天 23:45"的用量，**整体错开一个上报间隔**。总量不丢，只是日与日之间错开了 15 分钟。
- 需要严格的日边界时：用 `time > 起点 AND time <= 终点` 单独查询（专题 30 实验 4 中的写法），或者给窗口加一个上报间隔的 offset 修正：`GROUP BY time(1d, 15m)`（窗口变成 00:15～次日 00:15，正好收进 00:15～24:00 的 diff，即 00:00～24:00 的用量）。

### 1.4 五种算法的正确性对比（专题 21 实测汇总）

| 写法 | 跨日边界 | 归零 | 缺数据 |
|---|---|---|---|
| `last(raw) - first(raw)` | 丢一个间隔 | 负数 | 正确 |
| `spread(raw)` | 丢一个间隔 | 严重偏大 | 正确 |
| `non_negative_difference(last(raw))` 按窗口 | 正确（需多查一个窗口） | **整天丢失** | 正确 |
| `difference(last(raw))` 按窗口 | 正确 | 负数 | 正确 |
| `sum(diff)` | 错开一个间隔（1.3 节） | 取决于写入方 | 正确（diff 已包含跳变） |

### 1.5 实验：补点导致 diff 重复计数

```
1. 读数 10 → 11 → (12 丢失) → 13 → 14
   sum(diff)=4   last-first=4
2. 补传 12（diff 按"与前一条 11 之差"= 1）
   sum(diff)=5   last-first=4                      ← 重复计数
   raw/diff：10/0  11/1  12/1  13/2  14/1
3. 同时把 13 的 diff 从 2 改为 1
   sum(diff)=4   last-first=4                      ← 恢复一致
```

规则：**补一个点 = 写入这个点 + 改写它后一个点的 diff**。改写时只写 diff 一个 field 即可（同时间戳覆盖时 field 取并集，专题 5）。

### 1.6 实验：降采样计数器用 mean 还是 last

场景：用电集中在第 1 天 23:45（读数 100 → 196），其余时间不变。按小时降采样：

```
时间          mean(raw)  last(raw)
11-25 22:00   100        100
11-25 23:00   124        196      ← mean 只反映了这一小时 4 个点的平均
11-26 00:00   196        196
11-26 01:00   196        196

用小时值的 non_negative_difference 求日用量：
              by_mean   by_last
11-25         24        96         ← 真实为 96
11-26         72        0          ← mean 把 72 kWh 推到了第二天
```

结论：

- **raw 降采样用 `last(raw)`**（窗口末的读数仍然是读数，相邻窗口相减就是窗口用量）。
- **diff 降采样用 `sum(diff)`**。
- **不要用 `mean(raw)`**：读数的平均值不是读数，相减得到的"用量"会在窗口之间错位。总量不变，但日、月归属错了。

### 1.7 实验：换表

旧表读数 5000 拆下，新表从 9000 开始（新表的初始读数比旧表大）：

```
不区分表计：non_negative_difference(raw)  → 2 / 4000 / 3      ← 换表那一刻多出 4000
用 device tag 区分，每块表分别算再求和     → 5               ← 正确
```

- 新表初始读数**小于**旧表时，`non_negative_difference` 恰好把负差丢掉，结果看起来是对的；**大于**时会凭空多出一大段用量。这是"碰巧对"，不能依赖。
- 做法：换表时让 series 变化（加一个 `device` 或 `meter_serial` tag），按 series 分别计算再汇总；或者由入库服务在换表点写 diff=0。
- 注意：加 tag 会让同一计量点拆成两条 series（专题 17 的"两种写法共存"），这正是这里想要的效果。

### 1.8 归零与回绕

| 情况 | 识别 | 处理 |
|---|---|---|
| 换表 | 运维事件，有工单 | 1.7 节 |
| 表计清零（人为） | 读数突降到接近 0 | 入库服务按"新读数本身就是清零后的用量"写 diff |
| 回绕（计数器达到上限后从 0 开始） | 读数突降，且上一读数接近量程上限 | diff = (上限 − 上一读数) + 新读数 |
| 读数异常（跳变后又恢复） | 单点突增或突降 | 不能简单地丢弃负差；需要规则判断，必要时人工修订 |

这些判断需要上下文（量程、工单、前后多个点），**放在入库服务里做比放在查询里做可靠得多**，这也是保留 diff 的主要价值。

### 1.9 推荐方案（针对 raw + diff）

```
入库服务（看得到完整序列）
  ├─ 使用设备采样时间戳；同时写 raw 和 diff（同一个点，专题 6）
  ├─ diff = 本读数 − 上一读数；处理归零、回绕、换表（写 0 或按规则计算）
  ├─ 补点时同时改写后一点的 diff；修订 raw 时重算受影响的 diff
  └─ 统计晚到时长
原始 RP（如 30d / 1d shard，专题 27）
  └─ 降采样（RESAMPLE FOR 或外部任务，专题 28）：
       rp_1h：last(raw) AS raw, sum(diff) AS usage  GROUP BY time(1h), *
       rp_1d：last(raw) AS raw, sum(usage) AS usage  GROUP BY time(1d), *  tz('America/Toronto')
查询
  ├─ 小时、日用量：读 rp_1h / rp_1d 的 usage
  ├─ 任意区间：sum(diff) 用 time > 起点 AND time <= 终点；与 last(raw) 相减结果互相对账
  └─ 月用量：按本地日在应用层累加（InfluxQL 不支持按月窗口，专题 20）
对账
  └─ 定期比较 sum(usage) 与 last(raw) 之差，不一致说明 diff 或补传有问题
```

### 1.10 串联图

```
raw（事实，丢点不丢量）        diff（派生，记在区间终点）
   │                             │ 由入库服务计算：归零 / 回绕 / 换表 / 补点修正后一点
   │                             │
   ├─ 区间用量：difference(last(raw)) 类（边界对，归零错）
   │                             ├─ 区间用量：sum(diff)（time > 起 AND <= 止）
   │                             │   GROUP BY time(1d) 会错开一个间隔 → offset 修正
降采样：last(raw)               降采样：sum(diff)        ✗ mean(raw)：用量在窗口间错位
换表：tag 区分 series，分别计算再汇总（否则新表读数大时凭空多出用量）
对账：sum(usage) ≈ last(raw) 之差
```

---

## 2. 易混淆/易错点

| 错误理解 | 正确理解 |
|---|---|
| 存了 diff 就不需要 raw | raw 是事实，用于对账和纠错；只存 diff 丢点即丢量 |
| 补传一个丢失的点，sum(diff) 就补齐了 | 后一个点的 diff 已包含这段用量，必须同时修正 |
| `sum(diff) GROUP BY time(1d)` 就是自然日用量 | diff 记在区间终点，00:00 的 diff 属于前一天，结果错开一个间隔 |
| raw 降采样用 mean 也行 | 用量会在窗口之间错位（实验 24/72 vs 96/0） |
| `non_negative_difference` 能自动处理换表 | 新表读数比旧表大时会多出一段用量 |
| 归零可以在查询里统一处理 | 需要量程、工单等上下文，应在入库服务处理 |
| last-first 是最直观也最准确的区间用量 | 每个窗口丢一个间隔，归零时为负数 |

---

## 3. 与其他章节的关联

| 章节 | 关联 |
|---|---|
| 专题 5 | 同时间戳覆盖、field 取并集：只改写 diff 一个 field |
| 专题 6 | raw 与 diff 放在同一个点 |
| 专题 17 | 换表加 tag 造成"两种写法共存"，这里是有意为之 |
| 专题 20 | 窗口 [起点, 终点)、tz、按月不可行 |
| 专题 21 | 五种算法的实测 |
| 专题 27、28 | 降采样 RP 的设计与函数选择 |
| 专题 29 | 补传对 diff 的影响 |
| 专题 31 | 各算法的性能实测 |
| 专题 35 | 历史修订时 raw 与 diff 一起重算 |

---

## 4. 复习 checklist

- [ ] 能比较三种存储方案，并说出"raw 是事实，diff 是派生"的含义
- [ ] 能解释 diff 记在区间终点与 `[起点, 终点)` 窗口的错位，以及两种修正办法
- [ ] 能复述补点重复计数实验，并说出修正规则
- [ ] 能说出降采样时 raw、diff 分别用什么函数，以及用 mean(raw) 的后果
- [ ] 能说出换表的正确处理方法，以及"碰巧对"的情况
- [ ] 能区分换表、清零、回绕，并说出为什么应在入库服务处理
- [ ] 能画出推荐方案的完整链路

---

## 5. 诊断实践

| 现象 | 原因 | 处理 |
|---|---|---|
| sum(diff) 大于 last(raw) 之差 | 补点未修正后一点的 diff；重复写入时 diff 计算方式不幂等 | 修正 diff；diff 由入库服务基于完整序列计算 |
| sum(diff) 小于 last(raw) 之差 | 丢点（diff 丢失）；归零时 diff 被写成 0 | 用 raw 重算该区间的 diff |
| 日用量与报表差一个上报间隔 | diff 窗口归属错开 | `GROUP BY time(1d, 15m)` 或用 `time > 起 AND <= 止` |
| 降采样后的日用量在相邻两天之间"挪动" | 降采样用了 mean(raw) | 改为 last(raw) 并重算降采样数据 |
| 换表当天用量异常大 | 新旧表读数直接相减 | 用 tag 区分表计，或在换表点写 diff=0 |
| 月用量不对 | 按 UTC 日累加，或按 30 天窗口统计 | 按本地自然日（tz）汇总后在应用层按月累加 |

本地复现（1.13.2，补点与 mean/last）：

```bash
curl -XPOST localhost:8086/query --data-urlencode "q=CREATE DATABASE c30"
B=1795564800
curl -s -XPOST "localhost:8086/write?db=c30&precision=s" --data-binary \
$'e,meter_id=a raw=10,diff=0 '$B$'\ne,meter_id=a raw=11,diff=1 '$((B+900))$'\ne,meter_id=a raw=13,diff=2 '$((B+2700))$'\ne,meter_id=a raw=14,diff=1 '$((B+3600))
Q="SELECT sum(diff), last(raw)-first(raw) FROM e WHERE time >= ${B}s AND time < $((B+4000))s"
curl -s -G localhost:8086/query --data-urlencode db=c30 --data-urlencode "q=$Q"; echo
curl -s -XPOST "localhost:8086/write?db=c30&precision=s" --data-binary "e,meter_id=a raw=12,diff=1 $((B+1800))"
curl -s -G localhost:8086/query --data-urlencode db=c30 --data-urlencode "q=$Q"; echo     # 5 vs 4
curl -s -XPOST "localhost:8086/write?db=c30&precision=s" --data-binary "e,meter_id=a diff=1 $((B+2700))"
curl -s -G localhost:8086/query --data-urlencode db=c30 --data-urlencode "q=$Q"; echo     # 4 vs 4
```
