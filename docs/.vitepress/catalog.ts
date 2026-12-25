/**
 * 学习全景目录：顶部菜单、首页、/landscape 页面共用这一份数据。
 *
 * 结构：大类（顶部菜单） → 小类（下拉菜单里的分组标题） → 主题（下拉菜单里的条目）
 *
 * 新增一个学习主题时：
 *   1. 在对应小类的 topics 里加一项（没有合适的小类就新建一个）；
 *   2. 笔记开始写了就填 dir 和 link，status 改为 'learning'，它会自动出现在顶部菜单与首页；
 *   3. 主题的侧边栏仍在 config.mts 里按原方式配置。
 * 只有带 link 的主题会进入顶部菜单；某个大类下一个带 link 的主题都没有时，这个大类不出现在顶部菜单，
 * 只在 /landscape 页面里以"计划 / 候选"的形式展示。
 */

export type TopicStatus = 'done' | 'learning' | 'notes' | 'planned' | 'candidate'

export interface Topic {
  /** 菜单与卡片上显示的名称 */
  text: string
  /** 笔记目录名（docs/ 下），用于自动统计篇数 */
  dir?: string
  /** 入口链接；没有链接的主题不会进入顶部菜单 */
  link?: string
  status: TopicStatus
  /** 卡片上的一句话说明 */
  desc: string
}

export interface SubCategory {
  text: string
  topics: Topic[]
}

export interface Category {
  /** 顶部菜单上显示的名称 */
  text: string
  desc: string
  subs: SubCategory[]
}

export const statusLabel: Record<TopicStatus, string> = {
  done: '已完成',
  learning: '学习中',
  notes: '已有笔记',
  planned: '计划中',
  candidate: '候选方向',
}

export const catalog: Category[] = [
  {
    text: '数据库',
    desc: '数据怎么存、怎么查、怎么保证一致与可靠',
    subs: [
      {
        text: '关系型数据库',
        topics: [
          {
            text: 'MySQL',
            dir: 'mysql',
            link: '/mysql/',
            status: 'done',
            desc: '索引与 B+ 树、优化器、事务与 MVCC、锁、日志与崩溃恢复、复制与高可用、生产诊断、分布式架构，配套实验与可交互图解。',
          },
          {
            text: 'PostgreSQL',
            status: 'planned',
            desc: '生产在用，计划在 MySQL 之后学习；可与 MySQL 的事务、MVCC、复制对照。',
          },
        ],
      },
      {
        text: '时序数据库',
        topics: [
          {
            text: 'InfluxDB',
            dir: 'influxdb',
            link: '/influxdb/',
            status: 'done',
            desc: '以 1.13.2 为基线：数据模型、TSM 存储引擎、索引与基数、InfluxQL 与查询成本、降采样与累计量计算、运维诊断，并对比 2.x/3.x 与主流时序数据库。',
          },
          {
            text: 'TimescaleDB',
            status: 'candidate',
            desc: 'PostgreSQL 上的时序扩展：hypertable、行列混合存储、可重算的连续聚合。',
          },
        ],
      },
      {
        text: '缓存与键值',
        topics: [
          {
            text: 'Redis',
            dir: 'redis',
            link: '/redis/',
            status: 'done',
            desc: '基于《Redis 设计与实现》：数据结构、持久化、复制、Sentinel、集群，以及内存淘汰、缓存三问题、分布式锁等现代生产补充。',
          },
        ],
      },
      {
        text: '搜索与分析',
        topics: [
          { text: 'Elasticsearch', status: 'candidate', desc: '倒排索引、分片与副本、写入与查询路径。' },
          { text: 'ClickHouse', status: 'candidate', desc: 'MergeTree 列式存储、物化视图，分析与时序场景。' },
        ],
      },
    ],
  },
  {
    text: '消息中间件',
    desc: '消息怎么传、怎么不丢、怎么削峰与解耦',
    subs: [
      {
        text: '消息队列',
        topics: [
          {
            text: 'RabbitMQ',
            dir: 'rabbitmq',
            link: '/rabbitmq/',
            status: 'done',
            desc: '已学完（4.4.x 基线、3.13 对照）：围绕"消息不丢、确保执行"，讲路由、持久化、确认机制、幂等与 outbox、quorum 队列与集群故障、死信与延迟、流控与积压，并在 3 节点集群上做故障演练。',
          },
          {
            text: 'Kafka',
            dir: 'kafka',
            link: '/kafka/',
            status: 'done',
            desc: '已学完（17 篇，4.4.x 基线、3.9 对照）：高吞吐与扩展从哪里来、代价是什么——日志模型、存储与页缓存、生产者攒批、零拷贝、消费者位移、再均衡、分区规划、共享组、失败处理、复制与 ISR、幂等与事务，以及与 RabbitMQ 的选型对照、容量规划和故障演练。',
          },
        ],
      },
      {
        text: '物联网消息',
        topics: [
          {
            text: 'MQTT',
            dir: 'mqtt',
            link: '/mqtt/',
            status: 'done',
            desc: '协议报文与可靠性语义、MQTT 5.0、安全、broker 内部与集群、设备接入与工业物联网、运维诊断，配套实验与可交互图解。',
          },
        ],
      },
    ],
  },
  {
    text: '编程语言与框架',
    desc: '日常开发的语言、运行时与框架原理',
    subs: [
      {
        text: 'Java',
        topics: [
          {
            text: 'Java 核心原理',
            dir: 'java',
            link: '/java/',
            status: 'learning',
            desc: '学习中（JDK 17 基线、21 / 25 对照）：JVM 内存与垃圾回收、类加载与即时编译、内存模型与锁、ConcurrentHashMap、线程池与异步编排、IO 模型与 Netty 线程模型、虚拟线程，以及内存、线程、CPU 故障的诊断方法。',
          },
        ],
      },
      {
        text: '框架与微服务',
        topics: [
          { text: 'Spring Boot 与 Spring Cloud', status: 'candidate', desc: '容器与自动配置原理、服务治理、配置与网关。' },
        ],
      },
    ],
  },
  {
    text: '分布式与架构',
    desc: '从单机到分布式，从组件到系统设计',
    subs: [
      {
        text: '架构设计',
        topics: [
          {
            text: '系统架构师',
            dir: 'architect',
            link: '/architect/',
            status: 'notes',
            desc: '系统架构设计师备考笔记：基础知识、质量属性、架构演化，以及分层、云原生、SOA、安全、大数据等架构设计实践。',
          },
          { text: '高并发与高可用设计', status: 'candidate', desc: '限流、降级、熔断、容量规划与多活。' },
        ],
      },
      {
        text: '分布式系统',
        topics: [
          { text: '一致性、共识与分布式事务', status: 'candidate', desc: 'CAP 与一致性模型、Raft、2PC/TCC/Saga 与可靠消息。' },
        ],
      },
    ],
  },
  {
    text: '基础设施与运维',
    desc: '程序运行在哪里、怎么部署、怎么观测',
    subs: [
      {
        text: '系统与网络',
        topics: [
          { text: '计算机网络与 Linux', status: 'candidate', desc: 'TCP/IP、HTTP、TLS，Linux 进程、内存、IO 与排障工具。' },
        ],
      },
      {
        text: '云原生与可观测性',
        topics: [
          { text: 'Docker 与 Kubernetes', status: 'candidate', desc: '容器原理、调度、服务发现与发布策略。' },
          { text: 'Prometheus 与 OpenTelemetry', status: 'candidate', desc: '指标、日志、链路的采集、存储与告警。' },
        ],
      },
    ],
  },
]

/** 由目录生成顶部菜单：大类 → 下拉菜单，小类 → 下拉菜单中的分组标题，主题 → 条目 */
export function buildNav() {
  const nav: any[] = []
  for (const cat of catalog) {
    const groups = cat.subs
      .map((sub) => ({
        text: sub.text,
        items: sub.topics
          .filter((t) => t.link)
          .map((t) => ({ text: t.text, link: t.link!, activeMatch: `^${t.link}` })),
      }))
      .filter((g) => g.items.length > 0)
    if (groups.length === 0) continue
    const links = groups.flatMap((g) => g.items.map((i) => i.link.replace(/^\/|\/$/g, '')))
    nav.push({ text: cat.text, activeMatch: `^/(${links.join('|')})/`, items: groups })
  }
  nav.push({ text: '学习全景', link: '/landscape', activeMatch: '^/landscape' })
  return nav
}
