# 采集与接入：Telegraf 与其他协议

> 模块七 · 专题 34（☆ 实际应用）｜版本基线 InfluxDB 1.13.2、Telegraf v1｜无新增实验
> 依据：Telegraf 官方文档 [Agent configuration](https://docs.influxdata.com/telegraf/v1/configuration/agent/)；InfluxDB 1.13.2 源码 `services/`（graphite、collectd、opentsdb、udp 等内置服务）。

**主线位置**：专题 32、33 讲的是"自己写入库服务"。另一种做法是用通用的采集代理 Telegraf 承担"接收 → 转换 → 批量写入"。本专题讲它的工作方式、与 MQTT 接入的结合，以及什么时候该用、什么时候自己写。

---

## 1. 核心概念

### 1.1 Telegraf 是什么

Telegraf 是 InfluxData 的插件式采集代理，一条流水线四类插件：

```
inputs（采集/接收）→ processors（逐条处理）→ aggregators（窗口聚合）→ outputs（写出）
 mqtt_consumer          rename、converter          basicstats           influxdb（1.x）
 cpu / mem / modbus …   starlark（脚本）           …                    influxdb_v2、kafka …
```

每条数据在 Telegraf 内部是一个 metric（measurement + tag + field + 时间戳），与 InfluxDB 的点一一对应。

### 1.2 批量与缓冲：它替你做了专题 33 的事

agent 配置（官方文档默认值）：

| 参数 | 默认 | 含义 |
|---|---|---|
| `interval` | 10s | 输入插件的采集间隔（对 mqtt_consumer 这类服务型输入无意义） |
| `metric_batch_size` | 1000 | 每次写出的最大条数 |
| `flush_interval` | 10s | 写出间隔；实际间隔最长为 flush_interval + flush_jitter |
| `flush_jitter` | 0s | 写出时间的随机抖动，避免大量 Telegraf 同时写 |
| `metric_buffer_limit` | 10000 | 每个 output 未写出的缓冲上限；**满了以后最旧的数据被新数据覆盖** |
| `buffer_strategy` | memory | 设为 disk 时未写出的数据落盘（需配置 `buffer_directory`） |
| `precision` | 0s | 对采集时间戳取整（服务型输入不生效） |

两点要注意：

- 默认批大小 1000，专题 33 实测 1000 的吞吐约为 5000～10000 的一半；写入量大时可以调大 `metric_batch_size`。
- **缓冲满了会丢最旧的数据**：InfluxDB 停机时间 × 写入速率超过 `metric_buffer_limit`，数据就开始丢失。默认 10000 条，按每秒 1000 条只够 10 秒。要么调大缓冲，要么用 `buffer_strategy = "disk"`，要么在上游（MQTT 持久会话、消息队列）保留数据。

### 1.3 与 MQTT 接入结合

```
电表 ─MQTT─► Broker ─► Telegraf inputs.mqtt_consumer ─► processors（解析、改名、类型转换）─► outputs.influxdb ─► InfluxDB
```

- `mqtt_consumer` 订阅主题，按 `data_format`（如 json、json_v2）把消息解析成 metric；主题中的层级可以提取成 tag。
- 不丢数据要靠两端配合（MQTT 专题中的 QoS 与持久会话）：QoS 1 + 持久会话让 Broker 在 Telegraf 断线期间保留消息；Telegraf 的缓冲在 InfluxDB 不可用时保留数据。两段中任何一段溢出都会丢数据。
- 时间戳：要从消息体中取设备采样时间作为点的时间（json 解析器可指定时间字段），否则 Telegraf 用接收时间，补传的数据会全部落在补传时刻（专题 29 的幂等前提被破坏）。

### 1.4 Telegraf 做不好的事

| 需求 | Telegraf | 自写入库服务 |
|---|---|---|
| 解析、改名、类型转换、批量写入 | 擅长（配置即可） | 要自己写 |
| 计算 diff：需要每块表的上一条读数，并处理补传、换表、归零（专题 30） | 不擅长：processors 是逐条无状态的，starlark 能保存少量状态，但没有查库、修正后一点、跨实例共享状态的能力 | 适合 |
| 写失败的精细处理（区分可重试与不可重试，专题 32） | 统一重试，缓冲满则丢最旧 | 可以按状态码分类处理 |
| 运维 | 标准化、插件多 | 自己维护 |

所以对你们的 raw + diff 场景，常见的分工是：**带状态的计算（diff、acc）放在自写的入库服务里；纯转发、监控类采集（服务器指标、InfluxDB 自身指标）交给 Telegraf**。

### 1.5 InfluxDB 1.x 内置的其他接入协议

1.13.2 源码中仍保留以下内置服务，配置中默认都不启用：

| 协议 | 用途 | 注意 |
|---|---|---|
| Graphite | 兼容 Graphite 的明文协议，按模板把指标名拆成 measurement 与 tag | 模板配置复杂 |
| OpenTSDB | 兼容 OpenTSDB 的 telnet / HTTP 写入 | — |
| collectd | 接收 collectd 的二进制协议 | 需要 types.db |
| UDP | line protocol over UDP | **没有确认**，丢包无感知；只适合可以容忍丢失的指标 |

新系统一般不再使用这些协议，而是统一走 HTTP（或经 Telegraf 转换）。

### 1.6 串联图

```
电表 ─MQTT(QoS1+持久会话)─► Broker ─► 入库服务 或 Telegraf
                                         │
           Telegraf：inputs → processors → aggregators → outputs
             批量 metric_batch_size=1000、flush_interval=10s
             缓冲 metric_buffer_limit=10000，满则覆盖最旧；可改 disk
             时间戳要取消息体中的采样时间
           入库服务：带状态的计算（diff、acc、补传修正），精细失败处理
                                         ▼
                                   InfluxDB /write
内置协议（Graphite / OpenTSDB / collectd / UDP）：默认关闭，新系统不推荐；UDP 无确认
```

---

## 2. 易混淆/易错点

| 错误理解 | 正确理解 |
|---|---|
| Telegraf 会无限缓冲直到 InfluxDB 恢复 | 每个 output 默认只缓冲 10000 条，满了覆盖最旧的 |
| 用了 Telegraf，数据就不会丢 | Broker 端（QoS、持久会话）和 Telegraf 缓冲都要够，任何一段溢出都会丢 |
| Telegraf 默认用消息里的时间 | 不配置时间字段时使用接收时间，补传数据会落在补传时刻 |
| Telegraf 可以替代入库服务算 diff | 处理器逐条无状态，带状态、需查库、需修正前后点的计算不适合 |
| UDP 写入更快所以更好 | 没有确认，丢包无感知 |
| Telegraf 默认批大小就是最优 | 默认 1000，大流量时可调大到 5000～10000（专题 33） |

---

## 3. 与其他章节的关联

| 章节 | 关联 |
|---|---|
| 专题 29、30 | 补传的时间戳；diff 计算为什么放在入库服务 |
| 专题 32 | 写入失败的分类处理 |
| 专题 33 | 批大小对吞吐的影响 |
| 专题 40 | 用 Telegraf 采集 InfluxDB 自身指标 |
| MQTT 专题 41、42、50 | QoS、持久会话、规则引擎与接入方案 |

---

## 4. 复习 checklist

- [ ] 能说出 Telegraf 四类插件与数据流
- [ ] 能说出批量与缓冲相关的五个参数及默认值，以及缓冲满时的行为
- [ ] 能说出 MQTT → Telegraf → InfluxDB 不丢数据的条件
- [ ] 能说出为什么 diff 计算适合放在自写入库服务
- [ ] 能说出 1.x 内置的四种接入协议及其局限

---

## 5. 诊断实践

| 现象 | 原因 | 处理 |
|---|---|---|
| InfluxDB 重启后有一段数据缺失 | Telegraf 缓冲溢出，覆盖了最旧的数据 | 调大 `metric_buffer_limit` 或用 disk 缓冲；上游保留消息 |
| 补传的数据时间全是同一时刻 | 未从消息体取时间戳 | 配置解析器的时间字段 |
| Telegraf 日志中出现 buffer fullness 告警 | 写出速度跟不上 | 调大批大小、检查 InfluxDB 写入延迟 |
| 某些消息解析失败被丢弃 | data_format 与消息结构不符 | 检查解析配置，开启调试日志 |
