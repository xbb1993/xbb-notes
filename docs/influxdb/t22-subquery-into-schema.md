# 子查询、正则、SELECT INTO 与 Schema 探索速查

> 模块五 · 专题 22（☆ 兼顾），并入专题 23（☆ Schema 探索与元数据查询，按约定压缩为速查）｜版本基线 1.13.2｜实验：云端 1.6.7
> 依据：v1 官方文档 [Explore data](https://docs.influxdata.com/influxdb/v1/query_language/explore-data/)、[Explore your schema](https://docs.influxdata.com/influxdb/v1/query_language/explore-schema/)。
> 实验：子查询"先算每表再汇总"、SELECT INTO 丢失 tag 导致数据覆盖。

**主线位置**：专题 21 的函数不能嵌套聚合、不能跨 measurement；子查询解决前者，SELECT INTO 用于手工降采样与迁移（专题 28、35）。

---

## 1. 核心概念

### 1.1 子查询：先算每块表，再汇总

需求：全站每天用量 = 每块表每天用量之和。每块表的用量要用 `non_negative_difference(last(raw))` 按表计算，再求和，这是"聚合套聚合"，只能用子查询：

```sql
SELECT sum(u) FROM (
  SELECT non_negative_difference(last(raw)) AS u FROM energy
  WHERE time >= '2026-11-18T00:00:00Z' AND time < '2026-11-21T00:00:00Z'
  GROUP BY time(1d), meter_id
) WHERE time >= '2026-11-19T00:00:00Z' GROUP BY time(1d)
```

实测输出：

```
2026-11-19  （空）     ← 内层第一个窗口没有前驱（专题 21）
2026-11-20  240        ← 只有 e2；e1 当天归零，被 non_negative_difference 丢弃（专题 21）
2026-11-21  （空）
...                     ← 一直到 2026-11-30
```

逐项解读：

- 执行顺序：先执行内层，得到"每表每天"的结果集，外层把它当作一张表再分组聚合。
- **外层也有自己的默认时间范围**：外层带 GROUP BY time 但没写上界，于是上界是 `now()`，输出了一直到今天的空窗口。**内外两层都要写完整的时间范围。**
- 内层的错误会原样传到外层（e1 整天丢失），子查询不会纠正任何问题。

规则：

- 子查询可以多层嵌套，内层的 `GROUP BY` tag 会成为外层可以使用的 tag。
- 外层的 WHERE 可以过滤内层的结果列（例如 `WHERE u > 100`）。
- 代价：内层结果在内存中物化后交给外层，内层结果越大，内存越多。

### 1.2 正则

| 位置 | 写法 | 说明 |
|---|---|---|
| FROM | `FROM /^energy/` | 匹配多个 measurement，各自独立返回结果，**不会合并计算** |
| WHERE tag | `meter_id =~ /^e[12]$/`、`!~` | 走索引，但要遍历该 tag 的全部取值（专题 14） |
| SELECT | `SELECT /^f01/ FROM device_data` | 匹配多个 field |
| GROUP BY | `GROUP BY /^site/` | 匹配多个 tag key |

### 1.3 SELECT INTO：会把 tag 变成 field

用途：把查询结果写入另一个 measurement 或 RP，常用于手工降采样、数据迁移、修订后重写。

**实验**：把 e1、e2 两天的数据复制一份：

```
▶ SELECT raw, meter_id INTO energy_a FROM energy WHERE <两天>              → written 376
▶ SELECT raw INTO energy_b FROM energy WHERE <两天> GROUP BY *             → written 376
▶ SHOW TAG KEYS FROM energy_a      → （空）
▶ SHOW FIELD KEYS FROM energy_a    → meter_id string / raw float
▶ SHOW TAG KEYS FROM energy_b      → meter_id / site
▶ SELECT count(raw) FROM energy_a  → 192     ← 写入 376，只剩 192
▶ SELECT count(raw) FROM energy_b  → 376
```

逐行解读：

- 不带 `GROUP BY *` 时，**tag 全部变成了 field**（meter_id 成了字符串 field）。
- 更严重的是**数据被覆盖**：tag 没了，e1 与 e2 变成同一条 series（只剩 measurement 名），同一时刻的两个点是"同一个点"（专题 2：measurement + tag + 时间相同即为同一点），后写的覆盖先写的。写入报告 376，实际只剩 192，**而且不报错**。
- 带 `GROUP BY *` 时 tag 被保留，数据完整。

规则：**SELECT INTO 一律加 `GROUP BY *`**（或者明确列出要保留的 tag）。

常用写法：

```sql
-- 降采样到另一个 RP，保留 tag
SELECT mean(power) AS power INTO "db"."rp_1y"."energy_1h" FROM energy
WHERE time >= ... AND time < ... GROUP BY time(1h), *

-- 迁移整库（反向引用 :MEASUREMENT 保持表名）
SELECT * INTO "newdb"."autogen".:MEASUREMENT FROM "olddb"."autogen"./.*/
WHERE time >= ... AND time < ... GROUP BY *
```

注意：

- 大范围 SELECT INTO 一次会读出全部数据再写入，内存和写入压力很大，要按时间分段执行。
- 写入目标 shard 若是冷 shard，会触发专题 12 讲过的补报重写。
- 写入目标的 field 类型冲突时，那些点会被拒绝（专题 2）。

### 1.4 Schema 探索速查（原专题 23）

| 语句 | 用途 | 代价（专题 17 实测，60 万 series） |
|---|---|---|
| `SHOW DATABASES` / `SHOW RETENTION POLICIES` | 元数据 | 便宜 |
| `SHOW MEASUREMENTS [WITH MEASUREMENT =~ /re/]` | 列出表 | 便宜 |
| `SHOW TAG KEYS [FROM m]` | 列出 tag key | 中 |
| `SHOW TAG VALUES [FROM m] WITH KEY = "k"` | 列出某个 tag 的取值 | **按 series 遍历，基数高时昂贵**；Grafana 变量常用 |
| `SHOW FIELD KEYS [FROM m]` | 列出 field 及类型（同名多类型会出现多行，专题 2） | 便宜（读 fields.idx） |
| `SHOW SERIES [FROM m] [WHERE tag]` | 列出 series key | 昂贵 |
| `SHOW SERIES CARDINALITY`（不带子句） | series 数 | 便宜（位图计数，专题 17） |
| 其他 `CARDINALITY`、`EXACT` | 计数 | 昂贵（2～3 秒、+700～950 MB） |

- 元数据查询的 `WHERE time` 只在 TSI 下生效（官方文档）；云端 1.6.7 中 `SHOW SERIES WHERE time` 的时间条件被忽略（专题 3）。
- 元数据查询都支持 `LIMIT`/`OFFSET`，交互探索时加上，避免一次返回全部取值。
- 元数据查询会检查 `query-timeout`（1.8.5 起，官方发布说明），但检查频率低于普通查询。

### 1.5 串联图

```
需要"聚合套聚合"              → 子查询：内层先算（物化在内存），外层再算
                                 内外两层都要写完整时间范围；内层的错误原样传到外层
需要匹配多个表 / tag 值 / 字段  → 正则：FROM /re/ 各表独立返回；tag =~ 遍历全部取值
需要把结果写回库               → SELECT INTO：不加 GROUP BY * → tag 变 field → series 合并 → 同时刻点覆盖（静默丢数据）
                                 分段执行；注意冷 shard 重写与类型冲突
需要了解库里有什么             → SHOW 系列：MEASUREMENTS/FIELD KEYS 便宜；TAG VALUES/SERIES/CARDINALITY(带子句) 昂贵
```

---

## 2. 易混淆/易错点

| 错误理解 | 正确理解 |
|---|---|
| 子查询只需在内层写时间范围 | 外层有自己的默认范围，带 GROUP BY time 时上界为 now()，会输出大量空窗口 |
| 子查询能修正内层函数的问题 | 内层结果原样传递 |
| `FROM /re/` 会把多个表合并计算 | 各表独立返回 |
| `SELECT INTO` 会原样复制 | 不加 `GROUP BY *` 时 tag 变 field，series 合并后同时刻的点相互覆盖 |
| `written` 计数等于最终保存的点数 | 覆盖的点也计入 written；实测 376 写入只剩 192 |
| `SHOW TAG VALUES` 很便宜 | 按 series 遍历，基数高时昂贵 |
| 元数据查询都能按时间过滤 | 只有 TSI 下生效 |

---

## 3. 与其他章节的关联

| 章节 | 关联 |
|---|---|
| 专题 2 | 点的身份 = measurement + tag + 时间；SELECT INTO 丢 tag 导致覆盖 |
| 专题 3、17 | SHOW SERIES、CARDINALITY 的代价与实现 |
| 专题 12 | SELECT INTO 写入冷 shard 引发重写 |
| 专题 14 | 正则 tag 条件遍历全部取值 |
| 专题 21 | 聚合不能嵌套 → 子查询；内层转换函数的边界问题 |
| 专题 28 | CQ 本质上就是定时执行的 SELECT INTO |
| 专题 35 | 用 SELECT INTO 做历史修订与迁移 |

---

## 4. 复习 checklist

- [ ] 能写出"先算每表日用量，再求全站合计"的子查询，并说出内外两层时间范围的要求
- [ ] 能说出正则在 FROM、WHERE、SELECT、GROUP BY 中的含义
- [ ] 能解释 SELECT INTO 不加 GROUP BY * 时为什么会静默丢数据
- [ ] 能写出降采样到另一个 RP、整库迁移两种 SELECT INTO
- [ ] 能说出各类 SHOW 语句的代价排序

---

## 5. 诊断实践

| 现象 | 原因 | 处理 |
|---|---|---|
| 子查询输出一长串空窗口 | 外层没有时间上界 | 外层也写完整时间范围 |
| 复制或降采样后点数变少、tag 不见了 | SELECT INTO 未加 `GROUP BY *` | 删除目标表后重做，并加 `GROUP BY *` |
| 降采样目标表 `SHOW FIELD KEYS` 出现原来的 tag 名 | 同上 | 同上 |
| 打开 Grafana 面板时内存冲高 | 变量使用 `SHOW TAG VALUES`，基数高 | 限定 FROM 与 WHERE、加 LIMIT，或改用固定列表（专题 25） |
| 大范围 SELECT INTO 后写入变慢、磁盘 IO 高 | 一次读写过多，或写入了冷 shard | 按天或周分段执行 |

本地复现（1.13.2，SELECT INTO 丢 tag）：

```bash
curl -XPOST localhost:8086/query --data-urlencode "q=CREATE DATABASE q22"
curl -s -XPOST "localhost:8086/write?db=q22" --data-binary $'energy,meter_id=e1 raw=1 1795593600000000000\nenergy,meter_id=e2 raw=2 1795593600000000000'
for q in "SELECT raw, meter_id INTO energy_a FROM energy" "SELECT raw INTO energy_b FROM energy GROUP BY *" \
         "SELECT count(raw) FROM energy_a" "SELECT count(raw) FROM energy_b" "SHOW FIELD KEYS FROM energy_a"; do
  curl -s -G localhost:8086/query --data-urlencode db=q22 --data-urlencode "q=$q"; echo; done
```
