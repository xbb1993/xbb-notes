# inmem 索引：结构、内存占用与启动时间

> 模块四 · 专题 15（★ 通用原理）｜版本基线 1.13.2｜实验：云端 1.6.7
> 依据：1.13.2 源码 `tsdb/index/inmem/inmem.go`、`meta.go`，`tsdb/engine/tsm1/engine.go`（`LoadMetadataIndex`），`tsdb/index.go`（`NewIndex`），`tsdb/store.go`；v1 官方配置文档。
> 实验只测文档里查不到的两个量：每条 series 占多少内存、重启重建要多久。

**主线位置**：写入 → **索引（目录卡）** → TSM。专题 14 讲了倒排索引的逻辑结构，本专题讲第一种实现：全部放在内存里。

---

## 1. 核心概念

### 1.1 问题：倒排索引放在哪里

最朴素的方案：**全部放在进程内存里，用 Go map 实现**。查询没有磁盘 IO，实现简单。但随之而来三个问题：

1. 它属于谁？每个 shard 一份还是每个库一份？
2. 进程重启后内存清空，内容从哪里来？
3. 它会占多少内存，有没有上限？

类比（沿用专题 1 的档案室）：inmem 相当于**目录卡只放在办公桌上，不存档**。每天开门前，管理员把所有卷宗翻一遍，重新抄出全部目录卡。

### 1.2 结构：从一条 series 开始

写入 `meter,site=s1,mid=m1 kwh=1`：

```
series key "meter,mid=m1,site=s1"（tag 已排序）
  ↓ ① 向 series 文件（_series，磁盘，持久）申请 ID → 1
  ↓ ② 登记到内存索引
Index（每个库一份）
├─ series: map[series key] → *series
│     "meter,mid=m1,site=s1" → {ID:1, Key, Tags:[mid=m1, site=s1], Measurement:→meter}
└─ measurements: map[名字] → *measurement
      "meter" → measurement
                ├─ seriesByID:          {1 → *series}
                └─ seriesByTagKeyValue:  tag key → tag value → series ID 集合
                      "mid"  → "m1" → {1}
                      "site" → "s1" → {1}
```

再写入 `meter,site=s1,mid=m2`（得到 ID 2）：

```
seriesByTagKeyValue
  "mid"  → "m1" → {1}
           "m2" → {2}        ← 新增 tag value 节点
  "site" → "s1" → {1, 2}     ← 在已有集合中加入 ID
```

ID 集合的源码实现（`tagKeyValueEntry`）有两种形态：`m map[uint64]struct{}` 用来判断成员，`a []uint64` 是按需生成的有序数组，用于求交集和并集（专题 14）。

### 1.3 归属：每个库一份，所有 shard 共享

```go
type ShardIndex struct {
    id uint64
    *Index                        // 整个库共享的那一份
    seriesIDSet *tsdb.SeriesIDSet // 本 shard 里出现过的 series ID
}
```

```
库 db（Index，只有一份：key、tag、倒排）
   ▲            ▲             ▲
ShardIndex   ShardIndex    ShardIndex
 shard 1      shard 2       shard 3
 {1,2}        {1,2}         {1,2,3}     ← 每个 shard 只保存"本 shard 有哪些 ID"（位图）
```

- **为什么共享**：同一块表在每周的 shard 里都会出现。如果每个 shard 都存一份 key 和 tag，52 个 shard 就要 52 倍内存。
- **代价**：共享索引无法回答"这条 series 在哪些 shard 里有数据"，所以每个 shard 还要一个 ID 位图。

### 1.4 四要素

| 要素 | inmem 索引 |
|---|---|
| 归属与生命周期 | 每个库一份，存在于进程内存。启动打开 shard 时创建；写入新 series 时增加；DELETE 或 shard 过期删除时移除；**进程退出即销毁，不落盘** |
| 数据来源 | ID 来自 series 文件（持久）；key 和 tag 在启动时从 TSM key 和 Cache 重建 |
| 操作主体与对象 | 写入路径拿 series key 去 `series` map 查找，不存在则新建（`CreateSeriesListIfNotExists`）；查询引擎拿 tag 条件去 `seriesByTagKeyValue` 取 ID 集合，再求交集或并集 |
| 与相邻结构的配合 | 索引：找哪些 series。TSM 索引：这些 series 的块在哪（专题 9）。series 文件：ID 的持久分配 |

### 1.5 内存：每条 series 约 KB 级，线性增长

同一条 series 的信息在内存里存了多份：`series` map 的键、`*series` 对象（Key、Tags、指针、锁）、`seriesByID` 的一项、每个 tag key 下 ID 集合的一项、每个 shard 位图中的一位，再加上 Go map 的桶、指针和对象头开销。所以每条 series 占用的不是几十字节（key 的长度），而是 KB 级。

**实验**（云端 1.6.7，key 形如 `meter,mid=m0001,site=s0001`，2 个 tag，1 个 field；每批写完后重启，测量重建后的内存）：

```
series 总数 100000   HeapInuse=275.8 MB   RssAnon: 369912 kB
series 总数 300000   HeapInuse=734.4 MB   RssAnon: 883152 kB
series 总数 600000   HeapInuse=1422.2 MB  RssAnon: 1560536 kB
```

| 区间 | 新增 series | 堆增量 | 每条 series |
|---|---|---|---|
| 10 万 → 30 万 | 20 万 | +458.6 MB | ≈2.3 KB |
| 30 万 → 60 万 | 30 万 | +687.8 MB | ≈2.3 KB |

- 两段斜率一致，内存**随 series 数线性增长**；RssAnon 的增量与堆增量吻合，说明增长来自索引本身。
- 局限：2.3 KB 是在"短 key、2 个 tag"条件下测得的。tag 越多、值越长，这个数越大；GC 回收前的峰值也更高。只能作为数量级参考。
- 换算：默认上限 100 万 series ≈ 2.3 GB 堆，还不含 Cache 和查询内存。

### 1.6 重启：遍历全部 TSM key 重建

内存清空后，记得"有哪些 series"的只剩 TSM 索引区的 key（`series key#!~#field`）和 WAL（重放后进入 Cache）。

```
Shard.Open
  └─ LoadMetadataIndex（engine.go）
       ├─ 使用 TSI 并且有 fields.idx → 跳过扫描      ← 只有 TSI 有这个捷径
       └─ inmem：
            FileStore.WalkKeys   遍历该 shard 所有 TSM 文件的全部 key
            Cache.ApplyEntryFn   遍历 Cache
            每个 key → addToIndexFromKey → 共享 Index
```

推论：遍历量 = Σ（每个 shard 的 TSM key 数），而 **key 数 = series 数 × field 数**，所以宽表和 shard 多都会成倍增加启动时间。

**实验**（日志 `Open store (end)` 的 `op_elapsed`）：

```
series 总数 100000  op_elapsed=716.412ms
series 总数 300000  op_elapsed=1546.662ms
series 总数 600000  op_elapsed=3323.995ms
（空库基线约 450–470ms）
```

扣除基线后约 0.25 s → 1.1 s → 2.9 s，大致线性、略高于线性（map 扩容和 GC 压力）。这只是 1 个 shard、1 个 field 的最小情况，生产环境要乘上 shard 数和 field 数。启动期间 `/ping` 已经能返回，但 shard 还没全部打开。

### 1.7 两道上限（只有 inmem 检查）

| 参数（默认值，官方文档已核实） | 计数单位 | 超限后 |
|---|---|---|
| `max-series-per-database = 1000000` | 每个库的 series 总数 | 新 series 被拒，已有 series 继续写入正常 |
| `max-values-per-tag = 100000` | 每个 measurement 下每个 tag key 的取值数 | 部分写入：坏行丢弃，好行写入 |

设置为 0 表示关闭。两项检查都只在 inmem 代码中（`inmem.go` 第 199 行、第 1214 行），tsi1 没有对应实现；官方文档也把它们列在 "In-memory (inmem) index settings" 下。

实验中意外触发了第二道上限（单个 tag 写入 60 万个取值，停在 10 万）：

```
HTTP/1.1 400 Bad Request
{"error":"partial write: max-values-per-tag limit exceeded (100000/100000): measurement=\"meter\" tag=\"meter_id\" value=\"mX999999\" dropped=1"}
```

改用两个 tag（site 取 1000 个值 × mid 取 600 个值）后，每个 tag 都不超限，series 数达到 60 万。**这说明 max-values-per-tag 限制的是单个 tag 的取值数，而不是 series 数。**

### 1.8 了解即可

- **HLL 草图**：`Index` 里的 `seriesSketch` 等字段用 HyperLogLog（用少量内存估算"不同元素个数"的概率算法）。`SHOW SERIES CARDINALITY`（不带 EXACT）读的就是它，返回估算值。详见专题 17。
- **dirty 与重建**：删除 series 后 `measurement.dirty` 被标记，tag 集合之后才重建以回收内存，所以删除后内存不会立刻下降。

### 1.9 索引类型由谁决定（课后追问）

**不是服务动态决策，也不是整个实例一次性设定，而是每个 shard 单独判断：**

- 配置 `[data] index-version`（默认 `inmem`，修改后需重启）**只决定新建 shard 的类型**。
- 已有的 shard 每次打开时，看自己目录下**有没有 `index/` 子目录**（tsi1 的索引文件就在这里，inmem 不落盘所以没有）：

```
打开 shard 7（data/db/autogen/7/）
   ├─ 存在 7/index/ → tsi1（不管配置是什么）       ← tsdb/index.go NewIndex
   └─ 不存在        → inmem（即使配置写的是 tsi1）  ← tsdb/store.go 加载 shard 时覆盖
```

这样设计的原因：索引必须和 shard 已有的磁盘内容一致。旧 shard 里根本没有 tsi1 的索引文件，不能因为改了配置就强行换类型。

时间线示例：

```
时间 →   第1周  第2周  第3周 │ 配置 inmem→tsi1 并重启 │ 第4周  第5周
shard      1      2      3   │                        │   4      5
索引     inmem  inmem  inmem │ 旧 shard 无 index/，    │ tsi1   tsi1
                             │ 仍然是 inmem           │（新建，按配置）
```

### 1.10 混合索引的成因不止改配置（课后追问）

凡是能让同一个库里"有的 shard 有 `index/`、有的没有"的操作，都会造成混合：

| # | 成因 | 机制 | 依据 |
|---|---|---|---|
| 1 | 改配置（包括间接修改：环境变量 `INFLUXDB_DATA_INDEX_VERSION`、换容器或换机器时配置不同） | 新 shard 用新类型，旧 shard 不变 | 源码 |
| 2 | 部分转换 | `buildtsi` 只转了部分 shard 或中途失败 | 由规则推出 |
| 3 | 备份恢复、拷贝 shard | 1.13.2 的 `CreateSnapshot` 只对 TSM 做快照（`// Generate a snapshot of the index.` 注释下面没有代码），备份不含 `index/`；恢复出的 shard 类型由目标实例当时的配置决定；离线拷贝没有 `index/` 时按 inmem 打开 | 源码推断，**未实测** |
| 4 | `index/` 目录丢失 | 配置为 tsi1 时 `index/` 被误删，下次启动静默按 inmem 打开 | 源码推断，**未实测** |

第 3、4 条计划在专题 18 中用本地 1.13.2 验证。

判断来源：新旧以某一天为界整齐分开，多半是改了配置；零散分布在中间某几周，多半是恢复或部分转换。

混合库为什么不支持删除（`ErrMultipleIndexTypes`）需要先了解 TSI 的结构，放在专题 18 讲。

### 1.11 适用边界

| 适合 inmem | 不适合 inmem |
|---|---|
| series 数在几十万以内、内存充足 | 百万级以上 series，或基数持续增长 |
| 能接受重启时扫描所有 TSM key | 重启时间敏感，同时 shard 多、field 多 |
| 需要两道上限作为保护 | — |

### 1.12 串联图

```
写入 meter,site=s1,mid=m1
   │
   ├─①检查上限（只有 inmem 检查）：库 series < 100 万？单个 tag 取值数 < 10 万？
   │        否 → 拒绝（400 部分写入 / 报错），已有 series 不受影响
   ├─②series 文件分配 ID（磁盘，持久）
   └─③登记到共享 Index（内存，每库一份）
          series map ──► measurement ──► tag key ──► tag value ──► ID 集合
          ShardIndex（每个 shard 一个 ID 位图）
                         │
查询 site='s1' ──► 取 ID 集合 ──► 求交集/并集 ──► TSM 索引定位块（专题 9）

代价：内存 ≈ series 数 × KB 级（实测约 2.3 KB/条），线性增长
重启：内存清空 ──► 每个 shard 遍历全部 TSM key 和 Cache ──► 重建（时间 ∝ series × field × shard）
类型：配置决定新 shard；已有 shard 看自己有没有 index/ 目录 → 同一个库可能混合
        ↓ 两个痛点
     专题 16 TSI：索引落盘、按需加载
```

---

## 2. 易混淆/易错点

| 错误理解 | 正确理解 |
|---|---|
| series ID 是 inmem 在内存里生成的，重启后会变 | ID 由磁盘上的 series 文件分配并持久化；inmem 只在内存里保存映射，重启后重建，ID 不变 |
| inmem 是每个 shard 一份 | 每个库一份、所有 shard 共享（`ShardIndex` 内嵌 `*Index`），每个 shard 只额外保存 ID 位图 |
| 每条 series 只占 key 长度那么多内存 | 同一条 series 在多个 map 里重复存放，实测约 2.3 KB/条（短 key、2 个 tag），只能作数量级参考 |
| 重启时间只与 series 数有关 | 遍历的是 TSM key = series × field，而且每个 shard 都要遍历一次 |
| `/ping` 返回 204 就说明启动完成 | shard 可能还在打开，以日志 `Open store (end)` 为准 |
| max-values-per-tag 限制的是 series 数 | 限制的是每个 measurement 下单个 tag key 的取值数；两个 tag 组合出的 60 万 series 不受影响 |
| 部分写入返回 400，整批都失败了 | 好行已经写入，只有坏行被丢弃；客户端要检查响应体 |
| 两道上限对所有 shard 都生效 | 只有 inmem 检查；混合库里 tsi1 shard 不受保护 |
| 改了 `index-version` 并重启，整个库就换成新索引 | 只影响之后新建的 shard，已有 shard 看自己有没有 `index/` 目录 |
| 混合索引只会因为改配置出现 | 部分转换、备份恢复、`index/` 丢失也会造成混合 |
| 删除 series 后内存马上下降 | dirty 标记之后才重建，可靠的观察方式是重启后再看 |

---

## 3. 与其他章节的关联

| 章节 | 关联 |
|---|---|
| 专题 1 全链路 | `_series` 文件、档案室类比中的"目录卡" |
| 专题 3 series | series key 的构成；TSM key 是 `series key#!~#field`，决定重建时的遍历量 |
| 专题 6 schema 设计 | 读数做 tag 等反模式直接放大基数，进而放大 inmem 内存 |
| 专题 8 WAL 与 Cache | 重建时也要遍历 Cache（WAL 重放结果） |
| 专题 9 TSM 文件 | 重建读取的是 TSM 索引区的 key；mmap 文件页属于 RssFile，索引属于 RssAnon |
| 专题 14 倒排索引 | 本专题是它的内存实现：tag value → ID 集合 |
| 专题 16 TSI | 解决 inmem 的两个痛点；TSI 有 `fields.idx` 时可跳过启动扫描 |
| 专题 17 高基数 | HLL 估算、基数度量与治理 |
| 专题 18 索引运维 | 混合索引的成因验证、`ErrMultipleIndexTypes`、buildtsi |
| Redis 内存模型 | 同样是内存随对象数线性增长、元数据开销远大于直觉；区别是 inmem 不落盘，靠重建恢复 |

---

## 4. 复习 checklist

- [ ] 能画出 `Index → measurement → tag key → tag value → ID 集合` 的结构，并说出 `ShardIndex` 多存了什么
- [ ] 能说出 inmem 的四要素：每库一份、启动时创建、退出即销毁、数据来源是 TSM key + Cache + series 文件
- [ ] 能解释为什么每条 series 占 KB 级内存，并说出实测值和它的适用边界
- [ ] 能说出重启重建遍历的对象，以及为什么宽表和 shard 多会放大启动时间
- [ ] 能说出两道上限的默认值、计数单位、超限行为，以及"只有 inmem 检查"
- [ ] 能解释索引类型的判定规则：配置决定新 shard，已有 shard 看 `index/` 目录
- [ ] 能列出混合索引的四类成因，并说出如何根据 shard 分布判断来源
- [ ] 能说出 inmem 的适用边界，以及它引出 TSI 的两个痛点

---

## 5. 诊断实践

| 现象 | 观察点 | 判断 |
|---|---|---|
| 进程内存持续上涨 | `/debug/vars` 的 `memstats.HeapInuse`；`/proc/<pid>/status` 的 `RssAnon`；`_internal` 库 `database` measurement 的 `numSeries` | numSeries 同步上涨 → 基数增长导致（专题 17 排查）；不同步 → 查 Cache、查询 |
| 重启很慢 | 日志 `Open store (end) op_elapsed`，以及每个 shard 的 `Opened shard ... duration` | 对照 shard 数 × field 数 × series 数；inmem shard 多是主要嫌疑 |
| 写入返回 400 `max-values-per-tag limit exceeded` | 错误信息中的 measurement、tag、value | 查是谁写入了异常 tag 值，不要直接调大上限 |
| 写入报 `max series per database exceeded` | 库的 series 数 | 同上；已有 series 不受影响，所以通常只是"新设备写不进去" |
| 想知道每个 shard 的索引类型 | 启动日志 `Opened shard ... index_version=...`；shard 目录下是否有 `index/`；当前 `index-version` 配置 | 配置决定以后，目录决定现在 |
| 删除后内存不降 | — | 正常现象，dirty 标记之后才重建；重启后再看 |

本地复现脚本（1.13.2 Docker，写入 30 万 series 后重启测量）：

```bash
docker run -d --name i15 -p 8086:8086 influxdb:1.13.2
sleep 5; curl -XPOST localhost:8086/query --data-urlencode "q=CREATE DATABASE i15b"
python3 -c "
for i in range(300000): print('meter,site=s%04d,mid=m%04d kwh=1 1795593600000000000' % (i%1000, i//1000))
" | split -l 50000 - /tmp/s15_
for f in /tmp/s15_*; do curl -s -XPOST "localhost:8086/write?db=i15b" --data-binary @$f; done
docker restart i15; sleep 15
docker logs i15 2>&1 | grep -E "Open store \(end\)|Opened shard"
curl -s localhost:8086/debug/vars | python3 -c "import json,sys;print(json.load(sys.stdin)['memstats']['HeapInuse']/1048576,'MB')"
```
