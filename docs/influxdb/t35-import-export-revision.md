# 历史数据的导入、导出与修订

> 模块七 · 专题 35（☆ 实际应用）｜版本基线 1.13.2｜无新增实验（修订相关结论来自专题 5、12、18、22、29、30 的实测）
> 依据：v1 官方文档 [Influx Inspect（export、deletetsm）](https://docs.influxdata.com/influxdb/v1/tools/influx_inspect/)、[Influx CLI](https://docs.influxdata.com/influxdb/v1/tools/influx-cli/)、[Use influx CLI（Import data from a file）](https://docs.influxdata.com/influxdb/v1/tools/influx-cli/use-influx-cli/)。
> 备份与恢复见专题 39。

**主线位置**：把数据整体搬进搬出（导出、导入、迁移），以及改写已有的历史数据（修订）。修订对应你们"历史同期数据覆盖、重算 raw"的需求，是本专题的重点。

---

## 1. 核心概念

### 1.1 三类操作与工具

| 操作 | 工具 | 在线 / 离线 |
|---|---|---|
| 导出为 line protocol | `influx_inspect export`（直接读 TSM 与 WAL 文件） | 读文件，建议在低峰或副本上执行 |
| 导入 line protocol 文件 | `influx -import`（走 HTTP 写入） | 在线 |
| 库内或跨库搬运 | `SELECT ... INTO ... GROUP BY *`（专题 22） | 在线 |
| 修订（改写已有数据） | 同时间戳覆盖写；DELETE 后重写 | 在线 |

### 1.2 导出：influx_inspect export

```bash
influx_inspect export -datadir /var/lib/influxdb/data -waldir /var/lib/influxdb/wal \
  -database energy_db -retention raw \
  -start 2026-11-01T00:00:00Z -end 2026-12-01T00:00:00Z \
  -compress -out /backup/energy_202611.lp.gz
```

| 参数 | 说明（官方文档） |
|---|---|
| `-database`、`-retention` | 只导出指定库、RP |
| `-start`、`-end` | RFC3339 时间范围 |
| `-compress` | gzip 压缩 |
| `-out` | 输出文件，`-` 表示标准输出 |
| `-lponly` | 只输出 line protocol，不带 DDL 和 `# CONTEXT-` 元数据 |
| `-tsmfile` | 只导出一个 TSM 文件 |

输出格式分两段：DDL（`CREATE DATABASE`、`CREATE RETENTION POLICY`）与 DML（`# CONTEXT-DATABASE`、`# CONTEXT-RETENTION-POLICY` 加 line protocol）。

注意（官方文档）：导出工具读不到元数据，**生成的 RP 一律是无限时长、副本 1**，导入到别处之前要按需修改 DDL。

### 1.3 导入：influx -import

```bash
influx -import -path=/backup/energy_202611.lp.gz -compressed -precision=ns -pps 50000
```

- 文件格式同上：可选的 DDL 段，加上带 `# CONTEXT-` 的 DML 段。
- `-pps`：每秒最多导入的点数，默认 0 不限速。在线导入时用它保护实时写入（专题 33）。
- 官方建议每批 5000～10000 个点；文件中的点**必须带时间戳**，否则同一批共用一个时间戳会相互覆盖（专题 5）。
- 导入走的是普通 HTTP 写入，所以专题 32 的状态码、专题 27 的保留期与写入窗口、专题 29 的冷 shard 重写，全部适用。

### 1.4 修订的两种方式（回顾）

| 方式 | 机制 | 代价与风险 |
|---|---|---|
| 同时间戳覆盖写 | 点的身份相同 → field 取并集、新值覆盖（专题 5） | 只覆盖写到的 field，没写到的 field 保留旧值；冷 shard 会被重写（专题 12） |
| DELETE 后重写 | 墓碑删除 → 压实时消除 → 再写入 | 删除会连带删掉其他 field（专题 12 实测丢了 voltage）；**混合索引库中 DELETE 直接报错**（专题 18） |

结论：**修订优先用覆盖写，并且同一个点的所有相关 field 一起写**。

### 1.5 修订累计型数据：raw 与 diff 必须一起改

以"用历史同期的 diff 重塑一段时间的数据，再重算 raw"为例。设要改写的区间是 [A, B]：

```
原始：  … r(A−1)  │ r(A) … r(B) │ r(B+1) …
修订：用新的 diff'(A..B) 从 r(A−1) 起累加，得到新的 raw'(A..B)
        raw'(t) = r(A−1) + Σ diff'(A..t)
```

改写 [A, B] 之后，区间外还有两处会受影响：

1. **区间之后的 raw 与区间末尾不连续**：r(B+1) 是原来的读数，而 raw'(B) 已经变了，两者之差不再等于 diff(B+1)。处理方式二选一：
   - 把 B 之后的所有 raw 整体平移 Δ = raw'(B) − r(B)（改写范围扩大到"直到现在"）；
   - 或者只改写到 B，接受 B 与 B+1 之间的跳变，并把 diff(B+1) 改写为 r(B+1) − raw'(B)。
2. **降采样数据**：[A, B] 覆盖到的小时、日窗口（以及上一步受影响的窗口）要重新执行 SELECT INTO 重算（专题 28、29）。

所以一次完整的修订是：

```
① 计算：新的 diff' 与 raw'（以及是否平移后续 raw）
② 写入：raw' 与 diff' 写在同一行，按时间段（一个 shard 一段）覆盖写，限速
③ 边界：修正 B+1 的 diff（或平移后续 raw）
④ 下游：重算受影响的降采样窗口（窗口边界对齐，本地时区，专题 20）
⑤ 对账：sum(diff) 与 last(raw) 之差一致（专题 30）
```

### 1.6 修订的工程注意事项

| 注意事项 | 原因 |
|---|---|
| 修订前先导出受影响的时间段 | 覆盖写不可撤销，导出文件就是回滚手段 |
| 一次修订一个 shard 的时间段 | 每个被写的旧 shard 都会读放大并在变冷后整体重写（专题 12）；并发写多个旧 shard 会叠加 Cache 内存（专题 8） |
| 时间戳与原数据严格一致 | 差一纳秒就是新的点，而不是覆盖（专题 2） |
| tag 与原数据完全一致 | tag 不同就是另一条 series，形成"两种写法共存"（专题 17） |
| 字段类型与原数据一致 | 同一 shard 内类型冲突会被整点拒绝（专题 2） |
| 避开 RESAMPLE FOR 窗口内的时段，或修订后统一重算 | 否则 CQ 可能在修订进行中用一半新一半旧的数据算出结果 |

### 1.7 迁移：整库或跨实例

| 方式 | 适合 |
|---|---|
| `SELECT * INTO "新库"."RP".:MEASUREMENT FROM "旧库"."RP"./.*/ ... GROUP BY *`（专题 22） | 同实例内改库名、改 RP、调整 schema（去掉高基数 tag） |
| `influx_inspect export` + `influx -import` | 跨实例、跨版本，需要中间文件 |
| 备份与恢复（专题 39） | 整实例搬迁、灾备 |

### 1.8 串联图

```
导出：influx_inspect export（读 TSM+WAL；-database/-retention/-start/-end/-compress/-lponly）
        生成的 RP 一律 INF、副本 1 → 导入前改 DDL
导入：influx -import（HTTP 写入；-pps 限速；必须带时间戳；批 5000～10000）
搬运：SELECT INTO ... GROUP BY *
修订：覆盖写优先（同一行写全 raw+diff）；DELETE 会丢其他 field，混合索引库直接报错
  累计型数据修订 [A,B]：
    ① 算 diff'、raw' ② 按 shard 段覆盖写 ③ 修 B+1 的 diff 或平移后续 raw
    ④ 重算降采样窗口 ⑤ 对账；修订前先导出作为回滚
```

---

## 2. 易混淆/易错点

| 错误理解 | 正确理解 |
|---|---|
| export 出来的文件导入后 RP 与原来一样 | 导出工具读不到元数据，RP 一律无限时长 |
| 导入文件可以不带时间戳 | 同一批会共用一个时间戳，相互覆盖 |
| 修订一段 raw 只影响这一段 | 区间之后的 raw 会不连续，B+1 的 diff 要修正；降采样窗口要重算 |
| 先 DELETE 再写入最干净 | 会删掉其他 field；混合索引库中 DELETE 报错 |
| 修订可以并发处理很多周 | 每个旧 shard 会重写，并发写多个旧 shard 叠加内存 |
| 覆盖写时 tag 顺序或大小写不同没关系 | tag 顺序无所谓（排序后生成 key），大小写不同就是另一条 series |

---

## 3. 与其他章节的关联

| 章节 | 关联 |
|---|---|
| 专题 2、5 | 点的身份、覆盖写、field 并集 |
| 专题 12 | 覆盖写与删除的代价；冷 shard 重写 |
| 专题 17 | tag 不一致造成两种写法共存 |
| 专题 18 | 混合索引库不能 DELETE |
| 专题 22 | SELECT INTO 与 GROUP BY * |
| 专题 27、28、29 | 写入窗口、降采样重算、补传 |
| 专题 30 | raw 与 diff 的一致性、对账 |
| 专题 32、33 | 导入走 HTTP 写入；限速 |
| 专题 39 | 备份与恢复 |

---

## 4. 复习 checklist

- [ ] 能写出导出指定库、RP、时间段的 export 命令，并说出 RP 元数据的坑
- [ ] 能写出限速导入的 import 命令，并说出文件格式与时间戳要求
- [ ] 能比较覆盖写与 DELETE 后重写两种修订方式
- [ ] 能推导修订 [A, B] 后区间外受影响的两处，以及五步修订流程
- [ ] 能列出修订的六项工程注意事项
- [ ] 能说出三种迁移方式的适用场景

---

## 5. 诊断实践

| 现象 | 原因 | 处理 |
|---|---|---|
| 修订后某天的用量异常大或为负 | 区间之后的 raw 未平移，B+1 的 diff 未修正 | 修正边界 diff 或平移后续 raw |
| 修订后日报与明细对不上 | 降采样窗口未重算 | 对受影响窗口执行 SELECT INTO |
| 修订后同一块表出现两条 series | 写入的 tag 与原数据不一致 | 用原 tag 重写；清理多出的 series |
| 修订后部分点"没有变化" | 时间戳不一致，写成了新点 | 按原时间戳精确对齐 |
| 修订期间实时写入变慢、报 500 | 同时写多个旧 shard、Cache 超限 | 按 shard 段串行、限速 |
| 导入后数据保留期不对 | 导出 DDL 中 RP 为 INF | 导入前修改 DDL 或预先建好 RP |
