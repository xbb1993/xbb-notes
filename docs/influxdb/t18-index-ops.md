# 索引运维：混合索引、buildtsi、series file 压实

> 模块四 · 专题 18（★ 实际应用）｜版本基线 1.13.2｜实验：云端 1.6.7
> 依据：1.13.2 源码 `tsdb/store.go`（`hasMultipleIndexTypes`、`DeleteSeries`、`DeleteMeasurement`、启动警告）、`tsdb/engine/tsm1/engine.go`（`deleteSeriesRange`）、`cmd/influx_inspect/buildtsi/buildtsi.go`；官方文档：[Influx Inspect](https://docs.influxdata.com/influxdb/v1/tools/influx_inspect/)、[Rebuild the TSI index](https://docs.influxdata.com/influxdb/v1/administration/rebuild-tsi-index/)、[Compact a series file](https://docs.influxdata.com/influxdb/v1/administration/compact-series-file/)、[TSI details](https://docs.influxdata.com/influxdb/v1/concepts/tsi-details/)、[Configure](https://docs.influxdata.com/influxdb/v1/administration/config/)、[Release notes](https://docs.influxdata.com/influxdb/v1/about_the_project/release-notes/)。
> 实验：云端 1.6.7 只能演示混合状态的形成，以及不加检查时删除的表现；buildtsi 不在 apt 包里，转换要在本地 1.13.2 上做。

**主线位置**：模块四的落地专题，围绕生产环境的 inmem + tsi1 混合索引，把专题 14～17 的结论变成运维动作。

---

## 1. 核心概念

### 1.1 混合状态的形成（回顾专题 15）

```
每个 shard 打开时：有 index/ 目录 → tsi1；没有 → inmem
配置 index-version：只决定新建 shard 的类型
```

四类成因：改配置（含环境变量等间接修改）、部分 buildtsi、备份恢复或拷贝 shard、`index/` 丢失（后两类为源码推断，见 1.9 的本地验证脚本）。

**实验（云端 1.6.7）**：inmem 配置下建库 mx 写第 1、2 周，切换 tsi1 配置重启后写第 3 周：

```
index_version=tsi1   autogen/59
index_version=inmem  autogen/57
index_version=inmem  autogen/58
启动警告：msg="Mixed shard index types" ... tsi1_count=1 inmem_count=2 db_instance=mx
```

启动日志会对每个混合库打印 `Mixed shard index types` 警告并附带计数（1.13.2 源码中也有），这是检查生产状态最便宜的办法。

### 1.2 识别生产现状

| 方法 | 命令 | 得到什么 |
|---|---|---|
| 启动警告 | `grep "Mixed shard index types" influxd.log` | 哪些库混合、各有几个 shard |
| 每个 shard | `grep "Opened shard" influxd.log` 后提取 `index_version`、`path`、`duration` | 类型、路径、打开耗时 |
| 目录 | `find <data目录> -mindepth 4 -maxdepth 4 -type d -name index` | 有 `index/` 即 tsi1 |
| 配置 | `index-version` 与 `INFLUXDB_DATA_INDEX_VERSION` | 以后新 shard 的类型 |

用 `SHOW SHARDS` 把 shard ID 对应到时间段：以某一天为界整齐分开 → 多半是改配置；零散分布 → 多半是恢复或部分转换。

### 1.3 混合状态的影响

| 维度 | 影响 | 出处 |
|---|---|---|
| 内存 | inmem shard 的库有一份库级内存索引，约 2.3 KB/series | 专题 15 |
| 启动 | 每个 inmem shard 遍历全部 TSM key；device_data 每 shard 约 250 万 key，实测 2.5 秒/shard（云端） | 专题 15、17 |
| 上限 | 两道上限只在 inmem shard 检查，同一条越限写入，落到 inmem shard 被拒、落到 tsi1 shard 成功 | 专题 15 |
| 查询 | 正常，结果合并 | — |
| **删除** | **DELETE、DROP SERIES、DROP MEASUREMENT 报 `ErrMultipleIndexTypes`** | 1.4 |

### 1.4 为什么混合库不能删除

**检查位置（1.13.2）**：

```
Store.DeleteSeries（DELETE、DROP SERIES）
  └─ if s.databases[database].hasMultipleIndexTypes() → return ErrMultipleIndexTypes
Store.DeleteMeasurement（DROP MEASUREMENT）→ 同样的检查
hasMultipleIndexTypes() = 该库登记的索引类型数 > 1
```

- 检查在库级别、在处理任何 shard 之前，所以哪怕只删全在 tsi1 shard 里的最近一周，也会被拒绝。
- 1.6.6 源码中没有这个检查，1.13.2 中有；具体引入版本未核实。

**原因（源码推断，非官方说法）**：删除 series 的末尾（`Engine.deleteSeriesRange`）：

```
① 删除本 shard 的数据（TSM 墓碑、Cache、WAL）
② 本 shard 中已无数据 → 从本 shard 的索引移除
③ 与库内其他 shard 的 series ID 集合做差集 → 哪里都不存在 → 从 series file 删除
④ 本 shard 是 inmem → DropSeriesGlobal，从库级共享内存索引中移除
```

```
inmem：一份库级共享索引，删除时"全局移除"
tsi1 ：每个 shard 一份，删除时只改本 shard
混合库：series file 库级共享，"是否仍被引用"要同时问两种模型
        → 边界情况下可能出现 series file / 索引与数据不一致
```

开发者没有为混合情况逐一处理边界，而是直接禁止。

**实验：没有检查的 1.6.7 中混合库删除的表现**：

```
DROP SERIES WHERE dev='d1'（横跨 inmem 与 tsi1）            → d1 的数据和 series 都消失
DELETE dev='d2' 且 time < 第3周（只删 inmem shard 的数据）   → 只剩第 3 周 1 个点
DELETE dev='d3' 且 time >= 第3周（只删 tsi1 shard 的数据）   → 只剩第 1、2 周
重启后：结果不变；SHOW SERIES = m,dev=d2  m,dev=d3；CARDINALITY = 2
```

小规模、无并发写入时结果全部正确，**没能复现检查所防范的问题**。结论：这是保守的保护措施，防范边界情况，不是"混合库一删除就出错"。但在 1.13.2 中它一定会报错，没有绕过的配置项，**唯一的办法是统一索引类型**。

对照组发现的两个 1.6.7 现象（与混合无关）：

- 1.6.7 的 `EXACT CARDINALITY` 按 shard 累加、不去重（1.7.8 修复为只计不同 series），多 shard 时偏大。
- 纯 inmem 库删除后重启，数据"复活"：1.6.x 残留 WAL 段被重放（专题 8），1.13.2 已修复（源码推断）。

### 1.5 统一为 tsi1 还是 inmem

| | 统一为 tsi1 | 统一为 inmem |
|---|---|---|
| 做法 | 给 inmem shard 生成 `index/` | 删除 tsi1 shard 的 `index/`，配置改回 inmem |
| 启动 | 快（跳过 TSM key 扫描） | 所有 shard 都扫描 |
| 内存 | 小 | 随基数增长 |
| 上限保护 | 失去，靠监控 | 保留 |
| 官方建议 | 升级文档推荐大多数用户使用 TSI | — |

### 1.6 buildtsi 的内部流程（1.13.2 `IndexShard`）

```
对每个 shard：
  ① 已有 index/ → 跳过（"tsi1 index already exists, skipping"）
  ② 删除上次中断留下的临时目录 .index
  ③ 在 .index 中打开 TSI 索引
  ④ 遍历所有 TSM 文件的全部 key → 写入索引             ← 工作量 ∝ key 数
  ⑤ 读取 WAL 构建 Cache → 其中的 key 也写入
  ⑥ 压实；再以 max-index-log-file-size=1 重开，把 log 全部压实成 .tsi
  ⑦ .index 重命名为 index/                             ← 原子切换
```

性质：只处理缺 `index/` 的 shard（混合库可以直接跑）；中途失败安全（未完成的 shard 仍按 inmem 打开，重跑会清理临时目录）；耗时 ∝ key 数，先在一个 shard 副本上试跑计时。

### 1.7 转换步骤与参数

```bash
# 0. 备份（专题 39）；副本试跑计时；安排停机窗口
# 1. [data] index-version = "tsi1"（保证新 shard 为 tsi1）
# 2. 停止 influxd（只支持离线转换）
# 3. 以运行数据库的用户执行
sudo -u influxdb influx_inspect buildtsi \
     -datadir /var/lib/influxdb/data -waldir /var/lib/influxdb/wal \
     -database <库名>            # 可选；还可加 -retention、-shard
# 4. 以 root 执行过时修正属主
sudo chown -R influxdb:influxdb /var/lib/influxdb
# 5. 启动后验证
grep "Mixed shard index types" influxd.log                         # 应无输出
grep "Opened shard" influxd.log | grep -c "index_version=inmem"    # 目标库应为 0
# 在测试 measurement 上执行一次 DELETE，确认不再报错
```

| 参数 | 默认 | 说明 |
|---|---|---|
| `-concurrency` | GOMAXPROCS | 并行处理的 shard 数 |
| `-max-cache-size` | 1 GB | 读取 WAL 时 Cache 的上限 |
| `-max-log-file-size` | 1 MB | 构建时的 log 阈值 |
| `-batch-size` | 10000 | 每批写入索引的条数 |

**转换 ≠ 重建**：官方 "Rebuild the TSI index" 要求先删除所有 `_series` 和 `index/`，那是索引损坏时的全量重建。转换混合库不需要删除任何东西。

| 风险 | 应对 |
|---|---|
| 停机 | 副本计时；可按 `-database` 分批，每批都要停机 |
| 磁盘 | 每个 shard 多一个 `index/`（专题 16 实测约为 TSM 的 1/13） |
| 属主错误导致启动失败 | `sudo -u influxdb` 执行或事后 chown |
| 失去上限保护 | 上线前配置 `numSeries` 增长告警 |
| 回退 | 手动删除新生成的 `index/`，配置改回 inmem，shard 即恢复 inmem |

### 1.8 series file 压实

删除 series 时 series file 只打墓碑、不缩小，高流转或经常删除的库会持续变大。

| 方式 | 版本 | 说明 |
|---|---|---|
| `influx_inspect buildtsi -compact-series-file -datadir ... -waldir ...` | 1.8 起 | 离线；不重建索引，重写每个 segment、丢弃带墓碑的条目（源码 `compactSeriesFilePartition`）；不能与 `-retention`、`-shard` 同用 |
| 配置 `compact-series-file = true`（全局，默认 false，`INFLUXDB_COMPACT_SERIES_FILE`） | 1.11.7 起 | 每次启动前自动压实，增加启动时间 |

适用时机：大规模删除 series 之后，或 `_series` 明显大于当前基数应有的规模。

### 1.9 本地验证两条推断（可选，干净的 1.13.2 容器）

```bash
docker run -d --name m18 -p 8086:8086 -e INFLUXDB_DATA_INDEX_VERSION=tsi1 influxdb:1.13.2
sleep 5
curl -XPOST localhost:8086/query --data-urlencode "q=CREATE DATABASE m18"
curl -XPOST "localhost:8086/write?db=m18" --data-binary "m,dev=d1 v=1 1795593600000000000"
sleep 15
# A：备份是否包含 index/，恢复出的 shard 是什么类型
docker exec m18 influxd backup -portable -db m18 /tmp/bk
docker exec m18 sh -c 'find /tmp/bk | head -20'
docker exec m18 influxd restore -portable -db m18 -newdb m18r /tmp/bk
docker restart m18; sleep 8
docker logs m18 2>&1 | grep "Opened shard" | grep -E "m18r?/" | grep -oE 'index_version=\w+|path=[^ ]+'
# B：index/ 丢失后是否静默变成 inmem（只在测试容器中操作）
docker exec m18 sh -c 'mv /var/lib/influxdb/data/m18/autogen/*/index /tmp/idx_bak'
docker restart m18; sleep 8
docker logs m18 2>&1 | grep -E "Opened shard.*m18/|Mixed shard" | tail -3
```

预期（推断，未实测）：A 中备份不含索引，恢复出的 shard 类型由容器配置决定；B 中该 shard 重启后为 `index_version=inmem`，不报错。

### 1.10 串联图

```
形成：改配置（含环境变量） / 部分 buildtsi / 备份恢复 / index/ 丢失
   │      规则：有 index/ → tsi1；没有 → inmem；配置只决定新 shard
   ▼
识别：启动日志 "Mixed shard index types" + "Opened shard ... index_version=" + SHOW SHARDS 时间段
   ▼
影响：inmem 部分：库级内存索引、启动扫描全部 TSM key、只有它有上限
      整个库：DELETE / DROP SERIES / DROP MEASUREMENT → ErrMultipleIndexTypes（库级检查）
      原因（推断）：inmem"库级全局移除"与 tsi1"按 shard 移除"共用 series file，引用判断不一致
   ▼
统一为 tsi1：停机 → sudo -u influxdb influx_inspect buildtsi -datadir -waldir [-database]
            → 只处理缺 index/ 的 shard，临时 .index 原子重命名 → 耗时 ∝ key 数
            → 验证无警告、DELETE 可用 → 补 numSeries 告警
   ▼
收尾：大量删除后 series file 压实（-compact-series-file 离线，或 compact-series-file=true）
```

---

## 2. 易混淆/易错点

| 错误理解 | 正确理解 |
|---|---|
| 只删 tsi1 shard 时间范围内的数据就不会报错 | 检查在库级别、处理 shard 之前，整个库的删除都被拒绝 |
| 混合库删除一定会损坏数据，所以才禁止 | 1.6.7 小规模实测结果正确；这是防范边界情况的保守检查 |
| 有配置项可以关闭这个检查 | 没有，唯一办法是统一索引类型 |
| 转换前要先删除 `_series` 和 `index/` | 那是损坏时的全量重建；转换混合库什么都不用删，buildtsi 会跳过已有 `index/` 的 shard |
| buildtsi 可以在线执行 | 只支持离线转换，要停止 influxd |
| 用 root 执行 buildtsi 没关系 | 生成的文件属主不对会导致启动失败，用运行数据库的用户执行或事后 chown |
| buildtsi 中途失败会弄坏 shard | 先写临时目录再原子重命名，未完成的 shard 仍是 inmem |
| 统一为 tsi1 后一切更好 | 失去两道上限保护，需要补监控告警 |
| 删除 series 后 series file 会自动缩小 | 需要离线压实，或开启 `compact-series-file` |
| 1.6.7 中 EXACT CARDINALITY 偏大是混合索引造成的 | 1.6.7 按 shard 累加不去重，1.7.8 修复 |

---

## 3. 与其他章节的关联

| 章节 | 关联 |
|---|---|
| 专题 8 WAL | buildtsi 也读取 WAL；1.6.x 残留 WAL 段重放导致删除"复活" |
| 专题 12 删除与更新 | 修订历史数据依赖 DELETE，混合库中被阻断 |
| 专题 15 inmem | 索引类型判定规则、四类成因、两道上限 |
| 专题 16 TSI | `index/` 结构、`fields.idx` 跳过启动扫描、series file |
| 专题 17 高基数 | 清理 series 依赖 DROP；device_data 宽表的 key 数决定转换耗时；统一后要补 `numSeries` 告警 |
| 专题 39 备份与恢复 | 转换前备份；备份不含索引（推断待验证） |
| 专题 42 升级与迁移 | 升级时选择索引类型 |
| 专题 43 故障诊断 | 启动慢、删除报错的排查入口 |

---

## 4. 复习 checklist

- [ ] 能说出混合状态的四类成因和判定规则
- [ ] 能用启动日志、目录、`SHOW SHARDS` 识别每个库、每个 shard 的索引类型，并推断成因
- [ ] 能列出混合状态在内存、启动、上限、查询、删除上的影响
- [ ] 能说出 `ErrMultipleIndexTypes` 的检查位置、范围，以及源码推断的原因
- [ ] 能说出 1.6.7 实验的结论，以及为什么仍然必须统一索引类型
- [ ] 能比较统一为 tsi1 与 inmem 的取舍
- [ ] 能复述 buildtsi 的七个步骤及三个性质（跳过已有、失败安全、耗时 ∝ key 数）
- [ ] 能写出转换步骤，并区分"转换"与"全量重建"
- [ ] 能说出 series file 压实的两种方式与适用时机

---

## 5. 诊断实践

| 现象 | 观察点 | 处理 |
|---|---|---|
| DELETE / DROP 报 `ErrMultipleIndexTypes` | `grep "Mixed shard index types"` | 按 1.7 统一为 tsi1 |
| 重启很慢 | `Opened shard` 中 inmem shard 的 `duration`、各 shard 的 key 数 | 统一为 tsi1 |
| 同类写入有时被拒、有时成功（max-values-per-tag / max series） | 写入落到哪个 shard、该 shard 的索引类型 | 统一索引；tsi1 下改用监控 |
| buildtsi 后启动失败 | `index/`、`_series` 的属主 | `chown -R influxdb:influxdb` |
| `_series` 远大于基数应有的规模 | `numSeries` 趋势与 `du -sh _series` | 离线 `-compact-series-file` |
| 恢复数据后出现混合警告 | 恢复出的 shard 有无 `index/` | 对这些 shard 执行 buildtsi |

本地复现脚本：见 1.7（转换）与 1.9（验证推断）。
