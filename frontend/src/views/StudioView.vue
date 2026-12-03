<script setup lang="ts">
import { computed, nextTick, onMounted, ref } from "vue";
import { useRoute } from "vue-router";
import {
  ArrowLeft, ExternalLink, Globe2, Lock, GitBranch, RotateCcw, RefreshCw,
  Monitor, Smartphone, Send, Loader2, Check, ShieldCheck, FileCode2,
  Terminal, ChevronRight, Sparkles, ArrowUpRight, Copy, Circle
} from "lucide-vue-next";
import { app } from "@/stores/app";
import { api, ApiError, streamChat } from "@/lib/api";
import type { GitCommit, Session, Site, ToolEvent } from "@/types";

const route = useRoute();
const session = ref<Session | null>(null);
const site = ref<Site | null>(null);
const commits = ref<GitCommit[]>([]);
const input = ref("");
const sending = ref(false);
const statusLabel = computed(() => {
  if (sending.value) return "Agent 正在工作";
  const s = site.value?.status;
  if (s === "RUNNING") return "运行中";
  if (s === "READY") return "可预览";
  if (s === "BUILDING") return "构建中";
  if (s === "DRAFT") return "草稿";
  if (s === "FAILED") return "失败";
  if (s === "BLOCKED") return "已下线";
  return s ?? "运行中";
});
const status = ref("");
const live = ref<{ content: string; events: ToolEvent[] } | null>(null);
const pendingUser = ref("");
const previewKey = ref(Date.now());
const device = ref<"desktop" | "mobile">("desktop");
const panel = ref<"preview" | "git">("preview");
const messagesEl = ref<HTMLElement | null>(null);
const loading = ref(true);

const id = computed(() => String(route.params.id));
const isPublic = computed(() => site.value?.visibility === "PUBLIC" && site.value?.status === "RUNNING");
const siteId = computed(() => site.value?.id ?? "");
const previewSrc = computed(() => site.value ? `${site.value.previewUrl}?v=${previewKey.value}` : "");
const sessions = computed(() => app.sessions.value);
const contextPct = computed(() => session.value?.contextUsed ?? 0);
const agentName = computed(() => app.agents.value.find((a) => a.id === session.value?.agentId)?.name ?? "Agent");
const modelName = computed(() => app.models.value.find((m) => m.id === session.value?.modelId)?.name ?? session.value?.modelId ?? "");

async function load() {
  loading.value = true;
  try {
    session.value = app.session(id.value) ?? await api<Session>(`/api/sessions/${id.value}`);
    site.value = app.site(session.value.siteId) ?? await api<Site>(`/api/sites/${session.value.siteId}`);
    commits.value = await api<GitCommit[]>(`/api/sites/${session.value.siteId}/checkpoints`);
    await nextTick();
    scrollBottom();
    const key = `loom.autostart.${id.value}`;
    const idea = sessionStorage.getItem(key);
    if (idea) {
      sessionStorage.removeItem(key);
      await send(idea);
    }
  } catch (e) {
    app.notify(e instanceof ApiError ? e.message : "会话加载失败", "error");
  } finally {
    loading.value = false;
  }
}

onMounted(load);

function scrollBottom() {
  nextTick(() => {
    if (messagesEl.value) messagesEl.value.scrollTop = messagesEl.value.scrollHeight;
  });
}

async function send(text?: string) {
  const content = (text ?? input.value).trim();
  if (!content || sending.value || !session.value) return;
  if (!text) input.value = "";
  pendingUser.value = content;
  live.value = { content: "", events: [] };
  sending.value = true;
  status.value = "正在理解你的想法";
  scrollBottom();
  try {
    await streamChat(session.value.id, content, {
      onStatus: (m) => { status.value = m; scrollBottom(); },
      onTool: (event) => { live.value?.events.push(event); scrollBottom(); },
      onDelta: (delta) => { if (live.value) live.value.content += delta; scrollBottom(); },
      onDone: async (updated) => {
        if (updated) site.value = updated;
        await reloadSession();
        status.value = "";
      },
      onError: (message) => {
        status.value = "";
        app.notify(message, "error");
      }
    });
  } catch (e) {
    app.notify(e instanceof ApiError ? e.message : "发送失败", "error");
    status.value = "";
  } finally {
    sending.value = false;
    pendingUser.value = "";
    live.value = null;
    await reloadSession();
    await app.refresh();
    previewKey.value = Date.now();
    scrollBottom();
  }
}

async function reloadSession() {
  try {
    session.value = await api<Session>(`/api/sessions/${id.value}`);
    if (site.value) {
      commits.value = await api<GitCommit[]>(`/api/sites/${site.value.id}/checkpoints`);
      site.value = await api<Site>(`/api/sites/${site.value.id}`);
      previewKey.value = Date.now();
    }
  } catch {}
}

async function publish() {
  if (!site.value) return;
  try {
    site.value = await api<Site>(`/api/sites/${site.value.id}/publish`, { method: "POST", body: "{}" });
    previewKey.value = Date.now();
    await app.refresh();
    app.notify("已发布。这是一个真正可访问的网址了。", "success");
  } catch (e) {
    app.notify(e instanceof ApiError ? e.message : "发布失败", "error");
  }
}

async function rollback(sha: string) {
  if (!site.value) return;
  if (!window.confirm(`回滚到 ${sha.slice(0, 7)}？`)) return;
  try {
    commits.value = await api<GitCommit[]>(`/api/sites/${site.value.id}/rollback`, {
      method: "POST", body: JSON.stringify({ sha })
    });
    previewKey.value = Date.now();
    await reloadSession();
    await app.refresh();
    app.notify("已回滚到上一版。", "success");
  } catch (e) {
    app.notify(e instanceof ApiError ? e.message : "回滚失败", "error");
  }
}

function copyUrl() {
  if (!site.value) return;
  const value = isPublic.value ? `${location.origin}${site.value.url}` : `${location.origin}${site.value.previewUrl}`;
  navigator.clipboard.writeText(value);
  app.notify("网址已复制", "success");
}

function time(value: string) {
  return new Date(value).toLocaleTimeString("zh-CN", { hour: "2-digit", minute: "2-digit" });
}

function toolIcon(kind: string) {
  if (kind === "read") return FileCode2;
  if (kind === "write") return FileCode2;
  if (kind === "check") return ShieldCheck;
  if (kind === "run") return Terminal;
  return Circle;
}
</script>

<template>
  <div v-if="session && site" class="studio">
    <header class="studio-top">
      <div class="studio-top-left">
        <RouterLink :to="'/sites/' + site.id" class="icon-button" aria-label="返回站点"><ArrowLeft :size="18" /></RouterLink>
        <div class="studio-site">
          <b>{{ site.name }}</b>
          <span class="status-pill" :class="'status-' + site.status.toLowerCase()"><i /> {{ statusLabel }}</span>
        </div>
      </div>
      <div class="studio-top-center">
        <span class="studio-url"><Lock v-if="!isPublic" :size="12" /><Globe2 v-else :size="12" /> {{ isPublic ? site.url : "仅自己可见" }}</span>
        <button class="icon-button" aria-label="复制网址" @click="copyUrl"><Copy :size="14" /></button>
      </div>
      <div class="studio-top-actions">
        <button class="btn ghost sm" @click="previewKey = Date.now()"><RefreshCw :size="14" /> 刷新</button>
        <a :href="isPublic ? site.url : site.previewUrl" target="_blank" rel="noreferrer" class="btn ghost sm"><ExternalLink :size="14" /> 打开</a>
        <button v-if="!isPublic" class="btn primary sm" @click="publish"><Globe2 :size="14" /> 发布</button>
        <a v-else :href="site.url" target="_blank" rel="noreferrer" class="btn ghost sm"><Check :size="14" /> 已公开</a>
      </div>
    </header>

    <div class="studio-grid">
      <aside class="studio-sessions">
        <div class="studio-col-head">
          <span class="eyebrow">SESSIONS</span>
          <button class="icon-button" title="新建会话（占位）" @click="app.notify('V1 每个站点一个主会话。')">+</button>
        </div>
        <RouterLink
          v-for="s in sessions.filter(x => x.siteId === siteId)"
          :key="s.id"
          :to="'/studio/' + s.id"
          class="session-item"
          :class="{ active: s.id === session.id }"
        >
          <span class="session-dot" :class="{ live: sending }" />
          <div><b>{{ s.title }}</b><small>{{ new Date(s.updatedAt).toLocaleDateString("zh-CN") }}</small></div>
        </RouterLink>
        <div class="session-files">
          <span class="eyebrow">WORKSPACE</span>
          <div class="file-row"><FileCode2 :size="13" /> index.html</div>
          <div class="file-row"><FileCode2 :size="13" /> styles.css</div>
          <div class="file-row"><FileCode2 :size="13" /> app.js</div>
          <div class="file-foot"><span><GitBranch :size="12" /> {{ commits[0]?.shortSha ?? "—" }}</span><span>{{ site.sizeKb }} KB</span></div>
        </div>
        <div class="session-context">
          <div class="context-head"><span>上下文</span><b>{{ contextPct }}%</b></div>
          <div class="context-track"><i :style="{ width: contextPct + '%' }" /></div>
          <small>{{ contextPct > 70 ? "已自动压缩" : "还有空间" }} · {{ session.tokens.toLocaleString() }} tokens</small>
        </div>
      </aside>

      <section class="chat-panel">
        <div class="chat-head">
          <div>
            <span class="eyebrow">CONVERSATION / {{ agentName }}</span>
            <h2>{{ session.title }}</h2>
          </div>
          <div class="chat-head-meta">
            <span class="mini-pill"><Sparkles :size="12" /> {{ modelName }}</span>
            <span class="mini-pill muted">{{ contextPct }}% 上下文</span>
          </div>
        </div>

        <div ref="messagesEl" class="chat-scroll">
          <div v-if="!session.messages.length && !pendingUser" class="chat-empty">
            <span class="chat-empty-mark">✦</span>
            <h3>先说一句你想造什么。</h3>
            <p>不用写需求文档。气质、一个画面、一种感觉，都可以是起点。</p>
          </div>

          <template v-for="message in session.messages" :key="message.id">
            <div v-if="message.role === 'user'" class="msg-user">
              <p>{{ message.content }}</p>
              <span>{{ time(message.createdAt) }}</span>
            </div>
            <div v-else class="msg-assistant">
              <div v-if="message.events.length" class="tool-stack">
                <div v-for="event in message.events" :key="event.id" class="tool-card">
                  <span class="tool-icon"><component :is="toolIcon(event.kind)" :size="14" /></span>
                  <div><b>{{ event.title }}</b><small>{{ event.detail }}</small></div>
                  <span class="tool-duration">{{ event.duration }}ms</span>
                  <Check :size="13" class="tool-check" />
                </div>
              </div>
              <p class="assistant-text" v-text="message.content" />
            </div>
          </template>

          <div v-if="pendingUser" class="msg-user pending">
            <p>{{ pendingUser }}</p>
            <span>正在发送</span>
          </div>

          <div v-if="live" class="msg-assistant live">
            <div v-if="live.events.length" class="tool-stack">
              <div v-for="event in live.events" :key="event.id" class="tool-card live-card">
                <span class="tool-icon"><component :is="toolIcon(event.kind)" :size="14" /></span>
                <div><b>{{ event.title }}</b><small>{{ event.detail }}</small></div>
                <span class="tool-duration">{{ event.duration }}ms</span>
                <Check :size="13" class="tool-check" />
              </div>
            </div>
            <p v-if="live.content" class="assistant-text" v-text="live.content" />
            <p v-if="status" class="agent-thinking"><Loader2 :size="14" class="spin" /> {{ status }}<span class="thinking-dots">…</span></p>
          </div>
        </div>

        <div class="composer">
          <textarea
            v-model="input"
            rows="2"
            placeholder="描述你想改的地方，或者继续说说这个网站…"
            :disabled="sending"
            @keydown.ctrl.enter="send()"
            @keydown.meta.enter="send()"
          />
          <div class="composer-foot">
            <div class="composer-meta">
              <span class="mini-pill"><span class="agent-dot" :style="{ background: app.agents.value.find(a => a.id === session?.agentId)?.accent }" /> {{ agentName }}</span>
              <span class="mini-pill muted">{{ modelName }}</span>
              <span class="mini-pill muted">Ctrl + Enter 发送</span>
            </div>
            <button class="send-button" :disabled="!input.trim() || sending" aria-label="发送" @click="send()">
              <Loader2 v-if="sending" :size="17" class="spin" />
              <Send v-else :size="17" />
            </button>
          </div>
        </div>
      </section>

      <aside class="preview-panel">
        <div class="preview-head">
          <div class="panel-tabs">
            <button :class="{ active: panel === 'preview' }" @click="panel = 'preview'">实时预览</button>
            <button :class="{ active: panel === 'git' }" @click="panel = 'git'">Git <em>{{ commits.length }}</em></button>
          </div>
          <div class="preview-tools">
            <button class="device-button" :class="{ active: device === 'desktop' }" aria-label="桌面预览" @click="device = 'desktop'"><Monitor :size="14" /></button>
            <button class="device-button" :class="{ active: device === 'mobile' }" aria-label="手机预览" @click="device = 'mobile'"><Smartphone :size="14" /></button>
            <button class="device-button" aria-label="刷新" @click="previewKey = Date.now()"><RefreshCw :size="14" /></button>
          </div>
        </div>

        <div v-if="panel === 'preview'" class="preview-body">
          <div class="preview-browser" :class="{ mobile: device === 'mobile' }">
            <div class="preview-chrome">
              <div class="browser-dots"><i /><i /><i /></div>
              <span>{{ isPublic ? site.slug : "preview · only you" }}</span>
              <a :href="site.previewUrl" target="_blank" rel="noreferrer"><ArrowUpRight :size="12" /></a>
            </div>
            <iframe :key="previewKey" :src="previewSrc" :title="site.name + ' 实时预览'" />
            <div v-if="sending" class="preview-building"><Loader2 :size="14" class="spin" /> Agent 正在改动…</div>
          </div>
          <div class="preview-foot">
            <span><ShieldCheck :size="13" /> {{ isPublic ? "公开站点预览" : "私有预览" }}</span>
            <span>2s 防抖构建</span>
            <span>{{ device === "desktop" ? "1280 × 800" : "390 × 844" }}</span>
          </div>
        </div>

        <div v-else class="git-body">
          <div class="git-head">
            <div><span class="eyebrow">CHECKPOINTS</span><h3>每次停下，自动存档。</h3></div>
            <span class="mono muted">{{ commits.length }} commits</span>
          </div>
          <div v-if="commits.length" class="git-list">
            <article v-for="(c, i) in commits" :key="c.sha" class="git-row">
              <span class="git-dot" :class="{ head: i === 0 }" />
              <div class="git-main">
                <div class="git-title"><code>{{ c.shortSha }}</code><b>{{ c.message }}</b></div>
                <span>{{ time(c.createdAt) }} · {{ c.files }} files · +{{ c.insertions }} / −{{ c.deletions }}</span>
              </div>
              <button v-if="i > 0" class="icon-button" title="回滚到这一版" @click="rollback(c.sha)"><RotateCcw :size="14" /></button>
            </article>
          </div>
          <div v-else class="empty-inline"><GitBranch :size="18" /> Agent 第一次停下后会在这里留下提交。</div>
          <button class="btn ghost full" @click="rollback(commits[1]?.sha ?? '')" :disabled="!commits[1]"><RotateCcw :size="14" /> 回滚到上一次提交</button>
        </div>
      </aside>
    </div>
  </div>
  <div v-else class="page-loading"><Loader2 :size="20" class="spin" /> 正在打开铸造台…</div>
</template>
