<script setup lang="ts">
import { computed, onMounted, ref, watch } from "vue";
import { useRoute, useRouter } from "vue-router";
import {
  ArrowLeft, ArrowUpRight, Globe2, Lock, Copy, Check, ExternalLink,
  GitBranch, RotateCcw, Trash2, ShieldCheck, Clock3, Eye, Server, X, AlertTriangle, Loader2
} from "lucide-vue-next";
import { app } from "@/stores/app";
import { api, ApiError } from "@/lib/api";
import { isSiteEmpty } from "@/types";
import type { Site, SiteSession, Version } from "@/types";

const route = useRoute();
const router = useRouter();
const site = ref<Site | null>(null);
const versions = ref<Version[]>([]);
const loading = ref(true);
const busy = ref(false);
const copied = ref(false);
const deleteOpen = ref(false);
const deleteName = ref("");
const previewKey = ref(Date.now());
const tab = ref<"overview" | "versions" | "security">("overview");

/** 重新上线申请的小弹窗 */
const republishOpen = ref(false);
const republishNote = ref("");
const republishSaving = ref(false);
/** 后端拒绝时的原文（409 / 产物缺失等），原样展示，不改写成通用文案 */
const republishError = ref("");

/** 撤回申请的确认弹窗（只在"已提交申请"状态下能打开） */
const withdrawOpen = ref(false);
const withdrawing = ref(false);
/** 撤回被拒时的后端原文（例如 409「没有待处理的重新上线申请」），同样原样展示 */
const withdrawError = ref("");

const id = computed(() => String(route.params.id));
/** v2 没有 visibility 字段："公开"等价于 status === 'PUBLISHED' */
const isPublic = computed(() => site.value?.status === "PUBLISHED");
/**
 * 被管理员强制下线。
 *
 * <p>这个状态下「发布」是没意义的：产物可能已经被撤除，点下去只会拿到
 * 一条「站点还没有产物」之类驴唇不对马嘴的错误。正确的路只有一条：
 * 先看下线原因，再由作者申请、管理员审核。
 */
const isBlocked = computed(() => site.value?.status === "BLOCKED");
/** 已经提交过申请、正在等管理员处理（`republishRequestedAt` 非空） */
const republishPending = computed(() => !!site.value?.republishRequestedAt);
const previewSrc = computed(() => site.value ? `${site.value.previewUrl}?v=${previewKey.value}` : "");
const openHref = computed(() => site.value ? (isPublic.value ? site.value.url : site.value.previewUrl) : "#");
const studioHref = computed(() => (site.value?.mainSessionId ? `/studio/${site.value.mainSessionId}` : null));
const agentName = computed(() => app.agentName(site.value?.agentId));
const modelName = computed(() => app.modelName(site.value?.modelId));

/**
 * 这个站点下的会话（`GET /api/sites/{id}/sessions`）。
 *
 * <p>一个站点可以有多个会话，它们共用同一个工作目录 —— 所以站点详情里该看得到
 * "我一共开了几个话题、哪个在跑、每个用掉多少上下文"，点一条就进那个会话的铸造台。
 * 拉不到时是空数组：这里只是列表，不该把整页打成错误。
 */
const siteSessions = ref<SiteSession[]>([]);

/** 相对时间：列表里「刚刚 / 3 分钟前 / 昨天」那种写法（超过一周退回日期） */
function relativeTime(value?: string | null): string {
  if (!value) return "—";
  const then = new Date(value).getTime();
  if (!Number.isFinite(then)) return "—";
  const diff = Date.now() - then;
  if (diff < 60_000) return "刚刚";
  if (diff < 3_600_000) return `${Math.floor(diff / 60_000)} 分钟前`;
  if (diff < 86_400_000) return `${Math.floor(diff / 3_600_000)} 小时前`;
  if (diff < 2 * 86_400_000) return "昨天";
  if (diff < 7 * 86_400_000) return `${Math.floor(diff / 86_400_000)} 天前`;
  return new Date(value).toLocaleDateString("zh-CN");
}

async function loadSiteSessions(siteIdValue: string) {
  if (!siteIdValue) return;
  try {
    const data = await api<SiteSession[]>(`/api/sites/${siteIdValue}/sessions`);
    siteSessions.value = Array.isArray(data) ? data : [];
  } catch (e) {
    console.warn("site sessions unavailable", e);
  }
}
/**
 * 还没有任何产物：建站时后端不生成初始页面，`public/` 是空的，
 * 预览地址会 404。这时候显示空状态，不要给用户看破图。
 */
const emptySite = computed(() => (site.value ? isSiteEmpty(site.value, versions.value.length) : false));
/**
 * 能不能给 iframe 一个地址。
 *
 * <p>下线的站点产物可能已被撤除，预览地址同样是 404 —— 所以也别把 iframe 指过去，
 * 否则用户看到的是一个空白破图，而不是「我的站点被下线了」这个真正的原因。
 */
const showPreview = computed(() => !emptySite.value && !isBlocked.value);

/**
 * 按路由参数加载这个站点 + 它的版本列表。
 *
 * <p>有缓存（`/api/sites` 已经拉过）就直接用，否则单独取这一个；
 * 换站点时先清掉上一个的快照，别把 A 的详情显示成 B 的。
 */
async function load() {
  loading.value = true;
  site.value = null;
  versions.value = [];
  siteSessions.value = [];
  // 引擎 / 模型目录只为了把 agentId / modelId 翻成人读的名字：并行拉，失败只 warn
  void Promise.all([app.loadAgents(), app.loadModels()]);
  try {
    site.value = app.site(id.value) ?? await api<Site>(`/api/sites/${id.value}`);
    void loadSiteSessions(site.value.id);
    versions.value = await api<Version[]>(`/api/sites/${id.value}/versions`);
  } catch (e) {
    if (e instanceof ApiError && e.status === 404) router.replace("/sites");
    app.notify(e instanceof ApiError ? e.message : "加载失败", "error");
  } finally {
    loading.value = false;
  }
}

onMounted(load);
/** 站点之间直接跳转时组件会被复用，必须跟着路由参数重新加载 */
watch(id, () => {
  void load();
});

async function publish() {
  if (!site.value) return;
  busy.value = true;
  try {
    site.value = await api<Site>(`/api/sites/${site.value.id}/publish`, { method: "POST", body: "{}" });
    previewKey.value = Date.now();
    await app.refresh();
    app.notify("网站已公开，会出现在网站中心。", "success");
  } catch (e) {
    app.notify(e instanceof ApiError ? e.message : "发布失败", "error");
  } finally {
    busy.value = false;
  }
}

async function unpublish() {
  if (!site.value) return;
  busy.value = true;
  try {
    site.value = await api<Site>(`/api/sites/${site.value.id}/unpublish`, { method: "POST", body: "{}" });
    previewKey.value = Date.now();
    await app.refresh();
    app.notify("已取消公开。其他人无法再访问，你仍可预览。", "success");
  } catch (e) {
    app.notify(e instanceof ApiError ? e.message : "操作失败", "error");
  } finally {
    busy.value = false;
  }
}

/** 打开「申请重新上线」的小弹窗；已经申请过就不再打开（按钮本身也是禁用的） */
function openRepublish() {
  if (republishPending.value) return;
  republishNote.value = "";
  republishError.value = "";
  republishOpen.value = true;
}

/**
 * 提交重新上线申请（`POST /api/sites/{id}/request-republish`）。
 *
 * <p>成功时后端直接返回更新后的 Site（`republishRequestedAt` 有值了），
 * 失败按状态分两类：
 * <ul>
 *   <li>409 = 业务拒绝（已经申请过 / 站点不在下线状态）。<b>原样显示后端的 message</b> ——
 *       它会说清是哪一种，改写成「提交失败」就把唯一有用的信息丢了；</li>
 *   <li>其余错误另外弹一条 toast。</li>
 * </ul>
 */
async function requestRepublish() {
  if (!site.value || republishSaving.value) return;
  const note = republishNote.value.trim().slice(0, 200);
  republishSaving.value = true;
  republishError.value = "";
  try {
    site.value = await api<Site>(`/api/sites/${site.value.id}/request-republish`, {
      method: "POST",
      // note 是可选字段：没填就不上送，不要塞一个空串进去
      body: JSON.stringify(note ? { note } : {})
    });
    republishOpen.value = false;
    await app.refresh();
    app.notify("申请已提交，等待管理员处理。", "success");
  } catch (e) {
    if (e instanceof ApiError) {
      republishError.value = e.message;
      if (e.status !== 409) app.notify(e.message, "error");
    } else {
      republishError.value = "提交失败：网络异常，请稍后再试。";
    }
  } finally {
    republishSaving.value = false;
  }
}

/** 打开「撤回申请」确认弹窗：只有真的有待处理申请时才开 */
function openWithdraw() {
  if (!republishPending.value || withdrawing.value) return;
  withdrawError.value = "";
  withdrawOpen.value = true;
}

/**
 * 撤回重新上线申请（`DELETE /api/sites/{id}/request-republish`，仅站点作者）。
 *
 * <p>成功时后端返回更新后的 Site：`status` 仍是 `BLOCKED`，但
 * `republishRequestedAt` / `republishNote` 变回 null —— 本地直接换成这份最新快照，
 * 卡片于是回到「未申请」状态，「申请重新上线」按钮重新可点。
 * `app.refresh()` 让列表跟着同步（不额外请求别的数据）。
 *
 * <p>失败时<b>原样显示后端的 message</b>（409 = 没有待处理的申请，例如管理员刚处理完），
 * 改写成「撤回失败」就把唯一有用的信息丢了；非 409 另外补一条 toast。
 */
async function withdrawRepublish() {
  if (!site.value || withdrawing.value) return;
  withdrawing.value = true;
  withdrawError.value = "";
  try {
    site.value = await api<Site>(`/api/sites/${site.value.id}/request-republish`, {
      method: "DELETE"
    });
    withdrawOpen.value = false;
    await app.refresh();
    app.notify("申请已撤回，可以重新提交。", "success");
  } catch (e) {
    if (e instanceof ApiError) {
      withdrawError.value = e.message;
      if (e.status !== 409) app.notify(e.message, "error");
    } else {
      withdrawError.value = "撤回失败：网络异常，请稍后再试。";
    }
  } finally {
    withdrawing.value = false;
  }
}

async function rollback(sha: string) {
  if (!site.value) return;
  if (!window.confirm(`回滚到 ${sha.slice(0, 7)}？这会生成一个新的回滚提交。`)) return;
  busy.value = true;
  try {
    versions.value = await api<Version[]>(`/api/sites/${site.value.id}/rollback`, {
      method: "POST",
      body: JSON.stringify({ sha })
    });
    previewKey.value = Date.now();
    await app.refresh();
    app.notify("已回滚，预览已刷新。公开站点需重新发布才生效。", "success");
  } catch (e) {
    app.notify(e instanceof ApiError ? e.message : "回滚失败", "error");
  } finally {
    busy.value = false;
  }
}

async function remove() {
  if (!site.value || deleteName.value !== site.value.name) return;
  busy.value = true;
  try {
    await api(`/api/sites/${site.value.id}`, { method: "DELETE" });
    await app.refresh();
    app.notify("站点已删除，位置已释放。");
    router.replace("/sites");
  } catch (e) {
    app.notify(e instanceof ApiError ? e.message : "删除失败", "error");
  } finally {
    busy.value = false;
  }
}

async function copyUrl() {
  if (!site.value) return;
  const value = isPublic.value ? `${location.origin}${site.value.url}` : `${location.origin}${site.value.previewUrl}`;
  await navigator.clipboard.writeText(value);
  copied.value = true;
  setTimeout(() => (copied.value = false), 1600);
}

function date(value?: string | null) {
  if (!value) return "—";
  return new Date(value).toLocaleString("zh-CN", { month: "2-digit", day: "2-digit", hour: "2-digit", minute: "2-digit" });
}
</script>

<template>
  <div v-if="site" class="detail-page">
    <div class="detail-back">
      <RouterLink to="/sites" class="back-link"><ArrowLeft :size="15" /> 我的站点</RouterLink>
      <span class="mono muted">SITE / {{ site.id.slice(-6).toUpperCase() }}</span>
    </div>

    <header class="detail-head">
      <div>
        <p class="eyebrow">{{ site.category }} · v{{ site.deployVersion }}</p>
        <h1>{{ site.name }}</h1>
        <!-- 系统不编副标题：没填就退回用户自己写的那句话 -->
        <p class="detail-tagline">{{ site.tagline || site.description }}</p>
      </div>
      <div class="detail-actions">
        <!-- 下线站点没有可用的地址：公开地址已停、产物可能已被撤除，别给一个必然 404 的复制按钮 -->
        <button v-if="!isBlocked" class="btn ghost" @click="copyUrl">
          <Check v-if="copied" :size="15" /><Copy v-else :size="15" /> {{ copied ? "已复制" : "复制网址" }}
        </button>
        <a v-if="showPreview" :href="openHref" target="_blank" rel="noreferrer" class="btn ghost"><ExternalLink :size="15" /> 打开</a>
        <span v-else class="btn ghost muted">{{ isBlocked ? "已下线" : "还没有页面" }}</span>
        <!--
          下线时不显示「发布」：产物已经被撤除，点下去只会得到一条
          「站点还没有产物」的错误，对用户来说是驴唇不对马嘴的提示。
          重新上线走下面那张卡片里的「申请重新上线」。
        -->
        <button v-if="!isPublic && !isBlocked" class="btn primary" :disabled="busy" @click="publish"><Globe2 :size="15" /> 发布</button>
        <button v-else-if="isPublic" class="btn ghost" :disabled="busy" @click="unpublish"><Lock :size="15" /> 取消公开</button>
      </div>
    </header>

    <!--
      被管理员下线：先把「为什么」讲清楚，再给一条恢复的路。
      下线原因由管理员手填，没填就照实说没填 —— 不替后端编一句解释。
    -->
    <section v-if="isBlocked" class="danger-zone">
      <div>
        <span class="eyebrow">OFFLINE / 已下线</span>
        <h3>管理员把这个站点下线了。</h3>
        <p>下线原因：{{ site.offlineReason || "管理员未填写原因" }}</p>
        <p>下线时间：{{ date(site.offlineAt) }}</p>
        <!-- 申请过就把「什么时候提交的、写了什么」摆出来，右边那个按钮换成「撤回申请」 -->
        <template v-if="republishPending">
          <p>已于 {{ date(site.republishRequestedAt) }} 提交申请，等待管理员处理。</p>
          <p v-if="site.republishNote">申请说明：{{ site.republishNote }}</p>
        </template>
        <p v-else>重新上线需要管理员审核。点右边提交申请，说明一下现在可以恢复的理由。</p>
      </div>
      <div>
        <!--
          已提交申请时给一个「撤回申请」；等待中的状态上面那两行文案已经说清楚了，
          这里不再摆一个禁用的「等待管理员处理」占位。
          撤回成功后后端返回的 Site 里 republishRequestedAt / republishNote 变回 null，
          卡片自动退回「未申请」，这个位置换回「申请重新上线」。
        -->
        <button
          v-if="republishPending"
          class="btn ghost"
          :disabled="withdrawing || busy"
          :title="withdrawing ? '正在撤回…' : '撤回后可以重新提交申请'"
          @click="openWithdraw"
        >
          <Loader2 v-if="withdrawing" :size="14" class="spin" />{{ withdrawing ? "正在撤回…" : "撤回申请" }}
        </button>
        <button
          v-else
          class="btn primary"
          :disabled="busy || republishSaving"
          title="提交后由管理员审核"
          @click="openRepublish"
        >申请重新上线</button>
      </div>
    </section>

    <div class="detail-urlbar">
      <span class="url-state" :class="isPublic && !isBlocked ? 'public' : 'private'">
        <Globe2 v-if="isPublic && !isBlocked" :size="13" /><Lock v-else :size="13" />
        {{ isBlocked ? "已下线" : isPublic ? "公开网址" : "私有预览" }}
      </span>
      <code>{{ isBlocked ? "站点已被管理员下线" : isPublic ? site.url : "仅你登录后可访问" }}</code>
      <span class="url-sep" />
      <span class="muted small">
        {{ isBlocked ? "公开访问已停止，重新上线要等管理员审核通过" : isPublic ? "任何人可通过这个地址访问" : "不会暴露公网端口" }}
      </span>
    </div>

    <div class="detail-tabs">
      <button :class="{ active: tab === 'overview' }" @click="tab = 'overview'">概览</button>
      <button :class="{ active: tab === 'versions' }" @click="tab = 'versions'">Git 时间线 <em>{{ versions.length }}</em></button>
      <button :class="{ active: tab === 'security' }" @click="tab = 'security'">安全检查</button>
      <RouterLink v-if="studioHref" :to="studioHref" class="tabs-studio">继续改造 <ArrowUpRight :size="13" /></RouterLink>
      <span v-else class="tabs-studio muted">继续改造 <ArrowUpRight :size="13" /></span>
    </div>

    <template v-if="tab === 'overview'">
      <div class="detail-grid">
        <section class="preview-panel">
          <div class="preview-bar">
            <div class="browser-dots"><i /><i /><i /></div>
            <code>{{ site.slug }}</code>
            <button class="icon-button" aria-label="刷新预览" @click="previewKey = Date.now()">↻</button>
          </div>
          <iframe v-if="showPreview" :key="previewKey" :src="previewSrc" :title="site.name + ' 预览'" />
          <!-- 下线时产物可能已被撤除：这里说清原因，而不是「到铸造台发一句话」那种没用的引导 -->
          <div v-else-if="isBlocked" class="chat-empty">
            <span class="chat-empty-mark">✕</span>
            <h3>站点已下线。</h3>
            <p>公开访问已经停止，预览暂不可用。重新上线要由管理员审核，先在上面的卡片里提交申请。</p>
          </div>
          <div v-else class="chat-empty">
            <span class="chat-empty-mark">✦</span>
            <h3>还没有页面。</h3>
            <p>站点的第一版由 AI 生成。到铸造台发一句话，它就会开始写。</p>
            <RouterLink v-if="studioHref" :to="studioHref" class="btn primary sm" style="margin-top: 16px">
              去铸造台 <ArrowUpRight :size="13" />
            </RouterLink>
          </div>
        </section>

        <aside class="detail-side">
          <section class="side-block">
            <span class="eyebrow">STATUS</span>
            <div class="side-status">
              <b>{{ app.statusLabel(site.status) }}</b>
              <span v-if="isBlocked" class="visibility-pill private"><AlertTriangle :size="12" /> 已下线</span>
              <span v-else class="visibility-pill" :class="isPublic ? 'public' : 'private'">
                <Globe2 v-if="isPublic" :size="12" /><Lock v-else :size="12" />
                {{ isPublic ? "公开" : "私有" }}
              </span>
            </div>
            <div class="side-kv"><span>Agent</span><b>{{ agentName }}</b></div>
            <div class="side-kv"><span>模型</span><b>{{ modelName }}</b></div>
            <div class="side-kv"><span>最近更新</span><b>{{ date(site.updatedAt) }}</b></div>
            <div class="side-kv"><span>部署版本</span><b>v{{ site.deployVersion }}</b></div>
          </section>

          <section class="side-block">
            <span class="eyebrow">AUDIENCE</span>
            <div class="audience-row"><Eye :size="15" /><b>{{ (site.visits ?? 0).toLocaleString() }}</b><span>次访问</span></div>
            <div class="audience-row"><Clock3 :size="15" /><b>{{ date(site.publishedAt) }}</b><span>首次发布</span></div>
          </section>

          <!--
            这个站点的会话：多个会话共用同一个工作目录（public/ + .git）。
            点一条就进那个会话的铸造台接着改；正在跑的那条会亮一个点。
          -->
          <section class="side-block">
            <span class="eyebrow">SESSIONS</span>
            <RouterLink
              v-for="s in siteSessions"
              :key="s.id"
              :to="'/studio/' + s.id"
              class="detail-session-row"
            >
              <span class="session-dot" :class="{ live: s.running }" />
              <div>
                <b>
                  {{ s.title || "未命名会话" }}
                  <span v-if="s.main" class="switcher-tag">主会话</span>
                </b>
                <small>
                  {{ relativeTime(s.updatedAt) }}
                  <template v-if="s.running"> · ● 运行中</template>
                  <template v-else-if="s.contextUsed > 0"> · 上下文 {{ s.contextUsed.toLocaleString() }}</template>
                  <template v-else> · {{ s.messageCount }} 条消息</template>
                </small>
              </div>
            </RouterLink>
            <p v-if="!siteSessions.length" class="muted small">还没有会话。</p>
            <RouterLink v-if="studioHref" :to="studioHref" class="detail-session-more">
              去铸造台继续改 <ArrowUpRight :size="12" />
            </RouterLink>
          </section>

          <!--
            这里只列边界本身，不写「通过」之类的结论：
            后端还没有下发逐项检查结果的接口，写死一个「通过」就是假数据。
          -->
          <section class="side-block security-mini">
            <span class="eyebrow">CHECKS</span>
            <p><ShieldCheck :size="14" /> 路径隔离</p>
            <p><ShieldCheck :size="14" /> 外部脚本</p>
            <p><ShieldCheck :size="14" /> 密钥扫描</p>
          </section>
        </aside>
      </div>
    </template>

    <template v-else-if="tab === 'versions'">
      <section class="checkpoints-panel">
        <div class="section-title">
          <div>
            <span class="eyebrow">GIT / CHECKPOINTS</span>
            <h2>每次停下，都留一个存档。</h2>
          </div>
          <span class="muted small">回滚会生成新的提交，不篡改历史。</span>
        </div>
        <div v-if="versions.length" class="commit-list">
          <article v-for="(c, i) in versions" :key="c.sha" class="commit-row">
            <span class="commit-line"><i /><b v-if="i === 0" class="current-dot" /></span>
            <div class="commit-main">
              <div class="commit-title"><code>{{ c.shortSha }}</code><b>{{ c.message }}</b></div>
              <span class="commit-meta">{{ date(c.createdAt) }} · {{ c.files }} 个文件 · +{{ c.insertions }} / −{{ c.deletions }}</span>
            </div>
            <button v-if="i > 0" class="btn ghost sm" :disabled="busy" @click="rollback(c.sha)">
              <RotateCcw :size="13" /> 回滚
            </button>
            <span v-else class="current-tag">当前</span>
          </article>
        </div>
        <div v-else class="empty-inline"><GitBranch :size="18" /> 还没有提交。Agent 第一次停下后会自动保存。</div>
      </section>
    </template>

    <template v-else>
      <section class="checkpoints-panel">
        <div class="section-title">
          <div>
            <span class="eyebrow">SECURITY</span>
            <h2>公开之前，这些地方会被守住。</h2>
          </div>
        </div>
        <div class="security-grid">
          <article><ShieldCheck :size="18" /><b>路径与文件</b><p>只读取当前站点的 public/，拒绝 ../、符号链接和未知文件类型。</p></article>
          <article><ShieldCheck :size="18" /><b>脚本与外链</b><p>禁止外部追踪脚本，CSP 只允许本地资源。公开站点独立 origin。</p></article>
          <article><ShieldCheck :size="18" /><b>密钥扫描</b><p>产物中不包含 API Key、Cookie、环境变量。预览与公开分离。</p></article>
          <article><ShieldCheck :size="18" /><b>内容审核</b><p>发布前扫描公开内容；高风险站点进入人工复核。</p></article>
        </div>
      </section>
    </template>

    <section class="danger-zone">
      <div>
        <span class="eyebrow">DANGER ZONE</span>
        <h3>删除站点</h3>
        <p>立即下线、从网站中心移除，并释放一个站点位置。7 天内可联系管理员恢复。</p>
      </div>
      <button class="btn danger" @click="deleteOpen = true"><Trash2 :size="15" /> 删除站点</button>
    </section>

    <Teleport to="body">
      <div v-if="deleteOpen" class="modal-backdrop" @mousedown.self="deleteOpen = false">
        <div class="confirm-modal">
          <button class="modal-x icon-button" @click="deleteOpen = false"><X :size="18" /></button>
          <span class="danger-icon"><AlertTriangle :size="22" /></span>
          <h2>删除「{{ site.name }}」？</h2>
          <p>这个动作会立即停止站点、释放位置并返回 410。输入站点名确认。</p>
          <input v-model="deleteName" class="plain-input" :placeholder="site.name" />
          <div class="confirm-actions">
            <button class="btn ghost" @click="deleteOpen = false">取消</button>
            <button class="btn danger" :disabled="deleteName !== site.name || busy" @click="remove">确认删除</button>
          </div>
        </div>
      </div>
    </Teleport>

    <!-- 「申请重新上线」：说明可选，200 字以内；后端拒绝的原因原样显示在这里 -->
    <Teleport to="body">
      <div v-if="republishOpen" class="modal-backdrop" @mousedown.self="republishOpen = false">
        <div class="confirm-modal">
          <button class="modal-x icon-button" @click="republishOpen = false"><X :size="18" /></button>
          <span class="eyebrow">REPUBLISH / 重新上线申请</span>
          <h2>申请「{{ site.name }}」重新上线？</h2>
          <p>下线原因：{{ site.offlineReason || "管理员未填写原因" }}。管理员会看到下面这段说明再决定是否通过。</p>
          <label class="field">
            <span>说明（可选，200 字以内）</span>
            <textarea
              v-model="republishNote"
              rows="3"
              maxlength="200"
              placeholder="例如：之前被指出的几张图片已经换掉了，麻烦再审核一次。"
            />
          </label>
          <p class="hint">{{ republishNote.length }} / 200 字。不填也能提交，管理员只会看到下线原因。</p>
          <!-- 后端 message 原文：例如「已经提交过申请」/「站点不在下线状态」 -->
          <div v-if="republishError" class="form-error">{{ republishError }}</div>
          <div class="confirm-actions">
            <button class="btn ghost" :disabled="republishSaving" @click="republishOpen = false">取消</button>
            <button class="btn primary" :disabled="republishSaving" @click="requestRepublish">
              <Loader2 v-if="republishSaving" :size="14" class="spin" />{{ republishSaving ? "正在提交…" : "提交申请" }}
            </button>
          </div>
        </div>
      </div>
    </Teleport>
    <!-- 「撤回重新上线申请」：确认后才发 DELETE；后端拒绝的原因（409 原文）显示在这里 -->
    <Teleport to="body">
      <div v-if="withdrawOpen" class="modal-backdrop" @mousedown.self="withdrawOpen = false">
        <div class="confirm-modal">
          <button class="modal-x icon-button" @click="withdrawOpen = false"><X :size="18" /></button>
          <span class="eyebrow">WITHDRAW / 撤回申请</span>
          <h2>撤回「{{ site.name }}」的申请？</h2>
          <p>
            撤回后管理员那边就看不到这条申请了，站点仍然是下线状态。想恢复的话，随时可以重新提交。
          </p>
          <!-- 后端 message 原文：例如「没有待处理的重新上线申请」 -->
          <div v-if="withdrawError" class="form-error">{{ withdrawError }}</div>
          <div class="confirm-actions">
            <button class="btn ghost" :disabled="withdrawing" @click="withdrawOpen = false">取消</button>
            <button class="btn primary" :disabled="withdrawing" @click="withdrawRepublish">
              <Loader2 v-if="withdrawing" :size="14" class="spin" />{{ withdrawing ? "正在撤回…" : "确认撤回" }}
            </button>
          </div>
        </div>
      </div>
    </Teleport>
  </div>
  <div v-else class="page-loading"><Server :size="20" class="spin" /> 正在打开站点…</div>
</template>
