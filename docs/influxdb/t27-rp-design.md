# 保留策略设计：多 RP、默认 RP 与 shard 时长选择

> 模块六 · 专题 27（★ 实际应用）｜版本基线 1.13.2｜实验：云端 1.6.7
> 依据：v1 官方文档 [Schema design and data layout（Shard group duration management）](https://docs.influxdata.com/influxdb/v1/concepts/schema_and_data_layout/)、[Manage your database](https://docs.influxdata.com/influxdb/v1/query_language/manage-database/)、[Release notes v1.12.2](https://docs.influxdata.com/influxdb/v1/about_the_project/release-notes/)；1.13.2 源码 `services/meta/data.go`、`coordinator/points_writer.go`（写入窗口）。
> 实验：同样一年数据分别用 7 天 shard 和 52 周 shard 保存，比较文件大小与查询代价。

**主线位置**：专题 4 讲了 RP 与 shard 的结构和过期规则，本专题讲怎么**设计**：分几个 RP、哪个做默认、shard 时长怎么选。它是专题 28（降采样写到哪里）和专题 31（查询读哪里）的前提。

---

## 1. 核心概念

### 1.1 为什么要多个 RP

问题：原始数据（15 分钟一个点）只在近期有用，长期只需要小时或日粒度；但一个 RP 只有一个保留时长。

方案：**按粒度分 RP**，每个 RP 有自己的保留时长和 shard 时长：

```
库 energy_db
├─ raw     DURATION 30d    SHARD DURATION 1d   ← 原始数据，默认 RP（写入方不用指定）
├─ rp_1h   DURATION 365d   SHARD DURATION 7d   ← 小时级：last(raw)、sum(diff)
└─ rp_1d   DURATION INF    SHARD DURATION 52w  ← 日级：永久
          ▲ 由 CQ 或外部任务写入（专题 28）
```

```sql
CREATE DATABASE energy_db WITH DURATION 30d SHARD DURATION 1d NAME raw
CREATE RETENTION POLICY rp_1h ON energy_db DURATION 365d REPLICATION 1 SHARD DURATION 7d
CREATE RETENTION POLICY rp_1d ON energy_db DURATION INF  REPLICATION 1 SHARD DURATION 52w
```

专题 31 实测：同样求 200 块表的年用量，原始数据 1095 ms，小时 RP 216 ms，日 RP 17 ms。

### 1.2 默认 RP 的影响

默认 RP 是写入和查询**不指定 RP 时**使用的那个：

| 场景 | 不指定 RP 时 | 指定方式 |
|---|---|---|
| 写入 | 写到默认 RP | HTTP 参数 `rp=rp_1h` |
| 查询 | 查默认 RP | `FROM "energy_db"."rp_1h"."energy"` 或 `FROM rp_1h.energy` |
| CQ 的 INTO | 写到默认 RP | INTO 中写全 `"db"."rp"."m"` |

易错点：

- `ALTER RETENTION POLICY ... DEFAULT` 改了默认 RP 之后，**没指定 RP 的写入方会悄悄写到新的默认 RP**，查询方没指定 RP 时也会"突然查不到"旧数据。
- 同一个 measurement 名可以同时存在于多个 RP，彼此独立，查询时**不会自动合并**。

### 1.3 shard 时长：官方默认与建议

**默认值**（不指定 SHARD DURATION 时，按 RP 时长决定，官方文档）：

| RP 时长 | 默认 shard 时长 |
|---|---|
| < 2 天 | 1 小时 |
| 2 天 ～ 6 个月 | 1 天 |
| > 6 个月（含 INF） | 7 天 |

**官方建议**：shard 时长约为"最常见查询的最长时间范围"的 2 倍；每个 shard group 至少包含 10 万个点。约束：shard 时长不能超过 RP 时长（源码报错 `retention policy duration must be greater than the shard duration`），最小 1 小时。

### 1.4 shard 时长的取舍：从结构推导

shard 是独立的一组 TSM 文件 + 一份 TSI 索引（专题 16）。shard 越短，数量越多：

| 维度 | shard 短（多） | shard 长（少） | 出处 |
|---|---|---|---|
| 过期删除的粒度 | 细：按 shard 整组删除，最多多保留一个 shard 时长 | 粗：要等整个 shard 过期 | 专题 4 |
| 查询打开的 shard 数 | 多：每个 shard 每条 series 都要建 cursor | 少 | 专题 24 |
| 块大小与压缩 | 每个 shard 内每条 series 的点少，块小 | 块接近 1000 点上限，压缩更好 | 专题 9 |
| inmem 启动扫描 | 每个 shard 扫一次全部 key | 扫描次数少 | 专题 15 |
| TSI 索引 | 每个 shard 一份，series 重复存储 | 份数少 | 专题 16 |
| 补报或修订旧数据 | 只重写较小的 shard | 要重写整个大 shard | 专题 12 |
| 冷热 | 写入只落在最新的小 shard，旧 shard 很快变冷、完成全量压实 | 当前 shard 长期处于"热"状态 | 专题 11 |

### 1.5 实验：7 天 shard vs 52 周 shard

同样一年数据（200 块表 × 15 分钟 = 700 万个点，raw + diff）：

```
raw52w：shard 数 2，大小 89M；autogen（7 天）：shard 数 53，大小 95M

                              7 天 shard（53 个）                    52 周 shard（2 个）
sum(diff)×200 一年      1093 ms  cursors=10600  blocks=10600     822 ms  cursors=400  blocks=7400
last-first 单表一年      5.7 ms  shards=106     blocks=106       1.0 ms  shards=4     blocks=4
sum(diff) 单表 1 天      0.8 ms                                   0.8 ms
最新读数×200（1 小时）    5.5 ms                                   5.0 ms
```

逐行解读：

- 磁盘小了约 6%：7 天 shard 中每条 series 每个 field 只有 672 个点（7 × 96），不到一个块的上限 1000，块小、压缩差；52 周 shard 中块是满的。
- 全年 × 200 块表的扫描快了约 25%：cursor 从 10600 降到 400，解码的块从 10600 降到 7400。
- 单表全年的 last-first 快了 5.7 倍：要打开的 shard 从 106 个次降到 4 个次（专题 31 会解释为什么 last/first 要打开所有 shard）。
- 只查最近 1 天或 1 小时的查询没有差别：只碰一个 shard。

**结论**：长 shard 对"大范围扫描"有利，对"近期查询"无影响；代价在删除粒度和修订成本上。所以：**原始 RP（短保留、常查近期、可能修订）用短 shard；降采样 RP（长保留、常查长范围、很少修订）用长 shard。**

### 1.6 修改 RP 对已有 shard 的影响（回顾专题 4）

| 修改 | 影响 |
|---|---|
| `DURATION` 缩短 | 下次检查（默认 30 分钟）时，整个已过期的 shard group 被删除；部分过期的 shard 保留到自己的过期时间 |
| `SHARD DURATION` | 只影响**之后新建**的 shard group，已有 shard 不变 |
| `DEFAULT` | 只影响之后未指定 RP 的写入和查询 |

### 1.7 写入窗口：FUTURE LIMIT / PAST LIMIT（1.12.2+）

1.12.2 起 RP 可以设置写入窗口（官方发布说明；源码 `coordinator/points_writer.go` 的 `WriteWindow`）：

```sql
CREATE RETENTION POLICY raw ON energy_db DURATION 30d REPLICATION 1 SHARD DURATION 1d FUTURE LIMIT 1h PAST LIMIT 7d
```

- 时间戳晚于 `now() + FUTURE LIMIT`、或早于 `now() - PAST LIMIT` 的点被丢弃，报错信息中会给出窗口范围和被丢弃的最早、最晚点。
- 用途：拦截时钟错误的未来点（专题 19 中污染 `last()` 的问题）；限制补报到很旧的冷 shard（专题 12 的重写代价、专题 29）。
- 判断以写入时刻的 `now()` 为准。云端 1.6.7 没有这个功能，未实测。

### 1.8 串联图

```
需求：近期细、长期粗
   ▼
多 RP：raw（30d / 1d shard，默认）→ rp_1h（365d / 7d）→ rp_1d（INF / 52w）
   │      写入：rp= 参数；查询：FROM rp.m；同名 measurement 跨 RP 不合并
   ▼
shard 时长：默认按 RP 时长（1h / 1d / 7d）；建议 ≈ 常见查询范围 × 2、每组 ≥ 10 万点；≤ RP 时长
   短：删除细、修订便宜、近期热 shard 小        长：块满压缩好、大范围查询 cursor 少
   实测：52w vs 7d → 磁盘 -6%，全年扫描 -25%，单表全年 last-first 快 5.7 倍，近期查询无差别
   ▼
写入窗口（1.12.2+）：FUTURE LIMIT 拦未来点，PAST LIMIT 拦过旧补报
```

---

## 2. 易混淆/易错点

| 错误理解 | 正确理解 |
|---|---|
| 改了默认 RP，旧数据会跟着迁移 | 不会；只改变之后未指定 RP 的写入和查询的去向 |
| 同名 measurement 在不同 RP 中会自动合并查询 | 互相独立，要分别查询 |
| 修改 SHARD DURATION 会重组已有数据 | 只影响新建的 shard group |
| shard 越短越好（删除及时） | 大范围查询要打开更多 shard，块小压缩差 |
| shard 越长越好（查询快） | 删除粒度粗、修订要重写大 shard，且不能超过 RP 时长 |
| 降采样 RP 也用默认的 7 天 shard | 长保留、长范围查询的 RP 适合 52 周这类长 shard |
| 未来时间的点只能靠写入方自己过滤 | 1.12.2+ 可以用 FUTURE LIMIT 在服务端拦截 |

---

## 3. 与其他章节的关联

| 章节 | 关联 |
|---|---|
| 专题 4 | RP、shard group 的结构，过期规则 |
| 专题 9、10 | 块上限 1000 点，块越满压缩越好 |
| 专题 11、12 | 冷 shard 全量压实；补报到冷 shard 的重写代价 |
| 专题 15、16 | inmem 启动按 shard 扫描；TSI 每个 shard 一份 |
| 专题 19 | 未来点污染 `last()`，可用 FUTURE LIMIT 拦截 |
| 专题 24 | 查询代价随 shard 数增长 |
| 专题 28 | 降采样写入哪个 RP |
| 专题 29 | PAST LIMIT 与补报 |
| 专题 31 | 原始 RP 与降采样 RP 的查询代价 |

---

## 4. 复习 checklist

- [ ] 能设计"原始 + 小时 + 日"三层 RP，并写出建库语句
- [ ] 能说出默认 RP 对写入、查询、CQ 的影响，以及修改默认 RP 的风险
- [ ] 能说出默认 shard 时长规则、官方建议和约束
- [ ] 能从结构推导 shard 长短在七个维度上的取舍
- [ ] 能解释 7 天与 52 周 shard 的实验结果
- [ ] 能说出 FUTURE LIMIT / PAST LIMIT 的作用和版本

---

## 5. 诊断实践

| 现象 | 原因 | 处理 |
|---|---|---|
| 写入方说写成功了，但查不到数据 | 写到了默认 RP 之外，或查询没有指定 RP | 写入加 `rp=`，查询写全 RP |
| 改默认 RP 后部分查询"数据消失" | 查询未指定 RP | 查询写全 RP |
| 过期数据迟迟不删除 | shard 尚未整体过期（终点 + 保留时长） | 正常；需要更细删除粒度时缩短新 shard 的时长 |
| 大范围查询慢、shard 很多 | shard 时长偏短 | 降采样 RP 改用长 shard；查询改走降采样 RP |
| 修订旧数据后磁盘 IO 很高 | 重写了大 shard | 原始 RP 使用较短 shard |
| 时钟错误的未来点 | 写入方时钟 | 1.12.2+ 设置 FUTURE LIMIT |

本地复现（1.13.2，写入窗口）：

```bash
curl -XPOST localhost:8086/query --data-urlencode \
 "q=CREATE DATABASE w27 WITH DURATION 30d SHARD DURATION 1d FUTURE LIMIT 1h PAST LIMIT 7d NAME raw"
NOW=$(date +%s)
curl -i -XPOST "localhost:8086/write?db=w27&precision=s" --data-binary $'m v=1 '$NOW$'\nm v=2 '$((NOW+86400))$'\nm v=3 '$((NOW-10*86400))
```
