<script setup lang="ts">
import { computed, nextTick, onMounted, onUnmounted, ref, watch } from "vue";
import { useRoute, useRouter } from "vue-router";
import {
  ArrowLeft, ExternalLink, Globe2, Lock, GitBranch, RotateCcw, RefreshCw,
  Monitor, Smartphone, Send, Loader2, Check, ShieldCheck, FileCode2,
  Ban, Square, Sparkles, ArrowUpRight, Copy, ArrowDown,
  ChevronDown, Plus, MessagesSquare, ImagePlus, X
} from "lucide-vue-next";
import { app } from "@/stores/app";
import {
  api, ApiError, cancelRun, fetchRunState, streamChat, uploadAttachment
} from "@/lib/api";
import { isSiteEmpty } from "@/types";
import type {
  Attachment, RunState, Session, Site, SiteSession, ToolEvent, Version
} from "@/types";
import RunBlocks from "@/components/RunBlocks.vue";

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
/**
 * 后端 `ErrorCode.SITE_BUSY`：这个站点正在**另一个会话**里运行。
 *
 * <p>一个站点的多个会话共用一个工作目录，所以同一时刻只能有一个在跑。
 * 拿到它除了显示后端原文，还要把会话列表刷一遍 —— 用户得在切换器上看见
 * 到底是哪一个在跑，才谈得上"切过去停掉它"。
 */
const SITE_BUSY = 40016;

const route = useRoute();
const router = useRouter();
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
const agentName = computed(() => app.agentName(session.value?.agentId));

/* ---------------------------------------------------------------- 会话（一个站点多个）
 *
 * 一个站点可以有多个会话，它们**共用同一个工作目录**：`workspaces/{siteId}/public/`
 * 与那份 `.git`。所以"换会话"换的只是话题，不是目录 —— 上一个会话写进去的页面，
 * 在这个会话的预览里照样看得见。
 *
 * 列表走站点级接口 `GET /api/sites/{id}/sessions`，而不是全局的 `app.sessions`：
 * 切换器要显示每个会话的 `running` 与 `contextUsed`，而且"同一个站点"这个范围
 * 本身就是它要表达的。
 */
const siteSessions = ref<SiteSession[]>([]);
/** 会话切换器是否展开 */
const switcherOpen = ref(false);
/** 正在新建会话（按钮转圈 + 防重复点） */
const creatingSession = ref(false);
/**
 * 站点级别正在跑的那个会话。
 *
 * <p>后端按**站点**上锁（同一站点的多个会话共用目录），所以最多一个；
 * 它不一定就是当前这个会话 —— 那正是要给提示的原因。
 */
const runningSiteSession = computed(() => siteSessions.value.find((s) => s.running) ?? null);
/** 别的会话正在跑（不是当前这个）：切换器上要明说，别让人切走了不知道谁在跑 */
const otherSessionRunning = computed(() =>
  runningSiteSession.value && runningSiteSession.value.id !== id.value ? runningSiteSession.value : null
);

/**
 * 相对时间：列表里"刚刚 / 5 分钟前 / 昨天"那种写法。
 *
 * <p>会话列表的信息密度比精确时间重要 —— "刚才改过的那个"一眼就能认出来。
 * 超过一周才退回日期。
 */
function relativeTime(value?: string | null): string {
  if (!value) return "—";
  const then = new Date(value).getTime();
  if (!Number.isFinite(then)) return "—";
  const diff = Date.now() - then;
  if (diff < 0) return "刚刚";
  if (diff < 60_000) return "刚刚";
  if (diff < 3_600_000) return `${Math.floor(diff / 60_000)} 分钟前`;
  if (diff < 86_400_000) return `${Math.floor(diff / 3_600_000)} 小时前`;
  if (diff < 2 * 86_400_000) return "昨天";
  if (diff < 7 * 86_400_000) return `${Math.floor(diff / 86_400_000)} 天前`;
  return new Date(value).toLocaleDateString("zh-CN");
}

/** 拉一次这个站点的会话列表（切换器、左栏、跑完之后都用它） */
async function loadSiteSessions(siteIdValue: string) {
  if (!siteIdValue) return;
  try {
    const data = await api<SiteSession[]>(`/api/sites/${siteIdValue}/sessions`);
    siteSessions.value = Array.isArray(data) ? data : [];
  } catch (e) {
    // 拉不到就保持原样：会话切换器是辅助入口，不该把整个铸造台变成错误页
    console.warn("site sessions unavailable", e);
  }
}

/** 展开 / 收起切换器；展开时顺手刷新一次（别处刚建的会话、刚跑完的那一轮） */
async function toggleSwitcher() {
  switcherOpen.value = !switcherOpen.value;
  if (switcherOpen.value && siteId.value) await loadSiteSessions(siteId.value);
}

/**
 * 新建会话 → 自动跳过去（`POST /api/sites/{id}/sessions`）。
 *
 * <p>不传标题：后端按"这个站点的第几个会话"起名（例如「第 2 次改动」）。
 * 新会话与老的共用同一个目录，所以它一打开就能接着上一版继续改。
 */
async function createSession() {
  if (creatingSession.value || !site.value) return;
  creatingSession.value = true;
  try {
    const created = await api<Session>(`/api/sites/${site.value.id}/sessions`, {
      method: "POST",
      body: JSON.stringify({})
    });
    switcherOpen.value = false;
    await loadSiteSessions(site.value.id);
    // 配额里的"会话数"跟着变，顺手刷一下（失败只 warn，不挡跳转）
    void app.refresh();
    await router.push(`/studio/${created.id}`);
    app.notify("新会话建好了。它和之前那些会话用的是同一个站点目录。", "success");
  } catch (e) {
    app.notify(e instanceof ApiError ? e.message : "新建会话失败", "error");
  } finally {
    creatingSession.value = false;
  }
}

/** 切到某个会话：只改路由参数，`watch(id)` 会负责重新加载那一个 */
function openSession(sessionIdValue: string) {
  switcherOpen.value = false;
  if (sessionIdValue !== id.value) void router.push(`/studio/${sessionIdValue}`);
}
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
 * 这一轮引擎的限制程度，由后端下发（`sandboxNote`）；空 = 真正不涉及。
 *
 * <p>铸造台是"用户按下发送"的地方，所以这里只显示<b>事实</b>：
 * `claude-code` 是「只给文件工具、不能执行命令」，`dsh` 是「只能改站点目录，但可以执行命令」，
 * `api-direct`（自研 Loop）是「只有三个文件工具、不能执行命令、写入不出站点目录」。
 * 不再写"能访问整台机器的文件"——那句话曾经把 `dsh` 误报成危险引擎。
 *
 * <p>以前这里过滤了 `kind === "cli"`（`llm` 引擎没有沙箱可言）。自研 loop 会动文件之后
 * 那句话不成立了，过滤去掉：后端下发什么就显示什么。
 */
const sandboxNote = computed(() => currentAgent.value?.sandboxNote ?? "");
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

/* ---------------------------------------------------------------- 识图（图片附件）
 *
 * 一段话 + 一张参考图，是"照着这张图改"最自然的表达。链路上有三段，缺一段都用不了：
 *   1. 选文件 → **立刻上传**（`POST /api/sessions/{id}/attachments`）拿到 id；
 *   2. 发送时把这些 id 放进 `attachmentIds`，后端在同一个事务里把它们绑到
 *      刚落库的那条用户消息上；
 *   3. 气泡里用 `GET /api/attachments/{id}` 显示（那条接口带一年缓存，刷新也在）。
 *
 * ★ 图片**不是** base64 塞进消息里：一张最大 8 MB，编成 base64 是 10.7 MB，
 *   一个会话几十张就能让页面卡死。所以只传 id、只显示 url。
 */

/** 这条消息最多几张图（与后端 `AttachmentService.MAX_PER_MESSAGE` 同一个数） */
const MAX_IMAGES = 4;

/** 已经上传好、等着随下一条消息发出去的图片 */
const pendingImages = ref<Attachment[]>([]);
/** 正在上传（按钮转圈 + 禁止再点） */
const uploadingImage = ref(false);
/** 隐藏的文件选择框（点「图片」按钮去触发它） */
const filePicker = ref<HTMLInputElement | null>(null);
/** 点开的大图；null = 没在看大图 */
const zoomedImage = ref<Attachment | null>(null);
/** 「正在发送」那条待发气泡上的缩略图（发送时 pendingImages 会被清空） */
const pendingUserImages = ref<Attachment[]>([]);

/**
 * 当前模型支不支持识图。
 *
 * <p>`undefined` / 缺字段都按**不支持**处理：宁可让用户看不到上传按钮，
 * 也不要在点发送之后才从后端拿到一句 {@code 40017}。
 * 判据只有一个 —— 后端 `models.supports_vision`（种子里 deepseek-flash 是 true、
 * deepseek-v4-pro 是 false，因为官方只给 Flash 开了图像理解）。
 */
const modelSupportsVision = computed(() => currentModel.value?.supportsVision === true);
/** 还能不能再加一张 */
const imageRoom = computed(() => MAX_IMAGES - pendingImages.value.length);
/** 现在能不能点「图片」 */
const canAttachImage = computed(() =>
  modelSupportsVision.value && !running.value && !uploadingImage.value && imageRoom.value > 0);
const attachTitle = computed(() => {
  if (!currentModel.value) return "还没有选择模型";
  if (!modelSupportsVision.value) return `模型「${modelName.value}」不支持识图`;
  if (imageRoom.value <= 0) return `一条消息最多带 ${MAX_IMAGES} 张图片`;
  return "上传一张参考图（也可以直接粘贴截图）";
});

/** 点「图片」：开系统文件选择框 */
function pickImages() {
  if (!canAttachImage.value) return;
  errorText.value = "";
  filePicker.value?.click();
}

/** 文件选择框的回调 */
async function onImagesPicked(event: Event) {
  const input = event.target as HTMLInputElement;
  const files = Array.from(input.files ?? []);
  // 立刻清空：否则同一个文件再选一次不会触发 change
  input.value = "";
  await uploadImages(files);
}

/** 文本框里粘贴图片（截图直接粘进来，比找文件快） */
async function onComposerPaste(event: ClipboardEvent) {
  const files = Array.from(event.clipboardData?.files ?? [])
    .filter((file) => file.type.startsWith("image/"));
  if (!files.length) return;
  event.preventDefault();
  await uploadImages(files);
}

/**
 * 逐张上传。
 *
 * <p>为什么逐张而不是 `Promise.all`：上传要算"这个会话还挂着几张"，并发时
 * 两张都能通过检查，第 5 张就混进去了。串行最坏也只是慢一点。
 *
 * <p>失败文案**原样用后端给的**（40019 会写清"这张图 9.2 MB，上限 8 MB"/
 * "这个文件不是图片"），不在这里改写成一句没用的"上传失败"。
 */
async function uploadImages(files: File[]) {
  if (!session.value || !files.length) return;
  if (!modelSupportsVision.value) {
    errorText.value = `模型「${modelName.value}」不支持识图，换一个支持识图的模型，或者去掉图片`;
    return;
  }
  const room = imageRoom.value;
  if (room <= 0) {
    errorText.value = `一条消息最多带 ${MAX_IMAGES} 张图片。`;
    return;
  }
  uploadingImage.value = true;
  errorText.value = "";
  try {
    let uploaded = 0;
    for (const file of files.slice(0, room)) {
      pendingImages.value.push(await uploadAttachment(session.value.id, file));
      uploaded += 1;
    }
    if (files.length > uploaded) {
      const message = `一条消息最多带 ${MAX_IMAGES} 张图片，多出来的 ${files.length - uploaded} 张没有上传。`;
      errorText.value = message;
      app.notify(message, "info");
    }
  } catch (e) {
    const message = e instanceof ApiError ? e.message : "图片上传失败";
    errorText.value = message;
    app.notify(message, "error");
  } finally {
    uploadingImage.value = false;
  }
}

/** 从待发列表里去掉一张（它还在服务器上，只是这一次不发了） */
function removePendingImage(attachmentId: string) {
  pendingImages.value = pendingImages.value.filter((item) => item.id !== attachmentId);
}

/** 换会话时把待发图片清掉：它们属于上一个会话，带过去只会得到 404 */
function resetPendingImages() {
  pendingImages.value = [];
  pendingUserImages.value = [];
  uploadingImage.value = false;
}

/*
 * ---------------------------------------------------------------- 上下文占用
 *
 * `session.contextUsed` 是**最近一次模型调用的真实 token 数**（输入 + 输出），
 * 不是百分比、也不是累计值。占用率 = 它 / 当前模型的 `contextWindow`。
 *
 * 显示要实时：agent 每循环一次，后端就推一条 `usage` 事件（SSE），
 * 或者把新的 `contextUsed` 写进运行快照（轮询接续那条路）。下面这个 ref 就是
 * "运行中拿到的更鲜的值"；没有它（首屏 / 刷新 / 跑完之后）就以库里落库的为准。
 *
 * 刻意**不**在这里取两者的大值：上下文会在压缩、换会话之后<b>变小</b>，
 * 取大值就等于让它永远下不来。
 */
const liveContextUsed = ref<number | null>(null);
const contextUsed = computed(() => liveContextUsed.value ?? session.value?.contextUsed ?? 0);
/** 当前模型的上下文窗口（token）；没填 / 填 0 都算"不知道"，那时只显示绝对值 */
const contextWindow = computed(() => {
  const value = currentModel.value?.contextWindow;
  return typeof value === "number" && value > 0 ? value : null;
});
/**
 * 占用率（%）。模型没填上下文窗口时是 `null` —— 那就<b>不画进度条</b>、
 * 也不编一个百分比出来（编出来的百分比正是这次要修掉的老毛病）。
 */
const contextPct = computed(() => {
  const limit = contextWindow.value;
  if (!limit) return null;
  return Math.min(100, Math.round((contextUsed.value / limit) * 100));
});
/** 「12,345 / 1,000,000」：有窗口就带上限，没有就只报绝对值 */
const contextLabel = computed(() => {
  const used = contextUsed.value.toLocaleString();
  const limit = contextWindow.value;
  return limit ? `${used} / ${limit.toLocaleString()}` : used;
});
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
  // 换会话 = 换一个附件空间：上一台攒的待发图片带过来只会得到 404（不属于这个会话）
  resetPendingImages();
  // 换会话时把上一轮的思考行也清掉（思考内容后端不持久化，本来就带不过来）
  runThinking.value = "";
  thinkingMessageId.value = "";
  // 上下文占用回到"以库里落库的值为准"：上一个会话的运行中读数不能带到这一台
  liveContextUsed.value = null;
  // 换会话 = 换一条运行：上一台的轮询必须立刻停，别把它的快照刷到新页面上
  stopPolling();
  resuming.value = false;
  stopping.value = false;
  stopRequested.value = false;
  runState.value = null;
  elapsed.value = 0;
  // 换会话 / 首次进入：滚动状态回到"贴底"，浮动按钮收起来（新会话本来就该从底部看起）
  stickToBottom.value = true;
  pendingNewContent.value = false;
  pendingNewTools.value = 0;
  programmaticUntil = 0;
  // 换会话先收起切换器：它列的是这个站点上次进来时的快照
  switcherOpen.value = false;
  void Promise.all([app.loadAgents(), app.loadModels(), app.loadUsage()]);
  try {
    // 先问"还在跑吗"。拿不到（404 / 网络抖动）就当没在跑：正常流程自己会报错
    const state = await fetchRunState(id.value).catch(() => null);
    /*
     * 会话本体**一律重新取**，不拿 `app.sessions` 里的那份缓存：
     * 那份是列表投影（`messages` 恒为空数组），拿它渲染就是"打开会话一片空白"，
     * 而且刷新之后拿到的是列表里那一刻的 `contextUsed`，不是真实的最新值。
     */
    session.value = await api<Session>(`/api/sessions/${id.value}`);
    site.value = app.site(session.value.siteId) ?? await api<Site>(`/api/sites/${session.value.siteId}`);
    // 这个站点下的全部会话（切换器 / 左栏）：并行拉，失败只 warn
    void loadSiteSessions(session.value.siteId);
    versions.value = await api<Version[]>(`/api/sites/${session.value.siteId}/versions`);
    await nextTick();
    // 进会话总是从最底部开始看（用户刚点进来，不是"翻到一半"的状态）
    scrollToBottom();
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
  // 上下文占用也跟着快照走：轮询这条路上没有 SSE 的 usage 事件，
  // 不读它就一直停在打开页面那一刻的旧数字
  if (state.contextUsed > 0) liveContextUsed.value = state.contextUsed;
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
  startElapsedTicker();
}

/**
 * 「已跑 N 秒」的秒表。**两条路共用一个**：
 *
 * <p>轮询接续按快照里的 `elapsedSeconds` 校准（`applyRunSnapshot`），本页发起的那轮
 * 只能按自己的时钟走 —— SSE 流上没有秒数。`running` 为假时自然停手，
 * 所以本地那轮结束时不需要额外对时。
 */
function startElapsedTicker() {
  if (elapsedTimer !== undefined) return;
  elapsedTimer = window.setInterval(() => {
    if (running.value) elapsed.value += 1;
  }, 1000);
}

function stopElapsedTicker() {
  if (elapsedTimer !== undefined) {
    window.clearInterval(elapsedTimer);
    elapsedTimer = undefined;
  }
}

function stopPolling() {
  if (pollTimer !== undefined) {
    window.clearInterval(pollTimer);
    pollTimer = undefined;
  }
  stopElapsedTicker();
}

async function pollRunState() {
  if (!resuming.value) return;
  const state = await fetchRunState(id.value).catch(() => null);
  // 一次请求失败不等于跑完了：把它当成"再等等"，否则会把半截正文当成结果
  if (!state) return;
  if (state.running) {
    applyRunSnapshot(state);
    followNewContent();
    return;
  }
  await finishResume(state);
}

/** 轮询到 `running=false`：收尾并重新加载会话（正文与工具事件这时才落库） */
async function finishResume(state: RunState) {
  stopPolling();
  resuming.value = false;
  // 真的停了：这一步之后 composer 才会从「停止」变回「发送」
  stopping.value = false;
  runState.value = null;
  live.value = null;
  status.value = "";
  if (state.error) {
    // 自己点的停止不是"错误"：原话只说一声。后端给的原文照样原样展示
    if (stopRequested.value) {
      app.notify(state.error, "info");
    } else {
      errorText.value = state.error;
      app.notify(state.error, "error");
    }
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
  // 收尾时按"贴底才跟"处理：用户正在往回读，就别在结束这一刻把他拽下来
  followNewContent();
}

/**
 * 请求停止这一轮（composer 里的「停止」和运行卡上的「停止」走同一条路）。
 *
 * <p>拿到 200 不等于已经停了：服务端置取消标志、看门狗杀整棵进程树要几秒。
 * 所以这里只提示"已请求停止"，按钮继续显示「停止中…」并保持运行中 ——
 * 真正的收尾交给下一次轮询（`running=false`）或 SSE 流的 `done` / `error`。
 */
async function stopRun() {
  if (stopping.value || !running.value) return;
  stopping.value = true;
  stopRequested.value = true;
  try {
    const res = await cancelRun(id.value);
    app.notify(res?.message ? `${res.message}，正在清理进程` : "已请求停止，正在清理进程", "success");
  } catch (e) {
    // 409 = 这一轮刚好自己跑完了：不是失败，收尾会由轮询 / SSE 流正常做完
    if (e instanceof ApiError && e.code === RUN_NOT_ACTIVE) {
      app.notify("这一轮已经结束了", "info");
      stopping.value = false;
    } else {
      app.notify(e instanceof ApiError ? e.message : "停止失败", "error");
      stopRequested.value = false;
      stopping.value = false;
    }
  }
}

onMounted(load);
/** 在会话之间直接跳转时组件会被复用，必须跟着 `sessionId` 路由参数重新加载 */
watch(id, () => {
  void load();
});
/** 离开页面就把定时器停掉：轮询不该在已经卸载的组件上继续烧请求 */
onUnmounted(stopPolling);

/**
 * 大图的 Esc 关闭。
 *
 * <p>为什么要一条全局键盘监听：大图是覆盖整页的层，用户的第一反应就是按 Esc ——
 * 这时候焦点在哪颗按钮上都说不准，靠元素自己的 keydown 接不住。
 * 只在真的开着大图时才看这个事件，其余时候什么都不做。
 */
function onGlobalKeydown(event: KeyboardEvent) {
  if (event.key === "Escape" && zoomedImage.value) {
    zoomedImage.value = null;
  }
}
onMounted(() => window.addEventListener("keydown", onGlobalKeydown));
onUnmounted(() => window.removeEventListener("keydown", onGlobalKeydown));

/* ------------------------------------------------------------ 对话区滚动（粘底）
 *
 * 流式输出（delta / thinking / tool）几十毫秒就往对话区追加一次内容。这里<b>不能</b>
 * "每来一段就滚到底"：用户往上翻去看之前的输出时，会被紧接着的下一段立刻拽回底部，
 * 等于根本看不完旧内容。
 *
 * 策略是 messaging 应用的标准做法（"粘底" / sticky bottom）：
 * - 距底 ≤ {@link NEAR_BOTTOM_PX} 视为还贴着底 → 新内容到达时跟着滚；
 * - 已经翻上去了 → 一点都<b>不滚</b>，只把浮动按钮亮起来；
 * - 用户自己滚回底部附近 → 跟随自动恢复、按钮自动收起。
 *
 * 判定只在滚动事件（{@link onMessagesScroll}）里更新，不在每次渲染后算 ——
 * 渲染后算拿到的是渲染那一刻的位置，慢一帧，正好会把用户刚开始的上翻误判成"还在底部"。
 */

/**
 * 距底部多少像素以内算"贴底"。
 *
 * <p>唯一一处定义：判定（{@link onMessagesScroll}）读它 —— 这个阈值不要再散写第二遍，
 * 否则"判定用一套、恢复跟随用另一套"，两边迟早对不上。
 */
const NEAR_BOTTOM_PX = 80;
/** 平滑滚动的"我是程序滚的"标记存活时长（毫秒），略大于一次平滑动画 */
const PROGRAMMATIC_SCROLL_MS = 500;

/** 现在还贴着底部吗（true = 新内容到达时自动跟随） */
const stickToBottom = ref(true);
/** 翻上去之后又来了新内容（亮出浮动按钮，并说明是"有新内容"而不只是"回到底部"） */
const pendingNewContent = ref(false);
/** 翻上去之后又来了几个工具事件（按钮上的未读数，>=1 才显示） */
const pendingNewTools = ref(0);
/** 程序化平滑滚动的截止时间戳：这期间收到的滚动事件不算"用户翻走了" */
let programmaticUntil = 0;

/** 距底像素数：≤ {@link NEAR_BOTTOM_PX} 即贴底（直接比，不取整） */
function distanceToBottom(el: HTMLElement) {
  return el.scrollHeight - el.scrollTop - el.clientHeight;
}

/**
 * 立刻滚到最底（不走平滑动画）。
 *
 * <p>对话区在 `base.css` 里写着 `scroll-behavior: smooth`，直接赋 `scrollTop` 也会变成动画；
 * 而流式输出追着跑的时候，动画还没走完内容又长了一截 —— 越追越落后。所以这一次程序滚动
 * 临时把 behavior 改回 `auto`，滚完马上恢复，只影响这一下。
 */
function jumpToBottom(el: HTMLElement) {
  const prev = el.style.scrollBehavior;
  el.style.scrollBehavior = "auto";
  el.scrollTop = el.scrollHeight;
  el.style.scrollBehavior = prev;
}

/**
 * 滚到最底 + 恢复跟随 + 收起浮动按钮（发消息、进会话、点「回到底部」都走这里）。
 *
 * <p>`smooth = true`（只有用户主动点「回到底部」用）时走平滑动画：动画会连续触发 scroll
 * 事件，中间帧都停在半路上 —— 所以先打一个"我是程序滚的"标记，让那些帧不被判成
 * "用户翻走了"，否则跟随会在动画途中自己断掉。
 */
function scrollToBottom(smooth = false) {
  stickToBottom.value = true;
  pendingNewContent.value = false;
  pendingNewTools.value = 0;
  void nextTick(() => {
    const el = messagesEl.value;
    if (!el) return;
    if (smooth) {
      programmaticUntil = performance.now() + PROGRAMMATIC_SCROLL_MS;
      el.scrollTo({ top: el.scrollHeight, behavior: "smooth" });
    } else {
      jumpToBottom(el);
    }
  });
}

/**
 * 新内容到达时该不该滚。
 *
 * <p>贴底 → 跟随（不打断阅读的情况下保持"最新在眼前"）；
 * 已经翻上去 → 一点都不动，只在按钮上记一笔"下面还有新的"。
 */
function followNewContent(kind: "tool" | "other" = "other") {
  if (stickToBottom.value) {
    scrollToBottom();
    return;
  }
  pendingNewContent.value = true;
  if (kind === "tool") pendingNewTools.value += 1;
}

/** 滚动事件里更新"是否贴底"——**唯一**更新点 */
function onMessagesScroll() {
  const el = messagesEl.value;
  if (!el) return;
  // 平滑滚动的中间帧是我们自己滚的，不是用户翻上去的
  if (performance.now() < programmaticUntil) return;
  const atBottom = distanceToBottom(el) <= NEAR_BOTTOM_PX;
  stickToBottom.value = atBottom;
  if (atBottom) {
    pendingNewContent.value = false;
    pendingNewTools.value = 0;
  }
}

/**
 * 用户自己动了滚轮 / 手指：程序滚动的豁免立刻作废。
 *
 * <p>否则"刚点回到底部、动画还在跑、用户马上又往上翻"这一串里，用户那次真实的滚动
 * 会被当成程序滚动的中间帧忽略掉，然后被下一个 delta 拽回底部。
 */
function onUserScrollIntent() {
  programmaticUntil = 0;
}

/** 「↓ 有新内容」/「回到底部」：滚到最底 + 恢复跟随 + 收起按钮 */
function backToBottom() {
  scrollToBottom(true);
}

async function send(text?: string) {
  const content = (text ?? input.value).trim();
  // 运行中一律不发：按钮这时已经是「停止」，但 Ctrl+Enter 走的是同一条路，
  // 必须同一道闸（第 7 条验收：运行中按快捷键不该再触发发送，只该能停）。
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
  /*
   * 图片：上传阶段已经拿到 id，这里只把它们带上。
   *
   * ★ 先快照、再清空 `pendingImages`：气泡要立刻显示缩略图（`pendingUserImages`），
   *   而"还没发出去"的列表必须马上变空 —— 否则用户会在等待期间以为还能再带一批。
   *   如果请求在"服务器真正接住"之前就失败了（40019 / 40017 / 网络错误），
   *   下面 catch 里会把快照还回去，用户不用重新选一遍图。
   */
  const imagesToSend = pendingImages.value;
  const attachmentIds = imagesToSend.map((item) => item.id);
  pendingImages.value = [];
  pendingUserImages.value = imagesToSend;
  pendingUser.value = content;
  live.value = { content: "", events: [] };
  // 新一轮：上一轮的思考行/错误都清掉，别让旧内容挂在新回复上
  runThinking.value = "";
  thinkingMessageId.value = "";
  // 上一轮的错误已经过去了，新的一轮重新开始
  errorText.value = "";
  errorCode.value = undefined;
  /*
   * ★ 这一刻就进入"运行中"：composer 右侧那颗按钮立刻从「发送」变成「停止」。
   *
   * 不等服务端第一个事件 —— 连请求都还没发出去（下面 streamChat 里还要先取 CSRF）。
   * 用户按下发送却看不见停止按钮，正是这次要修的第一个问题：
   * 以前只有"离开页面再回来、靠运行快照接续"那条路才会出现停止入口。
   */
  sending.value = true;
  stopping.value = false;
  stopRequested.value = false;
  elapsed.value = 0;
  startElapsedTicker();
  status.value = "正在理解你的想法";
  // 发消息是用户主动行为：不管刚才是不是在往回翻，都强制回到底部并恢复跟随
  scrollToBottom();
  // 40004（上一轮还在跑）：收尾之后不要停在报错上，而是把那一轮的现场接过来
  let resumeAfterSend = false;
  try {
    await streamChat(session.value.id, content, attachmentIds, {
      // 下面几个回调都是「有新内容到达」：贴底才跟着滚，用户翻上去了就一点不动
      onStatus: (m) => { status.value = m; followNewContent(); },
      onTool: (event) => { live.value?.events.push(event); followNewContent("tool"); },
      // 思考内容边收边追加：几十秒的思考也看得见进度，不用干等
      onThinking: (text) => { runThinking.value += text; followNewContent(); },
      onDelta: (delta) => { if (live.value) live.value.content += delta; followNewContent(); },
      // 上下文实时刷新：agent 每循环一次就来一条，不等整轮跑完
      onUsage: (tokens) => { liveContextUsed.value = tokens; },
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
        if (stopRequested.value) {
          // 自己点的停止：后端把「运行已取消」当错误推下来了，但这不是错误
          app.notify(message, "info");
          return;
        }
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
    // 请求在"服务器接住这一轮"之前就失败了（40017 模型不识图 / 40019 图不合法 /
    // 40004 上一轮还在跑 / 网络抖动）：把图片还给输入区，用户不用重新选一遍。
    // 这些图在后端仍然是"未发送"状态，重发是合法的。
    if (imagesToSend.length) {
      pendingImages.value = [...imagesToSend, ...pendingImages.value].slice(0, MAX_IMAGES);
    }
    // 「上一轮还在运行」不是终点：把那一轮的现场接过来（能看到在做什么、能点停止）
    resumeAfterSend = e instanceof ApiError && e.code === RUN_ALREADY_ACTIVE;
    // 「这个站点正在另一个会话里运行」：刷新会话列表，让切换器上那个 ● 亮起来 ——
    // 后端已经说了是哪个会话，用户接下来要做的是"切过去停掉它"，不是在这里干等
    if (e instanceof ApiError && e.code === SITE_BUSY && siteId.value) {
      await loadSiteSessions(siteId.value);
      switcherOpen.value = true;
    }
  } finally {
    sending.value = false;
    // 这一轮真的结束了：composer 从「停止」变回「发送」
    stopping.value = false;
    stopRequested.value = false;
    stopElapsedTicker();
    pendingUser.value = "";
    pendingUserImages.value = [];
    live.value = null;
    await reloadSession();
    await app.refresh();
    // 一轮跑完 tokens 变了，额度提示要跟着更新
    void app.loadUsage(true);
    previewKey.value = Date.now();
    // 结束这一轮：同样按"贴底才跟"，不打断正在往回读的用户
    followNewContent();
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
      // 一轮跑完：`running` / `contextUsed` / 排序都变了，切换器要跟着刷新
      void loadSiteSessions(site.value.id);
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
</script>

<template>
  <div v-if="session && site" class="studio">
    <header class="studio-top">
      <div class="studio-top-left">
        <RouterLink :to="'/sites/' + site.id" class="icon-button" aria-label="返回站点"><ArrowLeft :size="18" /></RouterLink>
        <div class="studio-site">
          <b>{{ site.name }}</b>
          <span class="status-pill" :class="'status-' + app.statusTone(site.status)"><i /> {{ statusLabel }}</span>

          <!--
            会话切换器：一个站点可以有多个会话，它们**共用同一个工作目录**。
            点开就是"这个站点下的会话"清单 —— 谁在跑、谁用过多少上下文、哪个是主会话。
          -->
          <div class="session-switcher" :class="{ open: switcherOpen }">
            <button
              class="session-switcher-button"
              :aria-expanded="switcherOpen"
              title="这个站点下的会话（它们共用一个工作目录）"
              @click="toggleSwitcher"
            >
              <MessagesSquare :size="13" />
              <span>会话</span>
              <span class="session-switcher-count">{{ siteSessions.length }}</span>
              <!-- 有会话在跑时给个点：别让人切走了不知道谁在跑 -->
              <span
                v-if="runningSiteSession"
                class="session-switcher-live"
                :title="'「' + (runningSiteSession.title || '未命名会话') + '」正在运行这个站点'"
              >●</span>
              <ChevronDown :size="13" class="session-switcher-caret" />
            </button>
            <div v-if="switcherOpen" class="session-switcher-scrim" @click="switcherOpen = false" />
            <div v-if="switcherOpen" class="session-switcher-menu">
              <div class="switcher-head">
                <span class="eyebrow">SESSIONS</span>
                <span class="switcher-head-note">{{ siteSessions.length }} 个 · 共用一个工作目录</span>
              </div>
              <button
                v-for="s in siteSessions"
                :key="s.id"
                class="switcher-item"
                :class="{ active: s.id === session.id }"
                @click="openSession(s.id)"
              >
                <span class="session-dot" :class="{ live: s.running }" />
                <span class="switcher-main">
                  <b>{{ s.title || "未命名会话" }}<span v-if="s.main" class="switcher-tag">主会话</span></b>
                  <small>
                    {{ relativeTime(s.updatedAt) }}
                    <template v-if="s.running"> · <em class="switcher-live-text">● 运行中</em></template>
                    <template v-else-if="s.contextUsed > 0"> · 上下文 {{ s.contextUsed.toLocaleString() }}</template>
                    <template v-else> · 还没跑过</template>
                  </small>
                </span>
              </button>
              <button class="switcher-new" :disabled="creatingSession" @click="createSession">
                <Loader2 v-if="creatingSession" :size="13" class="spin" /><Plus v-else :size="13" />
                {{ creatingSession ? "正在新建…" : "新建会话" }}
              </button>
              <!-- 全站共用一把站点锁：别的会话在跑时，这里发消息会被 40016 拒绝 -->
              <p v-if="otherSessionRunning" class="switcher-note">
                「{{ otherSessionRunning.title || "未命名会话" }}」正在跑这个站点（同一个目录）。
                现在切过去能看到进度，也能在那里把它停掉。
              </p>
            </div>
          </div>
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
          <button class="icon-button" :disabled="creatingSession" title="新建会话（同一个站点目录）" @click="createSession">
            <Loader2 v-if="creatingSession" :size="12" class="spin" /><span v-else>+</span>
          </button>
        </div>
        <!--
          左栏与顶部的切换器是同一份数据（`GET /api/sites/{id}/sessions`）：
          最近动过的排最前；`●` 亮着的那条正在跑 —— 同一站点同时只会有一条。
        -->
        <RouterLink
          v-for="s in siteSessions"
          :key="s.id"
          :to="'/studio/' + s.id"
          class="session-item"
          :class="{ active: s.id === session.id }"
        >
          <span class="session-dot" :class="{ live: s.running }" />
          <div>
            <b>{{ s.title || "未命名会话" }}</b>
            <small>{{ relativeTime(s.updatedAt) }}<template v-if="s.main"> · 主会话</template></small>
          </div>
        </RouterLink>
        <p v-if="!siteSessions.length" class="muted small">还没有会话。</p>
        <div class="session-files">
          <span class="eyebrow">WORKSPACE</span>
          <!-- 不列假文件名：真实产出了哪些文件由模型决定，这里只说工作区的状态 -->
          <div v-if="emptySite" class="file-row"><FileCode2 :size="13" /> public/ · 还没有文件</div>
          <div v-else class="file-row"><FileCode2 :size="13" /> public/ · 已生成页面</div>
          <div class="file-foot"><span><GitBranch :size="12" /> {{ versions[0]?.shortSha ?? "—" }}</span><span>v{{ site.deployVersion }}</span></div>
        </div>
        <!--
          上下文 = **最近一次模型调用的真实 token 数**（输入 + 输出）。
          有模型窗口就画占用率，没有就只报绝对值 —— 不再有那个 0-96 的假百分比。
          额度（session.tokens）是另一本账，单独一行，不跟这里混。
        -->
        <div class="session-context">
          <div class="context-head">
            <span>上下文</span>
            <b>{{ contextPct === null ? "—" : contextPct + "%" }}</b>
          </div>
          <div v-if="contextPct !== null" class="context-track"><i :style="{ width: contextPct + '%' }" /></div>
          <small>{{ contextLabel }}</small>
          <small class="context-quota">累计 {{ session.tokens.toLocaleString() }} tokens</small>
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
            <span class="mini-pill muted" :title="contextLabel">上下文 {{ contextLabel }}</span>
          </div>
        </div>

        <div
          ref="messagesEl"
          class="chat-scroll"
          @scroll.passive="onMessagesScroll"
          @wheel.passive="onUserScrollIntent"
          @touchmove.passive="onUserScrollIntent"
        >
          <!--
            运行中（两条路都显示）：一张明显的进度卡 —— 已跑多少秒、现在在做什么。
            停止入口的"正位"是 composer 里那颗按钮（见下），这里保留一份是方便
            用户在对话区里就能顺手停下，但它不再是唯一入口。
          -->
          <div v-if="running" class="run-progress">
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
            <p class="run-progress-phase">{{ runState?.phase || status || "Agent 正在工作" }}</p>
            <div class="run-progress-track"><i /></div>
          </div>

          <div v-if="!session.messages.length && !pendingUser" class="chat-empty">
            <span class="chat-empty-mark">✦</span>
            <h3>先说一句你想造什么。</h3>
            <p>不用写需求文档。气质、一个画面、一种感觉，都可以是起点。</p>
          </div>

          <template v-for="message in session.messages" :key="message.id">
            <div v-if="message.role === 'user'" class="msg-user">
              <!--
                用户这一条带的图片。`src` 是 `GET /api/attachments/{id}`（带一年缓存），
                不是 base64 —— 刷新页面、翻历史消息都还在，而且不会重复下载。
              -->
              <div v-if="message.attachments?.length" class="msg-images">
                <img
                  v-for="image in message.attachments"
                  :key="image.id"
                  :src="image.url"
                  :alt="image.filename"
                  :title="`${image.filename} · 点击看大图`"
                  loading="lazy"
                  @click="zoomedImage = image"
                />
              </div>
              <p>{{ message.content }}</p>
              <span>{{ time(message.createdAt) }}</span>
            </div>
            <div v-else class="msg-assistant">
              <!--
                这条回复的完整渲染：思考折叠行 → 工具折叠块 → Markdown 正文。
                三个地方（落库的消息 / 运行中的 live 气泡 / 失败时的思考）共用
                `RunBlocks`，不在这里再写一套模板 —— 以前两边各写一遍，改一处忘一处。
              -->
              <RunBlocks
                :thinking="message.id === thinkingMessageId ? runThinking : ''"
                :tools="message.events"
                :content="message.content"
              />
            </div>
          </template>

          <div v-if="pendingUser" class="msg-user pending">
            <!-- 发送中的图片：直接给缩略图，用户能确认"我确实带了这几张" -->
            <div v-if="pendingUserImages.length" class="msg-images">
              <img
                v-for="image in pendingUserImages"
                :key="image.id"
                :src="image.url"
                :alt="image.filename"
                :title="image.filename"
                @click="zoomedImage = image"
              />
            </div>
            <p>{{ pendingUser }}</p>
            <span>正在发送</span>
          </div>

          <div v-if="live" class="msg-assistant live">
            <!-- 运行中：思考和工具边到边追加，正文按 Markdown 实时渲染 -->
            <RunBlocks
              :thinking="runThinking"
              :tools="live.events"
              :content="live.content"
              :status="status"
              live
            />
          </div>

          <!-- 这一轮失败（例如思考把输出预算吃光）：思考行留在错误提示上方，仍可展开查看 -->
          <div v-if="!live && runThinking && !thinkingMessageId" class="msg-assistant">
            <RunBlocks :thinking="runThinking" />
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

        <!--
          用户往上翻走了（stickToBottom=false）才出现：点一下滚到最底、恢复跟随、自己收起。
          它挂在下面这层「零高度定位锚点」上（.chat-jump-anchor），不在滚动内容里 ——
          所以翻看旧内容时它老老实实浮在对话区底部，不会跟着消息一起滚走；
          锚点零高度 + 按钮绝对定位，出现 / 消失都不会改变对话区的高度。
        -->
        <div v-if="!stickToBottom" class="chat-jump-anchor">
          <button class="btn ghost sm scroll-to-bottom" @click="backToBottom">
            <ArrowDown :size="14" />
            {{ pendingNewContent ? "有新内容" : "回到底部" }}
            <span v-if="pendingNewTools" class="scroll-to-bottom-count">{{ pendingNewTools }}</span>
          </button>
        </div>

        <div class="composer">
          <!--
            待发图片区：上传成功后立刻出现在这里，可以逐张删掉。
            藏着的 file input 挂在这里，由底部的「图片」按钮去 click() ——
            原生的 <input type=file> 长得难看，但我们只用它选文件，不用它展示。
          -->
          <div v-if="pendingImages.length || uploadingImage" class="composer-images">
            <figure v-for="image in pendingImages" :key="image.id" class="composer-image">
              <img
                :src="image.url"
                :alt="image.filename"
                :title="`${image.filename} · 点击看大图`"
                @click="zoomedImage = image"
              />
              <button
                type="button"
                class="composer-image-remove"
                :title="`移除 ${image.filename}`"
                @click="removePendingImage(image.id)"
              >
                <X :size="11" />
              </button>
            </figure>
            <span v-if="uploadingImage" class="composer-image-uploading">
              <Loader2 :size="13" class="spin" /> 上传中…
            </span>
          </div>
          <input
            ref="filePicker"
            class="file-input-hidden"
            type="file"
            accept="image/jpeg,image/png,image/gif,image/webp"
            multiple
            @change="onImagesPicked"
          />
          <textarea
            v-model="input"
            rows="2"
            placeholder="描述你想改的地方，或者继续说说这个网站…（可以粘贴截图）"
            :disabled="running"
            @keydown.ctrl.enter="send()"
            @keydown.meta.enter="send()"
            @paste="onComposerPaste"
          />
          <div class="composer-foot">
            <div class="composer-meta">
              <!--
                ★ 模型不支持识图时按钮是禁用的，标题里说清原因。
                判据来自后端 models.supports_vision，前端不自己猜。
              -->
              <button
                type="button"
                class="btn ghost sm image-button"
                :disabled="!canAttachImage"
                :title="attachTitle"
                @click="pickImages"
              >
                <Loader2 v-if="uploadingImage" :size="13" class="spin" />
                <ImagePlus v-else :size="13" />
                图片<template v-if="pendingImages.length"> {{ pendingImages.length }}/{{ MAX_IMAGES }}</template>
              </button>
              <span class="mini-pill"><span class="agent-dot" :style="{ background: currentAgent?.accent }" /> {{ agentName }}</span>
              <span class="mini-pill muted">{{ app.engineKindLabel(currentAgent?.kind) }}</span>
              <!-- 引擎限制程度：文案来自后端（sandboxNote），前端不自己编 -->
              <span v-if="sandboxNote" class="mini-pill muted" :title="sandboxNote">{{ sandboxNote }}</span>
              <span class="mini-pill muted">{{ modelName }}</span>
              <!-- 运行中不提发送快捷键：这时候按它什么都不会发生（见 send() 的第一道闸） -->
              <span v-if="running" class="mini-pill muted">运行中 · 可停止</span>
              <span v-else class="mini-pill muted">Ctrl + Enter 发送</span>
            </div>
            <!--
              ★ 同一颗按钮、同一个位置、同一个尺寸，只是状态不同：
                 空闲 → 「发送」；运行中 → 「停止」（点了调 run/cancel）。

              状态由 `running` 一个人说了算：
                - 本页发起的：按下发送那一刻 `sending=true`，不等第一个服务端事件；
                - 回来接续的：进页面时快照说 running=true，`resuming=true`。
              运行中它**不能**是禁用的（否则用户没处可点），只有"正在停止"那一小段禁用。
            -->
            <button
              class="send-button"
              :class="{ 'is-stop': running }"
              :disabled="running
                ? stopping
                : (!input.trim() || agentUnavailable || modelUnusable)"
              :title="running
                ? (stopping ? '正在停止…' : '停止这一轮运行（harness 的整棵进程树都会被结束）')
                : (agentUnavailable
                  ? '这个引擎的 harness 没装在这台服务器上'
                  : modelUnusable
                    ? app.modelUnusableHint(currentModel)
                    : '发送（Ctrl + Enter）')"
              :aria-label="running ? '停止' : '发送'"
              @click="running ? stopRun() : send()"
            >
              <Loader2 v-if="stopping" :size="17" class="spin" />
              <Square v-else-if="running" :size="14" />
              <Send v-else :size="17" />
            </button>
          </div>
          <!--
            运行中要说清"可以停"，而且指出停在哪里（就在右手边那颗按钮上）：
            以前只在回来接续那条路上提示一句，本页发起的那轮用户根本找不到停止入口。
          -->
          <p v-if="running" class="muted small composer-running">
            <template v-if="stopping">已请求停止，正在清理进程…</template>
            <template v-else-if="resuming">
              上一轮还在跑{{ runState?.phase ? `（${runState.phase}）` : "" }}，点右侧「停止」先结束它，或者等它跑完。
            </template>
            <template v-else>Agent 正在工作，点右侧「停止」可以中断这一轮。</template>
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
          <!--
            模型不支持识图：上传按钮已置灰，这里说清"为什么"和"怎么办"。
            ★ 别在这里编一句"这个模型看不见图片"—— 文案跟后端 40017 保持一致：
              换一个支持识图的模型，或者去掉图片。
          -->
          <p v-if="currentModel && !modelSupportsVision" class="muted small composer-hint">
            当前模型「{{ modelName }}」不支持识图，所以不能上传图片。换一个支持识图的模型
            （例如 DeepSeek Flash）就能带参考图。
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

  <!--
    大图：点气泡里 / 待发区里的缩略图打开，点任意处或按 Esc 关掉。
    `src` 还是同一个 `GET /api/attachments/{id}` —— 浏览器已经有缓存，不会再下一次。
  -->
  <div v-if="zoomedImage" class="image-lightbox" @click="zoomedImage = null">
    <img :src="zoomedImage.url" :alt="zoomedImage.filename" @click.stop />
    <div class="image-lightbox-bar" @click.stop>
      <span>{{ zoomedImage.filename }}</span>
      <a :href="zoomedImage.url" target="_blank" rel="noreferrer">
        在新标签打开 <ArrowUpRight :size="12" />
      </a>
      <button class="btn ghost sm" @click="zoomedImage = null">关闭</button>
    </div>
  </div>
</template>
