# xbb-notes

后端技术学习笔记，基于 [VitePress](https://vitepress.dev/) 构建，通过 GitHub Pages 发布。

站点地址：https://xbb1993.github.io/xbb-notes/

## 内容组织

笔记按"大类 → 小类 → 主题"三层组织，完整清单见站点的"学习全景"页面（`/landscape`）：

| 大类（顶部菜单） | 小类（下拉菜单分组） | 主题 |
|---|---|---|
| 数据库 | 关系型数据库 / 时序数据库 / 缓存与键值 / 搜索与分析 | MySQL、InfluxDB、Redis 等 |
| 消息中间件 | 消息队列 / 物联网消息 | RabbitMQ、MQTT 等 |
| 编程语言与框架 | Java / 框架与微服务 | 规划中 |
| 分布式与架构 | 架构设计 / 分布式系统 | 系统架构师等 |
| 基础设施与运维 | 系统与网络 / 云原生与可观测性 | 规划中 |

每个主题的笔记放在 `docs/<主题目录>/`，URL 为 `/<主题目录>/...`，与分类无关；调整分类不会改变任何笔记链接。

## 本地预览

```bash
npm install
npm run docs:dev      # 开发预览，默认 http://localhost:5173/xbb-notes/
npm run docs:build    # 构建，输出到 docs/.vitepress/dist
```

## 新增一个学习主题

1. 在 `docs/.vitepress/catalog.ts` 对应的小类下添加主题（没有合适的小类就新建）：填写 `text`、`desc`、`status`；开始写笔记后填 `dir` 和 `link`，它会自动出现在顶部菜单和首页，篇数自动统计。
2. 在 `docs/<主题目录>/` 下新建 `index.md`（路线图与目录）。
3. 在 `docs/.vitepress/config.mts` 中为该主题添加侧边栏，并在 `sidebar` 映射中加入 `'/<主题目录>/'`。
4. 主题状态变化（学习中 → 已完成）时，只需修改 `catalog.ts` 中的 `status` 和 `desc`。

## 新增笔记

1. 在对应目录新建 `.md`，文件名用英文，例如 `t25-xxx.md`，第一行写 `# 标题`。
2. 在 `docs/.vitepress/config.mts` 的侧边栏对应分组里加入文件名（不含 `.md`）。
3. 提交并推送到 `main`，GitHub Actions 会自动构建并发布。

## 写作注意

- 正文里的 `<xxx>` 会被当作 HTML 标签，尖括号内容请用反引号包起来，或写成 `\<`。
- 正文里的 `{{ }}` 会被当作 Vue 表达式，同样用反引号或代码块包起来。
- 动图/交互页面（独立 HTML）放进 `docs/public/`，笔记里用 `/xbb-notes/文件名.html` 链接。
