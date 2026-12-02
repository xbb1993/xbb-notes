# 常见故障诊断

> 模块九 · 专题 43（★ 实际应用）｜版本基线 1.13.2｜实验：云端 1.6.7（新增：TSM 文件损坏；其余引用前面专题的实测）
> 依据：1.13.2 源码 `tsdb/engine/tsm1/file_store.go`（损坏文件改名为 `.bad`、`vm.max_map_count` 提示）、`tsdb/engine/tsm1/cache.go`（`cache-max-memory-size exceeded`）、`tsdb/index/inmem`（`max-series-per-database exceeded`、`max-values-per-tag limit exceeded`）、`coordinator/points_writer.go`（超出保留期丢点、`timeout`）、`cmd/influx_inspect`（诊断工具清单）；v1 官方文档 [Troubleshoot](https://docs.influxdata.com/influxdb/v1/troubleshooting/)。
> 实验：损坏的 TSM 文件在启动时如何处理；数据块内部损坏能否被查询发现。

**主线位置**：这是模块一～八的"反向索引"。前面每个专题从机制出发讲到现象，本专题从现象出发找回机制。专题 40 提供观测手段，本专题给出使用顺序。

---

## 1. 核心概念

### 1.1 问题：同一个现象，原因可能在任何一层

"写入超时"可能是磁盘慢、压实抢 IO、Cache 写满、某个大查询占满 CPU，甚至是入库服务自己的连接池。直接猜原因效率很低，需要一个固定的排查顺序。

### 1.2 通用排查顺序

```
① 界定范围
   哪类操作（写 / 查 / 全部）？哪个库、哪个客户端？从什么时候开始？
   这个时间点前后有什么变更（发布、配置、数据量、补传、新面板）？
② 主机层（专题 40 的主机指标）
   CPU、内存（含页缓存）、磁盘使用率、磁盘 IO 利用率与延迟、文件句柄
③ InfluxDB 层
   指标：写入失败/超时速率、Cache、压实队列、numSeries、堆内存、活跃查询
   日志：错误信息原文、慢查询、压实、启动时各 shard 的打开耗时
   现场：SHOW QUERIES、/debug/requests、/debug/pprof
④ 对到机制
   错误信息原文 → 源码/专题 → 根因 → 处置 → 预防
```

原则：**先保住服务，再找根因**。例如查询拖垮服务时，先 `KILL QUERY`，再分析是哪条语句。

### 1.3 写入失败：按错误信息原文定位

| 错误信息（关键片段） | 状态码 | 根因 | 处置 | 专题 |
|---|---|---|---|---|
| `partial write: field type conflict` | 400 | 同一 shard 内同名 field 类型不同 | 修正写入方类型；新 shard 才能换类型 | 2、32 |
| `partial write: max-series-per-database exceeded` | 400 | inmem 库的 series 数到达上限（默认 100 万） | 查高基数来源；临时调大；根本上改 schema 或换 TSI | 15、17 |
| `partial write: max-values-per-tag limit exceeded` | 400 | inmem 下某个 tag 的取值数到达上限（默认 10 万） | 同上 | 15、17 |
| `partial write: dropped N points outside retention policy` | 400 | 点的时间早于保留期（或超出 1.12.2+ 的 PAST/FUTURE LIMIT） | 检查时间戳与精度；补传太旧的数据写不进去 | 27、29 |
| `unable to parse` | 400 | 行协议语法错误 | 修正写入方 | 5 |
| `database not found` | 404 | 库名错误 | — | 32 |
| `retention policy not found` | 500 | rp 参数错误（注意是 500） | 修正参数，不要重试 | 32 |
| `cache-max-memory-size exceeded` | 500 | 单个 shard 的 Cache 超过上限 | 降低对同一 shard 的写入速率（集中回填时常见）；排查快照为何跟不上 | 8 |
| `timeout` | 500 | 写入 shard 超过 `write-timeout`（10 s） | 看磁盘 IO、压实；退避重试 | 32、33 |
| `Request Entity Too Large` | 413 | 请求体超过 25 MB | 减小批次 | 32 |
| `request throttled` | 503 | 开启了写入限流且排队满 | 调整限流或写入速率 | 32 |

数据落到 1970 年、或"写成功却查不到"，多半是没写 `precision` 或写进了非默认 RP（专题 5、27）。

### 1.4 内存暴涨与 OOM

```
内存涨了 → 先分清是哪一块
   runtime.HeapInUse 涨、database.numSeries 同步涨       → series 增长（inmem 索引，专题 15）
   HeapInUse 尖峰、与某些查询时间吻合                     → 大查询（专题 17、25）
   tsm1_cache.memBytes 多个 shard 同时偏高                → 补传写入很多旧 shard，Cache 叠加（专题 8、29）
   TSI 库内存高、重启后下降                               → log file 未压实（4 小时冷却前都在内存，专题 16）
   进程 RSS 不高但机器内存紧张                            → 页缓存（mmap 的 TSM），通常不是问题（专题 41）
确认：/debug/pprof/heap 看堆分配的调用栈
```

处置与预防：

| 原因 | 立即处置 | 预防 |
|---|---|---|
| series 增长 | 定位新增 series 的 measurement/tag（专题 17 的方法） | schema 治理；inmem 上限作为保险丝；迁 TSI |
| 大查询 | `KILL QUERY` | `max-select-series`、`query-timeout`、`max-concurrent-queries`（专题 25）；避免在大库上跑 `SHOW TAG VALUES`、EXACT 基数 |
| 补传叠加 Cache | 放慢补传，按 shard 时间段顺序补 | 补传限速（专题 29） |

### 1.5 查询拖垮服务

现象：CPU 或内存打满，所有查询变慢，写入也开始超时。

```
① SHOW QUERIES → 找到耗时最长、状态 running 的查询
② KILL QUERY <qid>
③ 分析语句（专题 31 的成本模型）：
   没有时间范围？范围内 shard 多？命中 series 多？SELECT * 加正则？元数据查询？
④ /debug/requests 找出来源客户端（Grafana 面板？报表任务？）
⑤ 加保护参数，并在源头改写查询
```

### 1.6 磁盘满

| 先看 | 常见原因 |
|---|---|
| 各库、各 RP 的 shard 大小（`influx_inspect report-disk`、`_internal.shard.diskBytes`） | `autogen` 保留期为无限，数据从未过期（专题 27） |
| 是否有大量 `.tsm.tmp` 文件 | 压实进行中或失败留下的临时文件；full compaction 需要相当于整个 shard 的临时空间 |
| WAL 目录大小 | Cache 快照失败，WAL 无法删除 |
| tombstone 文件 | 大量删除后尚未压实（专题 12） |

磁盘满之后，写入和压实都会失败。恢复时：

- 用 `DROP SHARD`、缩短 RP 保留期、`DROP MEASUREMENT` 等**数据库自身的命令**释放空间；
- **不要手工删除 data 目录下的文件**：元数据仍然认为 shard 存在，会导致启动或查询错误；
- 释放空间后观察压实是否恢复、临时文件是否被清理。

### 1.7 启动极慢

启动期间 `/ping` 可能已经返回 204，但 shard 还没全部打开（专题 15）。日志中每个 shard 有一行 `Opened shard ... duration=`，按耗时排序就能找到慢的原因：

| 原因 | 特征 | 处置 |
|---|---|---|
| inmem 重建索引 | 耗时与 TSM key 数（series × field）成正比；inmem shard 普遍慢 | 迁 TSI（专题 18） |
| WAL 回放 | 崩溃或强杀前写入很多、Cache 未快照；该 shard 的 WAL 很大 | 正常关闭服务；避免 Cache 长时间不快照 |
| TSI log 回放 | log file 大（未达 1 MB 也未冷却 4 小时） | 正常现象，量大时考虑调低 `max-index-log-file-size` |
| series file 压实 | 开启了 `compact-series-file`（1.11.7+） | 只在需要时开启 |
| shard 数量多 | 小 shard 时长、保留期长 → shard 成千上万 | 调整 shard 时长（专题 27） |

### 1.8 压实积压与文件数暴涨

现象：`tsm1_engine` 的压实队列持续增长；`tsm1_filestore.numFiles` 不下降；查询变慢（要合并的文件多）；磁盘 IO 一直很高。

| 原因 | 判断 | 处置 |
|---|---|---|
| 写入跨很多 shard（补传旧数据） | 很多冷 shard 同时有压实 | 按时间顺序补传，限速（专题 29） |
| 乱序写入同一 shard | 同一 shard 反复 level 1 压实 | 入库前排序（专题 33） |
| 磁盘 IO 不足 | IO 利用率接近 100% | SSD；调整 `compact-throughput`；错峰 |
| 压实失败 | `*CompactionErr` 增长，日志有错误 | 看具体错误：磁盘满、文件损坏 |
| 冷 shard 无法完全压实 | 文件数停在多个、块未满 | 1.12.2+ 的 `aggressive-points-per-block` |

### 1.9 文件损坏

**实验（云端 1.6.7）：两种损坏，两种结果**

```
损坏方式 1：截断一个 TSM 文件的末尾（文件头或索引读不出来）
  第一次重启：
    lvl=error msg="Cannot read corrupt tsm file, renaming" ... path=.../11/000000001-000000001.tsm
    lvl=info  msg="Failed to open shard" ... db_shard_id=11
    目录：000000001-000000001.tsm.bad          ← 被改名
  第二次重启：shard 11 正常打开（.bad 文件不再加载，其中的数据丢失）

损坏方式 2：在一个 TSM 文件中间（数据块内部）写入 64 个随机字节
  启动正常，没有任何错误
  SELECT max(v), min(v) ... → 7.17e+218, -7.48e+171     ← 返回了错误数据，查询不报错
```

由此推出两点：

1. 文件头、索引损坏时，InfluxDB 会把文件改名为 `.bad`，**当次启动该 shard 打开失败**，下次启动时不带这个文件打开（1.13.2 源码 `file_store.go` 与 1.6.6 行为一致）。`.bad` 文件里的数据就此不可见；
2. 数据块内部损坏时，**查询路径不校验块的 CRC 校验和**，会静默返回错误的值。只有 `influx_inspect verify`（逐块校验 CRC32）能发现。

处置流程：

```
① 日志中找 "Cannot read corrupt tsm file" / "Failed to open shard"
② influx_inspect verify -dir /var/lib/influxdb   逐块校验（离线执行更稳妥）
   influx_inspect verify-seriesfile               检查 series 文件
   influx_inspect verify-tombstone                检查 tombstone 文件
③ 把损坏文件移出 data 目录（保留，不要删除）
④ 从备份恢复该 shard 对应时间段：restore -shard 到临时库 → SELECT INTO（专题 39）
```

**另一种"打不开"**：1.13.2 源码中，如果 mmap 失败的原因是内存映射数量不够，日志会写 `system limit for vm.max_map_count may be too low`，文件**不会**被改名，shard 打开失败。每个 TSM 文件至少占一个映射，shard 多、文件多时可能超过 Linux 默认值 65530。处置：调大 `vm.max_map_count`（例如 262144）后重启。

### 1.10 文件句柄耗尽

现象：日志出现 `too many open files`，写入或查询随机失败。每个 shard 的 TSM 文件、WAL 段、TSI 文件、网络连接都占句柄。处置：systemd 服务配置 `LimitNOFILE`（如 65536 以上）；减少 shard 数量。

### 1.11 "数据不对"类问题

| 现象 | 常见原因 | 专题 |
|---|---|---|
| 数据在 1970 年 | 没写 `precision` | 5 |
| 写成功却查不到 | 写进了非默认 RP，查询没指定 RP | 27 |
| 按天统计差 8 小时 | 没用 `tz()`；窗口按 UTC 对齐 | 20 |
| 某个时间点的值被"改了" | 同 series 同时间戳的覆盖写 | 5 |
| 查询结果里 tag 变成了 field | `SELECT INTO` 没有 `GROUP BY *` | 22 |
| 降采样数据缺一段 | CQ 执行后迟到的数据；重启后不补跑 | 28、29 |
| 区间用量重复计算 | 补点导致 diff 重复 | 30 |
| 历史数据突然消失 | 到期被保留策略删除；或误 DELETE | 27、12 |
| 值大得离谱 | 数据块损坏（1.9 节） | 本专题 |

### 1.12 诊断工具箱：`influx_inspect`（1.13.2）

| 子命令 | 用途 |
|---|---|
| `report` / `report-disk` / `report-db` | shard 的 series 数、磁盘占用、库级统计 |
| `reporttsi` | TSI 索引的基数分布 |
| `dumptsm` / `dumptsmwal` / `dumptsi` | 查看 TSM、WAL、TSI 文件内容 |
| `verify` / `verify-seriesfile` / `verify-tombstone` | 校验文件完整性 |
| `buildtsi` | 重建 TSI（专题 18） |
| `deletetsm` | 从 TSM 文件中删除某个 measurement（离线） |
| `export` | 导出行协议（专题 35） |
| `check-schema` / `merge-schema` | 检查、合并各 shard 的 field 类型（类型冲突排查） |

### 1.13 串联图

```
现象（写失败 / 慢 / OOM / 磁盘满 / 启动慢 / 数据不对）
   │ ① 界定范围 + 时间点 + 变更
   ▼
② 主机层：CPU / 内存与页缓存 / 磁盘空间 / IO / 句柄 / vm.max_map_count
   ▼
③ InfluxDB 层：错误原文 + 指标（专题 40）+ 日志 + SHOW QUERIES / pprof
   ▼
④ 对到机制：
   写入 → 专题 5、8、15、27、32、33      内存 → 15、16、17、25
   查询 → 24、25、31                     磁盘 → 11、12、27、41
   启动 → 15、16、18                     损坏 → 9、39（verify + 备份恢复）
   数据不对 → 5、20、22、28、30
   ▼
先保住服务（KILL / 限速 / 释放空间）→ 根因处置 → 预防（参数、schema、监控告警）
```

---

## 2. 易混淆/易错点

| 错误理解 | 正确理解 |
|---|---|
| 400 就是整个请求失败 | `partial write` 时好行已写入 |
| 写入超时就加大 `write-timeout` | 超时是结果，要找磁盘、压实、Cache 的原因 |
| 磁盘满了手动删旧 shard 目录 | 用 `DROP SHARD` 或缩短 RP；手动删除会让元数据与磁盘不一致 |
| 文件损坏一定会报错 | 数据块内部损坏会静默返回错误值；要定期 `influx_inspect verify` |
| `.bad` 文件可以直接改回来 | 它就是读不出来的文件；只能从备份恢复对应数据 |
| `/ping` 通了就说明启动完成 | shard 可能仍在打开 |
| 内存高就是泄漏 | 先区分 series 增长、大查询、Cache 叠加、页缓存 |

---

## 3. 与其他章节的关联

本专题引用了几乎所有前面的专题，最常用的对应关系见 1.13 节串联图。另外：

| 章节 | 关联 |
|---|---|
| 专题 39 | 损坏后的恢复依赖备份；`-shard` 恢复到临时库再合并 |
| 专题 40 | 所有指标与调试接口 |
| 专题 45 | 综合故障演练使用本专题的流程 |

---

## 4. 复习 checklist

- [ ] 能说出四步排查顺序和"先保服务再找根因"的原则
- [ ] 看到写入错误原文，能说出根因与对应专题（至少 8 种）
- [ ] 能把"内存涨"拆成四种来源并说出各自的判断依据
- [ ] 能写出查询拖垮服务时的处置步骤
- [ ] 能说出磁盘满的四类常见原因和正确的释放方法
- [ ] 能按启动日志判断启动慢的五种原因
- [ ] 能说出两种 TSM 损坏的不同表现，以及 `vm.max_map_count` 问题
- [ ] 能说出 `influx_inspect` 各子命令的用途

---

## 5. 诊断实践

演练脚本（本地 1.13.2，测试环境执行，会破坏数据）：

```bash
#!/bin/bash
# 文件损坏演练：截断一个 TSM 文件头，观察 .bad 改名与 shard 打开失败
DATA=/var/lib/influxdb/data/testdb/autogen
F=$(find $DATA -name '*.tsm' | head -1)
systemctl stop influxdb
cp "$F" /tmp/backup.tsm                       # 先留一份
truncate -s -100 "$F"
systemctl start influxdb; sleep 5
journalctl -u influxdb --since "1 min ago" | grep -E "corrupt|Failed to open shard"
ls "$(dirname $F)"                            # 预期出现 .tsm.bad
systemctl restart influxdb; sleep 5           # 第二次启动：shard 正常打开，但该文件数据缺失

# 块内部损坏：只有 verify 能发现
influx_inspect verify -dir /var/lib/influxdb
```

日常巡检建议：

| 频率 | 动作 |
|---|---|
| 每天 | 写入失败/超时、Cache、压实队列、numSeries、堆内存、磁盘使用率告警是否触发 |
| 每周 | 慢查询日志 Top N；`/debug/requests` 看主要查询来源 |
| 每月 | 冷 shard 的 `influx_inspect verify`（离线副本或备份上执行）；恢复演练（专题 39） |
| 每季度 | 容量重估（专题 41）；`vm.max_map_count`、`LimitNOFILE` 与 shard 数量对照 |
