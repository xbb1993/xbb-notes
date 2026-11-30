# InfluxQL 基础：SELECT、WHERE、时间范围与过滤差异

> 模块五 · 专题 19（★ 兼顾）｜版本基线 1.13.2｜实验：云端 1.6.7
> 依据：v1 官方文档 [Explore data using InfluxQL](https://docs.influxdata.com/influxdb/v1/query_language/explore-data/)。实验只验证反直觉的行为：静默返回空结果、默认时间范围等。

**主线位置**：从"存"转到"取"。一条查询要回答三个问题：哪段时间、哪些 series、哪些 field，分别对应 shard、索引、TSM key。

---

## 1. 核心概念

### 1.1 样例数据

```
meter,meter_id=m1,site=s1 kwh=1000.0,power=10,status="ok"   UTC 11-29 23:00 起每 15 分钟一次，共 8 个点
meter,meter_id=m2,site=s1 ...  /  meter,meter_id=m3,site=s2 ...
meter,meter_id=m1,site=s1 kwh=9999.0,status="clock_skew"     ← 时钟快了 1 天的"未来点"
meter,meter_id=m9,site=s9,status=online kwh=1.0,status="field_value"   ← tag 与 field 同名
```

数据跨过了 UTC 周一零点，所以落在两个 7 天 shard 中（专题 4）。

### 1.2 查询骨架：三问对应三种结构

```
SELECT kwh            → 哪些 field   → TSM key：series key#!~#kwh（专题 9）
FROM meter WHERE meter_id='m1'
                      → 哪些 series  → 倒排索引：meter_id=m1 → series ID 集合（专题 14）
time > now() - 3h     → 哪段时间     → 选 shard（专题 4）
```

### 1.3 时间范围

**默认范围（官方文档）**：

| 查询形式 | 默认时间范围 |
|---|---|
| 不带 `GROUP BY time()` | 1677 年到 2262 年，**包括未来** |
| 带 `GROUP BY time()` | 1677 年到 `now()` |

```
▶ SELECT count(kwh) FROM meter WHERE meter_id='m1'          → 9（含未来点）
▶ SELECT last(kwh) FROM meter WHERE meter_id='m1'           → 2026-12-01T01:36:05Z 9999
▶ ... AND time > now() - 3h GROUP BY time(1h)               → 22:00 0 / 23:00 4 / 00:00 4 / 01:00 0
```

- 一块表时钟快了，"取最新读数"就会一直拿到错误值，直到那个时间真正到来。**要写明 `time <= now()`。**
- 不写时间条件，查询要打开这个 RP 的所有 shard（专题 24、25）。
- 聚合结果的 `1970-01-01` 是查询下界（无下界时显示为纪元 0），不是数据时间。

**时间写法**：

| 写法 | 示例 | 注意 |
|---|---|---|
| RFC3339 | `time >= '2026-11-30T00:00:00Z'` | 单引号；默认 UTC，带时区写偏移 |
| 相对 | `time > now() - 1h` | 单位 `ns u ms s m h d w` |
| 纪元整数 | `time >= 1795593600s` | 不带单位按纳秒 |

**时间条件不能用 OR**：

```
▶ ... AND (time < now() - 100m OR time > now() - 50m)   → （空，不报错）
▶ ... AND time < now() - 100m                           → 4
```

### 1.4 tag 过滤与 field 过滤

```
▶ EXPLAIN ... WHERE meter_id='m1' AND time < now()   → SHARDS: 2  SERIES: 2  CACHED VALUES: 8
▶ EXPLAIN ... WHERE kwh > 2900 AND time < now()      → SHARDS: 2  SERIES: 7  CACHED VALUES: 50
```

- tag 条件：索引只找到 m1，这条 series 在 2 个 shard 中各算一次。
- field 条件：时间范围内所有 series 都要读（3 表 × 2 shard + m9），读出后再逐行过滤。

```
tag 条件：  索引 ──► 少量 series ──► 只读它们的块
field 条件：所有 series ──► 全部读出 ──► 逐行过滤（块级跳不过，专题 14）
```

| | tag | field |
|---|---|---|
| 支持的比较 | `=`、`!=`/`<>`、`=~`、`!~` | 另有 `>`、`<`、`>=`、`<=`、数值运算 |
| 比较方式 | 按字符串（`'9' > '10'`） | 按类型 |
| 代价 | 由索引过滤 series | 读全部 series 后过滤 |

### 1.5 引号：单引号是值，双引号是名字

```
▶ WHERE meter_id='m1'   → 8
▶ WHERE meter_id="m1"   → （空）   双引号是标识符：比较 meter_id 与名为 m1 的字段
▶ WHERE meter_id=m1     → （空）
```

| 东西 | 引号 | 示例 |
|---|---|---|
| tag 值、字符串 field 值、时间字符串 | 单引号 | `meter_id='m1'`、`status='ok'` |
| 含特殊字符或是关键字的名字 | 双引号 | `"my-measurement"`、`"name"` |
| 普通名字 | 可加可不加 | `meter` 与 `"meter"` 等价 |
| 数值、布尔 | 不加 | `kwh > 2900` |

### 1.6 SELECT 子句的规则

```
▶ SELECT meter_id FROM meter ...                  → （空）只选 tag 不返回数据
▶ SELECT meter_id, kwh FROM meter ... LIMIT 2     → 23:00 m1 1000 / 23:00 m9 1
▶ SELECT status FROM meter WHERE meter_id='m9'    → field_value（重名默认取 field）
▶ SELECT status::tag, status::field, kwh ...      → online | field_value | 1
▶ SELECT kwh FROM meter WHERE status='online'     → （空）WHERE 也按 field 处理
▶ SELECT kwh FROM meter WHERE status::tag='online'→ 1
▶ SELECT kwh, power, kwh / power ... ORDER BY time DESC LIMIT 2
      00:45  1017.5  17  59.85
```

- 至少要选一个 field；只列 tag 值用 `SHOW TAG VALUES`。
- tag 与 field 同名时默认按 field，用 `::tag`/`::field` 区分。
- `SELECT *` 按整个 measurement 的字段集合展开（device_data 返回 4502 列，专题 17）。
- 同一个点内的 field 可以做四则运算；跨 measurement 不行。
- 排序只支持 `ORDER BY time [DESC]`。

### 1.7 结果的形状：分组、LIMIT、SLIMIT

```
▶ ... WHERE site='s1' LIMIT 2               → 23:00 1000 / 23:00 2000（m1、m2 混在一起，看不出来源）
▶ ... GROUP BY * LIMIT 2                    → m1 两行、m2 两行
▶ ... GROUP BY * SLIMIT 1                   → 只有 m1 一组，组内 8 行
```

| 子句 | 限制 | 单位 |
|---|---|---|
| `LIMIT`/`OFFSET` | 每组返回的点数 | 点 |
| `SLIMIT`/`SOFFSET` | 返回的组数 | 组（series） |

不分组时所有 series 按时间合并成一张表；`GROUP BY *` 即每条 series 一组。

### 1.8 串联图

```
SELECT <field> FROM <db.rp.measurement> WHERE <tag 条件> AND <field 条件> AND <time 范围>
   │            │                          │                │                 └─► 选 shard；不写 → 无 GROUP BY time 时包括未来；OR → 空
   │            │                          │                └─► 读出全部 series 后逐行过滤
   │            │                          └─► 索引 → series ID 集合（= != =~ !~，按字符串比较）
   │            └─► 默认 RP；非默认要写全
   └─► TSM key（至少一个 field；* 展开整张表；重名取 field，用 ::tag 区分）
   ▼
结果：不分组 → 合并为一张表；GROUP BY → 每组一张表；LIMIT 按组限点数，SLIMIT 限组数；只能 ORDER BY time
引号：单引号 = 值，双引号 = 名字；写错只返回空
```

---

## 2. 易混淆/易错点

| SQL 习惯 / 错误理解 | InfluxQL 中 | 后果 |
|---|---|---|
| 字符串用单引号或双引号都行 | 双引号是标识符 | 静默返回空 |
| WHERE 可以用 OR 组合任意条件 | 时间条件不能 OR | 静默返回空 |
| 不写时间条件就是全部历史 | 无 GROUP BY time 时包括未来 | 未来点污染结果，且扫描所有 shard |
| 可以只选维度列 | 至少一个 field | 静默返回空 |
| tag 与 field 同名时按 tag 过滤 | 默认按 field | 静默返回空 |
| `ORDER BY 任意列` | 只能按 time | 语法错误 |
| 可以跨表 JOIN | 不支持 | 应用层处理 |
| LIMIT 限制总行数 | 有 GROUP BY 时按组 | 行数多于预期 |
| 不分组时结果能看出每行来自哪条 series | 所有 series 合并 | 需要加 tag 列或 GROUP BY |
| 索引列和普通列过滤代价差不多 | tag 走索引，field 读全部 series | 差几个数量级 |
| 聚合结果的时间是数据时间 | 是窗口起点或查询下界 | 误读时间 |

---

## 3. 与其他章节的关联

| 章节 | 关联 |
|---|---|
| 专题 2、6 | 类型冲突导致数据被静默忽略；tag 按字符串比较；跨 measurement 无法运算；`name` 需加引号 |
| 专题 4 | 时间范围决定打开哪些 shard；7 天 shard 从周一开始 |
| 专题 9 | SELECT 的 field 对应 TSM key |
| 专题 14 | tag 过滤走倒排索引，field 过滤跳不过块；`!=` 的语义 |
| 专题 17 | `SELECT *` 在宽表上的代价 |
| 专题 20、21 | GROUP BY time 与聚合函数 |
| 专题 24、25 | 无时间范围、field 过滤为什么慢，以及如何防护 |

---

## 4. 复习 checklist

- [ ] 能把一条查询拆成"时间 / series / field"三问，并对应到 shard、索引、TSM key
- [ ] 能说出两种默认时间范围，以及未来点的危害
- [ ] 能写出三种时间表达式，知道时间条件不能用 OR
- [ ] 能用 EXPLAIN 的 SERIES 数说明 tag 过滤与 field 过滤的差异
- [ ] 能说清单引号与双引号的用途，以及写错的后果
- [ ] 能说出 SELECT 的四条规则（至少一个 field、重名、`*`、同点运算）
- [ ] 能区分 LIMIT 与 SLIMIT，并说出不分组时结果的形状

---

## 5. 诊断实践

查询返回空时按顺序检查：

```
① 引号：tag 值是不是双引号或没加引号？
② 时间：有没有 OR 连接时间范围？时间字符串是否单引号？时区对不对？
③ SELECT：是不是只选了 tag？
④ 重名：WHERE 中的名字是否同时是 tag 和 field？（加 ::tag）
⑤ RP：数据在非默认 RP 时，FROM 要写全 "库"."RP"."表"
⑥ 类型：同一 field 在不同 shard 类型不同，部分数据会被静默忽略（专题 2）
```

结果"不对"时：有没有时间上界（未来点）？多条 series 是否被合并成了一张表？

本地复现（1.13.2）：

```bash
curl -XPOST localhost:8086/query --data-urlencode "q=CREATE DATABASE q19"
NOW=$(date +%s); T0=$(( (NOW/3600-2)*3600 ))
for k in 0 1 2 3; do curl -s -XPOST "localhost:8086/write?db=q19&precision=s" \
  --data-binary "meter,meter_id=m1,site=s1 kwh=$((1000+k)) $((T0+k*900))"; done
curl -s -XPOST "localhost:8086/write?db=q19&precision=s" --data-binary "meter,meter_id=m1,site=s1 kwh=9999 $((NOW+86400))"
for q in "SELECT last(kwh) FROM meter" "SELECT last(kwh) FROM meter WHERE time <= now()" \
         "SELECT count(kwh) FROM meter WHERE meter_id=\"m1\""; do
  curl -s -G localhost:8086/query --data-urlencode db=q19 --data-urlencode "q=$q"; echo; done
```
