// 构建时数据：在学习全景目录的基础上，统计每个主题目录下的笔记篇数（不含 index.md）
import { defineLoader } from 'vitepress'
import { catalog, type Category, type Topic } from './catalog'

export interface TopicWithCount extends Topic {
  count: number
}
export interface CategoryWithCount extends Omit<Category, 'subs'> {
  subs: { text: string; topics: TopicWithCount[] }[]
}

declare const data: CategoryWithCount[]
export { data }

const dirs = [
  ...new Set(catalog.flatMap((c) => c.subs.flatMap((s) => s.topics.map((t) => t.dir).filter(Boolean) as string[]))),
]

export default defineLoader({
  watch: dirs.map((d) => `../${d}/*.md`),
  load(files: string[]): CategoryWithCount[] {
    const counts: Record<string, number> = {}
    for (const file of files) {
      const parts = file.split(/[\\/]/)
      const name = parts.pop()
      const dir = parts.pop() as string
      if (name === 'index.md') continue
      counts[dir] = (counts[dir] ?? 0) + 1
    }
    return catalog.map((cat) => ({
      ...cat,
      subs: cat.subs.map((sub) => ({
        ...sub,
        topics: sub.topics.map((t) => ({ ...t, count: t.dir ? counts[t.dir] ?? 0 : 0 })),
      })),
    }))
  },
})
