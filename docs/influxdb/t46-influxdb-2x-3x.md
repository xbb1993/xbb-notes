# InfluxDB 2.x 与 3.x：核心特性及与 1.x 的主要区别

> 模块十 · 专题 46（★ 通用原理）｜参照系：1.13.2｜无实验（云端无法拉取 2.x、3.x 镜像；结论来自官方文档，核实于 2026-12）
> 依据：InfluxDB OSS v2 官方文档与发布说明（2.9.0 默认对 API token 做哈希；当前 2.10.x）、[Automatically upgrade from 1.x](https://docs.influxdata.com/influxdb/v2/install/upgrade/v1-to-v2/automatic-upgrade/)；InfluxDB 3 官方文档 [Core 概览](https://docs.influxdata.com/influxdb3/core/)、[Which InfluxDB 3 should I use?](https://docs.influxdata.com/influxdb3/which-influxdb-3/)、[Manage databases](https://docs.influxdata.com/influxdb3/core/admin/databases/)、[Line protocol reference（Duplicate points）](https://docs.influxdata.com/influxdb3/core/reference/line-protocol/)、[InfluxQL feature support](https://docs.influxdata.com/influxdb3/core/reference/influxql/feature-support/)、Core 3.12.x 发布说明；InfluxData 博客 [InfluxDB 3 Core and Enterprise Architecture Highlights](https://www.influxdata.com/blog/influxdb3-core-enterprise-architecture/)；GitHub 仓库 README（3 Core 为 MIT/Apache-2.0 双许可）。

**主线位置**：前 45 个专题都在 1.x 里。本专题以 1.x 为参照系，看后两代各自想解决 1.x 的哪些问题、改了什么、付出了什么代价，以及你的 1.x 知识哪些能直接带过去。

---

## 1. 核心概念

### 1.1 问题：1.x 的几个结构性痛点

学完前面的专题，1.x 的痛点可以归成五类：

| 痛点 | 根源 | 出处 |
|---|---|---|
| 高基数拖垮内存与启动 | 倒排索引以 series 为单位，inmem 全在内存；TSI 缓解但没有消除 | 专题 15～17 |
| 单机 | OSS 无集群 | 专题 44 |
| 计算能力弱 | InfluxQL 不能跨 measurement 计算、不能 join | 专题 26 |
| 降采样不可靠 | CQ 不补跑、无告警 | 专题 28 |
| 生态分散 | 采集、界面、告警是四个独立产品（TICK） | 专题 36 |

2.x 主要解决后三类，3.x 主要解决前两类。

### 1.2 2.x：存储不变，换了"外壳"

**一句话**：2.x 的存储引擎仍然是 TSM + TSI（与 1.x 同源，且只用 TSI），改动集中在数据组织、鉴权、查询语言和内置功能。

| 方面 | 1.x | 2.x |
|---|---|---|
| 数据容器 | 库 + 保留策略 | organization（组织）+ bucket（桶 = 库 + 保留期） |
| 鉴权 | 用户名密码，默认关闭 | API token，**强制开启**；2.9.0 起 token 默认以哈希形式存储 |
| 查询语言 | InfluxQL | Flux 为主；InfluxQL 通过 DBRP 映射（把"库/RP"对到 bucket）和 v1 兼容接口 `/query` 使用 |
| 降采样 | CQ | task：定时执行的 Flux 脚本，有运行记录 |
| 内置功能 | 无 | UI、仪表盘、告警（checks、notifications）、Telegraf 配置管理 |
| 集群 | OSS 无 | OSS 仍是单机 |
| 写入 | `/write` | `/api/v2/write`，并保留 v1 兼容 `/write` |

2.x 没有解决的：基数仍受 TSI 约束、仍是单机。它押注的 Flux 后来没有延续到 3.x（官方：Flux 在 3.x 中不受官方支持，处于维护模式）。

### 1.3 3.x：换掉存储引擎

**一句话**：3.x 用 Rust 重写，存储从"按 series 组织的 TSM + 倒排索引"换成"按表与列组织的 Parquet 文件 + 对象存储"，查询引擎换成 Apache DataFusion。

先解释几个新名词：

| 名词 | 含义 |
|---|---|
| Apache Arrow | 内存中的列式数据格式：同一列的值连续存放，适合向量化计算 |
| Apache Parquet | 磁盘上的列式文件格式，按列压缩，可按列、按行组跳读 |
| Apache DataFusion | 基于 Arrow 的 SQL 查询引擎（Rust） |
| 对象存储 | S3、MinIO、GCS、Azure Blob 之类按对象读写的存储；3.x 也可以用本地磁盘 |
| FDAP | Flight + DataFusion + Arrow + Parquet，InfluxData 对这套技术栈的称呼 |

**写入与持久化路径**（官方架构博客）：

```
写入（行协议：/api/v3/write_lp，或 v1 /write、v2 /api/v2/write 兼容接口）
   │
内存缓冲 ──每 1 秒刷一次──▶ WAL 文件（在对象存储或本地磁盘）
   │                          │
   ▼                          │
可查询缓冲（Arrow，内存）       │
   │ 每 10 分钟                │
   ▼                          ▼
WAL 快照转换为 Parquet 文件 ──▶ 对象存储 / 本地磁盘
                                 │
                       Enterprise：压实器把小 Parquet 整理、编目，
                       支撑长时间范围查询
查询：DataFusion（SQL / InfluxQL）同时读可查询缓冲与 Parquet
加速：Last Value Cache（最新值缓存）、Distinct Value Cache（取值去重缓存）
计算：处理引擎（内置 Python 解释器），数据到达时、定时或收到 HTTP 请求时触发插件
```

与 1.x 对照：

| 1.x 概念 | 3.x 对应 | 变化 |
|---|---|---|
| WAL + Cache | WAL（每秒刷）+ 可查询缓冲 | 思路相同：先落日志再进内存可查结构 |
| TSM 文件 | Parquet 文件 | 从"每个 series+field 一组块"变为"按表、按列存储" |
| 压实（level 1～4、full） | Enterprise 的压实器 | Core 没有面向长期历史数据的压实 |
| 倒排索引（inmem / TSI） | 无 series 级倒排索引 | 按列扫描 + 时间分区裁剪；官方宣称"基数不受限" |
| shard 按时间切分 | Parquet 文件按时间组织 | 过期删除仍按时间整块进行 |
| CQ | 处理引擎插件 | 由 Python 代码实现降采样 |

**为什么没有倒排索引也能查得动**：1.x 查询先用倒排索引把 `WHERE meter_id='m1'` 变成一组 series ID，再按 series 读块（专题 14、24）。3.x 把 tag 当作普通的字符串列，查询时按时间范围裁掉不相关的文件，再在列上做过滤——列式存储下扫描一列很快，series 数多少不再决定内存大小。代价是：没有了"按 series 精确定位"，过滤条件的选择性差、时间范围大时，要扫描的数据量比 1.x 大。

### 1.4 3.x 的数据模型与硬限制

- measurement 变成**表**，tag 与 field 都是**列**，`time` 也是一列；
- 每张表中 tag 应保持一致；第一次写入决定列的物理顺序，影响查询性能（官方写入优化建议）；
- tag 与 field 不能同名（1.x 允许，查询时 field 优先，专题 19）。

官方限制（Manage databases 页面）：

| 限制 | Core | Enterprise |
|---|---|---|
| 数据库 | 最多 5 个 | 可配置 |
| 表 | 所有库合计最多 2000 | 默认 10000，可配置 |
| 每表列数 | 最多 500（含时间、tag、field） | 默认 500，可配置 |

### 1.5 一个对你们影响很大的语义变化：覆盖写不再可靠

1.x 中，同 series 同时间戳再写一次，结果是确定的：后写的值生效，field 集合取并集（专题 5）。补传、修数、diff 重算（专题 29、30、35）都依赖这一点。

3.x Core 官方文档（Line protocol reference，Duplicate points）：

- 同表、同 tag 集、同时间戳视为同一个点，field 集合合并；
- **"覆盖一个点在 InfluxDB 3 Core 中是不可靠的"**，与两次写入间隔多久无关；查询可能返回任一版本，任一版本都可能被永久保存；保留哪个取决于写入速率、缓冲与快照时机、压实，多节点时还取决于哪个节点收到写入；
- 官方建议：要维护"最新值"视图，用**只追加**的方式（每次变化用新的时间戳写入，再查询最新的点），不要依赖覆盖。

推论：如果将来迁到 3.x，你们"同时间戳覆盖修正 raw / diff"的做法要重新设计（例如修正值写入带版本号或修正时间的新记录，查询时取最新版本），不能原样搬过去。

### 1.6 Core 与 Enterprise

| | 3 Core | 3 Enterprise |
|---|---|---|
| 许可 | MIT / Apache-2.0 双许可，开源 | 商业授权（有试用、家庭版许可） |
| 部署 | 单节点 | 单节点或多节点；读写节点分离、读副本 |
| 官方定位 | "近期数据引擎"：实时监控、采集、近期数据查询 | 新的生产部署首选 |
| 长期历史查询 | 无面向历史数据的压实，小文件累积后查老数据变慢 | 压实器 |
| 高可用 | 无 | 有 |
| 权限 | 令牌 | 3.12 起用户认证与 RBAC 正式可用 |

当前版本（2026-12）：Core 与 Enterprise 均为 3.12.x（3.12.2 发布于 2026-10-29）。官方同时说明：1.x 仍在维护，不强制迁移；Docker 的 `latest` 标签已指向 3 Core，部署 1.x、2.x 必须写明版本标签。

### 1.7 查询语言

| 语言 | 1.x | 2.x | 3.x |
|---|---|---|---|
| InfluxQL | 原生 | 经 DBRP 映射兼容 | 支持（v1 `/query` 兼容）；不支持 `SLIMIT`、`SOFFSET`，基数类元查询"很可能不会支持"，部分技术分析函数不支持 |
| Flux | 可选开启（专题 26） | 主语言 | **不受官方支持** |
| SQL | 无 | 无 | 主语言 |

### 1.8 横向对照表

| 维度 | 1.x | 2.x | 3.x |
|---|---|---|---|
| 实现语言 | Go | Go | Rust |
| 存储 | TSM + WAL | TSM + WAL | Parquet + WAL，对象存储或本地盘 |
| 索引 | inmem / TSI（series 倒排） | TSI | 无 series 倒排；列扫描 + 时间裁剪 |
| 基数瓶颈 | 有 | 有（缓解） | 官方称不受限；有表、列数量上限 |
| 覆盖写 | 确定（后写生效） | 确定 | 不可靠（官方明确） |
| 数据容器 | 库 + RP | org + bucket | 库（保留期）+ 表 |
| 查询 | InfluxQL | Flux、InfluxQL | SQL、InfluxQL |
| 降采样 | CQ | task（Flux） | 处理引擎（Python） |
| 鉴权 | 用户名密码，可关 | token，强制 | token（Enterprise 有 RBAC） |
| 集群 | Enterprise 1.x | OSS 无 | 3 Enterprise |
| 开源许可 | MIT | MIT | Core：MIT/Apache-2.0 |
| 写入兼容 | — | v1 `/write` | v1 `/write`、v2 `/api/v2/write` |

### 1.9 你的 1.x 知识，哪些能带走

| 能直接带走 | 需要重学或改变 |
|---|---|
| 行协议、时间戳精度（专题 5） | 存储与压实机制（Parquet、对象存储、压实器） |
| "过滤维度做 tag、数值做 field"的建模思路（专题 6） | 查询成本模型：从"shard × series × 块"变为"文件裁剪 × 列扫描"（专题 31 不再适用） |
| 时间窗口、时区、累计量算法（专题 20、21、30） | 覆盖写语义（1.5 节） |
| 保留期分层、降采样设计思路（专题 27、28） | 降采样实现（Python 插件） |
| 写入批量化、状态码分类重试（专题 32、33） | SQL 写法；InfluxQL 子集的差异 |
| 监控、备份、容量规划的方法（专题 39～41） | 表、列数量上限下的 schema 拆分 |

### 1.10 串联图

```
1.x 痛点：高基数 / 单机 / 计算弱 / CQ 不可靠 / 生态分散
   │
   ├─ 2.x：存储不变（TSM + TSI）
   │     改外壳：org/bucket、强制 token、Flux + task、内置 UI 与告警
   │     未解决：基数、单机；Flux 后来不再延续
   │
   └─ 3.x：换引擎（Rust + Arrow + Parquet + DataFusion）
         写入：缓冲 → WAL(1 s) → 可查询缓冲 → Parquet(10 min) → 对象存储
         查询：SQL / InfluxQL，无 Flux；无 series 倒排，按列扫描
         代价：表/列上限（Core 5 库、2000 表、500 列）、覆盖写不可靠、Core 无长期压实与 HA
         Enterprise：压实、多节点、HA、RBAC（商业）
   │
对你们：宽表要拆（4500 列 > 500）；覆盖修数要改为追加式；1.x 仍受支持，不必急迁
```

---

## 2. 易混淆/易错点

| 错误理解 | 正确理解 |
|---|---|
| 2.x 解决了高基数 | 存储仍是 TSM + TSI，只是强制 TSI |
| 3.x 是 2.x 的升级版 | 3.x 换了存储引擎和查询引擎，Flux 不再受支持 |
| 3.x 基数不受限，所以没有任何上限 | 有库、表、每表列数的上限 |
| 3.x 的覆盖写和 1.x 一样 | 官方明确不可靠；改数要用追加式 |
| 3 Core 可以直接替代生产的 1.x | 官方定位为近期数据、单机；长期历史与 HA 在 Enterprise |
| InfluxQL 查询迁到 3.x 不用改 | `SLIMIT`、基数元查询、部分函数不支持 |
| 用 Docker 拉 `influxdb:latest` 就是 1.x | `latest` 已指向 3 Core |

---

## 3. 与其他章节的关联

| 章节 | 关联 |
|---|---|
| 专题 5、29、30、35 | 1.x 覆盖写语义是修数与补传的基础；3.x 中不再成立 |
| 专题 6、17 | 宽表与 3.x 的列数上限 |
| 专题 14～18 | 倒排索引在 3.x 中被列扫描取代 |
| 专题 24、31 | 查询成本模型需要重建 |
| 专题 26、28 | Flux、CQ 在后续版本中的去向 |
| 专题 42 | 迁移路径与工具 |
| 专题 47、48 | 与其他时序库的比较与选型 |

---

## 4. 复习 checklist

- [ ] 能说出 1.x 的五类痛点，以及 2.x、3.x 各自主要解决哪几类
- [ ] 能说出 2.x 与 1.x 在数据容器、鉴权、查询语言、降采样上的区别
- [ ] 能画出 3.x 的写入与持久化路径，并与 1.x 的 WAL、Cache、TSM 对照
- [ ] 能解释 3.x 没有 series 倒排索引为何仍能查询，以及代价
- [ ] 能说出 3 Core 的库、表、列限制和覆盖写语义
- [ ] 能说出 Core 与 Enterprise 的主要差别
- [ ] 能说出哪些 1.x 知识可以带走、哪些要重学

---

## 5. 诊断实践

评估"是否、何时迁移"时逐项检查：

| 检查项 | 1.x 现状 | 3.x 下的结论 |
|---|---|---|
| 是否被基数卡住（内存、启动） | 看 `numSeries`、堆内存（专题 40） | 是 → 3.x 的主要收益点 |
| 最宽 measurement 的列数 | `SHOW FIELD KEYS` 计数 | > 500 → 先拆表 |
| 是否依赖覆盖写修数 | 补传、修正流程 | 是 → 改为追加式设计 |
| 是否用 Flux、CQ | 盘点 | 需改写为 SQL/InfluxQL 与处理引擎 |
| 是否需要 HA | 专题 44 | 需要 → 3 Enterprise（商业）或其他方案 |
| 是否用到 `SLIMIT`、基数查询 | 盘点 Grafana 与脚本 | 需改写 |

本地体验（需能访问 Docker Hub；镜像标签以官方文档为准）：

```bash
# 3 Core（端口 8181）；版本标签请先在官方安装页核实
docker run -d --name influxdb3 -p 8181:8181 influxdb:3-core \
  influxdb3 serve --node-id node0 --object-store file --data-dir /var/lib/influxdb3
# 生成管理员令牌后，用 v1 兼容接口写入同一份行协议，对照 1.x 的写法
```
