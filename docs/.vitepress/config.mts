import { defineConfig } from 'vitepress'
import { readFileSync } from 'node:fs'
import { fileURLToPath } from 'node:url'
import path from 'node:path'
import { buildNav } from './catalog'

const docsRoot = fileURLToPath(new URL('..', import.meta.url))

/** 读取笔记文件的第一行 H1 作为侧边栏标题，去掉“—— 学习笔记”之类的后缀 */
function titleOf(dir: string, slug: string): string {
  const file = path.join(docsRoot, dir, `${slug}.md`)
  const h1 = readFileSync(file, 'utf-8').split(/\r?\n/).find((l) => l.startsWith('# '))
  const raw = h1 ? h1.slice(2).trim() : slug
  return raw.replace(/\s*(——|—|-)\s*(学习)?笔记$/, '')
}

/** 按文件名前缀挑选一组笔记，生成侧边栏条目；新增笔记只需按命名规则放进目录并加入对应分组 */
function group(dir: string, text: string, slugs: string[]) {
  return {
    text,
    collapsed: false,
    items: slugs.map((s) => ({ text: titleOf(dir, s), link: `/${dir}/${s}` })),
  }
}

const redisSidebar = [
  { text: '学习总览', items: [{ text: '路线图与目录', link: '/redis/' }] },
  group('redis', '模块一 · 数据结构与对象', [
    'ch02-sds', 'ch03-linkedlist', 'ch04-dict', 'ch05-skiplist', 'ch06-intset', 'ch07-ziplist', 'ch08-object',
  ]),
  group('redis', '模块二 · 单机数据库', [
    'ch09-database', 'ch10-rdb', 'ch11-aof', 'ch12-event', 'ch13-client', 'ch14-server',
  ]),
  group('redis', '模块三 · 独立功能', [
    'ch18-pubsub', 'ch19-transaction', 'ch20-lua', 'ch21-sort', 'ch22-bitmap', 'ch23-slowlog', 'ch24-monitor',
  ]),
  group('redis', '模块四 · 多机数据库', ['ch15-replication', 'ch16-sentinel', 'ch17-cluster']),
  group('redis', '模块五 · 现代 Redis 补充', [
    'm5-01-eviction', 'm5-02-bigkey-hotkey', 'm5-03-cache-problems', 'm5-04-quicklist', 'm5-05-streams',
    'm5-06-multithread-io', 'm5-07-clients', 'm5-08-redlock', 'm5-09-effect-replication',
  ]),
]

const architectSidebar = [
  { text: '学习总览', items: [{ text: '目录', link: '/architect/' }] },
  group('architect', '基础知识', [
    'ch02-computer-basics', 'ch03-info-system', 'ch04-security-basics', 'ch05-software-engineering', 'ch06-database-design',
  ]),
  group('architect', '架构设计核心', [
    'ch07-architecture-basics', 'ch08-quality-attributes', 'ch09-reliability', 'ch10-evolution', 'ch11-future-tech',
  ]),
  group('architect', '架构设计理论与实践', [
    'ch12-info-architecture', 'ch13-layered', 'ch14-cloud-native', 'ch15-soa', 'ch17-communication',
    'ch18-security-architecture', 'ch19-bigdata',
  ]),
]

const mysqlSidebar = [
  { text: '学习总览', items: [{ text: '路线图与目录', link: '/mysql/' }] },
  // 每完成一篇笔记，在这里用 group('mysql', '模块名', ['slug', ...]) 追加一组
  group('mysql', '模块一 · 架构、SQL 生命周期与实验环境', ['t01-lab-env', 't02-architecture-lifecycle', 't03-select-execution', 't04-update-execution', 't05-sql-semantics', 't06-storage-engines']),
  group('mysql', '模块二 · InnoDB 物理存储', ['t07-tablespace-files', 't08-page-row-format']),
  group('mysql', '模块三 · 索引', ['t09-bplus-tree', 't10-clustered-secondary-pk', 't11-composite-index', 't12-index-design', 't13-statistics', 't14-other-indexes']),
  group('mysql', '模块四 · 优化器与查询优化', ['t15-explain', 't16-cost-model', 't17-optimizer-control', 't18-slow-query-refactor', 't19-sort-group-paging', 't20-join-subquery', 't21-common-slow-sql', 't22-slow-sql-workflow']),
  group('mysql', '模块五 · 事务、MVCC 与锁', ['t23-transaction-isolation', 't24-mvcc', 't25-locks-overview', 't26-gap-nextkey-locks', 't27-lock-diagnosis-deadlock']),
  group('mysql', '模块六 · Buffer Pool、日志与崩溃恢复', ['t28-30-bufferpool-redo-doublewrite', 't31-33-undo-binlog-recovery']),
  group('mysql', '模块七 · Schema 设计、DDL 与表结构', ['t34-35-types-normalization', 't36-38-online-ddl-partition-misc']),
  group('mysql', '模块八 · 复制、高可用与备份', ['t39-40-replication-lag', 't41-43-topology-ha-backup']),
  group('mysql', '模块九 · 性能监控、诊断与容量规划', ['t44-47-ps-metrics-config-benchmark', 't48-50-hardware-capacity-drills']),
  group('mysql', '模块十 · 分布式与数据库架构', ['t51-53-scaling-sharding-cache', 't54-55-distributed-tx-cloud-upgrade']),
]

const mqttSidebar = [
  { text: '学习总览', items: [{ text: '路线图与目录', link: '/mqtt/' }] },
  // 每完成一篇笔记，在这里用 group('mqtt', '模块名', ['slug', ...]) 追加一组
  group('mqtt', '模块一 · 全景、通识与实验环境', ['t01-iot-constraints', 't02-messaging-basics', 't03-protocol-vs-impl', 't04-lab-env']),
  group('mqtt', '模块二 · 协议基础', ['t05-packet-structure', 't06-connect', 't07-keepalive', 't08-topics', 't09-subscribe']),
  group('mqtt', '模块三 · 可靠性语义', ['t10-qos01', 't11-qos2', 't12-session', 't13-ordering-flow', 't14-retained', 't15-will', 't16-error-handling']),
  group('mqtt', '模块四 · MQTT 5.0 新特性', ['t17-reason-props', 't18-expiry-alias', 't19-shared-sub', 't20-req-resp-subopts', 't21-enhanced-auth-migration']),
  group('mqtt', '模块五 · 安全', ['t22-tls', 't23-authn', 't24-authz', 't25-device-identity']),
  group('mqtt', '模块六 · Broker 内部', ['t26-broker-arch', 't27-topic-routing', 't28-persistence-backpressure', 't29-broker-compare']),
  group('mqtt', '模块七 · 集群、高可用与桥接', ['t30-distributed-basics', 't31-cluster', 't32-access-layer', 't33-bridge']),
  group('mqtt', '模块八 · 传输与协议变体', ['t34-websocket', 't35-quic', 't36-mqtt-sn-coap']),
  group('mqtt', '模块九 · 设备接入与工业物联网', ['t37-sparkplug', 't38-uns', 't39-shadow-cmd-ota', 't40-edge-gateway', 't41-backfill-quality']),
  group('mqtt', '模块十 · 集成与客户端', ['t42-rule-engine', 't43-client-engineering', 't44-constrained-client', 't45-cloud-iot']),
  group('mqtt', '模块十一 · 运维、监控与诊断', ['t46-monitoring', 't47-troubleshooting', 't48-loadtest', 't49-packet-capture']),
  group('mqtt', '模块十二 · 架构与综合', ['t50-access-architecture', 't51-drill']),
]

const influxdbSidebar = [
  { text: '学习总览', items: [{ text: '路线图与目录', link: '/influxdb/' }] },
  // 每完成一篇笔记，在这里用 group('influxdb', '模块名', ['slug', ...]) 追加一组
  group('influxdb', '模块一 · 全景与快速入门', ['t01-overview']),
  group('influxdb', '模块二 · 数据模型', ['t02-data-model', 't03-series', 't04-rp-shard', 't05-line-protocol', 't06-schema-design']),
  group('influxdb', '模块三 · 存储引擎 TSM', ['t07-engine-history', 't08-wal-cache', 't09-tsm-file', 't10-compression', 't11-compaction', 't12-delete-update', 't13-filesystem-shard-lifecycle']),
  group('influxdb', '模块四 · 索引与基数', ['t14-inverted-index', 't15-inmem-index', 't16-tsi', 't17-high-cardinality', 't18-index-ops']),
  group('influxdb', '模块五 · InfluxQL 查询与执行', ['t19-influxql-basics', 't20-group-by-time', 't21-functions', 't22-subquery-into-schema', 't24-query-execution', 't25-query-protection', 't26-flux-in-1x']),
  group('influxdb', '模块六 · 数据生命周期、时间语义与查询成本', ['t27-rp-design', 't28-continuous-query', 't29-late-data', 't30-cumulative-counter', 't31-query-cost']),
  group('influxdb', '模块七 · 写入与接入工程', ['t32-write-api', 't33-write-tuning', 't34-telegraf-ingest', 't35-import-export-revision', 't36-ecosystem']),
  group('influxdb', '模块八 · 运维、安全与监控', ['t37-config', 't38-auth-https', 't39-backup-restore', 't40-self-monitoring', 't41-capacity-planning', 't42-upgrade-migration']),
  group('influxdb', '模块九 · 诊断、高可用与综合', ['t43-troubleshooting', 't44-ha-scaling', 't45-capstone']),
  group('influxdb', '模块十 · InfluxDB 后续版本与时序数据库选型', ['t46-influxdb-2x-3x', 't47-tsdb-landscape', 't48-tsdb-selection', 't49-influxdb3-internals']),
]

const rabbitmqSidebar = [
  { text: '学习总览', items: [{ text: '路线图与目录', link: '/rabbitmq/' }] },
  // 每完成一篇笔记，在这里用 group('rabbitmq', '模块名', ['slug', ...]) 追加一组；速览合集（专题 13～17）单独放一组 '速览合集'
  group('rabbitmq', '核心模块一 · 全景与路由', ['t01-overview', 't02-routing']),
  group('rabbitmq', '核心模块二 · 不丢：三段可靠性与端到端', [
    't03-persistence', 't04-publisher-confirms', 't05-consumer-ack', 't06-idempotency-outbox',
  ]),
  group('rabbitmq', '核心模块三 · 复制与故障', ['t07-quorum-queues', 't08-cluster-failover']),
  group('rabbitmq', '核心模块四 · 失败、延迟与积压', ['t09-dead-letter-retry', 't10-delayed-messages', 't11-flow-control-backlog']),
  group('rabbitmq', '核心模块五 · 综合', ['t12-capstone']),
  group('rabbitmq', '速览合集', ['t13-protocols-clients', 't14-queue-types', 't15-deploy-ops', 't16-monitoring-tools', 't17-ecosystem-versions']),
]

const kafkaSidebar = [
  { text: '学习总览', items: [{ text: '路线图与目录', link: '/kafka/' }] },
  // 每输出一篇笔记，在这里用 group('kafka', '模块名', ['slug', ...]) 追加；笔记文件不存在时构建会报错，只加已写出的
  // 模块：核心模块一 · 全景：日志模型 / 二 · 吞吐从哪里来 / 三 · 扩展：分区、消费者组与共享组 / 四 · 失败处理 / 五 · 复制与精确一次 / 六 · 综合；速览（专题 14～17）单独放一组 '速览合集'
  group('kafka', '核心模块一 · 全景：日志模型', ['t01-overview', 't02-log-model']),
  group('kafka', '核心模块二 · 吞吐从哪里来', ['t03-storage', 't04-producer', 't05-broker-requests', 't06-consumer-offsets']),
  group('kafka', '核心模块三 · 扩展：分区、消费者组与共享组', ['t07-consumer-groups', 't08-partition-scaling', 't09-share-groups']),
  group('kafka', '核心模块四 · 失败处理', ['t10-failure-handling']),
  group('kafka', '核心模块五 · 复制与精确一次', ['t11-replication', 't12-exactly-once']),
  group('kafka', '核心模块六 · 综合', ['t13-capstone']),
  group('kafka', '速览合集', ['t14-kraft-deploy', 't15-retention-tiered', 't16-monitoring-tools', 't17-ecosystem-versions']),
]

const javaSidebar = [
  { text: '学习总览', items: [{ text: '路线图与目录', link: '/java/' }] },
  // 每输出一篇笔记，在这里用 group('java', '模块名', ['slug', ...]) 追加；笔记文件不存在时构建会报错，只加已写出的
  // 模块：模块一 · JVM / 模块二 · 可见性与锁 / 模块三 · 核心集合 / 模块四 · 线程池与并发 / 模块五 · 网络 IO 与 Netty / 模块六 · 虚拟线程 / 模块七 · 综合
  group('java', '模块一 · JVM', ['t01-memory-layout', 't02-gc-basics', 't03-g1', 't04-gc-selection-tuning', 't05-memory-diagnosis', 't06-classloading-jit']),
  group('java', '模块二 · 可见性与锁', ['t07-jmm', 't08-synchronized', 't09-cas-atomic', 't10-aqs']),
  group('java', '模块三 · 核心集合', ['t11-hashmap-chm']),
  group('java', '模块四 · 线程池与并发', ['t12-threadpool-internals', 't13-threadpool-sizing', 't14-isolation-threadlocal-shutdown', 't15-completablefuture', 't16-thread-cpu-diagnosis']),
]

export default defineConfig({
  lang: 'zh-CN',
  title: "Engineer's Notes",
  description: '后端技术学习笔记：数据库、消息中间件、分布式与架构等',
  base: '/xbb-notes/',
  cleanUrls: true,
  lastUpdated: true,
  themeConfig: {
    // 顶部菜单由 catalog.ts 生成：大类 → 下拉菜单，小类 → 分组标题，主题 → 条目
    nav: buildNav(),
    sidebar: {
      '/redis/': redisSidebar,
      '/architect/': architectSidebar,
      '/mysql/': mysqlSidebar,
      '/mqtt/': mqttSidebar,
      '/influxdb/': influxdbSidebar,
      '/rabbitmq/': rabbitmqSidebar,
      '/kafka/': kafkaSidebar,
      '/java/': javaSidebar,
    },
    search: {
      provider: 'local',
      options: {
        translations: {
          button: { buttonText: '搜索笔记', buttonAriaLabel: '搜索笔记' },
          modal: {
            noResultsText: '没有找到相关内容',
            resetButtonTitle: '清除查询',
            footer: { selectText: '选择', navigateText: '切换', closeText: '关闭' },
          },
        },
      },
    },
    outline: { level: [2, 3], label: '本页目录' },
    docFooter: { prev: '上一篇', next: '下一篇' },
    lastUpdated: { text: '最后更新于' },
    returnToTopLabel: '回到顶部',
    sidebarMenuLabel: '目录',
    darkModeSwitchLabel: '主题',
    socialLinks: [{ icon: 'github', link: 'https://github.com/xbb1993/xbb-notes' }],
    footer: { message: '个人学习笔记，持续更新', copyright: '© xbb1993' },
  },
})
