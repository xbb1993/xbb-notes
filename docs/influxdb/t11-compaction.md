# Snapshot 与 Compaction

> 专题 11 · 模块三 · ★ 核心必会 · 主线：S O
> 地图位置：写入路径第 ⑧ 步。把专题 8（Cache、WAL）和专题 9（TSM 文件）连起来：Cache 怎么变成文件，文件又怎么逐层合并。
> 依据：云端 1.6.7 实测 + 1.13.2 源码 `tsdb/engine/tsm1/engine.go`、`compact.go`、`tsdb/config.go`、`store.go`。
> 交互动画：<a href="/xbb-notes/influxdb-t11-compaction.html" target="_blank">一个 shard 内的快照与逐层压实</a>

## 一、核心概念

### 1.1 快照：Cache → 第 1 层文件

后台**每秒**检查一次（源码 `ShouldCompactCache`）：

```
Cache 为空                                                → 不做
Cache 大小 > cache-snapshot-memory-size（默认 25 MB）       → 做
距最后一次写入 > cache-snapshot-write-cold-duration（默认 10 分钟） → 做
```

快照的产物：一个新文件，代号 + 1、序号 = 1（第 1 层）。快照完成后，已关闭的 WAL 分段被删除，Cache 被释放（专题 8）。

### 1.2 为什么要压实

| 小文件堆积带来的问题 | 原因 |
|---|---|
| 读放大 | 一列数据分散在每个文件里，读的时候要逐个文件查找，再合并结果 |
| 块不满、压缩差 | 每次快照只包含一小段时间，块里的点远少于 1000 个 |
| 句柄和内存映射多 | 每个文件都要打开、映射 |

**压实**：把若干个文件读出来，合并、重新分块、重新压缩，写成一个更大的新文件，再删掉旧文件。代价是**写放大**：同一份数据被反复重写，消耗 CPU 和磁盘 IO。

LSM 类引擎的取舍：用后台的写放大，换前台写入快、读取不至于太慢。

### 1.3 分层规则（源码 `PlanLevel`、`level()`、`Compactor.compact`）

1. 文件名 `代号-序号.tsm`。每次快照代号 + 1。序号小于 4 时，序号就是层级；4 及以上都算第 4 层。
2. 按代号排序后，找"代号相邻、层级相同"的一组：第 1 层满 **8** 个、第 2 和第 3 层满 **4** 个，就合并。
3. 新文件的代号取这组里最大的代号，序号取该文件的序号 + 1，即升一层。
4. 调度器每秒规划一次（`tickPeriod = time.Second`）。

为什么要求代号相邻：代号越大越新，同一时间戳以新的为准，只合并相邻的一段，新旧顺序不会乱。（这是推断，源码没有说明原因；"8 个"和"4 个"这两个数字源码也没有说明原因。）

### 1.4 full compaction（源码 `Plan`）

```
距最后一次写入 > compact-full-write-cold-duration（默认 4 小时）且 代数 > 1
→ 合并全部文件（超过 2 GB、块已经满的文件跳过；MaxTSMFileSize = 2 GB）
```

有墓碑文件时也会触发合并（专题 12）。1.13.2 还有一级 optimize，配合 `aggressive-points-per-block`（默认 10000）对冷 shard 做深度压实；1.6.7 没有这个功能，未实测。

### 1.5 资源控制

| 参数 | 默认值 | 依据 |
|---|---|---|
| `max-concurrent-compactions` | 0 = CPU 核数的一半（最少 1，最多不超过核数） | 源码 `store.go`；云端 2 核，日志显示为 1 |
| `compact-throughput` / `compact-throughput-burst` | 48 MB/s | 源码 `config.go`；日志显示 `50331648` |

压实先写临时文件，写完再替换旧文件，所以过程中新旧文件同时存在，需要额外的磁盘空间。

### 1.6 实验（云端 1.6.7）

设置：快照阈值临时改为 1 MB，full 冷却时长改为 45 秒；按时间顺序写入 100 块表一天的宽表数据，每批 2 万行。

```
已写  9 批：L1=1 L2=1      ← 攒满 8 个 L1，合并成 000000008-000000002
已写 18 批：L1=2 L2=2
已写 27 批：L1=3 L2=3
停止写入：3 个 L2（代号 8、16、24）+ 4 个 L1（代号 25～28），共 28 次快照
日志：Beginning compaction tsm1_level=1 tsm1_strategy=level tsm1_files_n=8（3 次）

冷却后：000000028-000000002.tsm（7 个 → 1 个）
日志：Beginning compaction tsm1_strategy=full tsm1_files_n=7
m1 全天 kwh：压实前 float_blocks_decoded=10（32,839 B）→ 压实后 6（33,168 B）
```

- 每攒满 8 个 L1 文件就合并一次，代号和序号的变化与源码规则一致。
- full compaction 后，解压块数从 10 降到 6，读放大被消除。
- full 的产物名为 `028-002`，按命名规则算第 2 层。所以文件名中的层级只说明文件的来历，不代表它是否经过 full compaction。
- 日志中其他 `full files_n=2` 的记录来自同一实例上其他已冷却的库，与本实验无关。

### 1.7 示意图

**图 1：一个 shard 内的层级与流向**

```
写入 ─▶ Cache（+WAL） ──快照(25MB 或冷 10min)──▶ 第1层：…-001.tsm × n（小、多）
                                                     │ 相邻 8 个合 1
                                                     ▼
                                              第2层：…-002.tsm
                                                     │ 相邻 4 个合 1
                                                     ▼
                                              第3层：…-003.tsm
                                                     │ 相邻 4 个合 1
                                                     ▼
                                              第4层：序号 ≥4
          冷却 4h（无写入）───────────────────────▶ full：全部合并（>2GB 的跳过）
                                                     ▼
                                    （1.13.2）optimize：冷 shard 深度压实，块可到 10000 点
```

**图 2：一列数据在压实前后的分布**

```
压实前（7 个文件）                                  压实后（1 个文件）
文件 008-002  m1#!~#kwh：[块][块]                   028-002  m1#!~#kwh：
文件 016-002  m1#!~#kwh：[块][块]                            [1000][1000][1000][1000][1000][760]
文件 024-002  m1#!~#kwh：[块][块]
文件 025-001  m1#!~#kwh：[小块]
...                                        → 读这一列：查 7 个文件、解压 10 块  vs  查 1 个文件、解压 6 块
```

（左图中每个文件里的块数只是示意；实测只记录了总块数。）

**图 3：连锁反应**

```
写入速度高 / 磁盘慢
  ▼
快照频繁 → L1 小文件堆积 ─▶ 压实排队（并发数、48 MB/s 限速）
  │                          ▼
  │                  磁盘 IO 被压实占满
  ▼                          ▼
读一列要查很多文件       快照写盘变慢 → 正在快照的部分一直占着 Cache
（查询变慢）                         ▼
                      Cache 超限 → 500（专题 8）
```

### 1.8 与工作场景的关系

重写旧周的数据，会让一个早已完成 full compaction 的冷 shard 重新变热：先产生新的 L1 文件，冷却 4 小时后，再把原来的大文件和新文件一起重新做一次 full compaction。shard 越大，这次重新整理的代价越高。批量修订历史数据时，要预留磁盘 IO 和临时空间（专题 12、35）。

## 二、易混淆 / 易错点

| 错误理解 | 正确理解 |
|---|---|
| 快照只在 Cache 满了时发生 | 还有冷写入时长（默认 10 分钟）这个触发条件 |
| 压实只是为了省磁盘空间 | 也是为了消除读放大（文件数和块数都会减少） |
| 压实没有代价 | 写放大：反复重写，消耗 CPU、磁盘 IO 和临时空间 |
| 任意几个同层文件都可以合并 | 必须代号相邻，以保证新旧顺序 |
| 文件名里的层级就代表压实程度 | full compaction 的产物也可能显示为第 2 层 |
| full compaction 会定时执行 | 只有在 shard 冷却（默认 4 小时无写入）且代数 > 1 时才执行 |
| 压实并发越高越好 | 默认取核数的一半，并限速 48 MB/s，避免挤占查询和写入 |
| 冷 shard 永远不会再压实 | 一旦被重新写入（补传、修订），就会再次经历整个过程 |

## 三、与其他章节的关联

| 关联对象 | 关系 |
|---|---|
| 专题 8 | 快照释放 Cache、删除 WAL 分段；压实积压会导致 Cache 超限 |
| 专题 9 | 合并树的层级；块数与读放大 |
| 专题 10 | 块越满，压缩越好 |
| 专题 12 | 墓碑文件会触发压实，删除在压实时才真正生效 |
| 专题 13 | shard 的完整生命周期，以及 1.13.2 的 optimize |
| 专题 29、35 | 补传和修订让冷 shard 重新变热 |
| 专题 40、43 | 压实相关指标与故障诊断 |
| Redis | AOF 重写同样是把增量记录整理成紧凑文件，代价都是 CPU 和 IO |
| MySQL | B+ 树原地更新，不需要压实，但随机写更多 |

## 四、诊断实践

| 现象 | 看哪里 | 判断与处置 |
|---|---|---|
| shard 目录中有大量 `-000000001.tsm` | 按序号统计各层文件数 | 压实跟不上；检查并发数、限速、磁盘 |
| 查询变慢，但数据量没有明显变化 | 同一列的 `EXPLAIN ANALYZE` 块数，以及文件数 | 小文件堆积造成读放大 |
| 磁盘 IO 周期性打满 | 日志 `TSM compaction (start/end)` 中的 `strategy` 和时间点 | 正常的压实活动；full 发生在 shard 冷却之后 |
| 写入返回 500，Cache 超限 | 压实是否积压、磁盘是否繁忙 | 快照被拖慢 |
| 磁盘快满时压实报错 | 剩余空间与待合并文件的总大小 | 压实需要临时空间 |
| 修订历史数据几小时后 IO 升高 | 被修订的旧 shard 是否在做 full compaction | 冷 shard 被重新整理 |

本地复现（1.13.2）：

```bash
docker run -d --name influx_cp -p 8089:8086 \
  -e INFLUXDB_DATA_CACHE_SNAPSHOT_MEMORY_SIZE=1m \
  -e INFLUXDB_DATA_COMPACT_FULL_WRITE_COLD_DURATION=45s influxdb:1.13.2
sleep 5; docker exec influx_cp influx -execute "CREATE DATABASE c11"
sort -t' ' -k3,3n wide.lp > wide_sorted.lp; split -l 20000 wide_sorted.lp c11_
for f in c11_*; do curl -s -o /dev/null -XPOST "http://localhost:8089/write?db=c11&precision=s" --data-binary @"$f"; sleep 1.2; \
  docker exec influx_cp sh -c 'ls /var/lib/influxdb/data/c11/autogen/*/ | grep tsm | tr "\n" " "'; echo; done
docker exec influx_cp influx -database c11 -execute "EXPLAIN ANALYZE SELECT MEAN(kwh) FROM meter_wide WHERE meter_id='m1'" | grep blocks_decoded
sleep 90
docker exec influx_cp sh -c 'ls /var/lib/influxdb/data/c11/autogen/*/'
docker logs influx_cp 2>&1 | grep "Beginning compaction"
```

## 五、复习 checklist

- [ ] 能说出快照的两个触发条件，以及快照的产物和副作用
- [ ] 能说出小文件堆积带来的三个问题，以及压实的代价（写放大）
- [ ] 能根据文件名判断层级，背出 8 / 4 / 4 的合并规则和新文件的命名方式
- [ ] 能解释为什么只合并代号相邻的文件
- [ ] 能说出 full compaction 的触发条件和 2 GB 的跳过规则
- [ ] 能说出压实并发数和限速的默认值
- [ ] 能用实验数据说明压实前后的读放大差异（10 块 → 6 块）
- [ ] 能画出"写入快 / 磁盘慢 → 压实积压 → Cache 超限"的连锁关系
- [ ] 能说明修订历史数据为什么会让冷 shard 重新压实
