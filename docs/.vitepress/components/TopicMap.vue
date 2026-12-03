<script setup lang="ts">
import { computed } from 'vue'
import { withBase } from 'vitepress'
import { statusLabel, type TopicStatus } from '../catalog'
import type { CategoryWithCount } from '../catalog.data'

const props = defineProps<{
  data: CategoryWithCount[]
  /** home：只展示已有笔记的主题；full：展示完整全景（含计划与候选方向） */
  mode: 'home' | 'full'
}>()

const badgeType: Record<TopicStatus, string> = {
  done: 'tip',
  learning: 'warning',
  notes: 'info',
  planned: 'info',
  candidate: 'info',
}

const categories = computed(() =>
  props.data
    .map((cat) => ({
      ...cat,
      subs: cat.subs
        .map((sub) => ({ ...sub, topics: props.mode === 'home' ? sub.topics.filter((t) => t.link) : sub.topics }))
        .filter((sub) => sub.topics.length > 0),
    }))
    .filter((cat) => cat.subs.length > 0),
)

const totals = computed(() => {
  const topics = props.data.flatMap((c) => c.subs.flatMap((s) => s.topics))
  return {
    started: topics.filter((t) => t.link).length,
    notes: topics.reduce((n, t) => n + t.count, 0),
    planned: topics.filter((t) => !t.link).length,
  }
})
</script>

<template>
  <div class="topic-map vp-raw" :class="`topic-map--${mode}`">
    <header v-if="mode === 'full'" class="intro">
      <div class="page-title">学习全景</div>
      <p>
        笔记按"大类 → 小类 → 主题"三层组织：大类对应顶部菜单，小类是下拉菜单里的分组标题，主题是具体的学习项目。
        已开始的主题 {{ totals.started }} 个、笔记 {{ totals.notes }} 篇；另有 {{ totals.planned }} 个计划中或候选的方向，开始学习后会自动出现在顶部菜单。
      </p>
      <p class="legend">
        <Badge type="tip" text="已完成" /> <Badge type="warning" text="学习中" /> <Badge type="info" text="已有笔记" />
        <Badge type="info" text="计划中" /> <Badge type="info" text="候选方向" />
        <span class="legend-note">计划中：已列入学习计划；候选方向：根据后端架构能力全景建议的方向，尚未确定。</span>
      </p>
    </header>

    <section v-for="cat in categories" :key="cat.text" class="category">
      <div class="category-head">
        <div class="category-title">{{ cat.text }}</div>
        <span class="category-desc">{{ cat.desc }}</span>
      </div>
      <div v-for="sub in (mode === 'home' ? [{ text: '', topics: cat.subs.flatMap((s) => s.topics.map((t) => ({ ...t, sub: s.text }))) }] : cat.subs)" :key="sub.text" class="sub">
        <div v-if="sub.text" class="sub-title">{{ sub.text }}</div>
        <div class="grid">
          <template v-for="t in sub.topics" :key="t.text">
            <a v-if="t.link" class="card" :href="withBase(t.link)">
              <div v-if="t.sub" class="card-sub">{{ t.sub }}</div>
              <div class="card-head">
                <span class="name">{{ t.text }}</span>
                <Badge :type="badgeType[t.status]" :text="statusLabel[t.status]" />
              </div>
              <p class="desc">{{ t.desc }}</p>
              <div class="meta">{{ t.count }} 篇笔记 · 进入目录 →</div>
            </a>
            <div v-else class="card card--off">
              <div class="card-head">
                <span class="name">{{ t.text }}</span>
                <Badge :type="badgeType[t.status]" :text="statusLabel[t.status]" />
              </div>
              <p class="desc">{{ t.desc }}</p>
              <div class="meta">尚未开始</div>
            </div>
          </template>
        </div>
      </div>
    </section>

    <p v-if="mode === 'home'" class="more">
      <a :href="withBase('/landscape')">查看完整学习全景（含计划中与候选方向）→</a>
    </p>
  </div>
</template>

<style scoped>
.topic-map {
  margin: 0 auto;
  max-width: 1152px;
  padding: 0 24px 48px;
}
.topic-map--full {
  padding-top: 32px;
}
@media (min-width: 640px) {
  .topic-map {
    padding-left: 48px;
    padding-right: 48px;
  }
}
@media (min-width: 960px) {
  .topic-map {
    padding-left: 64px;
    padding-right: 64px;
  }
}
.page-title {
  font-size: 28px;
  font-weight: 700;
  line-height: 1.3;
  margin-bottom: 12px;
}
.intro p {
  color: var(--vp-c-text-2);
  line-height: 1.7;
  margin: 8px 0;
}
.legend {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 6px;
}
.legend-note {
  font-size: 13px;
  color: var(--vp-c-text-3);
}
.category {
  margin-top: 36px;
}
.category-head {
  display: flex;
  flex-wrap: wrap;
  align-items: baseline;
  gap: 12px;
  border-bottom: 1px solid var(--vp-c-divider);
  padding-bottom: 8px;
}
.category-title {
  font-size: 20px;
  font-weight: 700;
  margin: 0;
}
.category-desc {
  font-size: 14px;
  color: var(--vp-c-text-2);
}
.sub {
  margin-top: 16px;
}
.sub-title {
  font-size: 13px;
  font-weight: 600;
  letter-spacing: 0.02em;
  color: var(--vp-c-text-2);
  margin-bottom: 8px;
}
.grid {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(260px, 1fr));
  gap: 16px;
}
.card {
  display: flex;
  flex-direction: column;
  border: 1px solid var(--vp-c-bg-soft);
  border-radius: 12px;
  background: var(--vp-c-bg-soft);
  padding: 16px 18px;
  color: inherit;
  text-decoration: none;
  transition: border-color 0.2s;
}
a.card:hover {
  border-color: var(--vp-c-brand-1);
}
.card--off {
  opacity: 0.6;
  border-style: dashed;
  border-color: var(--vp-c-divider);
  background: transparent;
}
.card-sub {
  font-size: 12px;
  color: var(--vp-c-text-3);
  margin-bottom: 4px;
}
.card-head :deep(.VPBadge) {
  white-space: nowrap;
  flex-shrink: 0;
  margin-left: 0;
}
.card-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}
.name {
  font-size: 16px;
  font-weight: 600;
}
.desc {
  flex: 1;
  font-size: 14px;
  line-height: 1.6;
  color: var(--vp-c-text-2);
  margin: 8px 0 10px;
}
.meta {
  font-size: 13px;
  font-weight: 500;
  color: var(--vp-c-brand-1);
}
.card--off .meta {
  color: var(--vp-c-text-3);
}
.more {
  margin-top: 28px;
  font-size: 14px;
}
.more a {
  color: var(--vp-c-brand-1);
  font-weight: 500;
}
</style>
