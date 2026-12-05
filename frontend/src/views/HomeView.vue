<script setup lang="ts">
import { computed, onMounted, ref } from "vue";
import { RouterLink } from "vue-router";
import {
  ArrowRight, ArrowUpRight, Plus, Clock3, Compass,
  GitBranch, ShieldCheck, Wand2, CircleDot, ChevronRight, Cpu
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
/** 还剩几个位置：只信后端配额（`/api/users/me/quota` 的 siteSlotsLeft），不数 sites.length */
const emptySlots = computed(() => app.slotsLeft.value);
/**
 * 静态元数据到没到（`/api/meta`，启动时拉过一次）。
 *
 * <p>这一页不请求登录后的引擎 / 模型目录（`/api/agents` / `/api/models`）：
 * 选引擎与模型发生在造站弹窗里，那里才需要目录。工作台与落地页要显示的引擎名
 * 走的是公开接口 `/api/public/agents`（见下面的 `publicAgents`）。
 * 没拿到元数据时宁可显示「—」，也不编一个 0 出来。
 */
const metaReady = computed(() => !!app.meta.value);
/** 支持的协议展示名，例如 ["OpenAI 兼容","Anthropic Messages"] —— 落地页用来说明能接哪些模型 */
const protocolNames = computed(() => app.protocolDetails.value.map((p) => p.displayName));
/**
 * 公开引擎（`GET /api/public/agents`，免登录）：只含启用中的引擎，顺序按后端的来。
 *
 * <p>未登录的落地页靠它显示真实引擎名；登录后的工作台也用它 —— 这一页<b>不</b>请求
 * `/api/agents`（那是登录后的完整目录，Agent 工坊与造站弹窗才要），同一个页面只取一份。
 * 拿不到就是空数组：页面只显示协议与分类，绝不编一个引擎名出来。
 */
const publicAgents = computed(() => app.publicAgents.value);
/** 引擎展示名，例如 ["DSH","Claude Code"] */
const engineNames = computed(() => publicAgents.value.map((a) => a.name).filter(Boolean));
/**
 * 工作台顶栏那行能力说明：`引擎名 · 支持 协议名`。
 *
 * <p>两半各自独立——引擎名来自公开接口，协议名来自静态元数据；
 * 哪一样没拿到就不写哪一样，两样都没有时整行不显示（不编、也不留半句）。
 */
const capabilityLine = computed(() => {
  const parts: string[] = [];
  if (engineNames.value.length) parts.push(engineNames.value.join("、"));
  if (metaReady.value && protocolNames.value.length) parts.push(`支持 ${protocolNames.value.join(" / ")}`);
  return parts.join(" · ");
});
/** 气质分类数（来自静态元数据） */
const categoryCount = computed(() => app.categories.value.length);

/**
 * 工作台要的数据只有三份：我的站点、配额、公开精选。
 * 未登录时这一页是落地页，只需要静态元数据 + 公开中心。
 *
 * <p>刻意不在这里请求会话 / 引擎目录 / 模型目录：那不是这一页的内容。
 * 唯一额外的是公开引擎（`/api/public/agents`）—— 落地页与工作台都要拿它显示引擎名，
 * 而它免登录、又不是 `/api/agents` 那份完整目录。
 */
onMounted(() => {
  void app.loadPublicAgents();
  if (app.state.user) {
    void app.loadSites();
    void app.loadQuota();
    void app.loadCenter();
  } else {
    void app.loadMeta();
    void app.loadCenter();
  }
});

const today = new Intl.DateTimeFormat("zh-CN", { month: "2-digit", day: "2-digit", weekday: "long" }).format(new Date());
const greeting = computed(() => {
  const h = new Date().getHours();
  if (h < 6) return "夜深了";
  if (h < 12) return "早上好";
  if (h < 18) return "下午好";
  return "晚上好";
});

/**
 * 打开造站弹窗。
 *
 * 先用服务端最新的配额校验，再决定要不要拦 —— 不要相信缓存里的 sitesUsed：
 * 用户可能在别的标签页删过站点，缓存没刷新就会"假满"而拦住创建。
 * 这里只要一份最新的配额，所以直接强制重取配额，不连带刷新别的数据。
 * 真正的兜底仍然是服务端的 409，这里只是提前给一句更友好的提示。
 */
async function openCreate(idea = "") {
  try {
    await app.loadQuota(true);
  } catch {
    // 刷新失败就不拦，交给服务端判断
  }
  if (app.quota.value && app.quota.value.siteSlotsLeft <= 0) {
    app.notify(`站点位置已经用满（${app.siteLimit.value} 个），先删除一个站点。`, "error");
    return;
  }
  initialIdea.value = idea;
  modalOpen.value = true;
}

function submitHero() {
  void openCreate(heroIdea.value.trim());
}
</script>

<template>
  <div v-if="app.state.user" class="dashboard">
    <header class="dash-head">
      <div>
        <p class="eyebrow">{{ today }} · {{ greeting }}，{{ app.state.user.nickname }}</p>
        <h1 class="dash-title">把一个念头，<br /><em>织成一个能打开的网址。</em></h1>
      </div>
      <div class="dash-head-meta">
        <span class="stat-block"><b>{{ quota?.sitesUsed ?? 0 }}</b><small>/ {{ app.siteLimit.value }} 站点</small></span>
        <span class="stat-block"><b>{{ sites.filter(s => s.status === 'PUBLISHED').length }}</b><small>个已发布</small></span>
        <RouterLink to="/center" class="round-cta"><Compass :size="18" /><span>去中心</span></RouterLink>
      </div>
    </header>

    <section class="hero-composer">
      <div class="composer-grid" aria-hidden="true" />
      <div class="composer-top">
        <span class="eyebrow">START A NEW SITE</span>
        <!-- 引擎名来自公开接口 `/api/public/agents`，协议名来自静态元数据；两样都没有时整行不显示 -->
        <span v-if="capabilityLine" class="composer-status"><i /> {{ capabilityLine }}</span>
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
          <span class="mini-pill muted">Agent 与模型在下一步选</span>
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
          <b>{{ emptySlots > 0 ? "下一个位置还空着" : "位置都满了" }}</b>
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
            <div class="pick-main">
              <b>{{ p.name }}</b>
              <small>{{ p.category }} · {{ p.ownerName }}</small>
            </div>
            <span class="pick-visits">{{ (p.visits ?? 0).toLocaleString() }} 访问</span>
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
            <b>v{{ sites.length ? sites[0].deployVersion : 0 }}</b>
            <small>最近一次部署</small>
          </div>
          <div class="mini-stat">
            <ShieldCheck :size="16" />
            <b>{{ app.stats.value?.publicSites ?? 0 }}</b>
            <small>公开站点</small>
          </div>
          <div class="mini-stat">
            <Clock3 :size="16" />
            <b>{{ metaReady ? categoryCount : "—" }}</b>
            <small>气质分类</small>
          </div>
          <div class="mini-stat">
            <CircleDot :size="16" />
            <b>{{ app.stats.value?.runsToday ?? 0 }}</b>
            <small>今日运行</small>
          </div>
        </div>
        <div class="agent-note">
          <span class="agent-note-mark">AI</span>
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
        <!--
          引擎名来自公开接口 `GET /api/public/agents`（免登录，只含启用中的引擎），
          协议名来自静态元数据。哪一段没拿到就不显示哪一段 —— 不编引擎名。
        -->
        <div v-if="engineNames.length || protocolNames.length" class="composer-pills" style="margin-top: 18px">
          <span v-for="name in engineNames" :key="`engine-${name}`" class="mini-pill"><Cpu :size="13" /> {{ name }}</span>
          <span v-if="protocolNames.length" class="mini-pill muted"><Wand2 :size="13" /> 支持 {{ protocolNames.join(" / ") }}</span>
        </div>
        <div class="landing-proof">
          <span><b>{{ app.state.publicStats?.publicSites ?? 0 }}</b> 个公开网站</span>
          <span v-if="metaReady"><b>{{ categoryCount }}</b> 个气质分类</span>
          <span><b>{{ app.stats.value?.runsToday ?? 0 }}</b> 次今日运行</span>
          <span v-if="quota?.siteLimit"><b>{{ app.siteLimit.value }}</b> 个站点位置 / 人</span>
        </div>
      </div>
      <!--
        纯几何装饰：两张"浏览器窗口"的抽象示意。
        刻意不放任何站名、域名、期数之类的文字 —— 那是没有用户能引用的脏数据。
        整块 `aria-hidden`，不承担任何数据含义。
      -->
      <div class="landing-art" aria-hidden="true">
        <div class="art-card art-card-a">
          <div class="art-browser"><i /><i /><i /></div>
          <div class="art-site florist">
            <span class="art-rule" />
            <div class="art-cards"><i /><i /><i /></div>
          </div>
        </div>
        <div class="art-card art-card-b">
          <div class="art-browser"><i /><i /><i /></div>
          <div class="art-site radio">
            <span class="art-rule" />
            <div class="waveform">
              <i v-for="n in 18" :key="n" :style="{ height: (n % 5) * 8 + 12 + 'px' }" />
            </div>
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
      <p>一个很安静的个人造站工坊。选一个引擎，剩下的交给它。</p>
      <RouterLink to="/login">进入工作台 <ArrowUpRight :size="14" /></RouterLink>
    </footer>
  </div>
</template>
