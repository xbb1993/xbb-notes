# 查询执行原理：从语句到结果

> 模块五 · 专题 24（★ 通用原理）｜版本基线 1.13.2｜实验：云端 1.6.7
> 依据：1.13.2 源码 `coordinator/statement_executor.go`、`coordinator/shard_mapper.go`（`MapShards`）、`query/compile.go`、`query/select.go`、`query/iterator.go`（`NewMergeIterator`、`NewSortedMergeIterator`、`Window`）、`query/functions.gen.go`（reducer 的 `Aggregated` 权重）、`tsdb/engine/tsm1/engine.go`（`CreateIterator`、`createCallIterator`、`createVarRefIterator`、`buildCursor`）、`tsdb/engine/tsm1/file_store.go`（`KeyCursor`）。
> 实验：EXPLAIN 与 EXPLAIN ANALYZE 的输出含义。

**主线位置**：把专题 4（shard）、9（TSM 块）、14～16（索引）、8（Cache）和专题 19～21（语言）串成一条完整的执行路径。专题 25 的保护参数和专题 31 的成本分析都建立在这条路径上。

---

## 1. 核心概念

### 1.1 一条查询的五个阶段

以 `SELECT mean(raw) FROM energy WHERE meter_id='e1' AND <两天> GROUP BY time(1h)` 为例：

```
① 解析与编译（query/compile.go）
   - 拆出时间范围：[11-19, 11-21)
   - 拆出剩余条件：meter_id::tag = 'e1'（tag 条件）/ field 条件
   - 展开 *、确定字段类型（读 measurement 的字段集合）
   - 检查 GROUP BY time 的窗口数（max-select-buckets，专题 25）
        ▼
② 选 shard（coordinator/shard_mapper.go MapShards）
   - 按 RP + 时间范围找出重叠的 shard group → 本地 shard 列表        ← 三问之"哪段时间"
        ▼
③ 每个 shard 内建迭代器（engine.CreateIterator）
   - 用索引按 tag 条件找 series，并按 GROUP BY 的 tag 分组（tag set） ← 三问之"哪些 series"
   - 每个 series × 每个需要的 field 建一个 cursor                    ← 三问之"哪些 field"
   - cursor = Cache 中的值 + TSM 文件中按时间定位的块（KeyCursor）
   - 有聚合函数时，在 shard 内先按窗口做部分聚合（call iterator）
        ▼
④ 跨 shard 合并（query/iterator.go）
   - 有聚合：合并各 shard 的部分结果，再做最终归约
   - 原始查询：按时间（或按 series 再按时间）归并排序
        ▼
⑤ 输出（emitter）：按 series 分组成行，JSON 分块返回给客户端
```

以上是 InfluxQL 的路径。Flux（`/api/v2/query`）不经过这套查询引擎，而是直接调用存储读取层（`services/storage`、`storage/reads`）：按 series 逐条、按 shard 逐个**惰性**打开游标，部分聚合（如单窗口的 `last`）还会把 shard 倒序排列、命中即停（专题 26、31）。同一个需求用两种语言写，代价可能不同。

### 1.2 阶段 ③ 的展开：cursor 是怎么读数据的

```
series key "energy,meter_id=e1,site=s1" + field "raw"
        ▼  TSM key = energy,meter_id=e1,site=s1#!~#raw
KeyCursor（file_store.go）
   ├─ 在每个 TSM 文件的索引中查这个 key 的块列表（每块有 minTime/maxTime，专题 9）
   ├─ 只挑出与查询时间范围重叠的块 → 解码（float_blocks_decoded 计数）
   ├─ 跨文件按时间合并，重叠时新文件优先（专题 12 的 Values.Merge）
   └─ 再与 Cache 中的值合并（Cache 优先）
```

field 条件（如 `kwh > 2900`）要为条件字段**再建一组 cursor**（EXPLAIN ANALYZE 中的 `cursors_cond`），读出后逐点判断。这就是 field 过滤跳不过块的原因（专题 14、19）。

### 1.3 聚合下推：为什么 mean 能分 shard 算

每个 shard 先在自己的数据上按窗口算出部分结果，再在阶段 ④ 合并。以 mean 为例，各 shard 不能简单地把平均值再平均，所以中间结果会带上"由多少个点聚合而来"的权重（源码 `functions.gen.go` 中 reducer 的 `Aggregated` 字段），最终按权重合并。

| 函数 | 能否在 shard 内部分计算 | 说明 |
|---|---|---|
| count、sum、min、max、first、last | 能 | 合并方式简单 |
| mean | 能 | 带点数权重合并 |
| median、percentile、mode、distinct 等 | 不能完全下推 | 需要把全部点或较多中间状态带到合并阶段，内存更大 |
| 原始查询（无聚合） | 无所谓下推 | 所有点都要返回，代价由点数决定 |

另一个优化（专题 21）：不带 GROUP BY time 的 `first()`/`last()`，每条 series 只读 1 个点。

### 1.4 代价模型：把五个阶段换算成"读了多少"

```
打开的 shard 数   = 时间范围覆盖的 shard group 数（× 每组 shard 数，单机为 1）
cursor 数         ≈ Σ每个 shard（命中的 series 数 × (选择的 field 数 + 条件中的 field 数)）
解码的块数         ≈ Σ每个 cursor（与时间范围重叠的块数）
内存               ∝ cursor 数（每个 cursor 有缓冲）+ 不能下推的中间状态 + 输出大小
```

由此推出"为什么某些查询会拖垮服务"：

| 写法 | 放大了哪一项 |
|---|---|
| 不写时间范围 | shard 数 → 所有 shard；块数 → 全部历史 |
| 只有 field 条件、没有 tag 条件 | series 数 → 时间范围内的全部 series |
| 高基数下宽泛的 tag 条件（如 `!=`、正则） | series 数 |
| `SELECT *`（宽表） | field 数 → 整张表的字段集合（device_data 4500 个） |
| 原始查询返回大量点 | 输出大小（全部点经过 JSON 编码） |
| median、percentile 等 | 不能下推的中间状态 |

### 1.5 EXPLAIN：执行前的计划

```
▶ EXPLAIN SELECT kwh FROM meter WHERE meter_id='m1' AND time < now()
      EXPRESSION: <nil>
      AUXILIARY FIELDS: kwh::float
      NUMBER OF SHARDS: 2
      NUMBER OF SERIES: 2
      CACHED VALUES: 8
      NUMBER OF FILES: 0
      NUMBER OF BLOCKS: 0
      SIZE OF BLOCKS: 0
```

| 行 | 含义 | 对应阶段 |
|---|---|---|
| EXPRESSION | 聚合表达式（原始查询为 nil） | ① |
| AUXILIARY FIELDS | 需要读的辅助字段及类型 | ① |
| NUMBER OF SHARDS | 打开的 shard 数 | ② |
| NUMBER OF SERIES | 命中的 series 数，**按 shard 累加**（同一条 series 在 2 个 shard 中算 2） | ③ |
| CACHED VALUES | 将从 Cache 中读的值数 | ③ |
| NUMBER OF FILES / BLOCKS / SIZE | 将读的 TSM 文件数、块数、字节数 | ③ |

EXPLAIN 不执行查询，只做规划，所以可以在生产环境中安全地用来估算代价。

### 1.6 EXPLAIN ANALYZE：真正执行后的统计

```
▶ EXPLAIN ANALYZE SELECT mean(raw) FROM energy WHERE meter_id='e1' AND <两天> GROUP BY time(1h)
└── select
    ├── execution_time: 165.302µs
    ├── planning_time: 172.299µs
    ├── total_time: 337.601µs
    └── build_cursor
        ├── statement: SELECT mean(raw::float) FROM q20.autogen.energy WHERE meter_id::tag = 'e1' GROUP BY time(1h)
        └── iterator_scanner
            ├── expr: mean(raw::float)
            └── create_iterator            ← 每个 shard 一个节点
                ├── cond: meter_id::tag = 'e1'
                ├── measurement: energy
                ├── shard_id: 73
                ├── cursors_ref: 1         ← 被选择的字段的 cursor 数
                ├── cursors_aux: 0         ← 辅助字段（原始查询、选择器附带列）
                ├── cursors_cond: 0        ← WHERE 中 field 条件所需的 cursor 数
                ├── float_blocks_decoded: 0
                ├── float_blocks_size_bytes: 0
                └── planning_time: 76.097µs
```

- `statement` 是编译后的语句：可以看到 `raw::float`、`meter_id::tag` 等类型已经确定，用来确认重名、类型是否按预期解析（专题 19）。
- 本例数据还在 Cache 中（重启后由 WAL 重放），所以块解码数为 0。数据落成 TSM 后，`*_blocks_decoded` 就是专题 9 中使用的指标。
- 定位慢查询时：`planning_time` 大 → 索引查找或 shard 多；`blocks_decoded` 大 → 时间范围或 series 太大；`cursors_cond` 不为 0 → 有 field 条件。

注意：EXPLAIN ANALYZE 会**真正执行**查询，在生产环境中对昂贵的查询使用时要小心。

### 1.7 串联图

```
SQL 文本
 ① compile：时间范围 | tag 条件 | field 条件 | 展开 * | 字段类型 | 窗口数检查
 ② MapShards：时间范围 → shard 列表                           ← 不写时间 = 全部 shard
 ③ 每个 shard：索引 → series（按 GROUP BY tag 分组）
             → 每个 series × field 一个 cursor（ref / aux / cond）
             → KeyCursor：TSM 索引定位重叠块 → 解码 → 跨文件合并 → 合并 Cache
             → shard 内部分聚合（mean 带权重；first/last 无窗口只读 1 点）
 ④ 跨 shard：合并部分聚合 → 最终结果；原始查询做归并排序
 ⑤ 输出：分组成行，JSON 分块
代价 ≈ shard 数 × series 数 × field 数 × 重叠块数（+ 不能下推的状态 + 输出大小）
观察：EXPLAIN（不执行，估算） / EXPLAIN ANALYZE（执行，逐 shard 统计）
```

---

## 2. 易混淆/易错点

| 错误理解 | 正确理解 |
|---|---|
| 查询先读出所有数据再过滤时间 | 先按时间选 shard，shard 内再按块的 min/max 时间跳过不相关的块 |
| tag 条件和 field 条件在同一个阶段处理 | tag 在 ③ 用索引筛 series；field 要额外建 cursor 读数据后逐点判断 |
| EXPLAIN 的 SERIES 是不同 series 的个数 | 按 shard 累加 |
| mean 是各 shard 的平均值再平均 | 带点数权重合并 |
| 所有聚合都能下推 | median、percentile 等需要更多中间状态 |
| EXPLAIN ANALYZE 只是"更详细的 EXPLAIN" | 会真正执行查询 |
| 块解码数为 0 说明没读数据 | 数据可能在 Cache 中（看 CACHED VALUES） |
| 查询慢一定是磁盘慢 | 先看 shard 数、series 数、field 数哪个被放大 |

---

## 3. 与其他章节的关联

| 章节 | 关联 |
|---|---|
| 专题 4 | 阶段 ② 按时间选 shard |
| 专题 8 | 阶段 ③ 合并 Cache |
| 专题 9 | 阶段 ③ 用 TSM 索引定位块、解码；`blocks_decoded` 指标 |
| 专题 12 | 跨文件合并时新数据优先；覆盖写后读的块变多 |
| 专题 14～16 | 阶段 ③ 用索引找 series；tag set 分组 |
| 专题 17 | 宽表、高基数如何放大 cursor 数 |
| 专题 19～21 | 语言层的写法如何落到各阶段 |
| 专题 25 | 各阶段的保护参数 |
| 专题 31 | 用这套代价模型解释各种查询的实测性能 |
| MySQL EXPLAIN | 都从"要读多少数据"估算代价；时序库多了 shard 和时间维度 |

---

## 4. 复习 checklist

- [ ] 能按五个阶段复述一条查询的执行过程，并标出三问分别在哪个阶段处理
- [ ] 能说出 cursor 如何合并 TSM 块与 Cache，以及 field 条件为什么需要额外的 cursor
- [ ] 能说出聚合下推的原理，以及哪些函数不能完全下推
- [ ] 能写出代价模型，并用它解释六种拖垮服务的写法
- [ ] 能逐行解释 EXPLAIN 的输出，并说出 SERIES 按 shard 累加
- [ ] 能用 EXPLAIN ANALYZE 的 planning_time、blocks_decoded、cursors_cond 定位慢在哪里

---

## 5. 诊断实践

| 现象 | 先看 | 判断 |
|---|---|---|
| 某个查询很慢 | `EXPLAIN` 的 SHARDS、SERIES、BLOCKS | 哪一项远超预期，就对应代价模型中的哪个放大因素 |
| SHARDS 很多 | 时间条件 | 补上时间范围 |
| SERIES 很多 | tag 条件、是否只有 field 条件 | 加 tag 条件；高基数时考虑 schema |
| 块数多但 series 不多 | 时间范围、是否覆盖写或补报（专题 12） | 缩小范围；等待压实 |
| planning_time 远大于 execution_time | 索引查找（正则、`!=`、高基数） | 收窄 tag 条件 |
| 内存冲高 | 原始查询的点数、median/percentile、宽表 `*` | 改为聚合、写明字段 |

本地复现（1.13.2）：

```bash
curl -s -G localhost:8086/query --data-urlencode db=q21 --data-urlencode \
 "q=EXPLAIN SELECT mean(raw) FROM energy WHERE time >= '2026-11-19T00:00:00Z' AND time < '2026-11-21T00:00:00Z' GROUP BY time(1h)"
curl -s -G localhost:8086/query --data-urlencode db=q21 --data-urlencode \
 "q=EXPLAIN ANALYZE SELECT mean(raw) FROM energy WHERE time >= '2026-11-19T00:00:00Z' AND time < '2026-11-21T00:00:00Z' GROUP BY time(1h)"
```
