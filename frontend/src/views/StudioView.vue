<script setup lang="ts">
import { computed, nextTick, onMounted, onUnmounted, ref, watch } from "vue";
import { useRoute } from "vue-router";
import {
  ArrowLeft, ExternalLink, Globe2, Lock, GitBranch, RotateCcw, RefreshCw,
  Monitor, Smartphone, Send, Loader2, Check, ShieldCheck, FileCode2,
  Terminal, ChevronRight, Sparkles, ArrowUpRight, Copy, Circle, Ban, Square
} from "lucide-vue-next";
import { app } from "@/stores/app";
import { api, ApiError, cancelRun, fetchRunState, streamChat } from "@/lib/api";
import { isSiteEmpty } from "@/types";
import type { RunState, Session, Site, ToolEvent, Version } from "@/types";
import ThinkingRow from "@/components/ThinkingRow.vue";

/**
 * 轮询间隔（毫秒）。
 *
 * <p>1.5 秒是"够实时"和"够省"之间的取舍：一次 harness 运行 60-120 秒，这个频率下
 * 一共产出几十个请求，而用户看到的最坏延迟也就 1.5 秒。再快没有意义（harness 的
 * 心跳本身就是 2 秒一次），再慢会让人以为卡住了。
 */
const RUN_POLL_MS = 1500;

/** 后端 `ErrorCode.RUN_ALREADY_ACTIVE`：上一轮还在跑，这一条发不出去 */
const RUN_ALREADY_ACTIVE = 40004;
/** 后端 `ErrorCode.RUN_NOT_ACTIVE`：想停下，但它已经结束了 */
const RUN_NOT_ACTIVE = 40015;

const route = useRoute();
const session = ref<Session | null>(null);
const site = ref<Site | null>(null);
const versions = ref<Version[]>([]);
const input = ref("");
const sending = ref(false);
/**
 * 正在"接续"一个**本页没有发起**的运行（进来时它就已经在跑）。
 *
 * <p>这条路上没有 SSE：流归发起它的那个页面组件所有，早就随卸载断掉了，
 * 所以改成轮询 `GET /api/sessions/{id}/run` 直到它跑完。
 * **两条路互斥** —— 同时跑会把同一段正文渲染两遍。
 */
const resuming = ref(false);
/** 那一轮的服务端快照（只在 `resuming` 时有值） */
const runState = ref<RunState | null>(null);
/** 已跑秒数：以快照为准，本地每秒 +1，轮询回来再对齐（不凭空编数字） */
const elapsed = ref(0);
/** 用户点过「停止」，正在等进程树被清理 */
const stopping = ref(false);
/** 用户点过「停止」：收尾时把「运行已取消」当提示而不是红色错误 */
const stopRequested = ref(false);
let pollTimer: number | undefined;
let elapsedTimer: number | undefined;

/**
 * 这一轮还在跑（本页发起的 SSE，或回来接续的轮询）。
 *
 * <p>输入框、发送按钮、预览上的「Agent 正在改动…」都按它禁用 —— 不是按 `sending`，
 * 否则回来接续时输入框是活的，用户一发就撞上 40004。
 */
const running = computed(() => sending.value || resuming.value);
const statusLabel = computed(() => {
  if (running.value) return "Agent 正在工作";
  return app.statusLabel(site.value?.status ?? "");
});
const status = ref("");
const live = ref<{ content: string; events: ToolEvent[] } | null>(null);
/**
 * 本轮（或刚刚结束的这一轮）模型吐出的思考内容。
 *
 * <p>它只用于展示：SSE 的 `thinking` 事件边到边追加（用户能看见进度），
 * 后端<b>不持久化</b>它，所以换会话/刷新就没了 —— 也从侧面保证它不会写进站点文件。
 */
const runThinking = ref("");
/** 思考过程是否展开全文（默认收起；两个渲染位置共用同一份状态） */
const thinkingOpen = ref(false);
/**
 * 思考行挂在哪条消息上：这一轮成功时挂到刚生成的 assistant 消息，
 * 失败（例如思考把预算吃光）时留空，单独渲染在错误提示上方。
 */
const thinkingMessageId = ref("");
/** 最近一条 assistant 消息（思考行要贴在它上面） */
const lastAssistantId = computed(() => {
  const list = session.value?.messages ?? [];
  for (let i = list.length - 1; i >= 0; i -= 1) {
    if (list[i].role === "assistant") return list[i].id;
  }
  return "";
});
const pendingUser = ref("");
const previewKey = ref(Date.now());
const device = ref<"desktop" | "mobile">("desktop");
const panel = ref<"preview" | "git">("preview");
const messagesEl = ref<HTMLElement | null>(null);
const loading = ref(true);

const id = computed(() => String(route.params.id));
/** v2 没有 visibility 字段："公开"等价于 status === 'PUBLISHED' */
const isPublic = computed(() => site.value?.status === "PUBLISHED");
const siteId = computed(() => site.value?.id ?? "");
const previewSrc = computed(() => site.value ? `${site.value.previewUrl}?v=${previewKey.value}` : "");
const sessions = computed(() => app.sessions.value);
const contextPct = computed(() => session.value?.contextUsed ?? 0);
const agentName = computed(() => app.agentName(session.value?.agentId));
/**
 * 这一轮用的引擎。
 *
 * <p>`kind='cli'` 且 harness 没装时它是<b>不可用的</b>：铸造台不该假装能发消息，
 * 否则用户点发送只会收到一句"未安装"的服务端报错。
 */
const currentAgent = computed(() =>
  app.agents.value.find((a) => a.id === session.value?.agentId) ?? null
);
const agentUnavailable = computed(() => !!currentAgent.value && !app.isEngineAvailable(currentAgent.value));
/**
 * 这一轮引擎的限制程度，由后端下发（`sandboxNote`）；空 = 不涉及（`api-direct`）。
 *
 * <p>铸造台是"用户按下发送"的地方，所以这里只显示<b>事实</b>：
 * `claude-code` 是「只给文件工具、不能执行命令」，`dsh` 是「只能改站点目录，但可以执行命令」。
 * 不再写"能访问整台机器的文件"——那句话曾经把 `dsh` 误报成危险引擎。
 */
const sandboxNote = computed(() =>
  currentAgent.value?.kind === "cli" ? (currentAgent.value?.sandboxNote ?? "") : ""
);
const modelName = computed(() => app.modelName(session.value?.modelId));
/**
 * 这一轮用的模型（从目录里取，拿不到就是 null）。
 *
 * <p>用它判断"这个模型现在能不能跑"：平台模型没配 Key 时，用户改不了、
 * 发送只会拿到 {@code 60001} —— 那就不该让他白写一段话再看到报错。
 */
const currentModel = computed(
  () => app.models.value.find((m) => m.id === session.value?.modelId) ?? null
);
/** 模型没配 Key：这一轮一定发不出去 */
const modelUnusable = computed(() => !!currentModel.value && !app.isModelUsable(currentModel.value));
/** 平台模型没 Key 时用户帮不上忙，只有管理员能填 */
const modelUnusableIsPlatform = computed(() => app.isSystemModel(currentModel.value));
/**
 * 还没有任何产物：建站时后端不生成初始页面，`public/` 是空的，
 * 这时预览地址一定 404 —— 显示空状态，别让用户看见破图。
 */
const emptySite = computed(() => (site.value ? isSiteEmpty(site.value, versions.value.length) : false));
/**
 * 被管理员下线：铸造台里也不该再出现「发布」。
 *
 * <p>产物可能已被撤除，点「发布」只会得到一条「站点还没有产物」的错误；
 * 恢复的正路在站点详情页（先看下线原因，再提交重新上线申请）。
 */
const isBlocked = computed(() => site.value?.status === "BLOCKED");
/** 下线时预览地址同样会 404，所以 iframe 一律不指过去 */
const showPreview = computed(() => !emptySite.value && !isBlocked.value);

/**
 * 当前会话模型还剩多少平台额度（`GET /api/users/me/usage`）。
 *
 * <p>拿不到（接口没就绪 / 这是我的模型 / 不限额）时一律不提示：
 * 这里是辅助提醒，额度判定仍然只信后端。
 */
const modelUsage = computed(() => app.usageOf(session.value?.modelId));
/**
 * 有具体额度数字可显示（平台模型且额度没被关掉）。
 *
 * <p>`quotaTokens` / `remainingTokens` 是可空的：我的模型、以及"额度被运维关掉"
 * 这两种情况都是 null。下面几处算术必须先过这一关，否则模板/计算里就是 null 参与运算。
 */
const usageHasQuota = computed(() => {
  const u = modelUsage.value;
  return !!u && u.quotaTokens != null && u.quotaTokens > 0 && u.remainingTokens != null;
});
/** 剩余额度低于 20% 时提示一句，不弹窗打断 */
const quotaLow = computed(() => {
  const u = modelUsage.value;
  if (!u || u.unlimited || !usageHasQuota.value || !u.quotaTokens || u.remainingTokens == null) {
    return false;
  }
  return u.remainingTokens / u.quotaTokens < 0.2;
});
const quotaRemainPct = computed(() => {
  const u = modelUsage.value;
  if (!u || !usageHasQuota.value || !u.quotaTokens || u.remainingTokens == null) return 0;
  return Math.max(0, Math.round((u.remainingTokens / u.quotaTokens) * 100));
});
const quotaTitle = computed(() => {
  const u = modelUsage.value;
  if (!u) return "";
  if (u.quotaTokens == null || u.remainingTokens == null) {
    // 我的模型 / 平台没设额度：没有数字可报，说清"不受平台额度限制"就够了
    return "这个模型不受平台额度限制（用你自己的 Key）";
  }
  return `剩余 ${u.remainingTokens.toLocaleString()} / 额度 ${u.quotaTokens.toLocaleString()} tokens`;
});

/**
 * SSE `error` 事件带来的原文文案（例如额度用尽时的 `FREE_QUOTA_EXHAUSTED` 引导语）。
 *
 * <p>原样展示，不改写成通用提示 —— 后端说的才是真的原因。
 */
const errorText = ref("");

/**
 * 这类错误是「去加个自己的模型就能继续」，给一个可点的入口。
 *
 * <p>{@code 60004 FREE_QUOTA_EXHAUSTED} = 平台免费额度用完；
 * {@code 60001 KEY_NOT_CONFIGURED} = 这个模型还没配 Key。
 * SSE 的 code 既可能是数字也可能是字符串标识，两种都认。
 */
const errorCode = ref<number | string | undefined>();
const needsOwnModel = computed(() =>
  ["60004", "60001", "FREE_QUOTA_EXHAUSTED", "KEY_NOT_CONFIGURED"]
    .includes(String(errorCode.value ?? ""))
);

/**
 * 按 `sessionId` 路由参数加载这一台铸造台要的数据：会话本身、它所属的站点、站点版本。
 *
 * <p>另外四份是辅助信息，并行拉、失败只 warn、不影响页面打开：
 * 会话列表（左栏）、引擎目录（显示引擎名与配色）、模型目录（显示模型名）、
 * token 额度（剩余额度提示）。
 *
 * <p>换会话（路由参数变化）时先把上一台的快照清掉，不要把 A 的对话当成 B 的。
 *
 * <p><b>顺序上多了一步</b>：先问一句 `GET /api/sessions/{id}/run`（"这一轮还在跑吗"）。
 * 在跑就<b>接续现场 + 轮询</b>，不在跑才按正常流程加载 —— 这就是"切走页面再回来"
 * 能看到输出的全部秘密，因为 SSE 那条流早就随组件卸载断掉了。
 */
async function load() {
  loading.value = true;
  session.value = null;
  site.value = null;
  versions.value = [];
  errorText.value = "";
  errorCode.value = undefined;
  live.value = null;
  pendingUser.value = "";
  // 换会话时把上一轮的思考行也清掉（思考内容后端不持久化，本来就带不过来）
  runThinking.value = "";
  thinkingOpen.value = false;
  thinkingMessageId.value = "";
  // 换会话 = 换一条运行：上一台的轮询必须立刻停，别把它的快照刷到新页面上
  stopPolling();
  resuming.value = false;
  stopping.value = false;
  stopRequested.value = false;
  runState.value = null;
  elapsed.value = 0;
  void Promise.all([app.loadSessions(), app.loadAgents(), app.loadModels(), app.loadUsage()]);
  try {
    // 先问"还在跑吗"。拿不到（404 / 网络抖动）就当没在跑：正常流程自己会报错
    const state = await fetchRunState(id.value).catch(() => null);
    session.value = app.session(id.value) ?? await api<Session>(`/api/sessions/${id.value}`);
    site.value = app.site(session.value.siteId) ?? await api<Site>(`/api/sites/${session.value.siteId}`);
    versions.value = await api<Version[]>(`/api/sites/${session.value.siteId}/versions`);
    await nextTick();
    scrollBottom();
    if (state?.running) {
      // 有正在跑的一轮：用快照渲染现场，然后轮询到它结束。
      // 建站时存在 sessionStorage 里的那句想法先留着 —— 这一轮还没跑完，现在发也发不出去。
      beginResume(state);
      return;
    }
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

// ------------------------------------------------------------ 接续运行（轮询）

/**
 * 把服务端快照铺到页面上。
 *
 * <p>复用 SSE 那一套渲染（思考折叠行 / 工具卡 / 正文 / 阶段行）：`live` 就是渲染载体，
 * 轮询只是<b>整块刷新</b>它。这样两条路看到的东西长得一模一样，也不用写第二套模板。
 */
function applyRunSnapshot(state: RunState) {
  runState.value = state;
  elapsed.value = state.elapsedSeconds;
  live.value = { content: state.text, events: state.tools };
  // 快照里的 thinking 是**全文**而不是增量：覆盖，绝不能拼接（否则每秒翻倍）
  runThinking.value = state.thinking;
}

/** 进来时发现这一轮还在跑：接续现场 + 开始轮询 */
function beginResume(state: RunState) {
  resuming.value = true;
  stopRequested.value = false;
  // 阶段显示在下面那张进度卡上，正文块里不要再重复一行
  status.value = "";
  applyRunSnapshot(state);
  startPolling();
}

/**
 * 主动问一次"还在跑吗"，在跑就接上。
 *
 * <p>用在撞到 40004 之后：用户刚写了一句话却发现上一轮没跑完 ——
 * 这时候停在红色报错上是不对的，得把他"接过去"看见现场、并且能点停止。
 */
async function resumeRun() {
  const state = await fetchRunState(id.value).catch(() => null);
  if (state?.running) beginResume(state);
}

function startPolling() {
  stopPolling();
  pollTimer = window.setInterval(() => { void pollRunState(); }, RUN_POLL_MS);
  elapsedTimer = window.setInterval(() => {
    if (resuming.value) elapsed.value += 1;
  }, 1000);
}

function stopPolling() {
  if (pollTimer !== undefined) {
    window.clearInterval(pollTimer);
    pollTimer = undefined;
  }
  if (elapsedTimer !== undefined) {
    window.clearInterval(elapsedTimer);
    elapsedTimer = undefined;
  }
}

async function pollRunState() {
  if (!resuming.value) return;
  const state = await fetchRunState(id.value).catch(() => null);
  // 一次请求失败不等于跑完了：把它当成"再等等"，否则会把半截正文当成结果
  if (!state) return;
  if (state.running) {
    applyRunSnapshot(state);
    scrollBottom();
    return;
  }
  await finishResume(state);
}

/** 轮询到 `running=false`：收尾并重新加载会话（正文与工具事件这时才落库） */
async function finishResume(state: RunState) {
  stopPolling();
  resuming.value = false;
  runState.value = null;
  live.value = null;
  status.value = "";
  if (state.error) {
    // 后端给的原文原样展示；自己点的停止不是"错误"，别用红色弹窗回敬用户
    errorText.value = state.error;
    app.notify(state.error, stopRequested.value ? "info" : "error");
  }
  await reloadSession();
  if (!state.error && runThinking.value) {
    // 落库之后把思考行挂到刚生成的那条 assistant 消息上（后端不存思考内容）
    thinkingMessageId.value = lastAssistantId.value;
  }
  await app.refresh();
  // 一轮跑完 tokens 变了，额度提示要跟着更新
  void app.loadUsage(true);
  previewKey.value = Date.now();
  stopRequested.value = false;
  scrollBottom();
}

/**
 * 请求停止这一轮。
 *
 * <p>拿到 200 不等于已经停了：服务端置取消标志、看门狗杀整棵进程树要几秒。
 * 所以这里只提示"已请求停止"，真正的收尾交给下一次轮询（`running=false`）。
 */
async function stopRun() {
  if (stopping.value) return;
  stopping.value = true;
  stopRequested.value = true;
  try {
    const res = await cancelRun(id.value);
    app.notify(res?.message ? `${res.message}，正在清理进程` : "已请求停止，正在清理进程", "success");
  } catch (e) {
    // 409 = 这一轮刚好自己跑完了：不是失败，下一次轮询会正常收尾
    if (e instanceof ApiError && e.code === RUN_NOT_ACTIVE) {
      app.notify("这一轮已经结束了", "info");
    } else {
      app.notify(e instanceof ApiError ? e.message : "停止失败", "error");
      stopRequested.value = false;
    }
  } finally {
    stopping.value = false;
  }
}

onMounted(load);
/** 在会话之间直接跳转时组件会被复用，必须跟着 `sessionId` 路由参数重新加载 */
watch(id, () => {
  void load();
});
/** 离开页面就把定时器停掉：轮询不该在已经卸载的组件上继续烧请求 */
onUnmounted(stopPolling);

function scrollBottom() {
  nextTick(() => {
    if (messagesEl.value) messagesEl.value.scrollTop = messagesEl.value.scrollHeight;
  });
}

async function send(text?: string) {
  const content = (text ?? input.value).trim();
  // 运行中也拦在这里：按钮已置灰，但 Ctrl+Enter 走同一条路，必须同一道闸
  if (!content || running.value || !session.value) return;
  // 模型没配 Key 时直接不发：按钮已置灰，但 Ctrl+Enter 也走这里，必须同一道闸
  if (modelUnusable.value) {
    errorText.value = `模型「${modelName.value}」还没有配置 Key，这一轮发不出去。`
      + (modelUnusableIsPlatform.value
        ? "它是平台模型，需要管理员在管理台填写（或部署时用 LOOM_PLATFORM_API_KEY 注入）。"
        : "请到设置页把它自己的 Key 填上。");
    return;
  }
  if (!text) input.value = "";
  pendingUser.value = content;
  live.value = { content: "", events: [] };
  // 新一轮：上一轮的思考行/错误都清掉，别让旧内容挂在新回复上
  runThinking.value = "";
  thinkingOpen.value = false;
  thinkingMessageId.value = "";
  // 上一轮的错误已经过去了，新的一轮重新开始
  errorText.value = "";
  errorCode.value = undefined;
  sending.value = true;
  status.value = "正在理解你的想法";
  scrollBottom();
  // 40004（上一轮还在跑）：收尾之后不要停在报错上，而是把那一轮的现场接过来
  let resumeAfterSend = false;
  try {
    await streamChat(session.value.id, content, {
      onStatus: (m) => { status.value = m; scrollBottom(); },
      onTool: (event) => { live.value?.events.push(event); scrollBottom(); },
      // 思考内容边收边追加：几十秒的思考也看得见进度，不用干等
      onThinking: (text) => { runThinking.value += text; scrollBottom(); },
      onDelta: (delta) => { if (live.value) live.value.content += delta; scrollBottom(); },
      onDone: async (updated) => {
        // done 的 site 可能存在也可能不存在，别拿 undefined 覆盖现有站点
        if (updated) site.value = updated;
        await reloadSession();
        // 落库之后把思考行挂到刚生成的那条 assistant 消息上（后端不存思考内容）
        thinkingMessageId.value = lastAssistantId.value;
        status.value = "";
      },
      onError: (message, code) => {
        status.value = "";
        // 后端给的原文（例如额度用尽的引导语）原样展示，不改写、不吞掉
        errorText.value = message;
        errorCode.value = code;
        app.notify(message, "error");
      }
    });
  } catch (e) {
    const message = e instanceof ApiError ? e.message : "发送失败";
    errorText.value = message;
    app.notify(message, "error");
    status.value = "";
    // 「上一轮还在运行」不是终点：把那一轮的现场接过来（能看到在做什么、能点停止）
    resumeAfterSend = e instanceof ApiError && e.code === RUN_ALREADY_ACTIVE;
  } finally {
    sending.value = false;
    pendingUser.value = "";
    live.value = null;
    await reloadSession();
    await app.refresh();
    // 一轮跑完 tokens 变了，额度提示要跟着更新
    void app.loadUsage(true);
    previewKey.value = Date.now();
    scrollBottom();
    if (resumeAfterSend) await resumeRun();
  }
}

async function reloadSession() {
  try {
    session.value = await api<Session>(`/api/sessions/${id.value}`);
    if (site.value) {
      versions.value = await api<Version[]>(`/api/sites/${site.value.id}/versions`);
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
  if (!site.value || !sha) return;
  if (!window.confirm(`回滚到 ${sha.slice(0, 7)}？`)) return;
  try {
    versions.value = await api<Version[]>(`/api/sites/${site.value.id}/rollback`, {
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
  // 下线的站点没有可用地址（公开已停、产物可能已被撤除），别把必然 404 的链接复制出去
  if (isBlocked.value) {
    app.notify("站点已下线，没有可复制的地址。", "error");
    return;
  }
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
          <span class="status-pill" :class="'status-' + app.statusTone(site.status)"><i /> {{ statusLabel }}</span>
        </div>
      </div>
      <div class="studio-top-center">
        <span class="studio-url"><Lock v-if="!isPublic" :size="12" /><Globe2 v-else :size="12" /> {{ isBlocked ? "站点已下线" : isPublic ? site.url : "仅自己可见" }}</span>
        <button class="icon-button" aria-label="复制网址" @click="copyUrl"><Copy :size="14" /></button>
      </div>
      <div class="studio-top-actions">
        <button class="btn ghost sm" @click="previewKey = Date.now()"><RefreshCw :size="14" /> 刷新</button>
        <a v-if="showPreview" :href="isPublic ? site.url : site.previewUrl" target="_blank" rel="noreferrer" class="btn ghost sm"><ExternalLink :size="14" /> 打开</a>
        <span v-else class="btn ghost sm muted">{{ isBlocked ? "已下线" : "还没有页面" }}</span>
        <!-- 下线时不给「发布」：产物已被撤除，点了只会得到一条对不上的错误 -->
        <button v-if="!isPublic && !isBlocked" class="btn primary sm" @click="publish"><Globe2 :size="14" /> 发布</button>
        <RouterLink v-else-if="isBlocked" :to="'/sites/' + site.id" class="btn ghost sm" title="到站点详情看下线原因、申请重新上线">
          <Ban :size="14" /> 已下线
        </RouterLink>
        <a v-else :href="site.url" target="_blank" rel="noreferrer" class="btn ghost sm"><Check :size="14" /> {{ app.statusLabel(site.status) }}</a>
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
          <span class="session-dot" :class="{ live: running }" />
          <div><b>{{ s.title }}</b><small>{{ new Date(s.updatedAt).toLocaleDateString("zh-CN") }}</small></div>
        </RouterLink>
        <div class="session-files">
          <span class="eyebrow">WORKSPACE</span>
          <!-- 不列假文件名：真实产出了哪些文件由模型决定，这里只说工作区的状态 -->
          <div v-if="emptySite" class="file-row"><FileCode2 :size="13" /> public/ · 还没有文件</div>
          <div v-else class="file-row"><FileCode2 :size="13" /> public/ · 已生成页面</div>
          <div class="file-foot"><span><GitBranch :size="12" /> {{ versions[0]?.shortSha ?? "—" }}</span><span>v{{ site.deployVersion }}</span></div>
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
            <!-- 额度低于 20% 只在模型名字旁边提示一句，不弹窗、不阻塞输入 -->
            <span v-if="quotaLow" class="status-pill status-building" :title="quotaTitle">
              <i /> 额度只剩 {{ quotaRemainPct }}%
            </span>
            <span class="mini-pill muted">{{ contextPct }}% 上下文</span>
          </div>
        </div>

        <div ref="messagesEl" class="chat-scroll">
          <!--
            运行中（回来接续的那条路）：一张明显的进度卡 —— 已跑多少秒、现在在做什么、
            以及一个能真正止损的「停止」。没有它，用户就只能盯着一个不动的页面干等。
          -->
          <div v-if="resuming" class="run-progress">
            <div class="run-progress-top">
              <span class="run-progress-title">
                <Loader2 :size="13" class="spin" />
                <b>⏳ 正在生成 · 已 {{ elapsed }} 秒</b>
              </span>
              <button
                class="btn ghost sm"
                :disabled="stopping"
                :title="'请求停止这一轮运行（会杀掉 harness 的整棵进程树）'"
                @click="stopRun"
              >
                <Square :size="11" /> {{ stopping ? "停止中…" : "停止" }}
              </button>
            </div>
            <p class="run-progress-phase">{{ runState?.phase || "Agent 正在工作" }}</p>
            <div class="run-progress-track"><i /></div>
          </div>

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
              <!-- 思考过程：默认折叠一行，挂在本轮生成的这条消息上 -->
              <ThinkingRow
                v-if="runThinking && message.id === thinkingMessageId"
                :text="runThinking"
                :open="thinkingOpen"
                @toggle="thinkingOpen = !thinkingOpen"
              />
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
            <!-- 思考还在流式到达：边收边展开成折叠行，用户能看见进度 -->
            <ThinkingRow
              v-if="runThinking"
              :text="runThinking"
              :open="thinkingOpen"
              @toggle="thinkingOpen = !thinkingOpen"
            />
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

          <!-- 这一轮失败（例如思考把输出预算吃光）：思考行留在错误提示上方，仍可展开查看 -->
          <div v-if="!live && runThinking && !thinkingMessageId" class="msg-assistant">
            <ThinkingRow :text="runThinking" :open="thinkingOpen" @toggle="thinkingOpen = !thinkingOpen" />
          </div>

          <!-- 失败原因原样显示在对话里：后端说什么就写什么（例如 FREE_QUOTA_EXHAUSTED 的引导语） -->
          <div v-if="errorText" class="form-error">
            <span>{{ errorText }}</span>
            <!-- 额度用完 / 没配 Key 时给一个可点的出口，而不是让用户自己去找设置页 -->
            <RouterLink v-if="needsOwnModel" to="/settings" class="btn ghost sm" style="margin-top: 8px">
              去设置页添加自己的模型
            </RouterLink>
          </div>
        </div>

        <div class="composer">
          <textarea
            v-model="input"
            rows="2"
            placeholder="描述你想改的地方，或者继续说说这个网站…"
            :disabled="running"
            @keydown.ctrl.enter="send()"
            @keydown.meta.enter="send()"
          />
          <div class="composer-foot">
            <div class="composer-meta">
              <span class="mini-pill"><span class="agent-dot" :style="{ background: currentAgent?.accent }" /> {{ agentName }}</span>
              <span class="mini-pill muted">{{ app.engineKindLabel(currentAgent?.kind) }}</span>
              <!-- 引擎限制程度：文案来自后端（sandboxNote），前端不自己编 -->
              <span v-if="sandboxNote" class="mini-pill muted" :title="sandboxNote">{{ sandboxNote }}</span>
              <span class="mini-pill muted">{{ modelName }}</span>
              <span class="mini-pill muted">Ctrl + Enter 发送</span>
            </div>
            <button
              class="send-button"
              :disabled="!input.trim() || running || agentUnavailable || modelUnusable"
              :title="agentUnavailable
                ? '这个引擎的 harness 没装在这台服务器上'
                : modelUnusable
                  ? app.modelUnusableHint(currentModel)
                  : ''"
              aria-label="发送"
              @click="send()"
            >
              <Loader2 v-if="running" :size="17" class="spin" />
              <Send v-else :size="17" />
            </button>
          </div>
          <!--
            运行中不再只丢一句"上一轮还在跑"：说清现在能做什么（上面那张卡上有「停止」），
            否则用户只会反复点发送、反复看到同一个报错。
          -->
          <p v-if="resuming" class="muted small">
            上一轮还在跑{{ runState?.phase ? `（${runState.phase}）` : "" }}，可以点上面的「停止」先结束它，或者等它跑完。
          </p>
          <p v-if="agentUnavailable" class="muted small">
            引擎「{{ agentName }}」的 harness 还没装在这台服务器上，这一轮发不出去。请联系管理员安装，或换一个引擎。
          </p>
          <!--
            模型没配 Key：这一轮一定发不出去（后端会回 60001）。
            平台模型的 Key 由管理员填，把"找谁"写清楚，别让用户白试。
          -->
          <p v-if="modelUnusable" class="form-error">
            模型「{{ modelName }}」还没有配置 Key，这一轮发不出去。
            <template v-if="modelUnusableIsPlatform">它是平台模型，需要管理员在管理台填写（或用 <code>LOOM_PLATFORM_API_KEY</code> 部署时注入）。</template>
            <template v-else>请到设置页把它自己的 Key 填上。</template>
          </p>
        </div>
      </section>

      <aside class="preview-panel">
        <div class="preview-head">
          <div class="panel-tabs">
            <button :class="{ active: panel === 'preview' }" @click="panel = 'preview'">实时预览</button>
            <button :class="{ active: panel === 'git' }" @click="panel = 'git'">Git <em>{{ versions.length }}</em></button>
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
              <span>{{ isBlocked ? "offline" : isPublic ? site.slug : "preview · only you" }}</span>
              <a v-if="showPreview" :href="site.previewUrl" target="_blank" rel="noreferrer"><ArrowUpRight :size="12" /></a>
            </div>
            <iframe v-if="showPreview" :key="previewKey" :src="previewSrc" :title="site.name + ' 实时预览'" />
            <div v-else-if="isBlocked" class="chat-empty">
              <span class="chat-empty-mark">✕</span>
              <h3>站点已下线。</h3>
              <p>公开访问已停止，预览暂不可用。到站点详情看下线原因，需要重新上线就在那里提交申请。</p>
            </div>
            <div v-else class="chat-empty">
              <span class="chat-empty-mark">✦</span>
              <h3>还没有页面。</h3>
              <p>发第一句话，AI 就会开始写这个站点的第一版。</p>
            </div>
            <div v-if="running" class="preview-building"><Loader2 :size="14" class="spin" /> Agent 正在改动…</div>
          </div>
          <!-- 脚注只放算得出来的真实值：预览来源、提交数（版本列表长度）、部署版本号 -->
          <div class="preview-foot">
            <span><ShieldCheck :size="13" /> {{ isBlocked ? "站点已下线" : isPublic ? "公开站点预览" : "私有预览" }}</span>
            <span>{{ versions.length }} 次提交</span>
            <span>v{{ site.deployVersion }}</span>
          </div>
        </div>

        <div v-else class="git-body">
          <div class="git-head">
            <div><span class="eyebrow">CHECKPOINTS</span><h3>每次停下，自动存档。</h3></div>
            <span class="mono muted">{{ versions.length }} commits</span>
          </div>
          <div v-if="versions.length" class="git-list">
            <article v-for="(c, i) in versions" :key="c.sha" class="git-row">
              <span class="git-dot" :class="{ head: i === 0 }" />
              <div class="git-main">
                <div class="git-title"><code>{{ c.shortSha }}</code><b>{{ c.message }}</b></div>
                <span>{{ time(c.createdAt) }} · {{ c.files }} files · +{{ c.insertions }} / −{{ c.deletions }}</span>
              </div>
              <button v-if="i > 0" class="icon-button" title="回滚到这一版" @click="rollback(c.sha)"><RotateCcw :size="14" /></button>
            </article>
          </div>
          <div v-else class="empty-inline"><GitBranch :size="18" /> Agent 第一次停下后会在这里留下提交。</div>
          <button class="btn ghost full" @click="rollback(versions[1]?.sha ?? '')" :disabled="!versions[1]"><RotateCcw :size="14" /> 回滚到上一次提交</button>
        </div>
      </aside>
    </div>
  </div>
  <div v-else class="page-loading"><Loader2 :size="20" class="spin" /> 正在打开铸造台…</div>
</template>
