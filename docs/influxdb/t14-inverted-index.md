# 为什么需要倒排索引：tag 过滤如何找到 series

> 专题 14 · 模块四 · ★ 核心必会 · 主线：S Q
> 地图位置：写入路径第 ③ 步"查索引，没见过的 series 就登记"；查询路径第 ③ 步"按 tag 条件找到 series"。专题 9 讲知道列名之后怎么读，本篇讲怎么知道要读哪些列。
> 依据：1.13.2 源码 `tsdb/index/inmem/meta.go`（`idsForExpr`、`seriesByTagKeyValue`）、`tsdb/store.go`；唯一与直觉相反的 `!=` 行为在云端 1.6.7 验证了一次。

## 一、核心概念

### 1.1 问题与朴素方案

查询给出的是 tag 条件，例如 `WHERE meter_id='m1'`，而读数据需要的是列名，例如 `meter,meter_id=m1#!~#kwh`。

朴素方案：把这个 measurement 下所有 series key 逐条拆开比较。1 万条 series 就比 1 万次，100 万条就比 100 万次，每次查询都要来一遍。

### 1.2 一步步推出倒排索引

| 步骤 | 输入 → 规则 → 输出 |
|---|---|
| 1 只有一个 tag | 3 条 series → 按 tag 值分组 → `m1 → {meter,meter_id=m1}` …；查询时直接按值取出 |
| 2 改存编号 | 完整 key 太长而且重复存很多次 → 给每条 series 分配 **series ID**（由每个库的 `_series` 分配，无法从 key 推出，必须单独记录） |
| 3 多个 tag | measurement → tag key → tag value → **有序的** series ID 集合 |
| 4 条件组合 | AND 求交集，OR 求并集；集合排好序后，用两个指针各走一遍就能算完 |

**倒排**：series key 记录的是"这条 series 有哪些 tag"，这是正向；索引记录的是"某个 tag 值被哪些 series 带着"，方向反过来，所以叫倒排。

```
measurement: meter
├── tag key: meter_id
│     ├── m1 → {1, 2, 3}
│     ├── m2 → {4, 5, 6}
│     └── m3 → {7, 8, 9}
└── tag key: phase
      ├── A  → {1, 4, 7}
      ├── B  → {2, 5, 8}
      └── C  → {3, 6, 9}

meter_id='m1' AND phase='A' → {1,2,3} ∩ {1,4,7} = {1}
meter_id='m1' OR  phase='A' → {1,2,3,4,7}
```

源码 `meta.go`：`seriesByTagKeyValue map[string]*tagKeyValue // map from tag key to value to sorted set of series ids`。

### 1.3 四种 tag 条件的处理（源码 `idsForExpr`）

| 条件 | 处理方式 | 代价 / 注意 |
|---|---|---|
| `tag = '值'` | 查表，取这个值的集合 | 最快 |
| `tag != '值'` | 全集减去这个值的集合 | **没有这个 tag 的 series 也会被选中** |
| `tag = ''` | 全集减去这个 tag key 下所有值的集合 | 用来找出"缺这个 tag"的 series |
| `tag =~ /re/` | 遍历这个 tag key 下的每个取值，逐一用正则匹配，再合并 | 代价与取值个数成正比 |

验证（4 条 series：m1+A、m1+B、m2+A、m4，其中 m4 没有 phase）：

```
WHERE phase != 'A'    → m1+B、m4
WHERE phase = ''      → m4
WHERE phase =~ /^A$/  → m1+A、m2+A
```

想要严格的"非 A"，应写 `phase = 'B' OR phase = 'C'` 或 `phase =~ /^(B|C)$/`。

### 1.4 field 条件

源码：遇到 field 条件时，"return all series IDs from this measurement and return the expression passed in, as the filter"。也就是返回全部 series，等数据从 Cache 和 TSM 中读出后再逐点比较。

### 1.5 为什么不能直接从查询条件拼出 series key（答疑）

series key 是 measurement 加上这条 series 的**全部** tag，而查询条件通常只给出其中一部分。

```
实际的 series：meter,meter_id=m1,phase=A / B / C ；meter,meter_id=m4
查询 meter_id='m1' → 拼出 meter,meter_id=m1 → 这个 key 根本不存在
                   → 正确答案是 phase=A、B、C 三条，查询前无法知道
```

即使查询写全了所有 tag：

- 也无法确认"tag 已经写全"：InfluxDB 是写入时定义结构，同一个 measurement 下各 series 的 tag 组合可以不同，还可能中途加过 tag；
- 读数据前仍然要确认这条 series 是否存在、series ID 是多少，这一步本身就是查表；
- `!=`、正则、`OR` 这类条件，只能在已有的 series 集合里筛选，无法拼出来。

### 1.6 tag 加 field 混用时，field 过滤的代价（答疑）

| 隐藏代价 | 原因 |
|---|---|
| field 条件**一个块也跳不过** | TSM 索引只记录每块的时间范围、偏移和大小，**不记录数值的最小值和最大值**（专题 9）；块里有没有满足条件的点，只有解压后才知道 |
| 条件里的 field 和查询的 field 不同时，要**多读一列** | 例如 `SELECT kwh WHERE voltage > 230`，voltage 这一列也要解压 |

| 情况 | field 过滤的额外代价 |
|---|---|
| tag 精确到少数几条 series，时间范围也窄 | 小，只是多了逐点比较 |
| 条件里的 field 和查询的 field 是同一个 | 不需要多读列 |
| tag 范围宽，或者时间范围长 | 大：命中的每条 series 的每个块都要解压 |
| 只有 field 条件 | 最大，相当于全表扫描 |

field 条件只决定**返回多少行**，不决定**要解压多少块**。

### 1.7 倒排是逻辑结构，inmem 和 tsi1 是两种实现（答疑）

```
              逻辑结构（两者相同）
     measurement → tag key → tag value → series ID 集合
                         │
           ┌─────────────┴──────────────┐
      inmem 实现                    tsi1 实现
   Go 哈希表 + 有序编号数组        磁盘文件：log file → index file（专题 16）
   （meta.go）                     series ID 集合用 roaring 位图存储
                                   （tsdb/series_set.go）
   每个库一份，所有 shard 共享      每个 shard 一份
   全部在内存，启动时重建           在磁盘上，通过 mmap 读取，不用重建
```

**roaring 位图**：一种压缩存储整数集合的结构，求交集、并集都很快。

inmem 的归属依据：`tsdb/store.go` 注释 "shared per-database indexes, only if using inmem"；`ShardIndex` 内嵌 `*Index // Shared reference to global database-wide index`。

查询时，在每个涉及的 shard 上：

```
索引查出满足 tag 条件的 series ID ∩ 该 shard 实际拥有的 series ID
  → series key → 拼上 field 得到列名 → 读 Cache 和 TSM
```

### 1.8 索引条目的来龙去脉

| | 说明 |
|---|---|
| 归属 | inmem：所在的库；tsi1：所在的 shard |
| 何时登记 | 写入时，series key 第一次出现 |
| 内容来源 | 从 series key 拆出 tag key、tag value；series ID 由库级 `_series` 分配 |
| 何时移除 | `DROP SERIES`；DELETE 后已经没有数据的 series；所在 shard 被删除 |
| 能否推出 | tag 部分能从 series key 推出（所以 inmem 可以重建）；series ID 不能推出，必须记录 |

### 1.9 示意图与串联图

```
SELECT kwh FROM meter WHERE meter_id='m1' AND phase='A'
        │
        ▼ 倒排索引
  meter_id=m1 → {1,2,3}      phase=A → {1,4,7}
        │  AND 求交集
        ▼
     {1}  ──series 登记簿──▶  meter,meter_id=m1,phase=A
        │  拼上 field
        ▼
  meter,meter_id=m1,phase=A#!~#kwh ──▶ Cache + TSM（专题 8、9）
```

```
查询条件
   ├─ tag 条件 ──▶ 倒排索引（AND 交集 / OR 并集 / != 全集减去 / 正则逐值匹配）
   ├─ field 条件 ─▶ 返回全部 series，读出数据后逐点比较（一个块也跳不过）
   ▼
series ID ∩ shard 自己的 series → series key → 列名 → Cache + TSM
代价 = 命中的列数 × 块数；tag 条件越精确，命中的列越少
```

## 二、易混淆 / 易错点

| 错误理解 | 正确理解 |
|---|---|
| 有了 tag 条件，就能直接拼出 series key | series key 包含全部 tag；查询通常只给出一部分，而且还需要确认存在、拿到 ID |
| `phase != 'A'` 等于"phase 是 B 或 C" | 等于"全部 series 去掉 phase=A 的"，没有 phase 的也会被选中 |
| 正则和 `=` 一样快 | 正则要遍历该 tag 的每个取值 |
| field 条件越严格，读的数据越少 | 只影响返回行数，不减少解压的块数 |
| `WHERE voltage > x` 不会额外读数据 | 如果查的不是 voltage，要多读 voltage 这一列 |
| 倒排索引是 inmem 或 tsi1 其中一种 | 倒排是逻辑结构，两种都是；区别在存放位置、划分方式和启动方式 |
| 索引里存的是 series key | 存的是 series ID，key 与 ID 的对应关系在 `_series` 中 |
| 每个 shard 都有自己的 inmem 索引 | inmem 每个库一份，shard 共享；tsi1 才是每个 shard 一份 |

## 三、与其他章节的关联

| 关联对象 | 关系 |
|---|---|
| 专题 2 | tag 建索引、field 不建索引的原因 |
| 专题 3 | series key 的组成；中途加 tag 会留下缺 tag 的 series，影响 `!=` 的结果 |
| 专题 6 | 需要筛选的信息应做成 tag |
| 专题 9 | TSM 索引不记录数值范围，所以 field 条件跳不过块；代价 = 列数 × 块数 |
| 专题 12 | DELETE 后修正索引 |
| 专题 15、16 | 同一个倒排结构的两种实现 |
| 专题 17 | 正则代价与 tag 取值数（基数）有关 |
| 专题 24、31 | 查询执行流程与代价实测 |
| MySQL | 类似二级索引：先查出主键集合，再回表；InfluxDB 先查出 series ID，再读列 |

## 四、诊断实践

| 现象 | 看哪里 | 判断与处置 |
|---|---|---|
| 条件查询很慢 | WHERE 中是否只有 field 条件 | 相当于全表扫描；加上 tag 条件缩小范围 |
| tag 正则过滤很慢 | `SHOW TAG VALUES CARDINALITY WITH KEY = ...` | 正则要逐个取值匹配；能用 `=` 就用 `=` |
| `!=` 统计结果偏大 | `WHERE tag = ''` 是否能查出缺 tag 的 series | `!=` 会把缺 tag 的 series 也选进去 |
| 加了 field 条件后反而更慢 | 条件里的 field 是否与查询的 field 不同 | 多读了一列 |

本地复现（1.13.2）：

```bash
docker exec influx113 influx -execute "CREATE DATABASE i14"
curl -s -XPOST "http://localhost:8086/write?db=i14" --data-binary "meter,meter_id=m1,phase=A kwh=1 1795593600000000000
meter,meter_id=m1,phase=B kwh=2 1795593600000000000
meter,meter_id=m2,phase=A kwh=3 1795593600000000000
meter,meter_id=m4 kwh=4 1795593600000000000"
docker exec influx113 influx -database i14 -execute "SELECT kwh, meter_id, phase FROM meter WHERE phase != 'A'"   # 预期包含 m4
docker exec influx113 influx -database i14 -execute "SELECT kwh, meter_id, phase FROM meter WHERE phase = ''"     # 预期只有 m4
```

## 五、复习 checklist

- [ ] 能说出为什么需要索引，以及朴素方案的代价
- [ ] 能从一个 tag 逐步推出三级结构，并解释为什么存 series ID、为什么要排序
- [ ] 能用集合运算算出 AND、OR 条件的结果
- [ ] 能说出 `=`、`!=`、`= ''`、正则四种条件的处理方式，以及 `!=` 的反直觉行为
- [ ] 能解释为什么不能直接从查询条件拼出 series key
- [ ] 能说出 tag 加 field 混用时 field 条件的两个隐藏代价
- [ ] 能说明倒排是逻辑结构，inmem 和 tsi1 是两种实现，以及它们的归属差别
