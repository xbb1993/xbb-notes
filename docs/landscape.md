---
layout: page
title: 学习全景
---

<script setup>
import TopicMap from './.vitepress/components/TopicMap.vue'
import { data } from './.vitepress/catalog.data'
</script>

<TopicMap :data="data" mode="full" />
