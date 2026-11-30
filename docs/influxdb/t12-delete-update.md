# 删除与更新：tombstone、覆盖写与代价

> 专题 12 · 模块三 · ★ 核心必会 · 主线：S O
> 地图位置：TSM 文件写完不改（专题 9），删除和修改只能另想办法；回答专题 5 的"覆盖写在存储层是追加"。直接关系到"重算 raw、覆盖历史"的做法。
> 依据：云端 1.6.7 实测；1.13.2 源码 `Engine.deleteSeriesRange`、`compact.go`、`cache.go`、`encoding.gen.go`；v1 官方文档 Manage your database。

## 一、核心概念

### 1.1 从"文件不能改"推出墓碑

- 朴素方案是立刻重写整个文件：为了删几千个点重写 14 MB，太贵，而且删除命令要等重写完成才能返回。
- 设计：**先标记，晚点再清理**。在受影响的文件旁边写一个 **tombstone（墓碑）** 文件；查询时按墓碑过滤；压实时丢弃被删的数据，墓碑随之删除。

### 1.2 DELETE 的四个步骤（源码 `deleteSeriesRange`）

```
① 每个含有这些 key 的 TSM 文件：写入墓碑（key + 时间范围）→ 生成 xxx.tombstone
② Cache.DeleteRange
③ WAL.DeleteRange（重启时删除操作也会被重放）
④ 修正索引：任何地方都已没有数据的 series，从索引中移除
```

实测（DELETE m1 在 00:00～06:00 的数据）：

```
删除后立刻：000000002-000000002.tombstone(111) + 000000002-000000002.tsm(14410264，没有变化)
            COUNT(kwh) of m1：5760 → 4320
20 秒后：   000000002-000000003.tsm(14376241)，墓碑消失
            日志 Beginning compaction tsm1_level=2 tsm1_strategy=level tsm1_files_n=1
```

### 1.3 删除后的重新压实是怎么触发的（答疑）

删除操作本身**不负责安排压实**。每个打开的 shard 都有压实调度器，每秒规划一次，冷热 shard 都一样。"文件带墓碑"是调度器的一个特殊条件，会绕过平时的门槛（1.13.2 `compact.go`）：

- `PlanLevel`：即使只有 1 个文件、凑不满 8 个或 4 个，只要带墓碑就会处理；
- `Plan`：文件没有变化时通常不再规划，但带墓碑除外；超过 2 GB 的大文件通常跳过，带墓碑时不跳过。

实测：在冷 shard `s6wide` 上（最后一次写入在 1 天前，full 冷却时间为默认的 4 小时）删除 m1 一小时的数据，**1 秒后**就开始压实，整个 14 MB 的文件被重写，只为删掉 960 个值。

```
删除 ──▶ 写墓碑（几毫秒）
调度器每秒检查 ──▶ 文件带墓碑 ──▶ 不用凑数量、不用等冷却、不跳过 2 GB 以上的文件
       ▼
重写整个文件（受 48 MB/s 限速）──▶ 墓碑消失
```

### 1.4 DELETE / DROP SERIES / DROP MEASUREMENT

| | 能限定时间吗 | 能只删某个 field 吗 | 对索引的影响 |
|---|---|---|---|
| `DELETE` | 能；不写时间条件时，默认删除 `time < now()` 的全部数据 | **不能**（官方："DELETE does not support fields in the WHERE clause"） | 不主动移除 series；但删完后已经没有数据的 series，会在第 ④ 步被移出索引 |
| `DROP SERIES` | 不能，删除全部时间的数据 | 不能 | 移出索引 |
| `DROP MEASUREMENT` | 不能 | 不能 | 整个 measurement 移出索引 |

实测：`DELETE ... WHERE meter_id='m3'`（不带时间条件）之后，`SHOW SERIES` 里 m3 也消失了；`DROP SERIES` m2 之后，series 总数从 100 变为 98。官方文档写的是"DELETE does not drop the series from the index"，实际行为以上面第 ④ 步为准（1.6.7 实测；1.13.2 源码逻辑相同，但未实测）。

### 1.5 覆盖写 = 追加

实测（把 m4 全天的 kwh 改成原值 +1000，只写 kwh）：

```
覆盖后立刻：kwh=2004.005（新值），voltage=228.1（保留）
快照后：    002-004.tsm(14086870，旧值仍在) + 004-001.tsm(32854，新值)
            m4 的 kwh：float_blocks_decoded=12（新旧各 6 块，读放大）
full 后：   004-002.tsm(14084907)，6 块，旧值被丢弃
```

### 1.6 跨文件乱序为什么不违背"顺序写"（答疑）

"顺序写"指的是磁盘 IO 方式：只在末尾追加，或者从头到尾写一个新文件。它不保证同一列的数据在所有文件之间整体按时间有序。

| 层面 | 是否保证有序 | 机制 |
|---|---|---|
| 块内 | 是 | 写块前排序、去重 |
| 文件内 | 是（key 有序，同一 key 的块按时间排列） | 一次写完 |
| 跨文件 | **否**：新文件的块可以和旧文件的块在时间上重叠 | 读的时候合并，压实时重新排序 |

源码依据：

- Cache 写入时只追加（`entry.add` 直接 `append`），读取或快照时调用 `deduplicate()`：排序，同一时间戳保留**最后写入**的值。
- 读取时多个文件按 `Values.Merge` 合并："If two values conflict with the same timestamp, b is used"（b 是较新的那份）。
- 压实时对重叠的块做归并排序，输出不重叠的有序块。

```
旧文件 002-004：m4#!~#kwh [00:00 ─── 块0..块5 ─── 16:00] 旧值
新文件 004-001：m4#!~#kwh [00:00 ─── 块0..块5 ─── 16:00] 新值   ← 物理上在后面，逻辑上覆盖整段
读：两份都读（12 块），按时间归并，冲突时取新值      压实后：6 块，只剩新值
```

### 1.7 修订一整天历史数据：直接覆盖 vs 先删后写（实测，100 块表全天，只重算 kwh）

| | A 直接覆盖 kwh | B 先 DELETE 整天，再写 kwh |
|---|---|---|
| 耗时 | 写入 0.78 秒 | DELETE 0.0087 秒 + 重写 0.76 秒 |
| 刚完成时的文件 | 旧文件 14.4 MB + 新文件 3.2 MB | DELETE 后：旧文件 + 1252 B 墓碑；重写后只剩新文件 3.2 MB（被墓碑完全覆盖的旧文件直接丢弃） |
| COUNT(voltage) | 576000（保留） | **空（全部丢失）** |
| 整理后 | 1 个文件，14.2 MB | 3.2 MB（只剩 kwh） |

| 情况 | 应该用 |
|---|---|
| 新旧时间戳完全相同，只改部分 field（如重算 raw 和 diff） | 直接覆盖，需要保持一致的几个 field 在同一次写入里一起写 |
| 旧数据有新数据中不存在的时间戳，或者时间戳精度不同 | 先 DELETE 这段时间再写；如果还有不打算重写的 field，要先导出再一起写回 |
| 想去掉某个 field 的值，其他 field 保留 | 导出 → DELETE → 去掉该 field 后写回 |

先删后写还有一个空窗期：DELETE 之后、重写完成之前，查询和 CQ 会看到缺数。

### 1.8 补报与删除的代价（答疑）

实测：往冷 shard 补报 m1 的 240 个新时间点（落在原有点之间）：

```
15 秒后：001-001.tsm(14410264) + 003-001.tsm(446)；m1 的块数 6 → 7
再等 30 秒：仍然 2 个文件（第 1 层只有 1 个文件，凑不满 8 个；shard 也还没冷却）
冷却后：full compaction，2 个文件 → 003-002.tsm(14413521)，整个 shard 重写
```

| | 删除 | 补报（新时间戳） |
|---|---|---|
| 操作当下 | 写墓碑，几毫秒 | 正常写入，开销与补报的数据量成正比 |
| 何时重写 | 约 1 秒后 | 第 1 层凑满 8 个文件时只合并新文件；整个 shard 要等冷却 4 小时后才重写 |
| 重写范围 | 含被删 key 的文件，通常等于整个 shard；被墓碑完全覆盖的文件直接丢弃 | 整个 shard |
| 等待期间的查询 | 按墓碑过滤，代价小 | 新旧文件重叠，有读放大 |
| 多次操作 | 每次都会很快重写一次 | 冷却窗口内的多次补报只重写一次；持续不断的补报会让 shard 一直不冷却 |

单次操作的最终代价差不多（约等于把整个 shard 重写一次）。规模估算：10 GB 的 shard，按 48 MB/s 的限速，每重写一次至少约 3.5 分钟。

**实践原则**：

1. 同一个 shard 的删除条件合并成一条 DELETE；不要不带时间条件删除，否则会重写所有 shard。
2. 同一个旧 shard 的补报一次写完。
3. 补报到当前仍在写入的 shard（比如 7 天一个 shard 时的本周 shard）几乎没有额外成本；真正昂贵的是修订已经冷却、做完 full compaction 的旧 shard。
4. 修订历史数据时按 shard（周）逐个处理，每个 shard 一次写完，并避开高峰时段。

### 1.9 墓碑的来龙去脉

| | 说明 |
|---|---|
| 归属 | 跟随某个 TSM 文件：`代号-序号.tombstone` |
| 创建 | 执行 DELETE / DROP SERIES 时，如果该文件中含有被删的 key |
| 内容 | key 加时间范围（1 个 key 6 小时：111 B；100 个 series 全天：1252 B） |
| 用途 | 查询时过滤；压实时丢弃数据 |
| 消失 | 所属文件被压实重写之后 |
| 为什么必须单独记录 | 文件不能修改，"已删除"这个信息无法从文件内容推出 |

### 1.10 示意图

**图 1：DELETE 的过程**

```
DELETE FROM meter_wide WHERE meter_id='m1' AND time in [00:00, 06:00)
   ├─①─▶ 002-002.tsm（不变） + 002-002.tombstone：{ m1#!~#kwh, m1#!~#voltage ... : [00:00, 06:00) }
   ├─②─▶ Cache：删除这段时间的数据
   ├─③─▶ WAL：追加删除记录
   └─④─▶ 索引：m1 还有其他数据 → 保留；一个点都不剩 → 移出
查询：按墓碑过滤        压实：带墓碑的文件立即重写 → 002-003.tsm，墓碑消失
```

**图 2：两种修订方式的时间线**

```
A 覆盖：   [旧数据] ──写入──▶ [新值可见，旧值仍在磁盘] ──压实──▶ [只剩新值]
          其他 field 一直可见           磁盘临时多出被重写那几列的大小

B 先删后写：[旧数据] ──DELETE──▶ [这段时间没有数据！] ──写入──▶ [只剩写入的 field]
                                  ↑ 空窗期                      没写的 field 全部丢失
```

### 1.11 串联图

```
文件不能改
  ├─ 删除 = 墓碑（+Cache、WAL、索引修正）→ 查询时过滤 → 调度器发现墓碑 → 立即重写文件
  └─ 修改 = 追加新值（Cache → 新文件）→ 跨文件重叠 → 读取时合并（新值优先）→ 压实时排序去重
代价：读放大（等待清理期间） + 写放大（整文件重写）
修订：时间戳相同只改值 → 覆盖；需要去掉多余的点 → DELETE（注意 field 全删和空窗期）
补报：当前 shard 便宜；冷 shard 要等冷却后整个重写一次
```

## 二、易混淆 / 易错点

| 错误理解 | 正确理解 |
|---|---|
| DELETE 后磁盘马上变小 | 先写墓碑，压实后才真正释放空间 |
| 删除很便宜，因为命令几毫秒就返回了 | 真正的代价是随后对整个文件的重写 |
| 冷 shard 上的删除要等 full compaction | 墓碑绕过所有门槛，约 1 秒后就重写 |
| DELETE 可以按 field 删除 | 不支持 field 条件，会删除所有 field |
| DELETE 一定不会移除 series | 删完后已经没有数据的 series 会被移出索引 |
| 覆盖写会修改旧文件 | 追加新文件，旧值压实前仍在磁盘上 |
| 跨文件乱序违背了"顺序写" | 顺序写指 IO 方式；跨文件重叠由读取合并和压实来处理 |
| 先删后写和覆盖写效果一样 | 先删后写会丢失没写的 field，还有空窗期 |
| 补报和删除一样，都会立刻触发重写 | 补报要等 shard 冷却后才整体重写 |
| 零散的小删除没关系 | 每次都会触发整文件重写，应合并成一条 |

## 三、与其他章节的关联

| 关联对象 | 关系 |
|---|---|
| 专题 3 | DELETE 之后没有数据的 series 被移出索引 |
| 专题 5 | 覆盖写的合并规则（并集，同名覆盖）；无法通过覆盖去掉 field |
| 专题 8 | 删除也写 WAL；修订历史数据时 Cache 内存会叠加 |
| 专题 9 | 文件写完不改；跨文件读取时合并 |
| 专题 11 | 墓碑触发压实；补报要等冷却后 full 重写；48 MB/s 限速 |
| 专题 28 | 先删后写的空窗期会影响 CQ |
| 专题 29、35 | 补传与历史修订的工程做法 |
| MySQL | B+ 树原地更新、删除（随机 IO）vs LSM 先标记再合并 |

## 四、诊断实践

| 现象 | 看哪里 | 判断与处置 |
|---|---|---|
| 删除后磁盘没有变小 | shard 目录里有没有 `.tombstone` | 还没压实，或者压实正在排队 |
| 删除后磁盘 IO 突然升高 | 日志 `Beginning compaction ... files_n=1` | 墓碑触发了整文件重写，正常现象；删除条件应合并成一条 |
| 修订后磁盘暂时变大 | 是否出现了新的第 1 层文件 | 覆盖写是追加，压实后会恢复 |
| 修订后某些 field 消失 | 是否用了先删后写，重写时又没带上所有 field | DELETE 会删除所有 field |
| 修订后出现重复数据 | 新旧时间戳的精度、tag 写法是否一致 | 不一致就不是覆盖，而是新增 |
| 修订期间报表缺数 | 是否处在 DELETE 与重写之间 | 空窗期 |
| 补报之后查询变慢，几小时后又恢复 | shard 文件数、`EXPLAIN ANALYZE` 块数 | 新旧文件重叠导致读放大，冷却后 full 重写即恢复 |

本地复现（1.13.2）：

```bash
docker run -d --name influx_dl -p 8090:8086 -e INFLUXDB_DATA_CACHE_SNAPSHOT_WRITE_COLD_DURATION=5s influxdb:1.13.2
sleep 5; docker exec influx_dl influx -execute "CREATE DATABASE d12"
for f in c11_*; do curl -s -o /dev/null -XPOST "http://localhost:8090/write?db=d12&precision=s" --data-binary @"$f"; done
sleep 30; docker exec influx_dl sh -c 'ls -l /var/lib/influxdb/data/d12/autogen/*/'
docker exec influx_dl influx -database d12 -execute "DELETE FROM meter_wide WHERE meter_id='m1' AND time >= '2026-11-25T00:00:00Z' AND time < '2026-11-25T06:00:00Z'"
docker exec influx_dl sh -c 'ls -l /var/lib/influxdb/data/d12/autogen/*/'          # 预期出现 .tombstone
sleep 20; docker exec influx_dl sh -c 'ls -l /var/lib/influxdb/data/d12/autogen/*/'
docker exec influx_dl influx -database d12 -execute "DELETE FROM meter_wide WHERE meter_id='m3'"
docker exec influx_dl influx -database d12 -execute "SHOW SERIES WHERE meter_id='m3'"
docker exec influx_dl influx -database d12 -execute "DELETE FROM meter_wide WHERE meter_id='m5'"
curl -s -XPOST "http://localhost:8090/write?db=d12" --data-binary 'meter_wide,meter_id=m5 kwh=1 1795536000000000000'
docker exec influx_dl influx -database d12 -execute "SELECT * FROM meter_wide WHERE meter_id='m5'"   # 预期只有 kwh
```

## 五、复习 checklist

- [ ] 能从"文件不能改"推出墓碑机制
- [ ] 能说出 DELETE 的四个步骤
- [ ] 能解释删除后为什么约 1 秒就重写，即使是冷 shard（墓碑绕过的三道门槛）
- [ ] 能比较 DELETE、DROP SERIES、DROP MEASUREMENT，知道 DELETE 不能按 field 删除
- [ ] 能描述覆盖写在 Cache、文件、读取、压实四个阶段分别发生了什么
- [ ] 能解释跨文件乱序与"顺序写"的关系，以及读取时合并、压实时排序的机制
- [ ] 能用实验数据说明直接覆盖与先删后写的差异，以及各自适用的情况
- [ ] 能比较补报与删除的代价，说出四条实践原则
