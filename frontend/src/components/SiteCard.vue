<script setup lang="ts">
import { computed } from "vue";
import { ArrowUpRight, Lock, Globe2, Clock3, Eye } from "lucide-vue-next";
import { app } from "@/stores/app";
import { isOwnedSite, isPublished } from "@/types";
import type { SiteLike } from "@/types";

const props = defineProps<{ site: SiteLike; owner?: boolean }>();

/** 有 status 就是自己的站点；中心卡片没有 status，一定已发布 */
const owned = computed(() => isOwnedSite(props.site));
const published = computed(() => isPublished(props.site));
const status = computed(() => (isOwnedSite(props.site) ? props.site.status : "PUBLISHED"));
const deployVersion = computed(() => (isOwnedSite(props.site) ? props.site.deployVersion : 0));
const previewSrc = computed(() => {
  if (!isOwnedSite(props.site)) return props.site.url;
  return published.value ? props.site.url : props.site.previewUrl;
});
/** 文案与配色语义都来自后端目录的 statuses */
const statusLabel = computed(() => app.statusLabel(status.value));
const tone = computed(() => app.statusTone(status.value));
const ownerName = computed(() =>
  isOwnedSite(props.site) ? (app.state.user?.nickname ?? "") : props.site.ownerName
);
const ownerInitial = computed(() =>
  isOwnedSite(props.site) ? (app.state.user?.initial ?? "") : props.site.ownerName.slice(0, 1)
);
const href = computed(() => (published.value ? props.site.url : `/sites/${props.site.id}`));
/**
 * 还没有产物（DRAFT 且没有提交）时缩略图是空的：
 * 预览地址会 404，所以这里不塞 iframe，改显示一句提示。
 * 站点卡片拿不到版本数，因此只按 status 判断 —— 后端只有成功运行过才会离开 DRAFT。
 */
const emptySite = computed(() => isOwnedSite(props.site) && props.site.status === "DRAFT");
/**
 * 被管理员下线：产物可能已被撤除，预览地址同样 404。
 * 卡片上也不该再写「还没有页面，发一句话让 AI 开始」—— 那是另一码事。
 */
const blocked = computed(() => isOwnedSite(props.site) && props.site.status === "BLOCKED");
</script>

<template>
  <article class="site-card">
    <a class="site-thumb" :href="href" :target="published ? '_blank' : undefined" rel="noreferrer">
      <div v-if="blocked" class="chat-empty">
        <span class="chat-empty-mark">✕</span>
        <p>站点已下线，等待重新上线申请审核。</p>
      </div>
      <div v-else-if="emptySite" class="chat-empty">
        <span class="chat-empty-mark">✦</span>
        <p>还没有页面，发一句话让 AI 开始。</p>
      </div>
      <iframe v-else :src="previewSrc" :title="site.name + ' 预览'" loading="lazy" tabindex="-1" />
      <span class="thumb-shade" />
      <span v-if="blocked" class="thumb-lock"><Lock :size="11" /> 已下线</span>
      <span v-else-if="!published" class="thumb-lock"><Lock :size="11" /> 仅自己可见</span>
      <span v-else class="thumb-live"><i /> 公开</span>
      <span class="thumb-open">打开 <ArrowUpRight :size="13" /></span>
    </a>
    <div class="site-card-body">
      <div class="site-card-head">
        <div>
          <h3>{{ site.name }}</h3>
          <p>{{ site.tagline }}</p>
        </div>
        <span class="status-pill" :class="'status-' + tone">
          <i /> {{ statusLabel }}
        </span>
      </div>
      <div class="site-meta">
        <span><Globe2 :size="12" /> {{ published ? site.slug : "私有" }}</span>
        <span v-if="owner"><Clock3 :size="12" /> v{{ deployVersion }} 部署</span>
        <!-- 访问量只读后端统计的真实值，字段缺失时按 0 -->
        <span v-else><Eye :size="12" /> {{ (site.visits ?? 0).toLocaleString() }}</span>
      </div>
      <div class="site-card-foot">
        <span class="owner-chip"><i>{{ ownerInitial }}</i> {{ ownerName }}</span>
        <RouterLink v-if="owned" :to="'/sites/' + site.id" class="text-link">管理 →</RouterLink>
        <span v-else class="mono muted">{{ site.category }}</span>
      </div>
    </div>
  </article>
</template>
