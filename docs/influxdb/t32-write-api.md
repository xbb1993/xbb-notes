# 写入 API 与客户端

> 模块七 · 专题 32（★ 实际应用）｜版本基线 1.13.2｜实验：云端 1.6.7
> 依据：1.13.2 源码 `services/httpd/handler.go`（`serveWrite`、`serveWriteV2`、`bucket2dbrp`、`Throttler`）、`services/httpd/config.go`、`coordinator/points_writer.go`、`errors.go`（`IsClientError`）；v1 官方文档 [Client libraries](https://docs.influxdata.com/influxdb/v1/tools/api_client_libraries/)、[Line protocol tutorial](https://docs.influxdata.com/influxdb/v1/write_protocols/line_protocol_tutorial/)。
> 实验：各种写入失败对应的 HTTP 状态码与响应体。

**主线位置**：模块三讲了一个写请求进入服务端之后的路径（WAL、Cache，专题 8）。本专题讲它进入服务端之前和返回之后：请求怎么构造、响应怎么解读、失败了要不要重试。这是入库服务（你们的 receiver）最直接打交道的一层。

---

## 1. 核心概念

### 1.1 一次写请求的全貌

```
客户端（入库服务）
  POST /write?db=energy_db&rp=raw&precision=s
  Header: Content-Encoding: gzip（可选）、Authorization（开启认证时）
  Body:   多行 line protocol（专题 5）
        ▼
httpd（services/httpd）
  ① 限流（可选）：max-concurrent-write-limit / max-enqueued-write-limit   → 503
  ② 读 body：超过 max-body-size（默认 25 MB）                           → 413
  ③ 校验库：库不存在                                                    → 404
  ④ 解析 line protocol：有坏行                                          → 坏行丢弃，记下错误
        ▼
coordinator.PointsWriter
  ⑤ 按 RP 找到每个点所属的 shard（专题 4）；超出保留期 / 写入窗口的点丢弃（专题 27）
  ⑥ 各 shard 并行写入：Cache → WAL → fsync（专题 8）；超过 write-timeout（10 s）→ 500 timeout
        ▼
响应：全部成功 204；部分失败 400；服务端错误 500
```

### 1.2 请求参数

| 参数 | 说明 | 不写时 |
|---|---|---|
| `db` | 库名 | 必填 |
| `rp` | 保留策略 | 写入默认 RP（专题 27） |
| `precision` | 时间戳单位：`n`/`u`/`ms`/`s`/`m`/`h` | 按纳秒解析（秒级时间戳会落到 1970 年，专题 5） |
| `u`、`p` 或 `Authorization` 头 | 开启认证时的凭据 | — |
| `consistency` | 集群版写一致性 | 单机无意义 |

**v2 兼容接口**（1.8 起，1.13.2 源码 `serveWriteV2`）：`POST /api/v2/write?bucket=库/RP&precision=s`，`Authorization: Token 用户名:密码`。bucket 没有斜杠时整个当作库名、RP 用默认值。v2 版本的客户端库就是通过这个接口写 1.x 的。

### 1.3 响应：状态码与重试

**实验（云端 1.6.7）**：

```
204 正常            (204, '')
404 库不存在         (404, '{"error":"database not found: \"nope\""}')
400 解析错误         (400, '{"error":"unable to parse 'm,meter_id=a raw= 1': missing field value"}')
400 部分写入(类型)    (400, '{"error":"partial write: field type conflict: input field \"raw\" ... dropped=1"}')
    → 同一请求中的好行已写入（count = 2）
204 gzip 写入        (204, '')
413 超过 max-body-size    (413, '{"error":"Request Entity Too Large"}')
RP 不存在            (500, '{"error":"retention policy not found: nope"}')     ← 不是 404
```

逐行解读：

- **400 不等于"什么都没写"**：部分写入时好行已经落库，只有坏行被丢弃（专题 5）。
- **RP 不存在返回 500**：源码 `errors.go` 的 `IsClientError` 只把字段类型冲突归为客户端错误，其他错误（包括 RP 不存在）一律走 500。1.13.2 源码的分支与 1.6.7 一致。
- 这意味着**不能简单地"5xx 就重试"**：RP 不存在的 500 重试多少次都不会成功。

| 状态码 | 含义 | 重试 |
|---|---|---|
| 204 | 全部写入，已 fsync（专题 8） | — |
| 400 | 解析错误或部分写入（类型冲突、超出保留期、写入窗口） | **不重试**；记录错误、修正数据（好行已写入，重试只会重复写入同样的好行，覆盖写无害但浪费） |
| 401 / 403 | 认证失败 / 无权限 | 不重试；告警 |
| 404 | 库不存在 | 不重试；告警 |
| 413 | 请求体过大 | 拆小批次后重试 |
| 500 | 服务端错误：写超时（`timeout`）、Cache 超限（`cache-max-memory-size exceeded`，专题 8）、RP 不存在等 | **看错误信息**：timeout、cache 超限可退避重试；RP 不存在不重试 |
| 503 | 写入限流（`request throttled`） | 退避重试 |

**重试的前提是幂等**：点的身份 = measurement + tag + 时间戳（专题 2），同一批数据重写一次就是覆盖，前提是时间戳由客户端给出（设备采样时间），不能依赖服务端打时间。超时的 500 尤其要注意：官方文档说明超时后服务端可能仍在继续写入，只是客户端拿不到确认，所以重试一定要基于幂等。

### 1.4 服务端与写入相关的配置（1.13.2 源码默认值）

| 配置 | 默认 | 作用 |
|---|---|---|
| `[http] max-body-size` | 25 MB（25e6 字节） | 单个请求体上限，超过返回 413；0 表示不限 |
| `[http] max-concurrent-write-limit` | 0（不限） | 同时处理的写请求数 |
| `[http] max-enqueued-write-limit` | 0（不限） | 排队等待的写请求数，满了返回 503 |
| `[http] enqueued-write-timeout` | 30 s | 排队超时，返回 503 |
| `[coordinator] write-timeout` | 10 s | 写入各 shard 的总超时，返回 500 timeout |
| `[data] cache-max-memory-size` | 1 GB | 单个 shard 的 Cache 上限，超过返回 500（专题 8） |

### 1.5 客户端的选择

- 官方 v1 文档目前列出的客户端库都是 **v2 客户端**（`influxdb-client-java`、`influxdb-client-go`、`influxdb-client-python` 等），文档说明它们同时支持 1.8+ 和 2.x：库名和 RP 会被转换成 bucket（即走 1.2 节的 v2 兼容接口）。
- 同一页文档也说，新接触 1.x 时建议使用 1.x 客户端与 InfluxQL；1.x 原生客户端（如 influxdb-java、Go 的 influxdb1-client）仍然可以使用，维护状态请以各仓库为准（未逐一核实）。
- 直接用 HTTP 也完全可行：1.x 的写入协议就是"POST 一段 line protocol 文本"，自己拼接加连接池往往更可控。

无论用哪种客户端，都要确认它的这几项行为：

| 行为 | 要确认的点 |
|---|---|
| 批量 | 是否攒批、批大小、最长等待时间（专题 33 实测批大小的影响） |
| 时间戳 | 是否由客户端带上、精度设置 |
| 失败处理 | 4xx 是否被当成可重试；重试次数、退避；重试队列满了怎么办（丢弃最旧还是阻塞） |
| 异步 | 异步写入时，失败是否能回调通知到业务；进程退出前是否 flush |
| tag 排序 | 是否按 key 排序后再发送（官方建议，专题 33） |

### 1.6 写入失败时，数据去哪里了

入库服务要对"写失败的数据"有明确去向，否则会在 InfluxDB 不可用时静默丢数据：

```
上报 → 入库服务 → 写 InfluxDB
                    ├─ 204：确认（MQTT 场景中此时才 ACK，或提交消费位点）
                    ├─ 可重试错误：退避重试；超过上限 → 落本地或消息队列，稍后补写
                    └─ 不可重试错误：记录 + 告警，进入人工处理队列
```

这与 MQTT 专题中"收到 ACK 之前不删除"的思路一致：确认点放在 InfluxDB 返回 204 之后。

### 1.7 串联图

```
POST /write?db&rp&precision  (+gzip, +auth)        或 /api/v2/write?bucket=db/rp（1.8+）
  ① 限流 → 503        ② body > 25MB → 413        ③ 库不存在 → 404
  ④ 解析：坏行丢弃     ⑤ 映射 shard：超保留期/写入窗口丢弃     ⑥ Cache→WAL→fsync，> 10s → 500 timeout
  ▼
204 全部成功 │ 400 部分写入（好行已写）│ 500 看错误信息（timeout/cache 可重试，RP 不存在不可重试）│ 503 退避
重试前提：客户端时间戳 → 覆盖写幂等
入库服务：204 之后才确认；失败数据要有去向（重试 → 落盘/队列 → 补写）
```

---

## 2. 易混淆/易错点

| 错误理解 | 正确理解 |
|---|---|
| 400 说明整批都没写进去 | 部分写入时好行已经写入，只丢弃坏行 |
| 5xx 都可以重试 | RP 不存在也返回 500，重试永远失败；要看错误信息 |
| 4xx 重试几次可能就好了 | 400/404/403 是数据或配置问题，重试无效 |
| 超时就是没写进去 | 服务端可能仍在写；重试必须基于幂等（客户端时间戳） |
| 不写 rp 就会报错 | 写到默认 RP（可能不是你以为的那个） |
| 不写 precision 时服务端会自动识别 | 一律按纳秒解析 |
| 官方 v1 文档列出的客户端都是 v1 专用 | 列出的是 v2 客户端，通过 1.8+ 的兼容接口写 1.x |
| 204 返回时数据可能还在内存里 | 204 在 WAL fsync 之后才返回（专题 8） |

---

## 3. 与其他章节的关联

| 章节 | 关联 |
|---|---|
| 专题 2、5 | 点的身份与覆盖写；line protocol 语法、部分写入、precision |
| 专题 8 | 204 之前的写入路径；Cache 超限的 500 |
| 专题 27 | 默认 RP；写入窗口导致的丢弃 |
| 专题 29、30 | 幂等重试、补传；入库服务计算 diff |
| 专题 33 | 批大小、并发、gzip 的实测影响 |
| 专题 34 | Telegraf 作为通用写入方 |
| 专题 38 | 认证与 HTTPS |
| MQTT 专题 41、50 | 确认点与断网补传 |

---

## 4. 复习 checklist

- [ ] 能画出一次写请求在服务端的六个步骤，以及每一步对应的失败状态码
- [ ] 能说出 `db`、`rp`、`precision` 不写时的行为
- [ ] 能写出 v2 兼容接口的 URL 与认证格式
- [ ] 能按状态码和错误信息判断是否重试，并说出 RP 不存在为什么是 500
- [ ] 能说出写入相关的六个服务端配置及默认值
- [ ] 能说出选择或审查客户端时要确认的五项行为
- [ ] 能设计入库服务的失败数据去向

---

## 5. 诊断实践

| 现象 | 原因 | 处理 |
|---|---|---|
| 写入方日志全是 400，但库里有数据 | 部分写入，只丢了坏行 | 看错误信息中的 `dropped` 与原因，修正写入方 |
| 持续 500 `retention policy not found` | rp 参数写错或 RP 被删 | 修正 rp；不要无限重试 |
| 间歇性 500 `timeout` | 写入慢：压实、磁盘、Cache 快照 | 看磁盘 IO 与压实（专题 11、33）；退避重试 |
| 500 `cache-max-memory-size exceeded` | 单个 shard 的 Cache 写满（批量回填同一 shard） | 降低单 shard 写入速率；专题 8 |
| 413 | 单个请求超过 25 MB | 减小批次 |
| 503 `request throttled` | 开启了写入限流且排队满或超时 | 调整限流参数或写入速率 |
| 数据落到 1970 年 | 没写 precision | 加 `precision=s` |
| InfluxDB 重启期间数据丢失 | 入库服务没有失败去向 | 重试 + 本地落盘或队列 |

本地复现（1.13.2，状态码）：

```bash
curl -XPOST localhost:8086/query --data-urlencode "q=CREATE DATABASE w32"
curl -i -XPOST "localhost:8086/write?db=nope" --data-binary 'm v=1'                      # 404
curl -i -XPOST "localhost:8086/write?db=w32&rp=nope" --data-binary 'm v=1'               # 500
curl -i -XPOST "localhost:8086/write?db=w32&precision=s" --data-binary $'m raw="x" 1795593900\nm raw=2 1795594200'   # 400 部分写入
curl -i -XPOST "localhost:8086/api/v2/write?bucket=w32/autogen&precision=s" --data-binary 'm raw=3 1795594500'      # 204
```
