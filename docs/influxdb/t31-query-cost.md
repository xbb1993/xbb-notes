# 各类查询场景的性能成本：从底层看代价

> 模块六 · 专题 31（★ 兼顾）｜版本基线 1.13.2｜实验：云端 1.6.7（4 核云主机，8 GB 内存）
> 依据：专题 24 的执行路径与代价模型；1.13.2 源码 `tsdb/engine/tsm1/engine.go`（first/last 优化）；本专题全部结论以实测为准。
> 测试数据：200 块表 × 1 年 × 15 分钟（700.8 万个点，每点 raw + diff），7 天 shard 共 53 个，每个 shard 全量压实为 1 个 TSM 文件，共 119 MB；小时 RP 175 万行、日 RP 7.3 万行（52 周 shard，由 `last(raw)`、`sum(diff)` 降采样）。每条查询先预热一次，再取 5 次的中位数；`blocks` 是 EXPLAIN ANALYZE 中解码的块数。

**主线位置**：用专题 24 的代价模型逐个解释计量场景中常见查询的实测结果，并给出"直觉以为 vs 实际如何"。专题 27 的 RP 设计、专题 28 的降采样策略据此确定。

---

## 1. 核心概念

### 1.1 代价模型（回顾专题 24）

```
代价 ≈ 打开的 shard 数 × 每个 shard 中命中的 series 数 × (选择的 field + 条件中的 field)
       × 每个 cursor 解码的块数
     + 窗口与聚合的计算 + 输出的点数
```

一个影响本专题所有结果的关键事实：**块是解码的最小单位，一个块最多 1000 个点**（专题 9）。7 天 shard 中，每条 series 每个 field 只有 672 个点（7 × 96），所以**每个 shard 中每个 cursor 恰好是 1 个块**。下面的结果中 cursors 与 blocks 相等就是这个原因。

### 1.2 场景一：单块表的区间能耗

```
范围   写法                    耗时      shards  blocks  结果
1 天   last(raw)-first(raw)    0.8 ms    2       2       97.80
       last(raw) 单独          0.7 ms    1       1
       sum(diff)               0.6 ms    1       1       98.94
       rp_1h sum(usage)        0.7 ms    1       1       96.33
30 天  last-first              1.3 ms    12      12      2878.76
       sum(diff)               1.2 ms    6       6       2879.54
       rp_1h sum(usage)        0.9 ms    1       2       2876.45
       rp_1d sum(usage)        0.9 ms    1       1       2810.88
1 年   last-first              6.9 ms    106     106     35011.51
       last(raw) 单独          5.1 ms    53      53
       sum(diff)               8.6 ms    53      53      35012.88
       rp_1h sum(usage)        2.0 ms    2       10      34997.44
       rp_1d sum(usage)        1.1 ms    2       2       34926.93
```

逐项解读：

- **last-first 并不是"只读首尾两个块"**。`last(raw)` 单独一年要打开 53 个 shard、解码 53 个块；last-first 是两个选择器，要打开 106 个 shard 次。原因（源码）：first/last 的优化是"每个 shard 内每条 series 只取 1 个点"，但**每个 shard 都要建一次迭代器**，引擎并不知道最早的点一定在第一个 shard。
- 即便如此，last-first 仍然比 sum(diff) 稍快（6.9 vs 8.6 ms）：两者解码的块数相当，但 sum 要累加块里的每一个值。差距不大。
- **结果不同**：last-first 比 sum(diff) 少约一个间隔（专题 21 的边界问题）；rp_1d 的 30 天结果明显偏小（2810.88），因为查询范围 `now-30d` 没有对齐到日窗口边界，首尾两个不完整的日被整天排除或截断。**降采样数据只适合按窗口边界对齐的范围**。
- 单块表的区间能耗**无论哪种写法都在 10 ms 以内**，这个场景不需要优化。

### 1.3 场景二：200 块表各自的年能耗

```
写法                     耗时        shards  cursors  blocks
last-first ×200          774 ms      106     21200    21200
sum(diff) ×200          1096 ms      53      10600    10600
rp_1h sum(usage) ×200    216 ms      2       400      2000
rp_1d sum(usage) ×200     17 ms      2       400      400
```

- 表数 × 范围放大后，差距才显现：日 RP 比原始数据快约 **64 倍**，小时 RP 快约 5 倍。
- last-first 的块数是 sum(diff) 的两倍，但仍快约 30%：选择器每个块只取一个点，而 sum 要遍历全部 700 万个值。
- **报表类的"多表 × 长范围"查询应该走降采样 RP**，这是降采样的主要收益。

### 1.4 场景三：200 块表的最新读数

```
写法                                  耗时      shards  blocks
last(raw) 不写时间                     352 ms    53      10600
last(raw) WHERE time > now() - 1h       6 ms    1       200
last(raw) WHERE time > now() - 365d    359 ms    53      10600
ORDER BY time DESC LIMIT 1（1 小时）     6.5 ms  1       200
ORDER BY time DESC LIMIT 1（365 天）    350 ms   53      10600
```

- **直觉以为"取最新值只读最新的数据"，实际上不写时间范围时会打开全部 53 个 shard**，比限定 1 小时慢约 **60 倍**。
- `last()` 与 `ORDER BY time DESC LIMIT 1` 在同样的时间范围下代价几乎相同：决定代价的是时间范围，不是写法。

为什么 InfluxQL 的 `last()` 不是"从最新的 shard 往前找，找到就停"？看执行路径（1.6.6、1.13.2、2.10.1 源码一致）：

```
tsdb/shard.go  Shards.CreateIterator：
  for _, sh := range 时间范围覆盖的全部 shard {   ← 没有按时间排序后提前退出
      itr := sh.CreateIterator(...)               ← 每个 shard 内：last 改写为 Limit=1、降序，只取 1 个点
  }
  Merge(itrs) → last 归约                         ← 拿到每个 shard 的候选点，比较后取最新
```

shard 内的"只取 1 个点"优化减少的是每个 shard 读多少，不是读多少个 shard；合并阶段必须拿到每个 shard 的候选点才能比较，所以每个 shard 都要解码一个块。同一块表、只差时间范围的对比：

```
单表 last 限 3 天       0.8 ms    shards=2    blocks=2
单表 last 限 182 天     2.0 ms    shards=27   blocks=27
200 表 last 限 3 天     11.2 ms   shards=2    blocks=400
200 表 last 限 182 天   186.1 ms  shards=27   blocks=5400
```

单表查询的绝对差距只有 1 毫秒多，在应用层几乎感觉不到，容易得出"范围大小无所谓"的错觉；但 `blocks` 等于 shard 数，说明并没有提前停止。在生产中差距会被放大：shard 时长越短打开得越多（6 个月的范围，1 天 shard 约 180 个），旧 shard 的块不一定在页缓存中，每个 shard 还要各做一次 TSI 索引查找（专题 16），查询频率高时累积起来可观。用 `EXPLAIN` 比较两个时间范围的 `NUMBER OF SHARDS` / `NUMBER OF BLOCKS` 就能在生产上确认（EXPLAIN 不执行查询）。

**Flux 的 `|> last()` 走的是另一条路径，行为不同**（1.x 从 1.7 起需开启 `flux-enabled`；2.x 默认）。存储读取层 `services/storage/store.go` 的 `findShardIDs` 在 `last` 时把 shard group 按时间**倒序**排列，`storage/reads` 把单窗口的 `last` 实现为"降序游标 + 只取 1 个点"，多 shard 游标只有在当前 shard 读空时才打开下一个 shard，所以第一个有数据的 shard 命中后就停止，长短范围的代价基本相同。所以讨论 `last()` 的代价时要先分清是 InfluxQL 还是 Flux，而不是版本。Flux 侧的结论来自源码（1.13.2、2.10.1），云端 1.6.7 没有 Flux，未实测。

实践：InfluxQL 的最新读数查询**一定要限定时间范围**（例如最近一个上报周期的若干倍），离线超过这个范围的表计会查不到，这恰好可以作为"离线"的判断依据；还要加上 `time <= now()` 排除未来点（专题 19）。入库服务为了计算 diff 而查询"上一条读数"的场景，见专题 30 的 1.9 节。

### 1.5 场景四：单块表一年的曲线

```
写法                    耗时       blocks  返回行数
原始点                   38.7 ms   53      35040
GROUP BY time(15m)      103.3 ms   53      35041
GROUP BY time(1h)        38.0 ms   53      8761
GROUP BY time(1d)         7.5 ms   53      366
rp_1d 原始点              1.4 ms   2       365
```

- **直觉以为聚合总比原始点便宜，实际上窗口数接近点数时，聚合比原始点还慢**（15 分钟窗口 103 ms vs 原始点 39 ms）：每个窗口都有分配、计算的固定开销。
- 解码的块数都一样（53），差别全部来自窗口计算和输出行数。
- 实践：曲线的窗口应该按"屏幕像素"选，一般几百到一两千个点就够了（Grafana 的 `$__interval` 就是这样计算的）；长范围直接读降采样 RP。

### 1.6 场景五：过滤方式（30 天，count）

```
条件                        耗时     cursors  blocks  结果
tag =（1 表）                1.5 ms   6        6       2880
tag =~ /^m001$/              2.1 ms   6        6       2880
tag OR（2 表）               1.9 ms   12       12      5760
tag site=（10 表）            4.1 ms   60       60      28800
tag !=（199 表）              57.5 ms  1194     1194    573120
field raw > 1e9（结果为 0）   80.6 ms  2400     2400    空
无条件（200 表）              65.7 ms  1200     1200    576000
```

- 精确匹配的正则只比 `=` 慢一点（需要遍历该 tag 的取值做匹配，200 个取值时可以忽略；取值多时差距会变大，专题 14）。
- 代价随命中的 series 数线性增长：1 → 2 → 10 → 199 表，cursors 6 → 12 → 60 → 1194。
- **`!=` 看起来是"排除一块表"，实际上是"选中其余 199 块表"**。
- **field 条件比不加条件还慢**（80.6 vs 65.7 ms）：每条 series 要建两个 cursor（被选字段 + 条件字段，2400 vs 1200），而且全部读完才发现一个点都不满足。

### 1.7 场景六：冷数据与热数据

```
清空操作系统页缓存并重启后：
  sum(diff)×200 一年：第 1 次 1.20 s，第 2 次 1.04 s，第 3 次 1.15 s；RssFile 29 MB → 121 MB
  rp_1d ×200 一年：   第 1 次 0.023 s，第 2 次 0.016 s
```

- 本实验中冷热只差约 15%：数据只有 119 MB，云主机的虚拟磁盘很快，冷读的成本被掩盖。
- **这个结果不能外推**：生产数据量大、磁盘慢（尤其是机械盘、网络盘）时，冷读可能比热读慢一个数量级以上。判断方法是观察 RssFile（mmap 的页缓存，专题 9）与磁盘读 IO：查询期间磁盘读 IO 高、RssFile 不断增长，说明在读冷数据。
- 内存充足时，常查的数据会留在页缓存中；降采样 RP 体积小，更容易一直保持在内存里。

### 1.8 场景七：元数据查询（专题 17 实测，60 万 series）

- 不带子句的 `SHOW SERIES CARDINALITY` 42 ms；`SHOW TAG VALUES ... CARDINALITY`、`EXACT` 等 2～3 秒、峰值 RSS 增加 700～950 MB。
- 它们的代价由**基数**决定，与时间范围、数据量无关。

### 1.9 "直觉以为 vs 实际如何"汇总

| 场景 | 直觉以为 | 实际如何（实测） |
|---|---|---|
| 首尾 raw 相减 | 只读首尾两个块，最快 | 每个 shard 都要打开（一年 106 个 shard 次）；只比 sum(diff) 快约 20～30% |
| sum(diff) | 要解压区间内全部块，会很慢 | 单表一年 8.6 ms；只有多表 × 长范围时才显著 |
| 降采样 RP | 快一些 | 200 表 × 一年：日 RP 快约 64 倍；但范围必须对齐窗口，否则结果偏差 |
| 最新读数 last() | 只读最新数据 | 不写时间范围要打开全部 shard，慢约 60 倍 |
| last() vs ORDER BY DESC LIMIT 1 | last() 更快 | 时间范围相同时代价相同 |
| InfluxQL last() 查 3 天与查 6 个月 | 从最新 shard 往前找，命中即停，代价一样 | 范围内每个 shard 都打开（2 vs 27 个块）；只有 Flux 的 last() 才会命中即停 |
| 聚合 vs 原始点 | 聚合更便宜 | 窗口数接近点数时，聚合反而慢 2.7 倍 |
| `!=` 排除一个值 | 很便宜 | 等于选中其余全部 series |
| field 条件筛掉大部分数据 | 能减少读取 | 读取翻倍（多一个条件 cursor），比不加条件还慢 |
| 精确正则 vs `=` | 正则很慢 | 取值少时几乎相同 |
| 冷数据 | 一定慢很多 | 本环境只差 15%，取决于数据量与磁盘，生产需自测 |
| 长 shard vs 短 shard | 无关 | 52 周 shard：全年扫描快 25%，单表全年 last-first 快 5.7 倍（专题 27） |

### 1.10 对设计的影响

| 结论 | 设计决定 |
|---|---|
| 单表、近期查询本来就很快 | 不要为它们过度设计 |
| 多表 × 长范围是主要代价来源 | 报表走降采样 RP（专题 27、28）；降采样 RP 用长 shard |
| 降采样结果只在窗口对齐时准确 | 报表范围按日、小时边界对齐（本地时区，专题 20） |
| 时间范围决定打开多少 shard | 所有查询都写时间范围，包括"最新值"查询 |
| 窗口数决定聚合代价 | 曲线窗口按显示宽度选择 |
| field 条件不能减少读取 | 能用 tag 表达的过滤用 tag；报警阈值类的筛选在应用层或降采样数据上做 |
| raw 与 diff 的取舍 | 性能不是决定因素（差距在 30% 以内）；按正确性（专题 30）选择 |

### 1.11 串联图

```
代价 = shard 数 × series 数 × field 数 × 块数（+ 窗口计算 + 输出）
         │          │          │         └─ 7 天 shard：每 cursor 1 块（672 点 < 1000）
         │          │          └─ field 条件：每 series 多一个 cursor（比不加条件还慢）
         │          └─ tag =/正则/OR/site/!= ：cursor 1→2→10→199 线性增长
         └─ 时间范围：最新值不写时间 → 53 个 shard（×60）；first/last 也要每个 shard 打开
   ▼
单表近期：都 < 10 ms，无需优化
多表 × 长范围：原始 1096 ms → 小时 RP 216 ms → 日 RP 17 ms（范围需对齐窗口）
曲线：窗口数 ≈ 点数时聚合比原始点慢；按像素选窗口或读降采样 RP
冷热：取决于数据量与磁盘，本环境差 15%，生产需观察 RssFile 与读 IO
```

---

## 2. 易混淆/易错点

见 1.9 的对照表。另外两点：

| 错误理解 | 正确理解 |
|---|---|
| EXPLAIN ANALYZE 的 blocks 少，查询就一定快 | last-first 的块数是 sum(diff) 的两倍却更快；还要看每个块里处理多少个值 |
| 降采样 RP 的结果和原始数据一样准确 | 只有查询范围对齐窗口边界时一致；不对齐时首尾窗口整窗计入或排除 |

---

## 3. 与其他章节的关联

| 章节 | 关联 |
|---|---|
| 专题 9、10 | 块是解码单位，最多 1000 点 |
| 专题 14 | tag 过滤、正则、`!=` 的索引行为 |
| 专题 17 | 元数据查询的代价 |
| 专题 19 | 时间范围、未来点 |
| 专题 20 | 窗口对齐；降采样结果需要按窗口边界查询 |
| 专题 21 | 各写法的正确性差异 |
| 专题 24 | 代价模型与 EXPLAIN ANALYZE |
| 专题 25 | 用保护参数限制昂贵查询 |
| 专题 27、28 | 降采样 RP 与 shard 时长的设计 |
| 专题 30 | raw 与 diff 的取舍以正确性为主 |

---

## 4. 复习 checklist

- [ ] 能用代价模型解释"7 天 shard 中 cursors 等于 blocks"
- [ ] 能说出 last-first 为什么要打开所有 shard，以及它与 sum(diff) 的实测差距
- [ ] 能说出多表 × 长范围时降采样 RP 的收益，以及窗口对齐的前提
- [ ] 能解释最新读数查询为什么必须写时间范围
- [ ] 能解释窗口数接近点数时聚合为什么更慢
- [ ] 能比较五种过滤方式的代价，并解释 field 条件为什么比不加条件还慢
- [ ] 能说出冷热实验的局限，以及在生产中如何判断冷读

---

## 5. 诊断实践

| 现象 | 先看 | 处理 |
|---|---|---|
| 报表（多表 × 长范围）慢 | EXPLAIN 的 SHARDS × SERIES | 改读降采样 RP；范围对齐窗口 |
| 最新读数面板慢 | 是否写了时间范围 | 加 `time > now() - N AND time <= now()` |
| 曲线面板慢 | 窗口数与返回行数 | 增大窗口；长范围读降采样 RP |
| 带 field 条件的查询慢 | cursors_cond | 改用 tag 条件，或在应用层筛选 |
| 同一查询有时快有时慢 | RssFile、磁盘读 IO | 冷读；加内存或让常用查询走降采样 RP |
| 降采样结果与原始数据对不上 | 查询范围是否对齐窗口 | 对齐到小时、日边界 |

本地复现（1.13.2，造数据与基准；与云端相同的脚本）：

```bash
# 造数据：200 块表 × 1 年 × 15 分钟（约 700 万行，耗时数分钟）
curl -XPOST localhost:8086/query --data-urlencode "q=CREATE DATABASE perf"
python3 - <<'EOF' | split -l 96000 - /tmp/pf_
import random, time
end = int(time.time()) // 900 * 900; start = end - 365*86400; random.seed(1)
raw = [1000.0 + 10*m for m in range(200)]; t = start
while t <= end:
    for m in range(200):
        d = round(random.uniform(0.5, 1.5), 2); raw[m] = round(raw[m] + d, 2)
        print('energy,meter_id=m%03d,site=s%02d raw=%.2f,diff=%.2f %d' % (m, m % 20, raw[m], d, t))
    t += 900
EOF
for f in /tmp/pf_*; do curl -s -XPOST "localhost:8086/write?db=perf&precision=s" --data-binary @$f; done
# 对比：不写时间 vs 限定 1 小时的最新读数
for q in "SELECT last(raw) FROM energy GROUP BY meter_id" "SELECT last(raw) FROM energy WHERE time > now() - 1h GROUP BY meter_id"; do
  curl -s -o /dev/null -w "%{time_total}s  $q\n" -G localhost:8086/query --data-urlencode db=perf --data-urlencode "q=$q"; done
```
