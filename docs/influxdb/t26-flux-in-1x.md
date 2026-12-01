# Flux 在 1.x 中的位置

> 模块五 · 专题 26（○ 通用原理）｜版本基线 1.13.2｜无实验
> 依据：1.13.2 源码 `services/httpd/config.go`（`flux-enabled` 默认 false）；v1 官方文档 [Flux](https://docs.influxdata.com/influxdb/v1/flux/)；大纲阶段已核实的 InfluxDB 3 文档（3.x 不支持 Flux）。

**主线位置**：了解即可。结论是：**在 1.x 上不建议为 Flux 做新的投入。**

---

## 1. 核心概念

### 1.1 Flux 是什么

Flux 是 InfluxData 在 2.x 时代推出的函数式、管道式查询与脚本语言：

```
from(bucket: "db/rp")
  |> range(start: -1d)
  |> filter(fn: (r) => r._measurement == "energy" and r._field == "raw")
  |> aggregateWindow(every: 1h, fn: last)
```

它能做 InfluxQL 做不到的事：

| 能力 | InfluxQL | Flux |
|---|---|---|
| 跨 measurement 运算、join | 不支持（专题 6、19） | 支持 |
| 按自然月窗口 | 不支持（专题 20） | 支持（`1mo`） |
| 在查询中做复杂变换、条件分支 | 有限 | 支持 |
| 访问外部数据源（SQL、CSV） | 不支持 | 支持 |

### 1.2 在 1.x 中如何启用

- 配置 `[http] flux-enabled = true`（1.13.2 源码默认 false），重启后通过 `/api/v2/query` 接口使用。
- 1.x 中 bucket 写作 `"数据库/RP"`。

### 1.3 为什么不建议新投入

- **InfluxDB 3.x 不再支持 Flux**（大纲阶段已核实，专题 46 详细讲），查询语言回到 SQL 与 InfluxQL。
- 1.x 是你们的生产版本，3.x 是官方的发展方向；在 Flux 上写的查询和脚本，迁移时无法复用。
- Flux 在 1.x 上执行时，仍然要经过同一套存储读取（专题 24），对高基数、宽表的代价没有本质改善。

### 1.4 读取路径不同：以 last() 为例

| | InfluxQL `SELECT last()` | Flux `\|> last()` |
|---|---|---|
| 读取路径 | 查询引擎：每个 shard 建迭代器，合并后取最新（`tsdb/shard.go`） | 存储读取层：shard 按时间倒序、逐个惰性打开，降序取 1 个点（`services/storage/store.go`、`storage/reads`） |
| 时间范围很大时 | 范围内的 shard 全部打开（专题 31 实测） | 第一个有数据的 shard 命中即停 |

依据：1.13.2 与 2.10.1 源码；Flux 侧云端未实测（1.6.7 无 Flux）。因此"last 查短范围和长范围代价一样"对 Flux 基本成立，对 InfluxQL 不成立；评估一个查询的代价时，先确认它走的是哪条路径。

### 1.5 什么时候可以用

- 一次性的数据分析，确实需要 join 或按月统计，而且不想在应用层处理。
- 即便如此，也可以优先考虑：用 InfluxQL 分别取数，在应用层计算。

---

## 2. 易混淆/易错点

| 错误理解 | 正确理解 |
|---|---|
| 1.x 默认支持 Flux | 默认关闭，需要 `flux-enabled = true` |
| Flux 是 InfluxDB 的未来方向 | 3.x 不再支持 Flux |
| Flux 能让慢查询变快 | 底层读取路径相同，代价模型不变 |

---

## 3. 与其他章节的关联

| 章节 | 关联 |
|---|---|
| 专题 6、19 | InfluxQL 不能跨 measurement 运算 |
| 专题 20 | InfluxQL 不能按月分组 |
| 专题 42 | 升级迁移时的查询语言选择 |
| 专题 46 | 2.x / 3.x 的查询语言变化 |

---

## 4. 复习 checklist

- [ ] 能说出 Flux 相比 InfluxQL 的三项能力
- [ ] 能说出在 1.x 中启用 Flux 的配置
- [ ] 能说出不建议在 1.x 上新投入 Flux 的理由

---

## 5. 诊断实践

本专题无诊断内容。遇到"InfluxQL 做不到"的需求时，按顺序考虑：应用层计算 → 调整 schema（专题 6）→ 一次性分析才考虑 Flux。
