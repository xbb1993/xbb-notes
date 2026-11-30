# TSI：series file、索引分区、log file 与 index file

> 模块四 · 专题 16（★ 通用原理）｜版本基线 1.13.2｜实验：云端 1.6.7
> 依据：1.13.2 源码 `tsdb/index/tsi1/`（`doc.go`、`partition.go`、`log_file.go`、`index_file.go`、`tag_block.go`、`index.go`）、`tsdb/series_file.go`、`series_partition.go`、`config.go`。
> 实验只测不确定的部分：同样 60 万 series 下 TSI 的实际内存、启动耗时和磁盘结构。

**主线位置**：写入 → **索引（目录卡）** → TSM。TSI 要解决 inmem 的两个痛点：内存随 series 数线性增长、重启要扫描所有 TSM key 重建（专题 15）。

交互动画：<a href="/xbb-notes/influxdb-t16-tsi.html" target="_blank">一个分区内的 log 压实、2 合 1 合并、墓碑与查询</a>

---

## 1. 核心概念

### 1.1 五个角色

| 角色 | 一句话 | 档案室类比 |
|---|---|---|
| series file（`_series`） | 库级，series key ↔ ID 的持久登记簿 | 总登记簿 |
| log file（`.tsl`） | 新 series 先追加写入的小日志，内存里有它的索引 | 当天新增的目录卡草稿 |
| index file（`.tsi`） | 由 log 压实而成的不可变、有序、带哈希索引的文件 | 装订好的目录册 |
| MANIFEST | 当前有效的文件及其顺序 | 目录册清单 |
| 分区（partition） | 每个 shard 的索引切成 8 份 | 8 个并排的目录柜 |

### 1.2 推导：为什么是 LSM 结构

- 目标：索引放在磁盘上，内存只保留常用部分；重启时直接打开文件，不再重建。
- 朴素方案：把 inmem 的 map 序列化成一个有序文件。缺陷是新 series 不断到来，在有序文件中间插入就要重写文件。
- 解决办法同 TSM（专题 8、11）：**先追加，再定期合并**。

```
TSM（存数据）： WAL（追加）+ Cache（内存）  ──快照──► TSM 文件（有序、不可变） ──compaction──► 更大的 TSM
TSI（存索引）： log file（追加 + 内存索引） ──压实──► index file（有序、不可变） ──合并──►      更高层 index file
```

### 1.3 log file

写入 `meter,site=s1,mid=m1`（第一次出现）：

```
① series file 分配 ID → 1
② 追加到当前分区的 L0-00000001.tsl：
     ┌──────────── LogEntry ────────────┐
     │ Flag（新增 series / 删除）         │
     │ Measurement: meter               │
     │ Key/Value: mid=m1                │
     │ Key/Value: site=s1               │
     │ Checksum                         │
     └──────────────────────────────────┘
③ 同时更新它在内存里的小索引（LogFile.mms）：
     meter → mid → m1 → {1}
           → site → s1 → {1}
```

| 要素 | log file |
|---|---|
| 归属与生命周期 | 每个 shard 的每个分区有一个活跃 log；超过阈值后转为只读，压实成 index file，完成后删除 |
| 数据来源 | 写入路径中首次出现的 series，以及删除操作留下的墓碑 |
| 操作主体与对象 | 写入时追加；查询时查它的内存小索引；重启时重放（校验和不对就截断） |
| 与相邻结构的配合 | 相当于索引层的"WAL + Cache"。**它与 TSM 的 WAL 是两回事**：后者记录数值，log 只记录出现了哪个 series |

log 越大，内存越多、重启越慢，越接近 inmem，所以要及时压实。

### 1.4 log 何时压实（`partition.go` `needsLogCompaction`）

```
log 大小 ≥ max-index-log-file-size（默认 1 MB）
或
log 非空，且最后修改时间早于 compact-full-write-cold-duration（默认 4 小时）
→ 只读 → 压实成 L1-*.tsi（编号与 log 相同）→ 新建 log
```

第二个条件借用 TSM 的冷却参数（`index.go` `WithMaximumLogFileAge(CompactFullWriteColdDuration)`）。

### 1.5 index file 结构

```
L1-00000002.tsi（不可变，通过 mmap 读取）
┌───────────────────────────────────────────────────────┐
│ Tag Block（每个 measurement 一个）                       │
│   tag value 列表（有序）+ 哈希索引                       │
│     site: s1 → series ID 集合 {1,2}（roaring 位图）      │
│     mid:  m1 → {1}   m2 → {2}                          │
│   tag key 列表（有序）+ 哈希索引                         │
├───────────────────────────────────────────────────────┤
│ Measurement Block                                      │
│   measurement 列表（有序）+ 哈希索引                     │
│     meter → {Tag Block 偏移、该表的 series ID 集合}       │
├───────────────────────────────────────────────────────┤
│ Series ID Set（本文件包含的 series）                     │
│ Tombstone Series ID Set（本文件标记删除的 series）        │
├───────────────────────────────────────────────────────┤
│ Trailer：各块的偏移与大小（定长，从文件末尾读）            │
└───────────────────────────────────────────────────────┘
```

查询 `site='s1'`：Trailer → Measurement Block（哈希查 meter）→ Tag Block（哈希查 site → s1）→ 读出 roaring 位图 `{1,2}`。全程在 mmap 的文件上做哈希查找，不需要整体读入内存。

**index file 不存 series key**，只存 ID 集合；key 的文本在 series file 里。所以 index file 很小。

### 1.6 合并与 MANIFEST

- 层级：L0（log）、L1～L7（index file）。
- 规则：同一层出现**相邻的 2 个**文件（`MaxIndexMergeCount = 2`）就合并成 1 个，放到下一层；L7 不再合并。
- MANIFEST 中每层的 `m`、`k` 是历史遗留的布隆过滤器参数，1.13.2 的压实函数接收了这两个参数但没有使用。
- **MANIFEST 记录文件及其顺序**：墓碑必须按时间顺序生效（新文件里的墓碑遮住旧文件里的同一个 ID）。每次文件集合变化都重写 MANIFEST；启动时不在 MANIFEST 中的文件会被删除。

```
合并示例（墓碑按新旧顺序生效）
  L1-06 {17,18,19,20}   +  L1-09 {21,22,23} 墓碑{13}
  ───────────────────────────────────────────────►  L2-11 {17..23} 墓碑{13}
  L2-11 的墓碑 {13} 继续遮住更旧的 L3-08 中的 13
```

### 1.7 分区

```
series key ──► xxhash(key) & 7 ──► 第 k 个分区（index.go 第 440 行）
shard 50/index/
  ├─ 0/  L0-*.tsl  L1-*.tsi ...  MANIFEST
  ├─ ...
  └─ 7/
```

- 原因：log file 每次访问都要加锁。分成 8 份后锁竞争降为约 1/8，压实也能 8 路并行。
- 代价：同一张表的 series 分散在 8 个分区，一次 tag 查询要查 8 遍再求并集。
- 分区数 `DefaultPartitionN = 8`，只能通过实验性环境变量 `INFLUXDB_EXP_TSI_PARTITIONS` 修改。

### 1.8 series file

| 要素 | series file（`<库>/_series/`） |
|---|---|
| 归属与生命周期 | 每个库一份，所有 shard 共享（inmem 和 tsi1 都使用）；随库创建和删除 |
| 数据来源 | 首次出现的 series key |
| 结构 | 8 个分区（`SeriesFilePartitionN = 8`，与 TSI 的分区无关）；每个分区 = segment（追加写入 key）+ 磁盘哈希索引（key → ID、ID → 偏移） |
| 关键细节 | 新条目先放在**内存 map** 里，每个分区累计到 **128K 条**（`DefaultSeriesPartitionCompactThreshold = 1 << 17`）后才压实进磁盘哈希索引 |

### 1.9 归属：TSI 是每个 shard 一份

| | inmem | TSI |
|---|---|---|
| 索引归属 | 每个库一份，所有 shard 共享 | **每个 shard 一份**（shard 目录下的 `index/`） |
| series file | 每个库一份 | 每个库一份 |
| shard 过期 | 要从共享索引中移除 series | 连同 `index/` 一起删除 |
| 查询代价 | 只查一份索引 | 跨 N 个 shard 要查 N 份索引 × 8 个分区 |

### 1.10 查询路径

```
查询 site='s1'（跨 shard 50、51）
  对每个 shard：
    对 8 个分区中的每一个：
      FileSet = MANIFEST 中的文件（新 → 旧：log, L1, L3 ...）
      每个文件：measurement → tag key → tag value → ID 集合
      按顺序合并：并集，再减去墓碑
    8 个分区结果求并集
  （series ID set cache：常用的 tag 条件结果会被缓存，series-id-set-cache-size 默认 100）
→ series ID 集合 → series file 查 key → TSM 索引定位块（专题 9）
```

1.13.2 新增了缓存自适应扩容参数 `series-id-set-cache-max-size`、`series-id-set-cache-target-hit-rate`，默认都是 0（关闭）。

### 1.11 实验（云端 1.6.7，60 万 series，2 个 tag）

**第一轮（默认 1 MB 阈值）**：

```
-- 分区 0 的文件：
  L0-00000001.tsl   817855 字节
  "files": ["L0-00000001.tsl"]
-- 8 个分区各自约 808K–820K
```

60 万 ÷ 8 ≈ 7.5 万条/分区，log 约 810 KB，没有达到 1 MB，所以**完全没有压实**，要等 4 小时冷却。推论：**默认配置下，最近不到 4 小时写入、每个分区不足 1 MB 的新 series，都只存在于 log 中（即内存中，重启要重放）。**

**第二轮（阈值调到 128 KB）**：

```
L0-00000009.tsl   69531
L1-00000006.tsi  121904
L3-00000008.tsi  391746
MANIFEST.files = ['L0-00000009.tsl', 'L1-00000006.tsi', 'L3-00000008.tsi']
index/ 总大小：4.5M；TSM 总大小：58M
```

没有 L2，因为两个 L2 已经合并成了 L3；MANIFEST 中 log 在最前（最新）；索引只有 TSM 的约 1/13。

**重启（强制 GC 后测量）**：

```
t16b 的 shard：index_version=tsi1 duration=69.490ms
GC 后 HeapInuse=126.3 MB
RssAnon: 169784 kB  RssFile: 51560 kB
```

| 指标 | inmem（专题 15） | TSI |
|---|---|---|
| 打开这个 shard 的耗时 | 约 2.9 s（扣除基线） | 69 ms |
| 堆内存 | 约 1.4 GB（未强制 GC） | 126 MB（强制 GC 后） |

两边的测量方式不完全相同，只比较数量级：启动快约 40 倍，内存少约 10 倍。

126 MB 的来源（pprof 抽样）：

```
55.0 MB  tsdb.(*SeriesIndex).execEntry+0x97
19.1 MB  tsdb.(*SeriesIndex).execEntry+0xb4
 0.1 MB  tsi1.(*Index).updateMeasurementSketches
```

大头是 **series file 的内存 map**（每个分区约 7.5 万条，没有达到 128K 的压实阈值），不是 TSI 本身。

**元数据查询与 tag 查询**：

```
执行 SHOW SERIES EXACT CARDINALITY 后
  GC 后 HeapInuse=124.5 MB    RssAnon: 1164928 kB
重启后只执行一次 tag 查询（site='s0001'）
  GC 后 HeapInuse=126.6 MB    RssFile: 111808 kB（重启后是 51560 kB）
```

- 全量元数据查询让 RSS 冲到 1.16 GB（临时内存，Go 不会立刻归还给操作系统），存活的堆不变。
- tag 查询几乎不增加堆，但 RssFile 增加了约 60 MB，这是 mmap 的文件页进入了页缓存。

### 1.12 局限与适用边界

- **适合**：高基数、series 持续增长、重启时间敏感。
- **代价**：
  1. 多一层需要压实的磁盘结构。
  2. 查询跨 shard × 8 个分区，冷查询要读磁盘。
  3. 没有 series 上限保护。
  4. 全量元数据查询仍需要大量临时内存。
- **默认参数的隐患**：1 MB 和 4 小时两个阈值，使新 shard 的大量新 series 停留在 log 中，所以新 shard 重启较慢、内存较高属于正常现象。

### 1.13 串联图

```
写入 meter,site=s1,mid=m1（新 series）
   │
   ├─① series file（库级，_series/）：key → ID=1
   │      新条目先进内存 map，每分区满 128K 条后压实进磁盘哈希索引
   │
   └─② xxhash(key) & 7 → shard 的第 k 个分区（index/k/）
          ▼
       log file L0-*.tsl：追加 LogEntry + 内存小索引          ← 索引层的 WAL+Cache
          │  ≥ 1 MB，或非空且冷却 4 小时
          ▼
       index file L1-*.tsi：Measurement Block → Tag Block → tag value → roaring ID 集合
          │  同层相邻 2 个                                    （不存 key；mmap 读取）
          ▼
       L2 → L3 → ... → L7       MANIFEST 记录文件及顺序（墓碑按时间生效）

查询：每个 shard × 8 个分区 × MANIFEST 中的每个文件 → 并集减墓碑 → ID → series file 查 key → TSM
启动：mmap index file + 重放小 log + 有 fields.idx 时跳过 TSM 扫描
代价：无 series 上限、跨 shard×分区查询、全量元数据查询仍需大量临时内存
```

---

## 2. 易混淆/易错点

| 错误理解 | 正确理解 |
|---|---|
| TSI 的 log file 就是 TSM 的 WAL | 两者同时存在：WAL 记录数值，`.tsl` 只记录新出现的 series 和墓碑 |
| TSI 的 L0～L7 与 TSM 文件名中的层级是一回事 | 各自独立：TSI 是同层相邻 2 合 1；TSM 是 L1 满 8 个、L2/L3 满 4 个合并 |
| series file 的 8 个分区就是 TSI 的 8 个分区 | 前者每个库一份，后者每个 shard 一份，只是数量恰好都是 8 |
| index file 里存着 series key | 只存 ID 集合（roaring 位图），key 在 series file 里 |
| TSI 不占内存 | log 的内存小索引、series file 未压实的条目都在内存中；查询还有临时内存和页缓存 |
| 写入后很快就会生成 `.tsi` | 默认要 log 达到 1 MB 或冷却 4 小时；实验中 60 万 series 仍全部停留在 log 中 |
| 删除 series 会修改旧的 index file | 不可变文件不会被修改，删除是在新文件里写墓碑，合并时才真正消除 |
| MANIFEST 只是文件列表，顺序无所谓 | 顺序决定墓碑能否正确遮住旧记录 |
| 用 TSI 也有 max-series 等上限 | 两道上限只有 inmem 检查 |
| TSI 的 shard 和 inmem 一样共享库级索引 | TSI 每个 shard 一份，查询跨多少个 shard 就查多少份 |

---

## 3. 与其他章节的关联

| 章节 | 关联 |
|---|---|
| 专题 1 全链路 | `_series` 目录、`index/` 目录第一次出现的位置 |
| 专题 8 WAL 与 Cache | log file 是索引层的"WAL + Cache"，结构思想相同 |
| 专题 9 TSM 文件 | index file 与 TSM 文件同为不可变、有序、mmap 读取、Trailer/Footer 定位 |
| 专题 11 Compaction | TSI 的 2 合 1 合并对应 TSM 的分层合并；log 冷却借用了 `compact-full-write-cold-duration` |
| 专题 12 删除与墓碑 | TSI 同样用墓碑表示删除，合并时消除 |
| 专题 14 倒排索引 | Tag Block 中 tag value → roaring 位图就是倒排索引的磁盘形态 |
| 专题 15 inmem | TSI 解决的两个痛点；索引类型判定规则（有 `index/` 即 tsi1） |
| 专题 17 高基数 | TSI 下基数膨胀的症状：索引文件、series file 变大、元数据查询变慢 |
| 专题 18 索引运维 | buildtsi 生成 `index/`、series file 压实、混合索引的删除限制 |
| MySQL B+ 树 | 原地更新的有序结构 vs LSM 追加加合并，写放大与读放大的取舍 |

---

## 4. 复习 checklist

- [ ] 能说出 TSI 五个角色各自的作用和归属（series file 库级；log、index file、MANIFEST、分区是 shard 级）
- [ ] 能从"有序文件中间插入代价高"推导出 log + index file + 合并的 LSM 结构
- [ ] 能说出 log 压实的两个触发条件及默认值，并解释实验中为什么没有压实
- [ ] 能画出 index file 的四部分结构，并说出查询 `site='s1'` 的读取路径
- [ ] 能说出合并规则（同层相邻 2 合 1、L1～L7），以及 MANIFEST 顺序为什么重要
- [ ] 能解释为什么要分 8 个分区，以及分区带来的查询代价
- [ ] 能说出 series file 的结构，以及 128K 内存阈值对内存的影响
- [ ] 能对比 inmem 与 TSI 的归属、启动耗时、内存的数量级
- [ ] 能说出 TSI 的局限：无上限保护、跨 shard × 分区查询、全量元数据查询仍昂贵

---

## 5. 诊断实践

| 现象 | 观察点 | 判断 |
|---|---|---|
| 想确认 shard 的索引类型 | 启动日志 `Opened shard ... index_version=`；shard 目录下是否有 `index/` | 有 `index/` 就是 tsi1 |
| 索引压实是否跟得上 | `index/<分区>/` 中 `.tsl` 和低层 `.tsi` 是否持续堆积；MANIFEST 的 `files` 长度 | 文件越多，每次查询要查的地方越多 |
| 新 shard 重启慢、刚启动时内存高 | `.tsl` 文件大小；series file 未压实的条目 | 默认 1 MB / 4 小时阈值下属于正常 |
| 内存高 | 分开看 RssAnon 与 RssFile；`/debug/pprof/heap?gc=1` 查存活堆来源 | 堆中大头是 `SeriesIndex` 说明是 series file 的内存 map |
| 元数据查询把内存冲高 | `SHOW SERIES`、`EXACT CARDINALITY` 等全量查询 | 临时内存，GC 后回落；需要从查询侧限制（专题 25） |
| 磁盘上出现不明 `.tsi` 文件 | 对照 MANIFEST | 不在 MANIFEST 中的文件会在启动时被删除 |

本地复现脚本（1.13.2 Docker，查看 TSI 目录结构和重启耗时）：

```bash
docker run -d --name t16 -p 8086:8086 \
  -e INFLUXDB_DATA_INDEX_VERSION=tsi1 -e INFLUXDB_DATA_MAX_INDEX_LOG_FILE_SIZE=128k \
  influxdb:1.13.2
sleep 5; curl -XPOST localhost:8086/query --data-urlencode "q=CREATE DATABASE t16b"
python3 -c "
for i in range(600000): print('meter,site=s%04d,mid=m%04d kwh=1 1795593600000000000' % (i%1000, i//1000))
" | split -l 50000 - /tmp/s16_
for f in /tmp/s16_*; do curl -s -XPOST "localhost:8086/write?db=t16b" --data-binary @$f; done
sleep 20
docker exec t16 sh -c 'ls -la /var/lib/influxdb/data/t16b/autogen/*/index/0; cat /var/lib/influxdb/data/t16b/autogen/*/index/0/MANIFEST'
docker restart t16; sleep 10
docker logs t16 2>&1 | grep -E "Opened shard.*t16b|Open store \(end\)"
```
