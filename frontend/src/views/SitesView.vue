<script setup lang="ts">
import { computed, onMounted, ref } from "vue";
import { Plus, ArrowUpRight, Globe2, Lock, Sparkles } from "lucide-vue-next";
import { app } from "@/stores/app";
import SiteCard from "@/components/SiteCard.vue";
import CreateSiteModal from "@/components/CreateSiteModal.vue";

const modalOpen = ref(false);
const sites = computed(() => app.sites.value);
/** 已用位置：唯一来源是后端配额，不要用 sites.length（列表口径 ≠ 配额口径） */
const sitesUsed = computed(() => app.sitesUsed.value);
/** 剩余位置：后端已经夹过零 */
const empty = computed(() => app.slotsLeft.value);
/**
 * 灵感例子直接用后端给的分类，不在这儿再抄一份。
 * 分类来自静态元数据（`/api/meta`），启动时已经拉过一次；没拿到时不编，用一句通用文案兜底。
 */
const categoryHint = computed(() => app.categories.value.join("、") || "任何你想做的题材");

/**
 * 进页面只拉这一页要用的两份数据：我的站点 + 配额。
 *
 * <p>这里<b>故意不</b>请求会话、引擎、模型、公开中心：站点列表用不上它们，
 * 请求了只会在 Network 面板里多几条没人看的记录。
 * 状态胶囊的文案与配色、分类提示都来自静态元数据（`/api/meta`，启动时已拉过），
 * 所以这一页既拿得到「已公开」这样的中文状态，又不需要把目录整包拉一遍。
 * 已经拉过的数据会被 store 直接复用，不会重复请求。
 */
onMounted(() => {
  void app.loadMeta();
  void app.loadSites();
  void app.loadQuota();
});

/** v2 没有 visibility 字段："公开"等价于 status === 'PUBLISHED' */
function isPublic(status: string) {
  return status === "PUBLISHED";
}
</script>

<template>
  <div class="sites-page">
    <header class="page-head">
      <div>
        <p class="eyebrow">MY SITES / {{ String(sitesUsed).padStart(2, "0") }} OF {{ String(app.siteLimit.value).padStart(2, "0") }}</p>
        <h1>每一个位置，<br /><em>都认真对待。</em></h1>
      </div>
      <div class="page-head-actions">
        <button class="btn primary" :disabled="empty === 0" @click="modalOpen = true">
          <Plus :size="16" /> 开始造站
        </button>
      </div>
    </header>

    <div class="slot-note">
      <span class="live-dot" />
      <p>每个账号有 {{ app.siteLimit.value }} 个站点位置。删除后立即释放；私有站点不会暴露公网端口。</p>
      <span class="slot-count">{{ sitesUsed }} / {{ app.siteLimit.value }}</span>
    </div>

    <div class="site-grid two sites-grid">
      <SiteCard v-for="site in sites" :key="site.id" :site="site" owner />
      <!-- 只多显示「一个」添加入口：有多少空位不渲染多少空框，
           那些空框既不承载信息，还会让人误以为已经建了 10 个站点 -->
      <button v-if="!sites.length" class="empty-slot tall" @click="modalOpen = true">
        <span class="empty-plus"><Plus :size="24" /></span>
        <b>还没有站点</b>
        <small>从一句想法开始。</small>
        <span class="empty-cta">开始造站 <ArrowUpRight :size="14" /></span>
      </button>
      <button v-else-if="empty > 0" class="empty-slot tall" @click="modalOpen = true">
        <span class="empty-plus"><Plus :size="24" /></span>
        <b>{{ empty }} 个位置还空着</b>
        <small>留给下一个念头。</small>
        <span class="empty-cta">开始造站 <ArrowUpRight :size="14" /></span>
      </button>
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
            <div><b>{{ site.name }}</b><small>{{ site.tagline || site.description }}</small></div>
          </div>
          <span class="visibility-pill" :class="isPublic(site.status) ? 'public' : 'private'">
            <Globe2 v-if="isPublic(site.status)" :size="12" /><Lock v-else :size="12" />
            {{ isPublic(site.status) ? "公开" : "私有" }}
          </span>
          <span class="status-pill" :class="'status-' + app.statusTone(site.status)"><i /> {{ app.statusLabel(site.status) }}</span>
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
        <p>{{ categoryHint }}——分类只是起点，最后长成什么样由你和 Agent 决定。</p>
      </div>
      <RouterLink to="/center" class="text-link">看别人造的 <ArrowUpRight :size="14" /></RouterLink>
    </aside>

    <CreateSiteModal :open="modalOpen" @close="modalOpen = false" @created="modalOpen = false" />
  </div>
</template>
