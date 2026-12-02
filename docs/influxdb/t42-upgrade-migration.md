# 升级与迁移

> 模块八 · 专题 42（○ 实际应用）｜版本基线 1.13.2｜无实验
> 依据：v1 官方发布说明（1.11.7～1.13.2）；v2 官方文档 [Automatically upgrade from InfluxDB 1.x to 2.10](https://docs.influxdata.com/influxdb/v2/install/upgrade/v1-to-v2/automatic-upgrade/)；InfluxDB 3 官方文档 [Migrate from InfluxDB v1 or v2](https://docs.influxdata.com/influxdb3/core/get-started/migrate-from-influxdb-v1-v2/)、[Manage databases（限制）](https://docs.influxdata.com/influxdb3/core/admin/databases/)、[InfluxQL feature support](https://docs.influxdata.com/influxdb3/core/reference/influxql/feature-support/)、[Which InfluxDB 3 should I use?](https://docs.influxdata.com/influxdb3/which-influxdb-3/)。版本信息核实于 2026-12。

**主线位置**：本专题分两半：1.x 内部的小版本升级（你们以后从 1.13.2 升到更新的 1.x 时用），以及跨大版本迁移（2.x、3.x）的路径与代价概览。2.x、3.x 本身的设计在专题 46 讲，这里只讲"怎么搬过去、搬的时候会碰到什么"。

---

## 1. 核心概念

### 1.1 1.x 小版本升级：原地替换二进制

1.x 各版本的数据目录格式向后兼容，升级的本质是**换一个可执行文件再启动**：

```
① 读目标版本的发布说明（新参数、行为变化、"强烈建议升级到某版本"的提示）
② 冷备份（专题 39 的 1.7 节）：停服 → 拷贝 meta、data、wal → 留存当前配置
③ 安装新版本二进制（包管理器或替换文件）
④ 用新版本的 influxd config 对比配置：新参数的默认值是否符合预期（专题 37）
⑤ 启动，看日志：每个 shard 是否打开成功、启动耗时（inmem 重建索引）
⑥ 验证：SHOW DIAGNOSTICS 的版本号、写入、典型查询、CQ 执行
```

降级不在官方承诺范围内，所以第②步的冷备份是唯一可靠的回退手段。

### 1.2 1.x 版本线上的几个关键节点

| 版本 | 要点 |
|---|---|
| 1.8.10 | 2021 年后很长一段时间里最后一个公开的 OSS 版本 |
| 1.11.7 | 1.8.10 之后首个公开 OSS 版本，跨度很大；官方建议先备份，并考虑先用双写的方式在 1.11 上验证；不再提供 32 位构建；新增 `compact-series-file`、`influx_inspect report-db / check-schema / merge-schema` 等 |
| 1.12.2 | `aggressive-points-per-block`；RP 的 `FUTURE LIMIT` / `PAST LIMIT`（专题 27）；`influx_inspect export -tsmfile` |
| 1.12.3 | TLS 证书 `SIGHUP` 热加载（专题 38）；`/debug/vars` 增加配置与 CQ 统计 |
| 1.12.4 | 修复 1.12.3 引入的 TSI 并发崩溃；官方**强烈建议所有 1.x 用户升级到 1.12.4 或更高** |
| 1.13.1 | mTLS、TSI 缓存自适应、`hardening-enabled`、备份压缩级别 |
| 1.13.2 | 修复与 Go 版本更新（你们当前版本） |

发布说明中没有 1.12.0、1.12.1、1.13.0 的独立 OSS 章节，版本号不是连续发布的。

### 1.3 升级时索引与配置的处理

- **索引类型**：升级不会改变已有 shard 的索引类型。想统一到 tsi1，在升级停机窗口里顺便做 `buildtsi`（专题 18），一次停机完成两件事；
- **新参数**：新版本新增的参数都有默认值，旧配置文件不写也能启动；但要用 `influxd config` 确认默认值是否适合（例如 1.13.1 的 TSI 缓存参数）；
- **1.13.2 的环境变量检查**：启动日志会列出未匹配的 `INFLUXDB_` 变量，正好用来发现旧部署脚本中已经失效的变量（专题 37）。

### 1.4 跨大版本：先搞清"能搬什么、不能搬什么"

```
                  ┌─────────────────────────────────────────────┐
                  │ 1.x（TSM + TSI，InfluxQL，CQ，库 + RP）        │
                  └───────────────┬─────────────────────────────┘
          influxd upgrade（原地转换）│              导出行协议 + 兼容接口写入
                  ┌───────────────▼─────────┐     ┌──────────────────────────────┐
                  │ 2.x（同为 TSM + TSI）     │     │ 3.x（Parquet + 对象存储）      │
                  │ bucket、token、Flux、task │     │ SQL + InfluxQL，无 Flux、无 CQ │
                  └─────────────────────────┘     └──────────────────────────────┘
```

| 迁移目标 | 数据怎么搬 | 查询怎么兼容 | 最大的不兼容 |
|---|---|---|---|
| 2.x | `influxd upgrade` 把 1.x 的数据和 WAL 转进 2.x 的 bucket，并创建 DBRP 映射 | 1.x 兼容接口 `/query` + InfluxQL；DBRP 映射把"库/RP"对到 bucket | CQ 不会转换成 task（只导出到一个文本文件）；管理员用户不迁移；Graphite/UDP 等协议不再支持；2.x 强制认证 |
| 3.x | `influx_inspect export -lponly` 导出行协议 → 写入 3.x 的 `/write`（v1 兼容）或 `/api/v2/write` | 3.x 提供 v1 兼容 `/query` 执行 InfluxQL | 没有 CQ、没有 Flux；部分 InfluxQL 不支持；表与列数量有上限；覆盖写不可靠 |

### 1.5 迁到 2.x 的要点（官方 `influxd upgrade` 文档）

- 转换内容：配置文件 → 2.x 的 `config.toml`；数据与 WAL → 2.x bucket；库/RP → DBRP 映射；有授权的非管理员用户 → 1.x 兼容授权；
- 不迁移：管理员用户、没有任何授权的用户、`_internal` 库；CQ 写到 `continuous_queries.txt` 由人工改写成 task；
- 前提：1.x 必须**开启了认证**；2.x 忽略 `auth-enabled = false`；
- 首次启动要为全部数据重建 TSI，数据量大时很慢；
- `max-series-per-database` 等 inmem 参数在 2.x 中被忽略。

### 1.6 迁到 3.x 的要点

**写入与查询兼容**：3.x 的 `/write` 接受 v1 写法，认证时把令牌放在 `p` 参数（忽略 `u`）；`/query` 接受 InfluxQL。入库服务和 Grafana 改动可以很小。

**数据模型的硬限制**（官方 Manage databases 页面）：

| 限制 | InfluxDB 3 Core | InfluxDB 3 Enterprise |
|---|---|---|
| 数据库数 | 最多 5 个 | 可配置 |
| 表（measurement）总数 | 所有库合计最多 2000 | 默认 10000，可配置 |
| 每表列数（时间 + tag + field） | 最多 500 | 默认 500，可配置 |

**这条限制直接影响你们**：专题 17 讨论过的宽表 `device_data` 有约 4500 个 field key。3.x 中一个 measurement 是一张表，所有 field 都是列，**4500 列远超 500 的默认上限**，迁移前必须先拆表（按设备类型或参数组拆成多个 measurement），或在 Enterprise 中调高上限并评估代价。

**覆盖写语义**：3.x Core 官方文档明确，同表、同 tag 集、同时间戳的覆盖写"不可靠"，保留哪个版本不确定（专题 46 的 1.5 节）。1.x 中依赖覆盖写的补传修正、diff 重算流程（专题 29、30、35），迁移前要改成追加式设计。

**InfluxQL 差异**（官方 feature support 页面，最后更新 2025-01）：不支持 `SLIMIT`、`SOFFSET`；基数类元查询（`SHOW SERIES CARDINALITY` 等）"很可能不会支持"——在 3.x 里 series 基数不再是瓶颈；部分技术分析函数（`HOLT_WINTERS` 等）不支持。没有 CQ，降采样要改用处理引擎（Python 插件）或外部任务。

**Core 与 Enterprise 的选择**：Core 是开源单机版，官方定位为"近期数据引擎"，没有面向长期历史数据的压实，也没有高可用；官方对新的生产部署推荐 Enterprise（需授权）。官方同时说明 1.x 仍在维护，不要求迁移。

### 1.7 迁移的通用流程

```
① 盘点：库、RP、measurement 数、最宽的 measurement 的列数、CQ、Kapacitor 任务、
        用到的 InfluxQL 特性（SLIMIT、基数查询、特殊函数）、写入协议
② 对照目标版本的限制，先在 1.x 上改 schema（拆宽表、去掉 tag/field 同名）
③ 双写：入库服务或 Telegraf 同时写旧库和新库（专题 34、44）
④ 历史数据：按 shard 组时间段分批导出、导入，逐段校验点数
⑤ 切读：Grafana、报表逐个切到新库，对比结果
⑥ 观察一段时间后停止写旧库；旧库保留到下一个备份周期
```

### 1.8 串联图

```
1.x 小版本升级：发布说明 → 冷备份 → 换二进制 → 对比配置 → 启动看日志 → 验证
                  └─ 可顺便 buildtsi 统一索引（专题 18）；至少升到 1.12.4 以上

跨大版本：
  1.x ──influxd upgrade──▶ 2.x：数据原地转换 + DBRP；CQ/管理员/协议不迁移；强制认证
  1.x ──export -lponly──▶ 3.x：行协议 + v1 兼容写入/查询；
                              限制：5 库（Core）/ 列 ≤ 500 / 无 CQ、Flux / 部分 InfluxQL / 覆盖写不可靠
  通用：盘点 → 先改 schema → 双写 → 分批迁历史 → 切读 → 下线旧库
```

---

## 2. 易混淆/易错点

| 错误理解 | 正确理解 |
|---|---|
| 升级会把旧 shard 转换成新索引 | 不会；需要单独 `buildtsi` |
| 1.x 可以随时降级回去 | 官方不承诺；只能靠升级前的冷备份 |
| `influxd upgrade` 会把 CQ 转成 task | 只导出到文本文件，要人工改写 |
| 迁到 3.x 后 InfluxQL 查询完全不用改 | 大部分可用，但 `SLIMIT`、基数查询、部分函数不支持 |
| 3.x 没有基数问题，所以 schema 怎么设计都行 | 有表数和列数上限；宽表要拆 |
| 3.x Core 可以直接替代生产上的 1.x | 官方定位为近期数据、单机、无长期压实；生产推荐 Enterprise |
| 修数流程可以原样搬到 3.x | 3.x 覆盖写不可靠，依赖覆盖的修正流程要改成追加式 |

---

## 3. 与其他章节的关联

| 章节 | 关联 |
|---|---|
| 专题 17 | 宽表 `device_data` 的 4500 个 field 与 3.x 的列数上限 |
| 专题 18 | 升级窗口内顺便 `buildtsi` |
| 专题 26 | Flux 在 3.x 不受支持 |
| 专题 28 | CQ 在 2.x 要改写为 task，在 3.x 要改为处理引擎或外部任务 |
| 专题 35 | `influx_inspect export` 导出行协议 |
| 专题 37、39 | 升级前对比配置、做冷备份 |
| 专题 46 | 2.x、3.x 的设计与取舍 |

---

## 4. 复习 checklist

- [ ] 能写出 1.x 小版本升级的六个步骤
- [ ] 能说出 1.11.7、1.12.4、1.13.1 各自的关键点
- [ ] 能说出 `influxd upgrade` 迁移和不迁移的内容
- [ ] 能说出迁移到 3.x 的数据路径与兼容接口
- [ ] 能说出 3.x Core 的库、表、列限制，并指出它对宽表的影响
- [ ] 能写出跨版本迁移的通用六步流程

---

## 5. 诊断实践

| 现象 | 原因 | 处理 |
|---|---|---|
| 升级后启动极慢 | inmem 重建索引；或首次打开时做 series file 压实 | 看启动日志各 shard 耗时；预留时间窗口 |
| 升级后部分写入被拒 | RP 设置了 `PAST LIMIT` / `FUTURE LIMIT` 后的行为（1.12.2+） | 检查 RP 定义（专题 27） |
| 迁到 2.x 后 Grafana 报 401 | 2.x 强制认证；管理员用户未迁移 | 建 1.x 兼容授权，更新数据源 |
| 写入 3.x 报列数超限 | 宽表超过每表 500 列 | 拆分 measurement |
| 迁到 3.x 后某些面板报错 | 用了 `SLIMIT` 或基数类查询 | 改写查询 |
