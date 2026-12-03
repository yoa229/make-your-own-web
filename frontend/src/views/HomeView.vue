<script setup lang="ts">
import { computed, ref } from "vue";
import { RouterLink } from "vue-router";
import {
  ArrowRight, ArrowUpRight, Sparkles, Plus, Clock3, Compass,
  GitBranch, ShieldCheck, Wand2, CircleDot, ChevronRight
} from "lucide-vue-next";
import { app } from "@/stores/app";
import SiteCard from "@/components/SiteCard.vue";
import CreateSiteModal from "@/components/CreateSiteModal.vue";

const modalOpen = ref(false);
const initialIdea = ref("");
const heroIdea = ref("");
const sites = computed(() => app.sites.value);
const quota = computed(() => app.quota.value);
const recent = computed(() => sites.value[0]);
const publicPicks = computed(() => app.state.publicSites.slice(0, 4));
const emptySlots = computed(() => Math.max(0, (quota.value?.siteLimit ?? 2) - sites.value.length));
const today = new Intl.DateTimeFormat("zh-CN", { month: "2-digit", day: "2-digit", weekday: "long" }).format(new Date());
const greeting = computed(() => {
  const h = new Date().getHours();
  if (h < 6) return "夜深了";
  if (h < 12) return "早上好";
  if (h < 18) return "下午好";
  return "晚上好";
});

function openCreate(idea = "") {
  if ((quota.value?.sitesUsed ?? 0) >= (quota.value?.siteLimit ?? 2)) {
    app.notify("2 个位置都满了，先删除一个站点。", "error");
    return;
  }
  initialIdea.value = idea;
  modalOpen.value = true;
}

function submitHero() {
  openCreate(heroIdea.value.trim());
}
</script>

<template>
  <div v-if="app.state.user" class="dashboard">
    <header class="dash-head">
      <div>
        <p class="eyebrow">{{ today }} · {{ greeting }}，{{ app.state.user.name }}</p>
        <h1 class="dash-title">把一个念头，<br /><em>织成一个能打开的网址。</em></h1>
      </div>
      <div class="dash-head-meta">
        <span class="stat-block"><b>{{ quota?.sitesUsed ?? 0 }}</b><small>/ 2 站点</small></span>
        <span class="stat-block"><b>{{ quota ? Math.round(quota.remaining / 1000) : 500 }}k</b><small>剩余 tokens</small></span>
        <RouterLink to="/center" class="round-cta"><Compass :size="18" /><span>去中心</span></RouterLink>
      </div>
    </header>

    <section class="hero-composer">
      <div class="composer-grid" aria-hidden="true" />
      <div class="composer-top">
        <span class="eyebrow">START A NEW SITE</span>
        <span class="composer-status"><i /> 2 个 Agent 在线</span>
      </div>
      <textarea
        v-model="heroIdea"
        rows="3"
        maxlength="500"
        placeholder="例如：一间只卖当季野花的小花房，安静、克制，有一点手作感。"
        @keydown.ctrl.enter="submitHero"
        @keydown.meta.enter="submitHero"
      />
      <div class="composer-foot">
        <div class="composer-pills">
          <span class="mini-pill"><Wand2 :size="13" /> DSH</span>
          <span class="mini-pill"><Sparkles :size="13" /> DeepSeek V3.2</span>
          <span class="mini-pill muted">可换 Agent / 模型</span>
        </div>
        <button class="btn primary" @click="submitHero">
          开始造站 <ArrowUpRight :size="16" />
        </button>
      </div>
    </section>

    <section class="dash-section">
      <div class="section-title">
        <div>
          <span class="eyebrow">YOUR SITES / {{ String(quota?.sitesUsed ?? 0).padStart(2, "0") }}</span>
          <h2>最近在织的</h2>
        </div>
        <RouterLink to="/sites" class="text-link">查看全部 <ArrowRight :size="14" /></RouterLink>
      </div>
      <div class="site-grid two">
        <SiteCard v-if="recent" :site="recent" owner />
        <button class="empty-slot" @click="openCreate()">
          <span class="empty-plus"><Plus :size="22" /></span>
          <b>{{ emptySlots > 0 ? "第二个位置还空着" : "两个位置都满了" }}</b>
          <small>{{ emptySlots > 0 ? "留给下一个念头。" : "删除一个站点后可继续。" }}</small>
          <span v-if="emptySlots > 0" class="empty-cta">开始造站 <ArrowRight :size="14" /></span>
        </button>
      </div>
    </section>

    <section class="dash-lower">
      <div class="dash-section">
        <div class="section-title">
          <div>
            <span class="eyebrow">PUBLIC PICKS</span>
            <h2>别人织的</h2>
          </div>
          <RouterLink to="/center" class="text-link">网站中心 <ArrowRight :size="14" /></RouterLink>
        </div>
        <div class="pick-list">
          <RouterLink v-for="(p, i) in publicPicks" :key="p.id" :to="'/center'" class="pick-row">
            <span class="pick-index">{{ String(i + 1).padStart(2, "0") }}</span>
            <span class="pick-dot" :style="{ background: p.accent }" />
            <div class="pick-main">
              <b>{{ p.name }}</b>
              <small>{{ p.category }} · {{ p.ownerName }}</small>
            </div>
            <span class="pick-visits">{{ p.visits.toLocaleString() }} 访问</span>
            <ArrowUpRight :size="15" />
          </RouterLink>
        </div>
      </div>

      <div class="dash-section">
        <div class="section-title">
          <div>
            <span class="eyebrow">WORKSHOP</span>
            <h2>今天的工作台</h2>
          </div>
        </div>
        <div class="mini-stats">
          <div class="mini-stat">
            <GitBranch :size="16" />
            <b>{{ sites.length ? sites[0].buildSeconds : 0 }}s</b>
            <small>最近一次构建</small>
          </div>
          <div class="mini-stat">
            <ShieldCheck :size="16" />
            <b>{{ app.state.bootstrap?.stats.publicSites ?? 0 }}</b>
            <small>公开站点</small>
          </div>
          <div class="mini-stat">
            <Clock3 :size="16" />
            <b>{{ app.state.bootstrap?.stats.avgBuildSeconds ?? 0 }}s</b>
            <small>平均构建</small>
          </div>
          <div class="mini-stat">
            <CircleDot :size="16" />
            <b>{{ app.state.bootstrap?.stats.buildsToday ?? 0 }}</b>
            <small>今日更新</small>
          </div>
        </div>
        <div class="agent-note">
          <span class="agent-note-mark">DSH</span>
          <p>“先做一个小的。网站可以反复修改，不用等到准备好。”</p>
          <RouterLink to="/agents" class="text-link">看看 Agent <ChevronRight :size="14" /></RouterLink>
        </div>
      </div>
    </section>

    <CreateSiteModal :open="modalOpen" :initial-idea="initialIdea" @close="modalOpen = false" />
  </div>

  <div v-else class="landing">
    <section class="landing-hero">
      <div class="landing-copy">
        <p class="eyebrow"><span class="live-dot" /> AGENT-DRIVEN WEBSITE FOUNDRY</p>
        <h1>把一个念头，<br /><em>织成一个网址。</em></h1>
        <p class="landing-lede">选一个 Agent，和它聊。右边实时看着网站长出来。停下来自动存档，满意就发布。公开进作品目录，私有只有你能看。</p>
        <div class="landing-actions">
          <RouterLink to="/login" class="btn primary lg">进入工作台 <ArrowUpRight :size="17" /></RouterLink>
          <RouterLink to="/center" class="btn ghost lg">先逛逛网站中心 <ArrowRight :size="16" /></RouterLink>
        </div>
        <div class="landing-proof">
          <span><b>{{ app.state.publicStats?.publicSites ?? 0 }}</b> 个公开网站</span>
          <span><b>2</b> 个 Agent</span>
          <span><b>2</b> 个站点位置 / 人</span>
        </div>
      </div>
      <div class="landing-art" aria-hidden="true">
        <div class="art-card art-card-a">
          <div class="art-browser"><i /><i /><i /><span>mori.loom</span></div>
          <div class="art-site florist">
            <small>FLOWER STUDIO / 01</small>
            <strong>把山野的花，<br />带回日常。</strong>
            <span class="art-rule" />
            <div class="art-cards"><i /><i /><i /></div>
          </div>
        </div>
        <div class="art-card art-card-b">
          <div class="art-browser"><i /><i /><i /><span>noise.loom</span></div>
          <div class="art-site radio">
            <small>INDEPENDENT RADIO / 03</small>
            <strong>在噪声里，<br />听见自己。</strong>
            <div class="waveform"><i v-for="n in 18" :key="n" :style="{ height: (n % 5) * 8 + 12 + 'px' }" /></div>
          </div>
        </div>
        <div class="art-note"><GitBranch :size="14" /> 每次停下，自动提交</div>
      </div>
    </section>

    <section id="how" class="landing-how">
      <div class="section-title">
        <div>
          <span class="eyebrow">HOW IT WORKS</span>
          <h2>三步，不用离开一个页面。</h2>
        </div>
      </div>
      <div class="how-grid">
        <article><span>01</span><h3>说一个想法</h3><p>不用写需求文档。一句气质准确的话，比十个功能列表更有用。</p></article>
        <article><span>02</span><h3>看它长出来</h3><p>Agent 在左边工作，右边实时预览。每次停下自动 Git 存档，不满意就回滚。</p></article>
        <article><span>03</span><h3>发布成网址</h3><p>公开就进入网站中心，私有就只有你登录后能预览。每个站都是独立网址。</p></article>
      </div>
    </section>

    <section class="landing-picks">
      <div class="section-title">
        <div>
          <span class="eyebrow">PUBLIC PICKS / {{ String(app.state.publicStats?.publicSites ?? 0).padStart(2, "0") }}</span>
          <h2>正在发生的网站。</h2>
        </div>
        <RouterLink to="/center" class="text-link">全部作品 <ArrowRight :size="14" /></RouterLink>
      </div>
      <div class="site-grid two">
        <SiteCard v-for="site in app.state.publicSites.slice(0, 2)" :key="site.id" :site="site" />
      </div>
    </section>

    <footer class="landing-footer">
      <span class="brand-type">织站<small>LOOM</small></span>
      <p>一个很安静的个人造站工坊。用 DSH、Claude Code 和一点耐心。</p>
      <RouterLink to="/login">进入工作台 <ArrowUpRight :size="14" /></RouterLink>
    </footer>
  </div>
</template>
