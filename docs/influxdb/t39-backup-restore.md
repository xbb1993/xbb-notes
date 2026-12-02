# 备份与恢复

> 模块八 · 专题 39（★ 实际应用）｜版本基线 1.13.2｜实验：云端 1.6.7
> 依据：1.13.2 源码 `cmd/influxd/backup/backup.go`、`cmd/influxd/restore/restore.go`、`services/snapshotter/service.go`、`tsdb/engine/tsm1/engine.go`（`Backup`、`Export`、`CreateSnapshot`、`filterFileToBackup`）、`tsdb/engine/tsm1/file_store.go`（`CreateSnapshot` 硬链接）；对照 1.6.6 源码；v1 官方文档 [Back up and restore data](https://docs.influxdata.com/influxdb/v1/administration/backup_and_restore/)；发布说明（1.13.1 新增备份压缩级别参数）。
> 实验：Cache 中的数据是否进入备份；按时间范围备份的实际粒度；恢复到已存在的库；`-newdb` + `SELECT INTO` 合并恢复；增量备份。

**主线位置**：模块三讲了数据在磁盘上的形态（WAL、Cache、TSM、tombstone），专题 35 讲了导出导入。本专题把它们用在"出事之后能不能找回来"上：备份时数据从哪几层取、怎样做到一致、恢复有哪些限制。它是"运维与诊断"主线（O）里最不能出错的一环。

---

## 1. 核心概念

### 1.1 问题：要防的是什么

| 风险 | 例子 | 副本能防吗 | 备份能防吗 |
|---|---|---|---|
| 硬件损坏 | 磁盘坏、机器坏 | 能 | 能 |
| 人为误操作 | 误 `DROP DATABASE`、误 `DELETE`、修数脚本写错 | **不能**（副本同步执行了同样的操作） | 能 |
| 升级失败 | 新版本启动不了、数据格式问题 | 不一定 | 能 |
| 机房级故障 | 整个机房不可用 | 跨机房副本能 | 异地备份能 |

结论：备份防的是"时间上回到过去"，副本防的是"空间上换一台机器"。OSS 单机没有副本（专题 44），备份就是唯一的回退手段。

### 1.2 朴素方案：直接拷贝数据目录，为什么不行

最直接的想法：`cp -r /var/lib/influxdb 备份目录`。运行中拷贝有三个问题：

```
问题 1：最新数据不在 TSM 里
   写入 → WAL（磁盘）+ Cache（内存）→ 稍后才快照成 TSM
   只拷 data 目录会漏掉 Cache 中的数据；连 wal 一起拷，又和问题 2 叠加

问题 2：文件在拷贝过程中会变
   压实（专题 11）不断生成新 TSM、删除旧 TSM
   拷到一半，旧文件被删、新文件还没拷 → 备份里的文件组合在任何时刻都不存在过

问题 3：元数据要配套
   meta.db 记录了库、RP、shard 组、shard ID；data 目录按 shard ID 存放
   两者拷贝时刻不同，可能对不上
```

停服再拷（冷备份）能解决全部三个问题，但要停写。在线备份要在不停服的前提下解决它们。

### 1.3 在线备份怎样做到一致：先快照，再硬链接

1.x 的在线备份（`influxd backup`）对每个 shard 做三步（`engine.go` 的 `Backup` → `CreateSnapshot`）：

```
① 把 Cache 写成 TSM 文件（WriteSnapshot）          → 解决问题 1
② 对该 shard 当前全部 TSM 文件做硬链接，              → 解决问题 2
   放进一个临时目录（file_store.go 的 CreateSnapshot）
③ 把临时目录打成 tar 流，经 8088 端口传给备份客户端；
   传完删除临时目录
元数据单独做一份快照（.meta 文件）                     → 解决问题 3
```

**为什么硬链接能解决"文件在变"**：硬链接是同一份磁盘数据的第二个文件名。压实删除原文件时只删掉了原名字，数据仍然被临时目录里的链接引用着，直到备份传完、临时目录删除，空间才真正释放。TSM 文件写成后不再修改（专题 9），所以链接到的内容就是快照那一刻的内容。

**四要素**：

| 要素 | 说明 |
|---|---|
| 归属与生命周期 | 快照属于单个 shard；备份开始时创建，传输结束即删除 |
| 数据来源 | Cache（先刷成 TSM）+ 已有 TSM 文件 + tombstone 文件 + 索引快照 |
| 操作主体与对象 | 备份客户端经 8088 请求 → 服务端 snapshotter 服务 → 各 shard 引擎 |
| 与相邻概念 | 依赖专题 8 的 Cache 快照、专题 9 的 TSM 不可变、专题 11 的压实；与专题 35 的 export（行协议文本）互补 |

**版本差异**：1.13.2 中，如果 Cache 快照连续三次遇到"快照正在进行"，会记一条 `Snapshotter busy: proceeding without cache contents.` 警告后**不带 Cache 内容继续备份**；1.6.6 源码中没有这个分支（会直接报错）。所以在 1.13.2 上，写入非常繁忙时，一次备份可能漏掉最近几秒到几分钟还在 Cache 里的数据。备份日志里出现这条警告，就要知道这次备份的末尾不完整。

**实验 1（云端 1.6.7）：刚写入、仍在 Cache 中的数据会不会进备份**

```
== 写入后（数据还在 Cache 中，未快照）==
shard 目录：fields.idx  index          ← 没有 .tsm 文件
meter,meter_id=m1 count 4320
== 全量备份 ==
20261201T093339Z.manifest  20261201T093339Z.meta  20261201T093339Z.s1.tar.gz
== 先 DROP 再恢复 ==
meter,meter_id=m1 count 4320            ← 全部回来了
```

### 1.4 备份的范围与格式

```bash
influxd backup -portable [选项] 备份目录
```

| 选项 | 含义 | 粒度 |
|---|---|---|
| （不写） | 全部库 + 元数据 | — |
| `-db` / `-rp` / `-shard` | 指定库 / RP / shard | 整个 shard |
| `-start` / `-end` | 只备份这个时间范围 | **TSM 块级**（见实验 2） |
| `-since` | 只备份此时刻之后**修改过的文件**（增量） | 文件级 |
| `-portable` | 新格式，兼容 Enterprise，可在线恢复 | — |
| `-gzip-compression-level` | 压缩级别（1.13.1 起，只配合 `-portable`） | — |
| `-skip-errors` | 某个 shard 失败时继续 | — |
| `-host` | 默认 `localhost:8088` | — |

产物：

```
20261201T093339Z.manifest      清单：包含哪些 shard、各文件大小
20261201T093339Z.meta          元数据快照（库、RP、用户、CQ、shard 组）
20261201T093339Z.s1.tar.gz     每个 shard 一个 tar 包（s 后面是 shard ID）
```

不写 `-portable` 是旧格式（legacy），官方文档已建议改用 portable，本笔记只讲 portable。

**实验 2：按时间范围备份，到底备份了多少**

直觉：`-start 10:00 -end 11:00` 只备份这 1 小时，每块表 61 个点。

```
数据：2 块表，2026-11-27 起 3 天，每分钟 1 点
备份：-start 2026-11-28T10:00:00Z -end 2026-11-28T11:00:00Z
恢复到 bk_part 后：
meter,meter_id=m1 count 1000          ← 不是 61
first: 2026-11-28 09:20   last: 2026-11-29 01:59
```

原因在源码 `filterFileToBackup`：TSM 文件与范围部分重叠时，按**块**判断——块的时间范围与 `[start, end]` 有交集就**整块写入**，不拆块。一个块最多 1000 个点（专题 9），每分钟一点的数据一个块就跨了约 16.7 小时。完全落在范围内的 TSM 文件则整个复制。

```
TSM 块（m1.raw）：  [11-27 00:00 ~ 16:39] [16:40 ~ 次日 09:19] [09:20 ~ 次日 01:59] ...
备份范围：                                       ↑10:00~11:00↑
写入备份的块：                                 └──── 整块 1000 点 ────┘
```

推论：

- 按时间范围备份的结果是"至少包含这段时间"，**会多出范围外的点**；
- 相邻两次范围备份会有重叠的点。恢复时同一 series、同一时间戳会覆盖写（专题 5），所以重叠无害；
- 想精确取一段数据，用专题 35 的 `influx_inspect export -start -end`（按点过滤）或 `SELECT INTO`。

### 1.5 恢复：只能恢复到不存在的库

```bash
influxd restore -portable [-db 原库 -newdb 新库] [-rp 原RP -newrp 新RP] [-shard ID] 备份目录
```

**实验 3：恢复到已存在的同名库**

```
influxd restore -portable -db bk /tmp/t39bk/full
error updating meta: DB metadata not changed. database may already exist
```

在线恢复要先在元数据里创建库和 RP，库已存在时直接失败。由此推出两种恢复方式：

```
方式 A：整库替换（库已坏或已误删）
   DROP DATABASE bk（如果还在）→ restore -db bk → 校验

方式 B：合并恢复（库还在用，只想找回一部分，例如误删了 11-28 一天）
   restore -db bk -newdb bk_copy           恢复成一个临时库
   → SELECT * INTO bk.autogen.meter FROM bk_copy..meter
       WHERE time >= '2026-11-28T00:00:00Z' AND time < '2026-11-29T00:00:00Z'
       GROUP BY *                            ← 必须 GROUP BY *，否则 tag 变成 field（专题 22）
   → 校验 → DROP DATABASE bk_copy
```

**实验 4：合并恢复**

```
误删 11-28 一天后：           m1 count 2881（4320 − 1440 + 1 个新点）
restore -newdb bk_copy 后立即 SELECT INTO：
   ERR: shard is disabled                      ← 恢复刚返回时 shard 还没重新启用
稍后重试 SELECT INTO：         written 2880
合并后：                      m1 count 4321，m2 count 4320
```

`shard is disabled` 的来源：snapshotter 在导入 shard 期间会先禁用它，导入结束后再启用（`service.go` 中 `SetShardEnabled(false)` + `defer SetShardEnabled(true)`）。恢复命令返回时启用可能还没完成。脚本里恢复之后要先查询确认可读，再做 `SELECT INTO`，或者加重试。

其他要点：

- 恢复出来的 shard 会分配**新的 shard ID**（实验中 1 → 3、5），不能假设 ID 不变；
- 只恢复一个 RP 或一个 shard 时必须指定 `-newdb`（源码：`-newdb is required to restore shard / retention policy`）；
- `-online` 与 `-metadir`/`-datadir` 属于旧格式的离线恢复，需要先停服，portable 恢复不需要。

### 1.6 增量备份与备份策略

**实验 5：增量**

```
DROP 后恢复、再写 1 个新点，然后：influxd backup -portable -db bk -since 2026-12-01T00:00:00Z
产物：s3.tar.gz 1139 字节，s4.tar.gz 227 字节      ← 只含这之后修改过的文件
```

`-since` 按文件修改时间过滤。它的局限：

- 压实会重写文件，热 shard 上的 `-since` 备份可能包含大文件，体积不一定小；
- portable 恢复只能恢复到不存在的库，**增量备份不能直接叠加到全量恢复出来的库上**，要按方式 B 逐个合并，流程长、易出错。

**利用 shard 生命周期设计策略**：shard 过了写入期、完成 full compaction 后（专题 11、13），文件就不再变化。所以：

```
冷 shard：变冷之后备份一次（按 -shard，或按与 shard 组边界对齐的 -start/-end），
          以后不必重复备份
热 shard：每天（或按 RPO 要求）备份当前 shard 组
元数据：  每次都会带上；用户、CQ、RP 变更后额外备份一次
```

与 shard 组边界对齐的时间范围，TSM 文件会完全落在范围内，整个文件复制，不会出现实验 2 的块级多余数据。

**两个指标**：RPO（Recovery Point Objective，最多能丢多长时间的数据）决定热 shard 的备份频率；RTO（Recovery Time Objective，多久能恢复服务）决定要不要准备"整机冷备 / 磁盘快照"这类恢复更快的手段。

### 1.7 冷备份与磁盘快照

| 方式 | 做法 | 一致性 | 适用 |
|---|---|---|---|
| 冷备份 | 停 influxd → 拷贝 meta、data、wal 三个目录 → 启动 | 完全一致 | 能接受停机；升级前最稳妥 |
| 磁盘快照 | LVM、ZFS 或云盘快照，**三个目录必须在同一时刻** | 等同于"突然断电"：启动时回放 WAL（专题 8） | 大库、要求 RTO 短 |
| 在线 portable 备份 | `influxd backup -portable` | 每个 shard 自身一致；不同 shard 的快照时刻略有先后 | 日常 |

磁盘快照的前提：三个目录要么在同一个卷上，要么使用支持"一致性组"的快照；否则 WAL 和 TSM 对不上。inmem 索引的实例从快照启动还要重建索引（专题 15），RTO 要把这段时间算进去。

### 1.8 一致性边界小结

| 边界 | 说明 |
|---|---|
| shard 内 | 快照那一刻一致（Cache 已刷入）；1.13.2 繁忙时可能跳过 Cache |
| shard 之间 | 逐个快照，时刻不同；备份期间仍在写入的数据可能一部分进、一部分不进 |
| 元数据与数据 | 元数据快照与 shard 快照不是同一时刻；备份期间新建的 shard 组可能只在其中一边 |
| CQ 结果 | 降采样 RP 与原始 RP 分别备份，时刻不同；恢复后检查最近窗口，必要时重跑（专题 28） |

### 1.9 恢复演练与校验

备份没有恢复过，就不能算有备份。演练步骤：

```
① 在另一台机器（或另一个实例）上 restore
② 校验：
   SHOW MEASUREMENTS / SHOW SERIES CARDINALITY        结构与规模
   SELECT count(*) ... GROUP BY time(1d)              按天的点数，与生产对比
   SELECT last(*) ... GROUP BY *                      最新点的时间
   降采样 RP 的最近窗口                                CQ 结果是否完整
③ 记录耗时：恢复 + 启动（inmem 要重建索引）= 实际 RTO
```

### 1.10 串联图

```
风险（误删 / 坏盘 / 升级失败）
   │ 副本防不了误操作 → 需要"回到过去"
   ▼
朴素：运行中 cp 目录
   ├─ 缺 Cache 数据        ──▶ ① 先把 Cache 快照成 TSM
   ├─ 文件被压实改动       ──▶ ② 硬链接当前 TSM 到临时目录（TSM 不可变）
   └─ 元数据不配套         ──▶ ③ 元数据单独快照
   ▼
influxd backup -portable（经 8088，逐 shard）
   ├─ 范围：库 / RP / shard（整 shard）、-start/-end（块级，会多出点）、-since（文件级增量）
   └─ 产物：manifest + meta + 每 shard 一个 tar.gz
   ▼
influxd restore -portable
   ├─ 目标库必须不存在 → 整库替换（DROP 后恢复）
   ├─ 合并：-newdb 临时库 → SELECT INTO ... GROUP BY * → 删临时库
   └─ 恢复后 shard 短暂禁用、shard ID 变化
   ▼
策略：冷 shard 备份一次 + 热 shard 按 RPO + 定期演练测 RTO
```

---

## 2. 易混淆/易错点

| 错误理解 | 正确理解 |
|---|---|
| 运行中直接拷贝 data 目录就是备份 | 缺 Cache 数据、文件在变、元数据不配套；要么停服拷贝，要么用 `influxd backup` |
| `-start/-end` 精确备份这段时间 | 块级：与范围有交集的块整块写入，会多出范围外的点 |
| 可以把备份恢复进正在使用的库 | 在线恢复要求目标库不存在；合并要走 `-newdb` + `SELECT INTO ... GROUP BY *` |
| 恢复命令返回就能马上查询 | shard 可能仍处于禁用状态，要确认或重试 |
| 增量备份可以直接叠加恢复 | 只能逐个恢复成新库再合并 |
| 备份包含了所有最新写入 | 1.13.2 中快照繁忙时会跳过 Cache；不同 shard 的快照时刻不同 |
| 8088 端口可以开放给备份服务器远程备份 | 8088 没有认证；应在本机执行备份，再把文件传走 |
| 有了副本就不需要备份 | 副本会同步误删，防不了人为错误 |

---

## 3. 与其他章节的关联

| 章节 | 关联 |
|---|---|
| 专题 5 | 恢复合并时重叠点按"同 series 同时间戳覆盖"处理，所以重叠无害 |
| 专题 8 | 备份第一步是把 Cache 快照成 TSM；磁盘快照恢复靠 WAL 回放 |
| 专题 9 | 块最多 1000 点 → 时间范围备份的多余量；TSM 不可变 → 硬链接可行 |
| 专题 11、13 | shard 变冷、full compaction 后文件不再变化 → 冷 shard 只需备份一次 |
| 专题 22 | 合并恢复的 `SELECT INTO` 必须 `GROUP BY *` |
| 专题 28 | 恢复后检查并重算降采样窗口 |
| 专题 35 | export / import 是按点的文本迁移；backup / restore 是按文件的二进制迁移 |
| 专题 38 | 8088 无认证 |
| 专题 42 | 升级前的冷备份 |

---

## 4. 复习 checklist

- [ ] 能说出备份与副本各自防什么
- [ ] 能说出运行中直接拷贝数据目录的三个问题，以及在线备份分别用什么解决
- [ ] 能解释硬链接为什么能让备份不受压实影响
- [ ] 能说出 1.13.2 与 1.6 在"Cache 快照繁忙"时的行为差异
- [ ] 能说出 `-start/-end` 的实际粒度并解释原因
- [ ] 能写出整库替换与合并恢复两种流程，并说出合并恢复的两个坑
- [ ] 能基于 shard 生命周期设计备份策略，并说出 RPO、RTO 各决定什么
- [ ] 能列出恢复演练的校验项

---

## 5. 诊断实践

| 现象 | 原因 | 处理 |
|---|---|---|
| `restore: DB metadata not changed. database may already exist` | 目标库已存在 | 整库替换先 DROP；合并用 `-newdb` |
| `-newdb is required to restore shard` | 只恢复 shard 或 RP 时没指定新库 | 加 `-newdb` |
| 恢复后立即查询或 `SELECT INTO` 报 `shard is disabled` | 导入中 shard 被禁用，尚未恢复启用 | 等待几秒后重试 |
| 按时间范围恢复后点数比预期多 | 块级过滤 | 正常；需要精确范围用 export 或 `SELECT INTO` 再过滤 |
| 备份日志出现 `Snapshotter busy: proceeding without cache contents.` | 1.13.2 写入繁忙，跳过了 Cache | 这次备份末尾不完整；在低峰重做，或接受并记录 |
| 备份连接失败 `dial tcp 127.0.0.1:8088` | 顶层 `bind-address` 被改，或服务未启动 | 检查配置；在本机执行 |
| 恢复后降采样数据最近一段缺失 | CQ 结果与原始数据备份时刻不同 | 用 `SELECT INTO` 重算最近窗口（专题 28） |

本地复现脚本（1.13.2，端口与路径按需调整）：

```bash
#!/bin/bash
# 备份恢复实验：Cache 数据、时间范围粒度、恢复到已存在库、合并恢复
influx -execute "CREATE DATABASE bk"
python3 - <<'PY'
import urllib.request
start=1795737600  # 2026-11-27T00:00:00Z
lines=[f"meter,meter_id={m} raw={1000+i*0.5} {start+i*60}" for m in ("m1","m2") for i in range(4320)]
urllib.request.urlopen(urllib.request.Request("http://localhost:8086/write?db=bk&precision=s",
    data="\n".join(lines).encode())).read()
PY
influxd backup -portable -db bk ./bk/full
influxd backup -portable -db bk -start 2026-11-28T10:00:00Z -end 2026-11-28T11:00:00Z ./bk/part
influxd restore -portable -db bk -newdb bk_part ./bk/part
influx -database bk_part -execute "SELECT count(raw) FROM meter GROUP BY meter_id"     # 预期多于 61
influxd restore -portable -db bk ./bk/full                                              # 预期失败：库已存在
influx -database bk -execute "DELETE FROM meter WHERE time >= '2026-11-28T00:00:00Z' AND time < '2026-11-29T00:00:00Z'"
influxd restore -portable -db bk -newdb bk_copy ./bk/full
sleep 5
influx -database bk_copy -execute "SELECT * INTO bk.autogen.meter FROM meter WHERE time >= '2026-11-28T00:00:00Z' AND time < '2026-11-29T00:00:00Z' GROUP BY *"
influx -database bk -execute "SELECT count(raw) FROM meter GROUP BY meter_id"           # 预期各 4320
```
