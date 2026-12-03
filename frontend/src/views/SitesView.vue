<script setup lang="ts">
import { computed, ref } from "vue";
import { Plus, ArrowUpRight, Globe2, Lock, Sparkles, Trash2 } from "lucide-vue-next";
import { app } from "@/stores/app";
import SiteCard from "@/components/SiteCard.vue";
import CreateSiteModal from "@/components/CreateSiteModal.vue";

const modalOpen = ref(false);
const sites = computed(() => app.sites.value);
const quota = computed(() => app.quota.value);
const empty = computed(() => Math.max(0, (quota.value?.siteLimit ?? 2) - sites.value.length));
const slots = computed(() => [0, 1]);
</script>

<template>
  <div class="sites-page">
    <header class="page-head">
      <div>
        <p class="eyebrow">MY SITES / {{ String(sites.length).padStart(2, "0") }} OF 02</p>
        <h1>两个位置，<br /><em>认真对待每一个。</em></h1>
      </div>
      <div class="page-head-actions">
        <button class="btn primary" :disabled="empty === 0" @click="modalOpen = true">
          <Plus :size="16" /> 开始造站
        </button>
      </div>
    </header>

    <div class="slot-note">
      <span class="live-dot" />
      <p>每个账号只有 2 个站点位置。删除后立即释放；私有站点不会暴露公网端口。</p>
      <span class="slot-count">{{ quota?.sitesUsed ?? 0 }} / {{ quota?.siteLimit ?? 2 }}</span>
    </div>

    <div class="site-grid two sites-grid">
      <template v-for="(slot, i) in slots" :key="slot">
        <SiteCard v-if="sites[i]" :site="sites[i]" owner />
        <button v-else class="empty-slot tall" @click="modalOpen = true">
          <span class="empty-plus"><Plus :size="24" /></span>
          <b>{{ i === 0 ? "还没有站点" : "第二个位置还空着" }}</b>
          <small>{{ i === 0 ? "从一句想法开始。" : "留给下一个念头。" }}</small>
          <span class="empty-cta">开始造站 <ArrowUpRight :size="14" /></span>
        </button>
      </template>
    </div>

    <section class="sites-manage">
      <div class="section-title">
        <div>
          <span class="eyebrow">MANAGE</span>
          <h2>站点与状态</h2>
        </div>
        <span class="muted small">公开 = 进入中心 + 可被任何人访问；私有 = 只有你能预览。</span>
      </div>
      <div class="manage-table">
        <div class="manage-row manage-head">
          <span>站点</span><span>可见性</span><span>状态</span><span>最近更新</span><span />
        </div>
        <div v-for="site in sites" :key="site.id" class="manage-row">
          <div class="manage-site">
            <span class="manage-mark" :style="{ background: site.accent }" />
            <div><b>{{ site.name }}</b><small>{{ site.tagline }}</small></div>
          </div>
          <span class="visibility-pill" :class="site.visibility.toLowerCase()">
            <Globe2 v-if="site.visibility === 'PUBLIC'" :size="12" /><Lock v-else :size="12" />
            {{ site.visibility === "PUBLIC" ? "公开" : "私有" }}
          </span>
          <span class="status-pill" :class="'status-' + site.status.toLowerCase()"><i /> {{ site.status }}</span>
          <span class="mono muted">{{ new Date(site.updatedAt).toLocaleDateString("zh-CN") }}</span>
          <RouterLink :to="'/sites/' + site.id" class="row-action">管理 <ArrowUpRight :size="13" /></RouterLink>
        </div>
        <div v-if="!sites.length" class="manage-empty">还没有站点。第一位访客可以是你自己。</div>
      </div>
    </section>

    <aside class="sites-tip">
      <Sparkles :size="18" />
      <div>
        <b>不知道造什么？</b>
        <p>花房、咖啡店、工作室、播客、书店、星座馆。灵感模板只是起点，最后长成什么样由你和 Agent 决定。</p>
      </div>
      <RouterLink to="/center" class="text-link">看别人造的 <ArrowUpRight :size="14" /></RouterLink>
    </aside>

    <CreateSiteModal :open="modalOpen" @close="modalOpen = false" @created="modalOpen = false" />
  </div>
</template>
