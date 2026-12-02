# 认证、授权与 HTTPS

> 模块八 · 专题 38（☆ 实际应用）｜版本基线 1.13.2｜实验：云端 1.6.7
> 依据：1.13.2 源码 `services/httpd/handler.go`（`authenticate`、调试接口路由与 `ServeHTTP`）、`services/meta/query_authorizer.go`、`services/meta/write_authorizer.go`、`services/meta/client.go`（`Authenticate`、bcrypt 与认证缓存）、`services/httpd/config.go`、`pkg/tlsconfig`；v1 官方文档 [Authentication and authorization](https://docs.influxdata.com/influxdb/v1/administration/authentication_and_authorization/)、[Enable HTTPS](https://docs.influxdata.com/influxdb/v1/administration/https_setup/)、发布说明（1.12.3 证书热加载、1.13.1 mTLS）。
> 实验：开启认证前后各接口的行为、首个管理员的创建规则、只读用户的权限边界。

**主线位置**：专题 32 讲了写请求怎么构造，专题 37 列出了 `[http]` 的参数。本专题回答"谁能访问"：认证（你是谁）、授权（你能做什么）、传输加密（别人能不能看到），以及默认配置下哪些入口是敞开的。

---

## 1. 核心概念

### 1.1 问题：默认配置下谁都能做任何事

1.13.2 默认 `auth-enabled = false`。只要能连上 8086 端口，就能写入、查询、`DROP DATABASE`。

先区分三个概念，后面每一节都只解决其中一个：

| 概念 | 回答的问题 | InfluxDB 1.x 的机制 |
|---|---|---|
| 认证 Authentication | 请求者是谁 | 用户名 + 密码，或 JWT |
| 授权 Authorization | 这个人能做什么 | 管理员 / 普通用户 + 按库的 READ、WRITE、ALL |
| 传输加密 | 内容会不会被窃听或篡改 | HTTPS（TLS）；1.13.1 起支持 mTLS |

### 1.2 开启认证：第一个管理员怎么来

**朴素方案**：先在配置里打开 `auth-enabled = true`，再重启。问题是：此时一个用户都没有，谁来建第一个用户？

**源码中的规则**（`query_authorizer.go`）：用户数为 0 时，只允许一种语句——**第一条语句是创建管理员**（`CREATE USER ... WITH ALL PRIVILEGES`）。其他任何查询都返回 `create admin user first or disable authentication`。

**实验（云端 1.6.7，`auth-enabled = true`，空库启动）**：

```
1 无用户时查询          403 create admin user first or disable authentication
2 无用户时建普通用户     403 create admin user first or disable authentication
3 无用户时建管理员       200 成功                      ← 任何能连上端口的人都可以做这一步
4 有管理员后匿名查询     401 unable to parse authentication credentials
5 匿名写入              401 unable to parse authentication credentials
6 匿名 /debug/vars      200 返回全部运行统计            ← 开了认证仍可匿名访问
7 匿名 /ping            204
8 管理员建库、建只读用户 200
9 只读用户写入          403 "r1" user is not authorized to write to database "a38"
10 只读用户 DROP        403 ... requires admin privilege
```

由第 3 步推出一个操作要求：**开启认证后、创建管理员前，端口不能对外开放**。否则谁先连上，谁就成了管理员。推荐顺序：

```
① 在 auth-enabled = false 时（或只监听本机时）创建管理员
② 打开 auth-enabled = true，重启
③ 用管理员创建业务用户并授权
④ 再开放网络访问
```

### 1.3 认证：凭据怎么传、服务端怎么验

**四种传法**（`parseCredentials`）：

| 方式 | 写法 | 注意 |
|---|---|---|
| URL 参数 | `?u=用户名&p=密码` | 会出现在访问日志、代理日志、浏览器历史里，**不建议** |
| Basic 认证头 | `Authorization: Basic base64(用户名:密码)` | 客户端库默认用这个；必须配合 HTTPS |
| v2 兼容 Token 头 | `Authorization: Token 用户名:密码` | 给 v2 客户端库用（专题 32） |
| JWT | `Authorization: Bearer 令牌` | 需要配置 `shared-secret`；令牌里带 `username` 和过期时间 `exp` |

**服务端怎么验证密码**（`meta/client.go` 的 `Authenticate`）：

```
用户表（meta 中）存的是 bcrypt 哈希
            │
请求到达 → 查认证缓存（进程内存，按用户名）
            ├─ 命中且"加盐 SHA-256(密码)"一致 → 通过（很快）
            └─ 未命中或不一致 → bcrypt 比对（故意设计得慢）
                                 └─ 通过后把"盐 + SHA-256"放进缓存
```

- **归属与生命周期**：认证缓存属于进程，第一次认证成功时创建，进程重启就清空。
- **为什么要缓存**：bcrypt 每次比对都很耗 CPU（防暴力破解）。如果每个写请求都做一次，高频写入会被拖慢；缓存让同一用户只在第一次付出 bcrypt 的代价。
- **推论**：写入方应该用固定的服务账号，而不是每个设备一个用户。

### 1.4 授权：两级权限模型

```
用户
├─ 管理员（admin）：可以执行所有语句（建库删库、管理用户、CQ、KILL QUERY……）
└─ 普通用户：只能按库授权
      ├─ READ   该库的 SELECT、SHOW
      ├─ WRITE  该库的写入
      └─ ALL    READ + WRITE
```

常用语句：

```sql
CREATE USER writer WITH PASSWORD '******'
GRANT WRITE ON energy_db TO writer
CREATE USER grafana WITH PASSWORD '******'
GRANT READ ON energy_db TO grafana
SHOW GRANTS FOR grafana
REVOKE WRITE ON energy_db FROM writer
SET PASSWORD FOR writer = '******'
```

**局限**：OSS 只能授权到**库**一级，不能按 measurement 或 RP 授权（Enterprise 有细粒度权限）。需要隔离的数据只能放进不同的库。

建议的账号划分（不涉及具体口令）：

| 账号 | 权限 | 使用方 |
|---|---|---|
| 管理员 | admin | 只给运维，平时不用于程序 |
| 写入账号 | 业务库 WRITE | 入库服务、Telegraf |
| 只读账号 | 业务库 READ | Grafana、报表、查询服务 |
| 备份 | 不经过 HTTP 认证 | 见 1.6 节：8088 端口只监听本机 |

### 1.5 认证覆盖不到的入口

开了 `auth-enabled` 不等于所有入口都要认证。1.13.2 的规则（`handler.go`）：

| 入口 | 默认是否认证 | 控制参数 |
|---|---|---|
| `/query`、`/write`、`/api/v2/write` | 是 | `auth-enabled` |
| `/ping`、`/health`、`/status`、`/metrics` | 否 | `ping-auth-enabled = true` 后需要认证 |
| `/debug/vars`、`/debug/requests`、`/debug/pprof/*` | 否 | `pprof-auth-enabled = true`（且 `auth-enabled = true`）后需要**管理员** |
| 8088 端口（备份恢复 RPC） | 没有认证机制 | 只能靠 `bind-address = "127.0.0.1:8088"`（默认就是本机） |
| Graphite、UDP、collectd、OpenTSDB 入口 | 没有认证 | 默认都关闭，不需要就不要开 |

`/debug/vars` 会暴露库名、shard 路径、写入量等信息，`/debug/pprof` 可以抓取运行时剖析。生产环境建议同时打开 `pprof-auth-enabled`，或在网络层只允许监控机访问。

### 1.6 HTTPS 与 mTLS

**朴素方案的问题**：Basic 认证只是 base64 编码，明文 HTTP 下等于把密码直接发出去。

**HTTPS 配置**：

```toml
[http]
  https-enabled = true
  https-certificate = "/etc/ssl/influxdb.crt"   # 默认 /etc/ssl/influxdb.pem
  https-private-key = "/etc/ssl/influxdb.key"   # 不写则假定证书文件里同时含私钥
[tls]
  min-version = "tls1.2"
  # ciphers = [...] 需要时限定加密套件
```

版本演进（发布说明 + 1.13.2 源码）：

| 版本 | 新增 |
|---|---|
| 1.12.3 | 收到 `SIGHUP` 重新加载证书，换证书不用重启；`https-insecure-certificate` 允许宽松校验证书文件 |
| 1.13.1 | mTLS：`https-client-auth-type`（取值如 `RequireAndVerifyClientCert`）+ `https-client-ca`；HTTP、OpenTSDB、订阅服务都支持 |

**mTLS 是什么**：普通 HTTPS 只有客户端验证服务端证书；mTLS（mutual TLS，双向 TLS）还要求客户端出示证书，服务端用指定的 CA 验证。适合"只有持有公司签发证书的入库服务才能连"的场景，是密码之外的第二道门。

客户端侧：

```bash
curl --cacert ca.crt https://influx.example.local:8086/ping          # 正确：校验服务端证书
curl -k https://...                                                  # 跳过校验，只能用于临时排查
influx -ssl -host influx.example.local                               # CLI
```

### 1.7 串联图

```
请求到达 8086
   │
   ├─ 传输层：HTTPS?（证书 SIGHUP 热加载）── mTLS? 校验客户端证书（1.13.1+）
   │
   ├─ 路由：/debug/* /ping /metrics ── 默认不认证（ping-auth / pprof-auth 可开启）
   │
   ├─ 认证：auth-enabled?
   │     ├─ 用户数 = 0 → 只允许"创建管理员"
   │     └─ 解析凭据（URL / Basic / Token / JWT）→ 认证缓存 → bcrypt
   │
   └─ 授权：管理员 → 全部；普通用户 → 按库 READ / WRITE / ALL
          写入：WriteAuthorizer；查询：QueryAuthorizer（逐条语句检查）

8088（备份 RPC）：无认证 → 只监听 127.0.0.1
```

---

## 2. 易混淆/易错点

| 错误理解 | 正确理解 |
|---|---|
| 打开 `auth-enabled` 就全部受保护了 | `/debug/*`、`/ping`、`/metrics` 默认仍匿名可访问；8088 端口没有认证 |
| 开启认证后先重启、再慢慢建管理员也没关系 | 用户数为 0 时谁都能建管理员，这段时间端口不能暴露 |
| 普通用户可以按 measurement 授权 | OSS 只能按库授权 |
| `GRANT ALL ON db` 等于管理员 | 只是该库的读写；管理员是 `WITH ALL PRIVILEGES` 或 `GRANT ALL PRIVILEGES TO 用户` |
| 每个设备一个账号更安全 | 认证缓存按用户名生效；大量账号会反复付出 bcrypt 代价，且 OSS 无法按 measurement 隔离，收益很小 |
| 用 `?u=&p=` 传密码方便 | 会进入各种日志；用请求头 |
| HTTPS 证书过期必须停服 | 1.12.3 起 `SIGHUP` 即可重新加载 |

---

## 3. 与其他章节的关联

| 章节 | 关联 |
|---|---|
| 专题 32 | 四种凭据写法；401/403 的含义 |
| 专题 37 | `[http]`、`[tls]` 参数与默认值 |
| 专题 39 | 8088 端口与备份恢复 |
| 专题 40 | `/debug/vars` 与 `/debug/pprof` 是监控入口，也是暴露面 |
| 专题 46 | 2.x 改为 token 鉴权；3.x 的令牌体系 |
| MQTT 专题 22～24 | 认证、ACL、TLS 的思路可以对照 |

---

## 4. 复习 checklist

- [ ] 能区分认证、授权、传输加密，并说出 1.x 分别用什么机制
- [ ] 能说出用户数为 0 时的特殊规则，以及由此推出的开启认证顺序
- [ ] 能说出四种凭据传法及各自风险
- [ ] 能解释认证缓存为什么存在，以及它对"账号怎么划分"的影响
- [ ] 能写出建用户、授权、查授权、改密码的语句
- [ ] 能列出开启认证后仍然匿名可访问的入口，以及对应的开关
- [ ] 能写出 HTTPS 的最小配置，说出 1.12.3 与 1.13.1 在 TLS 上的新增能力

---

## 5. 诊断实践

| 现象 | 原因 | 处理 |
|---|---|---|
| 所有查询返回 `create admin user first or disable authentication` | 开了认证但没有用户 | 立刻创建管理员（并确认端口未暴露） |
| 401 `unable to parse authentication credentials` | 没带凭据或格式不对 | 检查客户端认证配置 |
| 401 `authorization failed` | 用户名或密码错 | 核对账号；注意密码中特殊字符的转义 |
| 403 `not authorized to write to database` | 用户没有该库 WRITE 权限 | `GRANT WRITE ON 库 TO 用户` |
| 403 `requires admin privilege` | 普通用户执行了管理语句 | 换管理员执行，或调整流程 |
| 安全扫描报告 `/debug/pprof` 可匿名访问 | 默认 `pprof-auth-enabled = false` | 打开 `pprof-auth-enabled`，或网络层限制 |
| 换证书后客户端仍报过期 | 未重启也未发送 `SIGHUP`（1.12.3 前只能重启） | `kill -HUP` 进程，或重启 |

本地复现（1.13.2，开启认证的空库）：

```bash
# influxdb.conf: [http] auth-enabled = true，空数据目录启动
curl -s -G localhost:8086/query --data-urlencode "q=SHOW DATABASES"          # 403 create admin user first
curl -s -XPOST localhost:8086/query --data-urlencode "q=CREATE USER admin1 WITH PASSWORD 'change-me' WITH ALL PRIVILEGES"
curl -s -G localhost:8086/query --data-urlencode "q=SHOW DATABASES"          # 401
curl -s localhost:8086/debug/vars | head -c 200                               # 200（默认不认证）
# 打开 pprof-auth-enabled = true 后重启，再访问 /debug/vars：需要管理员凭据
```
