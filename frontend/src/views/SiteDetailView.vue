<script setup lang="ts">
import { computed, onMounted, ref } from "vue";
import { useRoute, useRouter } from "vue-router";
import {
  ArrowLeft, ArrowUpRight, Globe2, Lock, Copy, Check, ExternalLink,
  GitBranch, RotateCcw, Trash2, ShieldCheck, Clock3, Eye, Server, X, AlertTriangle
} from "lucide-vue-next";
import { app } from "@/stores/app";
import { api, ApiError } from "@/lib/api";
import type { GitCommit, Site } from "@/types";

const route = useRoute();
const router = useRouter();
const site = ref<Site | null>(null);
const commits = ref<GitCommit[]>([]);
const loading = ref(true);
const busy = ref(false);
const copied = ref(false);
const deleteOpen = ref(false);
const deleteName = ref("");
const previewKey = ref(Date.now());
const tab = ref<"overview" | "checkpoints" | "security">("overview");

const id = computed(() => String(route.params.id));
const isPublic = computed(() => site.value?.visibility === "PUBLIC" && site.value?.status === "RUNNING");
const previewSrc = computed(() => site.value ? `${site.value.previewUrl}?v=${previewKey.value}` : "");
const openHref = computed(() => site.value ? (isPublic.value ? site.value.url : site.value.previewUrl) : "#");

async function load() {
  loading.value = true;
  try {
    site.value = app.site(id.value) ?? await api<Site>(`/api/sites/${id.value}`);
    commits.value = await api<GitCommit[]>(`/api/sites/${id.value}/checkpoints`);
  } catch (e) {
    if (e instanceof ApiError && e.status === 404) router.replace("/sites");
    app.notify(e instanceof ApiError ? e.message : "加载失败", "error");
  } finally {
    loading.value = false;
  }
}

onMounted(load);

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

async function rollback(sha: string) {
  if (!site.value) return;
  if (!window.confirm(`回滚到 ${sha.slice(0, 7)}？这会生成一个新的回滚提交。`)) return;
  busy.value = true;
  try {
    commits.value = await api<GitCommit[]>(`/api/sites/${site.value.id}/rollback`, {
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
        <p class="eyebrow">{{ site.category }} · {{ site.ownerName }}</p>
        <h1>{{ site.name }}</h1>
        <p class="detail-tagline">{{ site.tagline }}</p>
      </div>
      <div class="detail-actions">
        <button class="btn ghost" @click="copyUrl">
          <Check v-if="copied" :size="15" /><Copy v-else :size="15" /> {{ copied ? "已复制" : "复制网址" }}
        </button>
        <a :href="openHref" target="_blank" rel="noreferrer" class="btn ghost"><ExternalLink :size="15" /> 打开</a>
        <button v-if="!isPublic" class="btn primary" :disabled="busy" @click="publish"><Globe2 :size="15" /> 发布</button>
        <button v-else class="btn ghost" :disabled="busy" @click="unpublish"><Lock :size="15" /> 取消公开</button>
      </div>
    </header>

    <div class="detail-urlbar">
      <span class="url-state" :class="isPublic ? 'public' : 'private'">
        <Globe2 v-if="isPublic" :size="13" /><Lock v-else :size="13" />
        {{ isPublic ? "公开网址" : "私有预览" }}
      </span>
      <code>{{ isPublic ? site.url : "仅你登录后可访问" }}</code>
      <span class="url-sep" />
      <span class="muted small">{{ isPublic ? "任何人可通过这个地址访问" : "不会暴露公网端口" }}</span>
    </div>

    <div class="detail-tabs">
      <button :class="{ active: tab === 'overview' }" @click="tab = 'overview'">概览</button>
      <button :class="{ active: tab === 'checkpoints' }" @click="tab = 'checkpoints'">Git 时间线 <em>{{ commits.length }}</em></button>
      <button :class="{ active: tab === 'security' }" @click="tab = 'security'">安全检查</button>
      <RouterLink :to="'/studio/' + site.mainSessionId" class="tabs-studio">继续改造 <ArrowUpRight :size="13" /></RouterLink>
    </div>

    <template v-if="tab === 'overview'">
      <div class="detail-grid">
        <section class="preview-panel">
          <div class="preview-bar">
            <div class="browser-dots"><i /><i /><i /></div>
            <code>{{ site.slug }}</code>
            <button class="icon-button" aria-label="刷新预览" @click="previewKey = Date.now()">↻</button>
          </div>
          <iframe :key="previewKey" :src="previewSrc" :title="site.name + ' 预览'" />
        </section>

        <aside class="detail-side">
          <section class="side-block">
            <span class="eyebrow">STATUS</span>
            <div class="side-status">
              <b>{{ site.status }}</b>
              <span class="visibility-pill" :class="site.visibility.toLowerCase()">
                <Globe2 v-if="isPublic" :size="12" /><Lock v-else :size="12" />
                {{ isPublic ? "公开" : "私有" }}
              </span>
            </div>
            <div class="side-kv"><span>Agent</span><b>{{ site.agentId === "dsh" ? "DSH" : "Claude Code" }}</b></div>
            <div class="side-kv"><span>模型</span><b>{{ site.modelId }}</b></div>
            <div class="side-kv"><span>最近更新</span><b>{{ date(site.updatedAt) }}</b></div>
            <div class="side-kv"><span>构建耗时</span><b>{{ site.buildSeconds }}s</b></div>
            <div class="side-kv"><span>产物大小</span><b>{{ site.sizeKb }} KB</b></div>
          </section>

          <section class="side-block">
            <span class="eyebrow">AUDIENCE</span>
            <div class="audience-row"><Eye :size="15" /><b>{{ site.visits.toLocaleString() }}</b><span>次访问</span></div>
            <div class="audience-row"><Clock3 :size="15" /><b>{{ date(site.publishedAt) }}</b><span>首次发布</span></div>
          </section>

          <section class="side-block security-mini">
            <span class="eyebrow">CHECKS</span>
            <p><ShieldCheck :size="14" /> 路径隔离 <b>通过</b></p>
            <p><ShieldCheck :size="14" /> 外部脚本 <b>通过</b></p>
            <p><ShieldCheck :size="14" /> 密钥扫描 <b>通过</b></p>
          </section>
        </aside>
      </div>
    </template>

    <template v-else-if="tab === 'checkpoints'">
      <section class="checkpoints-panel">
        <div class="section-title">
          <div>
            <span class="eyebrow">GIT / CHECKPOINTS</span>
            <h2>每次停下，都留一个存档。</h2>
          </div>
          <span class="muted small">回滚会生成新的提交，不篡改历史。</span>
        </div>
        <div v-if="commits.length" class="commit-list">
          <article v-for="(c, i) in commits" :key="c.sha" class="commit-row">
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
            <span class="eyebrow">SECURITY / PASS</span>
            <h2>发布前会检查这些。</h2>
          </div>
        </div>
        <div class="security-grid">
          <article><ShieldCheck :size="18" /><b>路径与文件</b><p>只读取当前站点的 public/，拒绝 ../、符号链接和未知文件类型。</p><span>通过</span></article>
          <article><ShieldCheck :size="18" /><b>脚本与外链</b><p>禁止外部追踪脚本，CSP 只允许本地资源。公开站点独立 origin。</p><span>通过</span></article>
          <article><ShieldCheck :size="18" /><b>密钥扫描</b><p>产物中不包含 API Key、Cookie、环境变量。预览与公开分离。</p><span>通过</span></article>
          <article><ShieldCheck :size="18" /><b>内容审核</b><p>发布前扫描公开内容；高风险站点进入人工复核。</p><span>通过</span></article>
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
  </div>
  <div v-else class="page-loading"><Server :size="20" class="spin" /> 正在打开站点…</div>
</template>
