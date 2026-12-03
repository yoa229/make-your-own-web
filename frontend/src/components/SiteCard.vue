<script setup lang="ts">
import { computed } from "vue";
import { ArrowUpRight, Lock, Globe2, Clock3, Eye } from "lucide-vue-next";
import type { Site } from "@/types";

const props = defineProps<{ site: Site; owner?: boolean }>();
const isPublic = computed(() => props.site.visibility === "PUBLIC" && props.site.status === "RUNNING");
const previewSrc = computed(() => isPublic.value ? props.site.url : props.site.previewUrl);
const statusLabel = computed(() => {
  if (props.site.status === "RUNNING") return "运行中";
  if (props.site.status === "READY") return "可预览";
  if (props.site.status === "BUILDING") return "构建中";
  if (props.site.status === "FAILED") return "失败";
  if (props.site.status === "BLOCKED") return "已下线";
  if (props.site.status === "DRAFT") return "草稿";
  return props.site.status;
});
const href = computed(() => isPublic.value ? props.site.url : `/sites/${props.site.id}`);
</script>

<template>
  <article class="site-card" :style="{ '--site-accent': site.accent, '--site-surface': site.surface }">
    <a class="site-thumb" :href="href" :target="isPublic ? '_blank' : undefined" rel="noreferrer">
      <iframe :src="previewSrc" :title="site.name + ' 预览'" loading="lazy" tabindex="-1" />
      <span class="thumb-shade" />
      <span v-if="!isPublic" class="thumb-lock"><Lock :size="11" /> 仅自己可见</span>
      <span v-else class="thumb-live"><i /> 公开</span>
      <span class="thumb-open">打开 <ArrowUpRight :size="13" /></span>
    </a>
    <div class="site-card-body">
      <div class="site-card-head">
        <div>
          <h3>{{ site.name }}</h3>
          <p>{{ site.tagline }}</p>
        </div>
        <span class="status-pill" :class="'status-' + site.status.toLowerCase()">
          <i /> {{ statusLabel }}
        </span>
      </div>
      <div class="site-meta">
        <span><Globe2 :size="12" /> {{ site.visibility === "PUBLIC" ? site.slug : "私有" }}</span>
        <span v-if="owner"><Clock3 :size="12" /> {{ site.buildSeconds }}s 构建</span>
        <span v-else><Eye :size="12" /> {{ site.visits.toLocaleString() }}</span>
      </div>
      <div class="site-card-foot">
        <span class="owner-chip"><i>{{ site.ownerInitial }}</i> {{ site.ownerName }}</span>
        <RouterLink v-if="owner" :to="'/sites/' + site.id" class="text-link">管理 →</RouterLink>
        <span v-else class="mono muted">{{ site.category }}</span>
      </div>
    </div>
  </article>
</template>
