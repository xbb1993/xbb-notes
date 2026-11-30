# 高基数问题：成因、症状、度量与治理

> 模块四 · 专题 17（★ 实际应用）｜版本基线 1.13.2｜实验：云端 1.6.7
> 依据：1.13.2 源码 `tsdb/store.go`（`SeriesCardinality`、`DeleteShard`、统计项 `numSeries`）、`query/statement_rewriter.go`、`monitor/`；v1 官方文档：[InfluxQL reference](https://docs.influxdata.com/influxdb/v1/query_language/spec/)、[Influx Inspect](https://docs.influxdata.com/influxdb/v1/tools/influx_inspect/)、[Hardware sizing](https://docs.influxdata.com/influxdb/v1/guides/hardware_sizing/)、[Release notes](https://docs.influxdata.com/influxdb/v1/about_the_project/release-notes/)。
> 实验只测文档没写清的部分：各种基数查询的真实代价，以及宽表（key 数大、series 数小）的代价。

**主线位置**：写入的 tag 决定 series 数 → 影响索引（专题 15、16）→ 影响内存、启动、查询。

---

## 1. 核心概念

### 1.1 基数的定义

**基数（cardinality）**：集合中不同元素的个数。不加说明时指 **series 基数**，即一个库中 measurement + tag 组合的个数（索引层 series，专题 3）。

| 容易混淆 | 区分 |
|---|---|
| Cloud 文档中的基数含 field key | 1.x 的索引、`SHOW SERIES`、上限都不含 field |
| 基数 = 各 tag 取值数相乘 | 实际出现过的组合数，相乘只是上限 |
| 基数 = 点数 | 无关；一条 series 可以有十亿个点 |
| 基数 = key 数 | 存储层 key = series × field，是另一个维度（见 1.9） |

### 1.2 成因推导：从一块表开始

```
meter,meter_id=m1 kwh=100     → series: meter,meter_id=m1   基数 1
meter,meter_id=m1 kwh=101     → 同一条 series                基数 1
meter,meter_id=m2 kwh=50      → 新 series                    基数 2
```

规则：**一个从未出现过的 tag 组合 = 一条新 series。** 表号做 tag 是健康的，因为表的数量有界。

**加一个依附 tag**（一块表只属于一个站点）：

```
meter,meter_id=m1,site=s1     → series key 变成 meter,meter_id=m1,site=s1
```

- 如果**从第一个点起每个点都带 site**：每块表仍然只有一条 series，基数不变。
- 如果**中途才加上 site**，两种写法同时出现过：`meter,meter_id=m1` 与 `meter,meter_id=m1,site=s1` 是**两条不同的 series**（series key 按全部 tag 的完整字符串比较）。

| schema | 每块表的 series | 1 万块表 |
|---|---|---|
| 一直只有 meter_id | A | 1 万 |
| 一直是 meter_id + site | B | 1 万 |
| 中途从 A 改成 B | A 和 B | 2 万 |

结论：**依附 tag 不会让基数相乘，但两种写法共存时，基数会翻倍**，直到含有 A 的 shard 全部过期。共存期间，`WHERE meter_id='m1'` 会同时命中两条；`GROUP BY site` 时，A 会被归入 `site=''` 一组。

**加一个每个点都不同的 tag**：

```
meter,meter_id=m1,req_id=a7f3 kwh=100   → 新 series
meter,meter_id=m1,req_id=9c21 kwh=101   → 又一条新 series
```

1 万块表每 15 秒上报一次，一天就是约 5760 万条 series。

### 1.3 series 的寿命

源码 `Store.DeleteShard`：删除 shard 时，找出不存在于其他任何 shard 的 series，把它们从 series file（以及 inmem 索引）中删除。

```
一条 series 的寿命 ≈ 最后一次写入它的 shard 被过期删除为止
                   ≈ 最后一次写入 + shard 时长 + 保留时长
当前基数 ≈ 新 series 的产生速率 × series 的寿命
```

### 1.4 四类成因

| 类型 | 机制 | 计量场景中的例子 |
|---|---|---|
| ① 无界取值做 tag | 每个新值一条新 series | 请求 ID、时间戳、读数、报警文本 |
| ② 独立 tag 组合爆炸 | 相互独立的 tag 相乘 | 表号 × 费率 × 相别 × 型号都做成独立 tag |
| ③ 短寿命实体（churn） | 单个不多，但累积整个保留期 | 临时会话 ID、动态 IP、容器 ID、频繁变化的固件版本 |
| ④ 格式变体 | 本该相同的值写成不同 | 大小写、空格、`m01`/`m1`、中途增减 tag 导致两种写法共存 |

第 ③ 类最容易被忽视：每天新增 1000 条，保留 1 年后会累积到 36.5 万条。

### 1.5 症状

series 增多时，跟着变大的结构：

```
series 数 ↑
  ├─ series file（每库）：key 文本、哈希索引、未压实的内存 map
  ├─ inmem 索引（每库）：约 2.3 KB/条，全在堆上；重启时每个 shard 都要遍历全部 TSM key
  ├─ tsi1 索引（每 shard）：log 内存小索引、index file、合并
  ├─ TSM：key = series × field
  └─ 查询：每条命中的 series 至少一个迭代器
```

| 症状 | inmem | tsi1 |
|---|---|---|
| 内存 | 线性增长，最终 OOM | 常驻小，但元数据查询会瞬间冲高 |
| 写入 | 触发两道上限：400 部分写入 / max series 错误 | **没有上限保护** |
| 启动 | 越来越慢 | 基本不受影响 |
| 磁盘 | series file 变大 | series file、`index/` 变大，合并负载增加 |
| 查询 | 宽条件查询、`SHOW` 类查询变慢、内存冲高 | 同左 |

常见触发方式：Grafana 模板变量定期执行 `SHOW TAG VALUES`，基数高时打开 Dashboard 就会出现内存毛刺。

### 1.6 度量工具

| 工具 | 说明 | 依据 |
|---|---|---|
| `SHOW SERIES CARDINALITY`（不带子句） | **合并各 shard 的 series ID 位图后计数**，结果是精确值，列名却叫 "cardinality estimation" | 源码 `Store.SeriesCardinality`（1.6.6 与 1.13.2 相同） |
| `SHOW SERIES EXACT CARDINALITY` | 遍历全部 series key 计数 | 文档 |
| 带 `FROM`/`WHERE`/`GROUP BY`/`LIMIT` 的写法 | 文档说退回精确计数；1.13.2 只带 `FROM`/`WHERE` 时改写为 `count_hll(sum_hll(_seriesKey))`（1.11.7 起），仍要遍历 key | 文档 + 源码 |
| `SHOW MEASUREMENT CARDINALITY` | 便宜 | 实测 |
| `SHOW TAG VALUES [EXACT] CARDINALITY WITH KEY = "k"` | 找出取值最多的 tag | 文档 |
| `_internal` 库 `database` 表的 `numSeries` | 每 10 秒记录一次，保留 7 天，与 `SHOW SERIES CARDINALITY` 同源 | 源码 `store.go`、`monitor/` |
| `influx_inspect reporttsi` | 离线读取 TSI，按 shard、measurement 给出精确基数，可只看前 N 名 | 文档 |
| `influx_inspect report [-exact] [-detailed]` | 按 shard 给出 series 元数据报告 | 文档 |

**文档与源码不一致**：文档说不带 EXACT 的写法"用 sketch 估算"，但最常用的不带子句的写法实际是位图精确计数。时间过滤：`SHOW SERIES CARDINALITY` 的 WHERE 不支持 time；其他 CARDINALITY 命令只在 TSI 下支持时间过滤（文档）。

### 1.7 实验：基数查询的代价（云端 1.6.7，60 万 series，tsi1，每条查询前重启，测峰值 RSS）

```
SHOW SERIES CARDINALITY                         [[600000]]   42 ms   峰值 RSS 258 MB → 258 MB
SHOW SERIES EXACT CARDINALITY                   [[600000]] 3003 ms   峰值 RSS 261 MB → 1213 MB
SHOW SERIES CARDINALITY FROM meter              [[600000]] 2831 ms   峰值 RSS 258 MB → 1227 MB
SHOW MEASUREMENT CARDINALITY                    [[1]]        29 ms   峰值 RSS 260 MB → 260 MB
SHOW TAG KEY CARDINALITY                        [[2]]      2192 ms   峰值 RSS 257 MB → 976 MB
SHOW TAG VALUES CARDINALITY WITH KEY = "site"   [[1000]]   2701 ms   峰值 RSS 261 MB → 1051 MB
SHOW TAG VALUES CARDINALITY WITH KEY = "mid"    [[600]]    2349 ms   峰值 RSS 262 MB → 1041 MB
_internal: last(numSeries)=600000, last(numMeasurements)=1
```

- 只有两条便宜：不带子句的 `SHOW SERIES CARDINALITY` 和 `SHOW MEASUREMENT CARDINALITY`。前者结果与 EXACT 一致（本实验只有 1 个 shard；1.6.7 的 EXACT 按 shard 累加、不去重，多 shard 时会偏大，1.7.8 修复，见专题 18）。
- 其余全部要遍历 series：2～3 秒，峰值 RSS 增加约 700～950 MB，包括 `SHOW TAG KEY CARDINALITY`。
- 加了 `FROM` 后从 42 ms 变成 2831 ms，列名从 `cardinality estimation` 变成 `count`，说明执行路径换了。
- 代价随基数线性增长；几百万 series 时，一次元数据查询可能占用数 GB。
- 1.13.2 中带 `FROM` 的写法改用 HLL，内存可能不同，但仍需遍历 key（未实测）。

### 1.8 排查与治理

**排查步骤（从便宜到昂贵）**：

```
① 看趋势（便宜）
   SELECT max(numSeries) FROM _internal.monitor."database"
     WHERE time > now() - 7d GROUP BY time(1h), "database"
   → 哪个库在涨？跳升（新写入方）还是匀速增长（churn）？
② 定位 measurement（昂贵，低峰期执行）
   influx_inspect reporttsi -top 10（离线读文件）或逐个 SHOW SERIES EXACT CARDINALITY FROM <m>
③ 定位 tag（昂贵）
   SHOW TAG VALUES EXACT CARDINALITY FROM <m> WITH KEY = "<tag>"
   → 取值数接近 series 数的 tag 就是凶手
④ 看样本（便宜）
   SHOW TAG VALUES FROM <m> WITH KEY = "<tag>" LIMIT 20
```

**止血**：改写入方的 schema，把无界取值移到 field；inmem 有两道上限兜底，tsi1 没有，必须对 `numSeries` 增长速率设置告警。改 schema 不会让已有的 series 消失。

**清理已有的 series**：

| 办法 | 效果 | 代价与风险 |
|---|---|---|
| 等保留期到期 | 旧 shard 删除时，只在其中出现的 series 自动移除 | 最便宜，但慢 |
| `DROP SERIES` / `DELETE` | 立即从索引移除 | 墓碑与压实；**混合索引库中报 `ErrMultipleIndexTypes`** |
| `DROP MEASUREMENT` | 整表移除 | 同上 |
| 迁移到新库后删除旧库 | `SELECT INTO` 去掉高基数 tag；`DROP DATABASE` 连同 series file 一起删除 | 迁移 IO，应用要切换库名 |

删除 series 后，series file 不会自动缩小，需要压实（专题 18）。

**结构调整**：

| 办法 | 解决 | 不解决 |
|---|---|---|
| 高流转数据单独用短 RP | 缩短寿命，降低稳态基数 | 写入速率 |
| 拆库 | series file、inmem 索引、上限都按库计算，隔离影响 | 总量 |
| inmem 改用 TSI | 常驻内存、启动 | 元数据查询代价、磁盘；会失去上限保护 |
| 降采样时去掉高基数 tag | 长期存储的基数 | 原始 RP 的基数 |

**多大算高**：官方硬件指南按 unique series 给出单机配置（< 10 万：2～4 GB 内存；< 100 万：8～32 GB；> 100 万：32 GB 以上），超过 1000 万时单机可能无法支撑。这些只是粗略档位，**更有用的判断标准是增长曲线**：随设备数线性增长并趋于平稳是健康的，随时间持续增长或出现跳升就要排查。

### 1.9 宽表场景：series 少，但 key 多（课后追问）

场景：核心表 `device_data`，1 个 tag、约 2.5 万个取值，约 4500 个 field，每条 series 平均 100 多个 field。

```
索引层 series（measurement + tag）：2.5 万              ← 基数，影响索引
存储层 key（series key#!~#field）：2.5 万 × 100 ≈ 250 万（每个 shard）
                                                       ← 影响 TSM、启动扫描、查询
```

**模拟实验**（云端 1.6.7；45 类设备 × 每类 100 个 field = 4500 个 field；写两周 2 个 shard；dwA 为 inmem，dwB 为 tsi1）：

```
dwA：series=25000  field keys=4501
重启：
  index_version=inmem  dwA/52  duration=2504.759ms
  index_version=inmem  dwA/53  duration=2505.302ms
  index_version=tsi1   dwB/54  duration=300.566ms
  index_version=tsi1   dwB/55  duration=313.739ms
  GC 后 HeapInuse=79.0 MB
一台设备两周：
  SELECT f0100,f0101,f0102 ... → 12 ms；BLOCKS: 6
  SELECT * ...                 → 59 ms；BLOCKS: 200；返回 4502 列，第 1 行非空 102 列
```

- 只有 2.5 万 series 的 inmem shard 打开要 2.5 秒（专题 15 中 60 万 series × 1 field 约 2.9 秒）：**inmem 启动时间取决于 key 数，而不是 series 数**（`LoadMetadataIndex` 遍历每个 TSM key）。tsi1 有 `fields.idx` 可以跳过扫描，只需 0.3 秒。
- 堆只有 79 MB：25k series 对索引来说很小。
- `SELECT *` 按整个 measurement 的字段集合展开：读 200 个块，返回 4502 列，其中 4400 列为空。
- 实验中每个 key 每个 shard 只有 1 个点，TSM 中索引区占 65%；生产中每个 key 的点数多得多，比例会小很多，不能直接套用。

**风险排序**：

| # | 风险 | 严重程度 |
|---|---|---|
| 1 | inmem shard 的启动时间按每个 shard 的 key 数计算，所有 inmem shard 都要扫描（按 CPU 核数并行） | 取决于 inmem shard 的数量，看启动日志 |
| 2 | `SELECT *` 读取全部 field、返回 4500 列 | 高（如有程序或面板使用） |
| 3 | field 类型冲突：同名 field 在不同设备上写成不同类型，同一 shard 内后写入的点被整点拒绝（专题 2） | 中 |
| 4 | 设备数增长到 10 万时撞上 inmem 的 `max-values-per-tag`，新设备写入 inmem shard 被拒、写入 tsi1 shard 却成功 | 远期 |
| 5 | TSM 索引区按 key × 块计算，mmap 占用 RssFile，大 shard 压实更重 | 低到中 |
| — | 基数、series 上限、inmem 索引内存 | 无风险 |

**按设备类型拆表**（每张约 100 个 field）：能让 `SELECT *` 只展开约 100 列、把类型冲突限制在同类设备、使 `SHOW FIELD KEYS` 有意义；**不能**减少 key 总数，所以不改善 inmem 启动（要靠统一为 tsi1，专题 18）；需要迁移历史数据、改查询。

### 1.10 串联图

```
写入方 schema
   │  无界取值做 tag / 独立 tag 相乘 / 短寿命实体 / 格式变体（含 tag 增减导致的两种写法共存）
   ▼
新 series 产生速率 ──×── 寿命（≈ 最后写入 + shard 时长 + 保留时长；DeleteShard 清理）
   ▼
当前基数（_internal numSeries）            ← 另一维度：key 数 = series × field（宽表）
   ▼                                              ↓ inmem 启动扫描、SELECT *、TSM 索引
结构变大：series file │ inmem 堆 │ tsi1 log/index file │ TSM key │ 查询迭代器
   ▼
症状：inmem 内存、启动、上限 │ tsi1 无上限、磁盘 │ 元数据查询峰值约 1 GB / 60 万 series
   ▼
度量：便宜（SHOW SERIES CARDINALITY、numSeries）→ 昂贵（EXACT、TAG VALUES、reporttsi）
      趋势 → 库 → measurement → tag → 样本 → 写入方
   ▼
治理：止血（改 schema、告警）→ 清理（等过期 / DROP / 迁库）→ 结构（短 RP、拆库、TSI、降采样）
                                  ↑ 混合索引库中 DROP/DELETE 报错 → 专题 18
```

---

## 2. 易混淆/易错点

| 错误理解 | 正确理解 |
|---|---|
| 基数就是点数，或者是各 tag 取值数相乘 | 实际出现过的 measurement + tag 组合数 |
| `meter_id=m1` 与 `meter_id=m1,site=s1` 是同一块表，算一条 series | series key 按全部 tag 的完整字符串比较，是两条；两种写法共存时基数翻倍 |
| 依附 tag 在任何情况下都不增加基数 | 只有从一开始每个点都带上时才成立 |
| 改了 schema，高基数问题就解决了 | 已有的 series 要等相关 shard 过期或被删除才会消失 |
| `SHOW SERIES CARDINALITY` 是估算，不准 | 不带子句时是位图精确计数，而且很便宜；带子句后变成昂贵的路径 |
| `SHOW TAG KEY CARDINALITY` 这种小结果的查询很便宜 | 实测要遍历 series，峰值 RSS +700 MB |
| 换成 TSI 就没有基数问题了 | 常驻内存和启动改善了，但元数据查询代价、磁盘增长仍在，还失去了上限保护 |
| series 少就不会有性能问题 | 宽表的 key 数 = series × field，inmem 启动扫描与 key 数成正比 |
| `SELECT *` 只返回这台设备有的 field | 按整个 measurement 的字段集合展开，稀疏宽表下大量空列 |
| 删除 series 后磁盘马上缩小 | series file 需要压实；TSM 需要压实才能消除墓碑 |

---

## 3. 与其他章节的关联

| 章节 | 关联 |
|---|---|
| 专题 2 数据模型 | field 类型冲突会被整点拒绝，宽表多设备类型时风险更高 |
| 专题 3 series | series key 构成；中途加 tag 把历史拆成两条 series |
| 专题 4 RP 与 shard | series 寿命 = shard 时长 + 保留时长 |
| 专题 5 line protocol | 格式变体（大小写等）造成的意外 series |
| 专题 6 schema 设计 | tag 还是 field 的根本取舍；宽表与窄表 |
| 专题 12 删除 | DROP SERIES / DELETE 的墓碑与压实代价 |
| 专题 15 inmem | 内存 2.3 KB/条、两道上限、启动扫描 TSM key |
| 专题 16 TSI | 无上限保护；`fields.idx` 跳过启动扫描 |
| 专题 18 索引运维 | 混合索引库删除报错、buildtsi 统一、series file 压实 |
| 专题 25 查询保护 | 限制元数据查询与宽查询的手段 |
| 专题 40 自监控 | `_internal` 的 `numSeries` 等指标 |

---

## 4. 复习 checklist

- [ ] 能区分基数（series 数）、点数、key 数（series × field）
- [ ] 能判断 `meter_id=m1` 与 `meter_id=m1,site=s1` 是几条 series，并说出依附 tag 不增加基数的前提
- [ ] 能写出"当前基数 ≈ 产生速率 × 寿命"，并说出寿命由什么决定
- [ ] 能说出四类成因，并各举一个计量场景的例子
- [ ] 能按 inmem 和 tsi1 分别说出高基数的症状
- [ ] 能说出哪些基数查询便宜、哪些昂贵，以及 `SHOW SERIES CARDINALITY` 的真实实现
- [ ] 能按"趋势 → 库 → measurement → tag → 样本"的顺序排查
- [ ] 能比较四种清理办法，并说出混合索引库中删除的限制
- [ ] 能分析宽表场景的风险：inmem 启动、`SELECT *`、类型冲突、上限、TSM 索引

---

## 5. 诊断实践

| 现象 | 先看 | 再看 |
|---|---|---|
| 内存持续上涨 | `numSeries` 是否同步上涨 | inmem → 基数；tsi1 → series file 与 log |
| 内存周期性毛刺 | 有无 `SHOW TAG VALUES` 等元数据查询（Grafana 变量、定时任务） | 查询日志、慢查询（专题 25） |
| 写入 400 max-values-per-tag / max series 错误 | 错误信息中的 measurement、tag | 排查步骤 ③④ 找写入方 |
| `_series`、`index/` 持续变大 | `numSeries` 趋势 | 是否 churn，考虑短 RP |
| 重启很慢但 series 不多 | 启动日志中 inmem shard 的 `Opened shard ... duration` | 宽表 key 数大；统一为 tsi1 |
| 部分点写入失败，报类型冲突 | `SHOW FIELD KEYS FROM <m>` 中是否有同名不同类型的 field | 统一写入方的类型 |
| 删除报 `ErrMultipleIndexTypes` | 库内是否同时有 inmem 和 tsi1 shard | 专题 18 |

常用检查命令：

```bash
# 每个 shard 的索引类型与打开耗时
grep "Opened shard" influxd.log | grep "<库名>" | grep -oE 'index_version=\w+|duration=[^ ]+'
# 类型冲突：同名 field 出现两次
influx -database <库名> -execute 'SHOW FIELD KEYS FROM device_data' | awk '{print $1}' | sort | uniq -d
# 基数趋势
influx -execute 'SELECT max(numSeries) FROM _internal.monitor."database" WHERE time > now() - 7d GROUP BY time(1h), "database"'
```

本地复现脚本（1.13.2，比较基数查询代价；`t16b` 可用专题 16 的脚本生成）：

```bash
for q in "SHOW SERIES CARDINALITY" "SHOW SERIES EXACT CARDINALITY" \
         "SHOW SERIES CARDINALITY FROM meter" 'SHOW TAG VALUES CARDINALITY WITH KEY = "site"'; do
  s=$(date +%s%N)
  curl -s -G localhost:8086/query --data-urlencode "db=t16b" --data-urlencode "q=$q"; echo
  echo "$q : $(( ($(date +%s%N)-s)/1000000 )) ms"
  docker stats --no-stream --format "{{.MemUsage}}" t16
done
```
