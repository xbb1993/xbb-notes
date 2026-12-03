---
layout: home

hero:
  name: "Engineer's Notes"
  text: 后端技术学习笔记
  tagline: 从“会用”到“懂原理”——系统学习，持续沉淀
  actions:
    - theme: brand
      text: 浏览学习全景
      link: /landscape
---

<script setup>
import TopicMap from './.vitepress/components/TopicMap.vue'
import { data } from './.vitepress/catalog.data'
</script>

<TopicMap :data="data" mode="home" />
