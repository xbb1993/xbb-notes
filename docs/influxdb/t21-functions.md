# 函数体系：聚合、选择器、转换函数

> 模块五 · 专题 21（★ 兼顾）｜版本基线 1.13.2｜实验：云端 1.6.7
> 依据：v1 官方文档 [InfluxQL functions](https://docs.influxdata.com/influxdb/v1/query_language/functions/)；1.13.2 源码 `tsdb/engine/tsm1/engine.go`（`CreateIterator` 对 first/last 的优化）。
> 本专题只比较"结果对不对"；各写法的性能差异留到专题 31 实测。

**主线位置**：专题 20 把点分进窗口，本专题讲窗口内（聚合、选择器）和窗口之间（转换函数）怎么计算。与 raw + diff 场景交叉最深。

---

## 1. 核心概念

### 1.1 三类函数

| 类型 | 做什么 | 例子 | 输出的时间戳 |
|---|---|---|---|
| 聚合（aggregation） | 把一组点算成一个新值 | `mean`、`sum`、`count`、`spread`、`integral`、`median` | 窗口起点；无窗口时为查询下界 |
| 选择器（selector） | 从一组点中挑出一个**真实存在**的点 | `first`、`last`、`max`、`min`、`top`、`bottom`、`percentile` | 无窗口时为**该点自己的时间**；有窗口时为窗口起点 |
| 转换（transformation） | 对相邻的点（或相邻窗口的结果）做运算 | `difference`、`non_negative_difference`、`derivative`、`cumulative_sum`、`moving_average` | 后一个点的时间 |

### 1.2 选择器的时间戳与附带列

```
▶ SELECT max(raw) FROM energy WHERE meter_id='e1' AND <两天>           → 2026-11-20T09:45:00Z 437.5（点自己的时间）
▶ SELECT max(raw) ... GROUP BY time(1d)                                → 11-19 00:00 337.5 / 11-20 00:00 437.5（窗口起点）
▶ SELECT mean(raw) ... （无窗口）                                       → 2026-11-19T00:00:00Z（查询下界）
▶ SELECT max(raw), meter_id FROM energy WHERE <两天>                    → 2026-11-20T23:45:00Z 577.5 e2
```

- 选择器无窗口时返回最大值出现的时刻，有窗口时这个信息丢失，只剩窗口起点。
- 选择器可以带上同一个点的 tag 或其他 field（最后一行带出了 e2），聚合函数不行。

### 1.3 first/last 的优化（源码）

不带 GROUP BY time 的 `first()`/`last()`，引擎会改写成"每条 series 只取 1 个点、按时间有序读取"（`engine.go` `CreateIterator`：`Limit = 1`，`last` 为降序）。所以"取每块表的最新读数"只读最新的块，代价很小。这是专题 31 要实测的一点。

### 1.4 用累计读数求区间用量：五种写法的结果差异

**实验数据**：两块表，每 15 分钟一个点，每次 +2.5 kWh，共两天（11-19、11-20）。

- e1：11-20 10:00 计数器归零（换表或溢出）。
- e2：11-20 12:00～14:00 缺数据（数据到达后会出现一次跳变）。
- 写入时同时存了 diff（本点与上一点的差，归零点记为 0）。

**真实每日用量**：一天 96 个间隔 × 2.5 = **240**（包括前一天 23:45 到当天 00:00 这一段）。

```
▶ SELECT last(raw)-first(raw) AS lf, spread(raw) AS sp, sum(diff) AS sd ... GROUP BY time(1d), meter_id
  e1  11-19  lf 237.5   sp 237.5   sd 237.5
  e1  11-20  lf -202.5  sp 437.5   sd 237.5
  e2  11-19  lf 237.5   sp 237.5   sd 237.5
  e2  11-20  lf 237.5   sp 237.5   sd 240
▶ SELECT non_negative_difference(last(raw)) AS nnd, difference(last(raw)) AS d ... GROUP BY time(1d), meter_id
  e1  11-20  nnd （空）  d -200
  e2  11-20  nnd 240     d 240
```

逐项解读：

| 写法 | 正常日 | 跨午夜那一段 | 计数器归零 | 缺数据 | 说明 |
|---|---|---|---|---|---|
| `last(raw) - first(raw)` | 237.5（少 2.5） | **丢失**：只算当天第一个点到最后一个点 | **负数**（-202.5） | 正确（跳变包含在内） | 每个窗口都少一个间隔 |
| `spread(raw)` = max - min | 237.5（少 2.5） | 丢失 | **严重偏大**（437.5） | 正确 | 归零时完全错误 |
| `sum(diff)` | 237.5 / 240 | 取决于 diff 是怎么写入的 | 由写入方处理（本例归零点记 0，少一个间隔） | 正确（240） | 结果只取决于写入方算得对不对 |
| `difference(last(raw))` 按窗口 | 240 | **包含**（用的是前一窗口的最后一个点） | 负数（-200） | 正确 | 需要查询范围多包含前一个窗口 |
| `non_negative_difference(last(raw))` 按窗口 | 240 | 包含 | **整天为空**（负数被丢弃） | 正确 | 归零那天的用量全部丢失 |

为什么 e2 的 11-19 没有 `nnd` 行：转换函数需要**前一个窗口**的值，查询从 11-18 开始，但 11-18 没有数据，所以第一个有数据的窗口没有前驱，不输出。**按窗口用转换函数时，查询范围要比需要的结果多包含一个窗口，而且那个窗口必须有数据。**

**结论（只看正确性）**：

```
边界（跨午夜）：  last-first、spread 丢失一个间隔；difference(last()) 类正确
计数器归零：      所有基于 raw 的写法都会出错，只是错法不同（负数 / 偏大 / 整天丢失）
缺数据：          基于 raw 的写法都能自动覆盖（跳变包含在差值里）；fill 不影响这一点
sum(diff)：       正确性完全取决于写入时 diff 的计算
```

这也说明了 raw + diff 双存的价值：raw 用于对账和补算，diff 用于直接求和；遇到归零时，以写入方的 diff 为准。是否只存 raw，取决于归零的处理方式和专题 31 的性能结果。专题 30 会把这些写成完整的方案。

### 1.5 转换函数的原始输出

```
▶ SELECT difference(raw), non_negative_difference(raw) ... 09:30～10:30
  09:45   2.5      2.5
  10:00   -437.5   （空）
  10:15   2.5      2.5
```

- `difference`：后一个点减前一个点，输出时间是后一个点的时间。
- `non_negative_difference`：负数被丢弃（不是变成 0），归零前后的那一段用量就丢失了。

### 1.6 嵌套：转换函数套在聚合或选择器外面

```sql
SELECT non_negative_difference(last(raw)) FROM energy
WHERE time >= '2026-11-18T00:00:00Z' AND time < '2026-11-21T00:00:00Z'
GROUP BY time(1d), meter_id
```

执行顺序：先按窗口取 `last(raw)`，再对相邻窗口的结果做差。规则：

- 转换函数的参数可以是原始字段（逐点运算），也可以是聚合或选择器（逐窗口运算），后者必须配合 `GROUP BY time`。
- 聚合函数不能嵌套聚合（`sum(mean(x))` 不行），需要用子查询（专题 22）。

### 1.7 其他常用函数

| 函数 | 用途 | 注意 |
|---|---|---|
| `integral(power, 1h)` | 对功率积分得到电量 | 只在相邻点之间积分（梯形）；实验中 23.75 小时 × 10 kW = 237.5，同样**丢失窗口边界的一段** |
| `derivative(raw, 1h)` | 变化率（每小时） | 归零时为负；有 `non_negative_derivative` |
| `cumulative_sum(x)` | 累加 | 可以用 diff 重建 raw |
| `count`、`mean`、`median`、`mode`、`stddev` | 统计 | `count` 只计非空值 |
| `top(x, N)`、`bottom(x, N)` | 前 N 个点 | 可加 tag 参数：每个 tag 值取一个 |
| `moving_average`、`holt_winters` | 平滑、预测 | 了解即可 |

### 1.8 串联图

```
窗口内（专题 20 分好的桶）
  聚合：mean/sum/count/spread/integral → 新值，时间 = 窗口起点（无窗口 = 查询下界）
  选择器：first/last/max/min/top → 真实点，时间 = 点时间（无窗口）/ 窗口起点（有窗口）；可带出 tag
     └─ 无窗口的 first/last：每 series 只读 1 个点（源码优化）
窗口之间
  转换：difference / non_negative_difference / derivative / cumulative_sum
     └─ 套在 last() 外：用前一窗口的最后一个点 → 跨边界正确；需要查询范围多含一个有数据的窗口
求用量（raw → 用量）
  last-first、spread：丢边界间隔；归零 → 负数 / 偏大
  non_negative_difference(last())：边界正确；归零 → 整天丢失
  sum(diff)：正确性取决于写入方
```

---

## 2. 易混淆/易错点

| 错误理解 | 正确理解 |
|---|---|
| 选择器和聚合返回的时间都是窗口起点 | 无窗口时选择器返回点自己的时间 |
| `last(raw) - first(raw)` 就是当天用量 | 少了前一天最后一个点到当天第一个点的那一段 |
| `spread` 等于用量 | 是 max - min，计数器归零时严重偏大 |
| `non_negative_difference` 把负数变成 0 | 是丢弃负数，那一段（按窗口时是整个窗口）的用量丢失 |
| 转换函数结果第一行就是第一个窗口 | 第一个窗口没有前驱，不输出；查询范围要多含一个窗口 |
| `integral` 能精确算出窗口内的电量 | 只在窗口内相邻点之间积分，边界的一段丢失 |
| 可以 `sum(mean(x))` | 聚合不能嵌套，用子查询 |
| 缺数据时基于 raw 的写法会少算 | 跳变会包含在差值中，总量不丢，只是落到数据恢复的那个窗口 |
| fill 能修正用量计算 | fill 只填空窗口的输出 |

---

## 3. 与其他章节的关联

| 章节 | 关联 |
|---|---|
| 专题 5 | 重复点覆盖：只重写 raw 时 diff 保留旧值，sum(diff) 会与 raw 不一致 |
| 专题 19 | 聚合结果的时间戳含义；默认时间范围 |
| 专题 20 | 窗口划分、tz、fill |
| 专题 22 | 子查询实现"先算每表用量再求和" |
| 专题 24 | first/last 的引擎优化、聚合下推 |
| 专题 28 | CQ 降采样中选哪个函数 |
| 专题 30 | 累计型计数器的完整方案（归零、补传、跨日） |
| 专题 31 | 各写法的性能实测 |

---

## 4. 复习 checklist

- [ ] 能区分聚合、选择器、转换三类函数，并说出各自输出的时间戳
- [ ] 能说出无窗口 first/last 的引擎优化
- [ ] 能对比五种求用量写法在边界、归零、缺数据三种情况下的结果
- [ ] 能解释按窗口使用转换函数时，第一个窗口为什么没有输出
- [ ] 能说出 `non_negative_difference` 与 `difference` 的差别以及对用量的影响
- [ ] 能说出 integral 的边界问题
- [ ] 能说出聚合不能嵌套，以及替代办法

---

## 5. 诊断实践

| 现象 | 原因 | 处理 |
|---|---|---|
| 日用量总是比实际少一个上报间隔 | 用了 last-first 或 spread | 改用 `difference(last(raw))` 并多查一个窗口，或用 sum(diff) |
| 某天用量为负 | 计数器归零，用了 last-first 或 difference | 检查归零；改用 sum(diff) 或分段计算 |
| 某天用量异常偏大 | 用了 spread 且当天归零 | 同上 |
| 某天整天没有用量 | non_negative_difference 丢弃了负值 | 检查当天是否归零 |
| 第一天总是没有数据 | 转换函数第一个窗口没有前驱 | 查询范围前移一个窗口 |
| 缺数据后某个窗口用量突增 | 恢复时的跳变落入了这个窗口 | 正常现象；需要分摊时在应用层处理 |
| raw 与 sum(diff) 对不上 | 只重写了 raw 或只重写了 diff（专题 5） | 修订时两者一起写 |

本地复现（1.13.2，五种写法对比）：

```bash
curl -XPOST localhost:8086/query --data-urlencode "q=CREATE DATABASE q21"
python3 -c "
import datetime as d
t=int(d.datetime(2026,11,19,tzinfo=d.timezone.utc).timestamp()); raw=100.0
for i in range(192):
    if i==136: raw=0.0                                  # 11-20 10:00 归零
    print('energy,meter_id=e1 raw=%.2f %d' % (raw, t+i*900)); raw+=2.5" > /tmp/e1.lp
curl -s -XPOST "localhost:8086/write?db=q21&precision=s" --data-binary @/tmp/e1.lp
curl -s -G localhost:8086/query --data-urlencode db=q21 --data-urlencode \
 "q=SELECT last(raw)-first(raw), spread(raw) FROM energy WHERE time >= '2026-11-19T00:00:00Z' AND time < '2026-11-21T00:00:00Z' GROUP BY time(1d)"
curl -s -G localhost:8086/query --data-urlencode db=q21 --data-urlencode \
 "q=SELECT non_negative_difference(last(raw)), difference(last(raw)) FROM energy WHERE time >= '2026-11-18T00:00:00Z' AND time < '2026-11-21T00:00:00Z' GROUP BY time(1d)"
```
