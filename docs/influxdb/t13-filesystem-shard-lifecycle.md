# 文件系统布局与 shard 生命周期

> 模块三 · 专题 13（☆ 兼顾）｜版本基线 1.13.2｜观察：云端 1.6.7 的真实目录
> 依据：1.13.2 源码 `services/precreator/service.go`（预创建窗口）、`services/meta/client.go` 的 `PrecreateShardGroups`、`services/meta/data.go` 的 `ExpiredShardGroups`（过期判定）、`services/retention/service.go`（删除流程与"幽灵 shard"清理）、`tsdb/shard.go`（`fields.idx` 与 1.13.2 的 `fields.idxl`）、`tsdb/config.go`（冷却时长默认值）；v1 官方文档 [File system layout](https://docs.influxdata.com/influxdb/v1/concepts/file-system-layout/)。

**主线位置**：专题 4 讲了"库 → RP → shard 组 → shard"的逻辑层次，专题 8～12 讲了 shard 内部的 WAL、Cache、TSM、压实。本专题把两者落到磁盘上：每一层在哪个目录、有哪些文件，以及一个 shard 从被创建到被删除的完整时间线。

---

## 1. 核心概念

### 1.1 三个顶层目录

```
/var/lib/influxdb/
├─ meta/     元数据：库、RP、shard 组与 shard、用户、CQ    ← 一个文件 meta.db
├─ data/     时序数据与索引，按 库/RP/shard 分层
└─ wal/      预写日志，按 库/RP/shard 分层（与 data 对称）
```

| 目录 | 归属 | 内容来源 | 丢了会怎样 |
|---|---|---|---|
| `meta/` | 整个实例 | DDL 语句（建库、建 RP）、shard 组的自动创建与删除 | data 里的文件找不到归属（"库不存在"） |
| `data/` | 每个 shard 一个子目录 | Cache 快照与压实生成的 TSM、索引 | 数据丢失 |
| `wal/` | 每个 shard 一个子目录 | 每次写入追加 | 最近尚未快照的数据丢失 |

WAL 与 data 可以放在不同磁盘（`wal-dir`），这正是官方建议"WAL 与 data 分盘"的依据（专题 41）。

### 1.2 data 目录的真实样子

云端 1.6.7 实例（tsi1 索引），库 `bk`、默认 RP `autogen`：

```
data/
├─ _internal/                      自监控库（专题 40）
└─ bk/                             库
   ├─ _series/                     series 文件：库级，8 个分区 00～07（专题 16）
   │  ├─ 00/0000                   分区内的段文件
   │  └─ ... 07/0000
   └─ autogen/                     RP
      ├─ 3/                        shard（目录名 = shard ID）
      │  ├─ 000000001-000000002.tsm     TSM 文件
      │  ├─ fields.idx                  该 shard 的 measurement → field 及类型
      │  └─ index/                      TSI（只有 tsi1 的 shard 才有，专题 15、18）
      │     ├─ 0/ MANIFEST, L0-00000001.tsl
      │     └─ ... 7/                   8 个索引分区
      └─ 4/                        下一个 shard 组的 shard
wal/
└─ bk/autogen/3/_00001.wal         该 shard 的 WAL 段（10 MB 切段，专题 8）
```

各类文件：

| 文件 | 归属 | 作用 | 何时变化 |
|---|---|---|---|
| `NNNNNNNNN-MMMMMMMMM.tsm` | shard | 数据。前半是代数（generation），后半是序号，序号大致对应压实级别 | 快照生成新代；压实合并后旧文件删除 |
| `*.tombstone` | 某个 TSM 文件 | 删除记录（专题 12） | DELETE 时生成，压实后消失 |
| `*.tsm.tmp` | shard | 压实或快照写到一半的临时文件 | 完成后改名为 `.tsm` |
| `*.tsm.bad` | shard | 启动时读不出来而被改名的损坏文件（专题 43） | 需要人工处理 |
| `fields.idx` | shard | field 名与类型（类型冲突就是靠它判断，专题 2） | 新 field 出现时 |
| `fields.idxl` | shard | **1.13.2 源码中的 field 变更日志**：新 field 先追加记录，shard 关闭时把内存中的完整集合写回 `fields.idx` | 新 field 出现时 |
| `index/`（tsi1） | shard | TSI 的 log file（`.tsl`）、index file（`.tsi`）、MANIFEST | 新 series 写入、TSI 压实（专题 16） |
| `_series/` | 库 | series 文件：series key ↔ ID | 新 series 写入；series 文件压实（专题 18） |
| `_NNNNN.wal` | shard | 预写日志段 | 写入追加；快照后删除旧段 |

### 1.3 一个 shard 的一生

以 RP `raw`（保留 7 天、shard 时长 1 天）为例，跟踪 11-27 这一天的 shard：

```
时间（UTC）            事件                                  由谁触发
───────────────────────────────────────────────────────────────────────────────
11-26 23:30 前后       ① 预创建：11-26 的组将在 30 分钟内结束      precreator 服务（每 10 分钟检查）
                         → 提前创建 11-27 的 shard 组与目录
11-27 00:00～24:00    ② 热：持续写入                              写入请求
                         WAL 追加 → Cache；Cache ≥ 25 MB 就快照成 TSM；
                         level 1～3 压实（专题 8、11）
11-28 00:10 左右       ③ 变冷：10 分钟没有写入                      cache-snapshot-write-cold-duration
                         → Cache 全部快照成 TSM，WAL 段删除
11-28 04:00 左右       ④ 完全冷：4 小时没有写入                      compact-full-write-cold-duration
                         → full compaction，得到最优的少量大文件
...                    （期间若有补传写入，回到②，之后重新变冷）
12-05 00:00 之后       ⑤ 过期：组结束时间 + 保留期 < 当前时间         retention 服务（每 30 分钟检查）
                         11-28 00:00 + 7 天 = 12-05 00:00
                         → 元数据中标记删除，删除 shard 目录与 WAL 目录
```

各阶段对应的配置（1.13.2 默认值）：

| 阶段 | 参数 | 默认值 |
|---|---|---|
| 预创建 | `[shard-precreation] check-interval` / `advance-period` | 10m / 30m |
| 变冷快照 | `[data] cache-snapshot-write-cold-duration` | 10m |
| full compaction | `[data] compact-full-write-cold-duration` | 4h |
| 过期删除 | `[retention] check-interval` | 30m |

### 1.4 两个容易算错的时间

**① 数据实际保留多久**：过期判定是"组的**结束时间** + 保留期 < 现在"（`ExpiredShardGroups`），而不是"点的时间 + 保留期"。

```
RP 保留 7 天、shard 时长 1 天：
  11-27 00:01 写入的点，所在组结束于 11-28 00:00
  → 12-05 00:00 之后才可能被删，再加上最多 30 分钟的检查间隔
  → 实际保留约 8 天
推论：实际保留期 ≈ 保留期 + shard 时长（最坏情况）+ 检查间隔
      shard 时长越长，"多保留"的部分越长（专题 27 中 52 周 shard 的问题之一）
```

**② shard 组的边界**：按 UTC 对齐；7 天的组从周一开始（Go 的 `Truncate` 从公元 1 年 1 月 1 日周一起算，专题 4）。专题 39 的备份实验中，`SHOW SHARDS` 显示的组正是 11-23（周一）到 11-30（周一）。

### 1.5 预创建为什么存在

**朴素做法**：第一个落在新时间段的点到达时，才创建 shard 组。问题：

- 创建 shard 组要修改元数据（meta.db），还要创建目录、打开引擎；
- 每天 00:00 整点，所有设备的第一批数据同时到达，同时等待这一次创建；
- 写入延迟在整点出现尖峰。

**预创建**：precreator 每 10 分钟检查一次，对于"结束时间落在未来 30 分钟内"的组，提前创建下一个组（起点 = 当前组结束时间）。整点到来时 shard 已经就绪。

局限：只为"当前时间附近"预创建。补传旧数据落到一个已经过期、或从未存在的时间段时，仍然是写入时现场创建（或者因超出保留期被丢弃，专题 29）。

### 1.6 删除的两步与"幽灵 shard"

retention 服务删除过期组分两步：先在元数据中标记组为已删除，再删除磁盘上的 shard 目录。中途失败时，源码会在下次检查时重试；1.13.2 还会检查"元数据中存在、但磁盘上没有"的过期 shard（日志 `Expired phantom shard detected during retention check, removing from metadata`）并从元数据中清除。

这也说明了专题 43 的原则：**不要手工删除 shard 目录**——元数据与磁盘会对不上，要靠这类修复逻辑兜底。

### 1.7 串联图

```
磁盘布局
  meta/meta.db ── 库、RP、shard 组（时间范围）、shard ID
  data/库/_series/00..07 ── series 文件（库级）
  data/库/RP/shardID/ ── *.tsm、*.tombstone、fields.idx(+fields.idxl)、index/0..7（tsi1）
  wal/库/RP/shardID/_NNNNN.wal

shard 生命周期（以 1 天 shard、7 天保留为例）
  预创建（结束前 30 分钟内，每 10 分钟检查）
    → 热（WAL + Cache → 快照 → level 压实）
    → 冷（10 分钟无写：Cache 全部落盘）
    → 完全冷（4 小时无写：full compaction）
    → [补传会让它重新变热]
    → 过期（结束时间 + 保留期 < 现在；每 30 分钟检查）→ 标记删除 → 删目录
  实际保留 ≈ 保留期 + shard 时长 + 检查间隔
```

---

## 2. 易混淆/易错点

| 错误理解 | 正确理解 |
|---|---|
| 保留 7 天就是 7 天后删除 | 以组的结束时间计算，最坏多保留一个 shard 时长，再加检查间隔 |
| shard 目录名是时间 | 目录名是 shard ID；时间范围记录在元数据中（`SHOW SHARDS`） |
| `index/` 目录每个 shard 都有 | 只有 tsi1 的 shard 有；没有它就是 inmem shard（专题 18） |
| series 文件在每个 shard 里 | `_series` 是库级的，所有 shard 共用 |
| TSM 文件名的两个数字是时间 | 是代数和序号 |
| 新时间段的 shard 都是写入时才创建 | 当前时间附近的由 precreator 提前创建 |
| 可以手工删目录来释放空间 | 元数据不同步；用 `DROP SHARD` 或调整 RP |

---

## 3. 与其他章节的关联

| 章节 | 关联 |
|---|---|
| 专题 4 | 逻辑层次与 shard 组的 UTC/周一对齐 |
| 专题 8 | WAL 段与 Cache 快照 |
| 专题 11 | 冷却后的快照与 full compaction |
| 专题 12 | tombstone 文件 |
| 专题 15、16、18 | `index/` 与 `_series/` |
| 专题 27 | shard 时长与实际保留期的关系 |
| 专题 29 | 补传让冷 shard 重新变热 |
| 专题 39 | 冷 shard 文件稳定 → 只需备份一次 |
| 专题 43 | `.bad` 文件、手工删目录的后果 |

---

## 4. 复习 checklist

- [ ] 能画出 meta、data、wal 三个目录的层次，并说出每层的归属
- [ ] 能说出 shard 目录中每类文件的作用与变化时机（包括 1.13.2 的 `fields.idxl`）
- [ ] 能按时间线讲出一个 shard 的五个阶段，以及每个阶段由哪个服务、哪个参数触发
- [ ] 能算出给定保留期和 shard 时长下的实际最长保留时间
- [ ] 能解释预创建要解决的问题与局限
- [ ] 能说出删除的两步，以及为什么不能手工删目录

---

## 5. 诊断实践

| 现象 | 原因 | 处理 |
|---|---|---|
| 数据比保留期多留了好几天 | 过期按组结束时间计算 | 正常；需要更精确就缩短 shard 时长 |
| 整点写入延迟尖峰 | 预创建被关闭，或补传触发了现场创建 | 确认 `[shard-precreation] enabled` |
| 磁盘上有 shard 目录，`SHOW SHARDS` 里没有 | 删除中途失败或手工拷贝残留 | 确认无用后移出（先备份）；查 retention 日志 |
| `SHOW SHARDS` 有、磁盘上没有 | 手工删了目录 | 1.13.2 会在过期时清理；未过期的用 `DROP SHARD` |
| 某个旧 shard 的 WAL 一直不消失 | 该 shard 持续有补传写入，没有变冷 | 检查补传来源（专题 29） |

本地观察（1.13.2）：

```bash
influx -execute "SHOW SHARDS" | head -20                    # shard ID、组的起止时间、过期时间
find /var/lib/influxdb/data/<库> -maxdepth 3 | sort | head    # 对照 shard ID 看目录
ls -la /var/lib/influxdb/wal/<库>/<RP>/<shardID>/            # 热 shard 有 WAL 段，冷 shard 没有
```
