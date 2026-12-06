<script setup lang="ts">
import { computed, reactive, ref, watch } from "vue";
import { useRoute, useRouter } from "vue-router";
import {
  Users, Globe2, MessageSquare, ShieldAlert, LogOut, Ban, Power, AlertTriangle, Boxes,
  Pencil, Plus, Trash2, X, Loader2, KeyRound, ChevronLeft, Gauge
} from "lucide-vue-next";
import { app } from "@/stores/app";
import { api, ApiError } from "@/lib/api";
import { adoptPage, pageQuery, pagingState, reloadPage } from "@/lib/paging";
import {
  ADMIN_TAB_PLATFORM, ADMIN_TAB_USERS, adminTabQuery, parseAdminTab, type AdminTab
} from "@/lib/adminTab";
import PagerBar from "@/components/PagerBar.vue";
import RunBlocks from "@/components/RunBlocks.vue";
import type {
  AdminAgent, AdminCatalog, AdminOverview, AdminQuotaGrant, AdminSessionMessage,
  AdminSessionSummary, AdminSetting, AdminUser, AdminUserCreate, AdminUserSite,
  AdminUserUpdate, Agent, AgentInput, AuditEntry, DeploymentEntry, EngineKind, Model,
  ModelInput, PageResult, PendingRepublish, ProtocolDetail
} from "@/types";

/*
 * 四张表（用户 / 审计 / 部署 / 待审核申请）各自一份分页状态。
 *
 * <p>刻意<b>不共用</b>同一个 `page`：翻审计日志不该把用户表也翻过去，
 * 而且它们的页大小也不一样（管理台表格行高较大，默认 10；审计一行只占一条，
 * 用 20）。分页状态、请求、翻页条都是同一套写法，见 `@/lib/paging`。
 *
 * <p>「用户管理」与「平台管理」两个区块各有自己的分页状态，
 * 所以<b>切区块不会把另一块的页码弄乱</b>（回到用户管理还是刚才那一页）。
 */

/** 管理台表格每页 10 行（行高较大，一屏正好） */
const ADMIN_PAGE_SIZE = 10;
/** 审计日志一行很矮，一页 20 条 */
const AUDIT_PAGE_SIZE = 20;

const usersPaging = reactive(pagingState(ADMIN_PAGE_SIZE));
const auditPaging = reactive(pagingState(AUDIT_PAGE_SIZE));
const deployPaging = reactive(pagingState(ADMIN_PAGE_SIZE));
const republishPaging = reactive(pagingState(ADMIN_PAGE_SIZE));

/** `GET /api/admin/overview`：只有统计数字（用户列表已经挪到 `/api/admin/users`） */
const data = ref<AdminOverview | null>(null);
/** `GET /api/admin/users?page&size`：用户列表的一页 */
const users = ref<AdminUser[]>([]);
/** `GET /api/admin/audit?page&size`：审计日志的一页（最新在前） */
const audit = ref<AuditEntry[]>([]);
/** `GET /api/admin/deployments?page&size`：部署记录的一页（一个站点一行） */
const deployments = ref<DeploymentEntry[]>([]);
/** `GET /api/admin/sites/pending-republish?page&size`：待审核申请的一页 */
const republish = ref<PendingRepublish[]>([]);
const loading = ref(true);
const busy = ref("");

/**
 * 各表正在翻页 / 重拉：翻页条据此禁用两个按钮。
 *
 * <p>没有这层，连点「下一页」会发出两条请求，而它们的返回顺序不保证 ——
 * 先发的可能后到，把列表盖成上一页的内容，页码和行数就对不上了。
 * 分开记（不是共用一个开关）：审计在飞的时候，用户表的翻页条不该跟着变灰。
 */
const usersFetching = ref(false);
const auditFetching = ref(false);
const deployFetching = ref(false);
const republishFetching = ref(false);

/** 概览：只取数字。审核完一条申请 / 下线一个站点后要重取（站点与公开站点数会变） */
async function loadOverview() {
  try {
    data.value = await api<AdminOverview>("/api/admin/overview");
  } catch (e) {
    app.notify(e instanceof ApiError ? e.message : "管理数据加载失败", "error");
  }
}

/*
 * 四个加载函数都接受"要哪一页"，默认当前页；返回这一页的行、失败返回 null。
 * 失败返回值很关键：`reloadPage` 靠它区分"这页是空的"和"这页没拉到"。
 */

async function loadUsers(page = usersPaging.page): Promise<AdminUser[] | null> {
  usersFetching.value = true;
  try {
    const res = await api<PageResult<AdminUser>>(
      `/api/admin/users${pageQuery({ ...usersPaging, page })}`
    );
    users.value = adoptPage(usersPaging, res);
    return users.value;
  } catch (e) {
    app.notify(e instanceof ApiError ? e.message : "用户列表加载失败", "error");
    return null;
  } finally {
    usersFetching.value = false;
  }
}

async function loadAudit(page = auditPaging.page): Promise<AuditEntry[] | null> {
  auditFetching.value = true;
  try {
    const res = await api<PageResult<AuditEntry>>(
      `/api/admin/audit${pageQuery({ ...auditPaging, page })}`
    );
    audit.value = adoptPage(auditPaging, res);
    return audit.value;
  } catch (e) {
    app.notify(e instanceof ApiError ? e.message : "审计日志加载失败", "error");
    return null;
  } finally {
    auditFetching.value = false;
  }
}

async function loadDeployments(page = deployPaging.page): Promise<DeploymentEntry[] | null> {
  deployFetching.value = true;
  try {
    const res = await api<PageResult<DeploymentEntry>>(
      `/api/admin/deployments${pageQuery({ ...deployPaging, page })}`
    );
    deployments.value = adoptPage(deployPaging, res);
    return deployments.value;
  } catch (e) {
    app.notify(e instanceof ApiError ? e.message : "部署记录加载失败", "error");
    return null;
  } finally {
    deployFetching.value = false;
  }
}

// ------------------------------------------------------------ 两个区块：用户管理 / 平台管理

/**
 * 管理后台的两个区块。
 *
 * <p>为什么要在页面内部再分一层：原来这六块（引擎 / 平台模型 / 待审核 / 用户 / 部署 / 审计）
 * 平铺在一张长页面上，管理员每天要做的事（找人、看他的站点和会话）被夹在平台配置中间。
 * 现在顶上选一次区块，下面只显示这一块的模块（各自的 `v-if="tab === ..."`）：
 * <ul>
 *   <li><b>用户管理</b>（默认）：用户列表 + 新建用户 + 某个用户的详情（站点 / 会话 / 对话内容）；</li>
 *   <li><b>平台管理</b>：总览统计 / 引擎 / 平台模型 / 待审核申请 / 部署记录 / 审计日志 / 平台设置。</li>
 * </ul>
 *
 * <p>状态记在 <b>URL query</b>（`?tab=users` / `?tab=platform`）而不是组件内部：
 * 刷新、收藏、从别处直接贴一条链接进来，都要落到同一个区块。
 * 解析规则本身在 `@/lib/adminTab`（纯函数，可以单独验证）。
 */
const USERS_TAB: AdminTab = ADMIN_TAB_USERS;
const PLATFORM_TAB: AdminTab = ADMIN_TAB_PLATFORM;

const route = useRoute();
const router = useRouter();

/** 当前区块。唯一事实来源是 URL query，组件自己不另存一份（否则两者会不同步） */
const tab = computed<AdminTab>(() => parseAdminTab(route.query.tab));

/** 每个区块各自是否已经拉过数据：切回来不重复请求 */
const loadedTabs = reactive<Record<AdminTab, boolean>>({ users: false, platform: false });

/**
 * 切区块：只改 URL，数据由下面的 `watch(tab)` 负责拉。
 *
 * <p>用 `router.replace` 而不是 `push`：翻区块不算"进入一个新页面"，
 * 浏览器的后退键应该回到进入管理台之前那个页面，而不是在两个区块之间来回跳。
 */
function switchTab(next: AdminTab) {
  if (next === tab.value) return;
  void router.replace({ query: { ...route.query, ...adminTabQuery(next) } });
}

/**
 * 第一次进入某个区块时把它需要的接口拉起来。
 *
 * <p>两个区块的接口是分开的：进「用户管理」不该顺带去拉引擎目录与部署记录。
 * 概览（几个数字）两块都要，所以两条路都会拉。
 */
async function activateTab(which: AdminTab) {
  if (loadedTabs[which]) return;
  loading.value = true;
  try {
    if (which === USERS_TAB) {
      await Promise.all([loadUsers(), loadOverview()]);
    } else {
      await Promise.all([
        loadOverview(), loadAudit(), loadDeployments(), loadCatalog(), loadPendingRepublish(),
        loadSettings()
      ]);
    }
    loadedTabs[which] = true;
  } finally {
    loading.value = false;
  }
}

// 直接访问 `/admin?tab=platform` 时这里立刻就是 platform；刷新同理
watch(tab, (next) => void activateTab(next), { immediate: true });

// ------------------------------------------------------------ 目录：引擎与模型

/**
 * 管理端目录（含停用项）：只打 `/api/admin/catalog`，<b>不</b>碰用户端的
 * `/api/agents` / `/api/models` —— 管理台看到的是全量视图，口径不同。
 */
const catalog = ref<AdminCatalog | null>(null);
const engines = computed(() => catalog.value?.engines ?? []);
const catalogModels = computed(() => catalog.value?.models ?? []);
/** 可选协议：id 取管理端目录（权威的可编辑范围），展示名取静态元数据的协议映射 */
const protocolOptions = computed<ProtocolDetail[]>(() => {
  const ids = catalog.value?.protocols ?? [];
  if (ids.length) return ids.map((id) => ({ id, displayName: app.protocolName(id) }));
  return app.protocolDetails.value;
});
/** 供应商选项：目录里已经出现过的取值，作为输入框的候选，不另立一份名单 */
const providerOptions = computed(() => {
  const seen = new Set<string>();
  for (const m of catalogModels.value) if (m.provider) seen.add(m.provider);
  return [...seen];
});

async function loadCatalog() {
  try {
    catalog.value = await api<AdminCatalog>("/api/admin/catalog");
  } catch (e) {
    app.notify(e instanceof ApiError ? e.message : "目录加载失败", "error");
  }
}

/**
 * 改完目录后刷新管理端自己的目录与审计记录。
 *
 * <p>用户端的目录缓存（`/api/agents` / `/api/models`）这时肯定过期了，
 * 但<b>不该由管理台替它请求</b>：把那两面的缓存作废，
 * 等真正需要目录的页面（Agent 工坊 / 设置 / 造站弹窗）自己去拉。
 */
async function refreshCatalog() {
  await Promise.all([loadCatalog(), loadAudit()]);
  app.invalidateAgentsAndModels();
}

/**
 * 管理动作的原因。
 *
 * <p>返回 `null` 表示<b>用户取消了</b>——调用方必须中止，不能继续执行。
 * 之前这里把 `window.prompt` 的 null（取消）和空字符串一视同仁地返回 ""，
 * 调用方再 `|| undefined` 就照样把请求发了出去：管理员只是点了取消，
 * 站点却被下线了。破坏性操作还要求原因不能为空。
 */
function askReason(label: string): string | null {
  const value = window.prompt(`${label}的原因（必填，会写入审计）`, "");
  if (value == null) return null;
  const trimmed = value.trim().slice(0, 200);
  if (!trimmed) {
    app.notify("请填写原因；点取消可放弃这次操作。", "error");
    return null;
  }
  return trimmed;
}

async function forceLogout(id: string) {
  // 先问原因：取消或留空都在这里中止，绝不发请求
  const reason = askReason("强制下线");
  if (!reason) return;
  busy.value = id;
  try {
    await api(`/api/admin/users/${id}/force-logout`, {
      method: "POST",
      body: JSON.stringify({ reason })
    });
    app.notify("已强制下线该用户。", "success");
    // 只重拉"被这次动作改到"的两块：用户表当前页 + 审计（多了一条记录）。
    // 概览数字不变，其它表更不变 —— 不整页刷新。
    await Promise.all([reloadPage(usersPaging, loadUsers), loadAudit()]);
    syncDetailRow();
  } catch (e) {
    app.notify(e instanceof ApiError ? e.message : "操作失败", "error");
  } finally { busy.value = ""; }
}

async function suspend(user: { id: string; suspended: boolean }) {
  const reason = askReason(user.suspended ? "恢复账号" : "暂停账号");
  if (!reason) return;
  busy.value = user.id;
  try {
    await api(`/api/admin/users/${user.id}/suspend`, {
      method: "POST",
      body: JSON.stringify({ suspended: !user.suspended, reason })
    });
    app.notify(user.suspended ? "账号已恢复。" : "账号已暂停。", "success");
    await Promise.all([reloadPage(usersPaging, loadUsers), loadAudit()]);
    syncDetailRow();
  } catch (e) {
    app.notify(e instanceof ApiError ? e.message : "操作失败", "error");
  } finally { busy.value = ""; }
}

// ------------------------------------------------------------ 重置密码

/**
 * 管理员重置<b>别人</b>的密码（`POST /api/admin/users/{id}/password`）。
 *
 * <p>这是"用户忘了密码、平台又没有自助找回"时唯一的路：密码一换，
 * 该用户<b>所有</b>会话立刻失效（后端递增 sessionVersion），他得用新密码重新登录。
 *
 * <p>刻意不用 {@link askReason}（{@code window.prompt}）：那个对话框会把密码
 * <b>明文回显</b>在一个系统级窗口里，长得就像在让人截图。这里用页面内的弹窗，
 * 输入框是 {@code type="password"}，原因也不让管理员填 —— 后端把审计理由
 * 写死成「管理员重置了密码」，于是密码不可能被顺手打进 reason。
 *
 * <p>自己那一行不给点：重置自己会把自己也踢下线（包括正在用的这一台），
 * 后端同样会拒绝；改自己的密码请走设置页的「修改密码」。
 */
const resetTarget = ref<AdminUser | null>(null);
const resetSecret = ref("");
const resetSaving = ref(false);
const resetError = ref("");

function openReset(user: AdminUser) {
  resetTarget.value = user;
  resetSecret.value = "";
  resetError.value = "";
}

function closeReset() {
  resetTarget.value = null;
  resetSecret.value = "";
  resetError.value = "";
}

async function saveResetPassword() {
  const target = resetTarget.value;
  if (!target || resetSaving.value) return;
  if (resetSecret.value.length < 10) {
    resetError.value = "密码至少 10 位（后端规则 10-100 位）。";
    return;
  }
  resetSaving.value = true;
  resetError.value = "";
  try {
    await api(`/api/admin/users/${target.id}/password`, {
      method: "POST",
      body: JSON.stringify({ newPassword: resetSecret.value })
    });
    app.notify(`已重置 ${target.email} 的密码，该用户的登录状态已失效。`, "success");
    closeReset();
    // 只重拉"被这次动作改到"的两块：用户表当前页（会话数会变）+ 审计（多了一条）
    await Promise.all([reloadPage(usersPaging, loadUsers), loadAudit()]);
  } catch (e) {
    resetError.value = e instanceof ApiError ? e.message : "重置失败，请稍后再试";
  } finally {
    resetSaving.value = false;
  }
}

// ------------------------------------------------------------ 用户详情（站点 / 会话 / 对话内容）

/**
 * 详情面板的数据。
 *
 * <p>放在一个面板里而不是新页面：管理员的心智是"在列表里点一个人，看完就回去继续找人"，
 * 跳走一个路由再返回会丢掉用户列表的页码（列表状态在组件里，不在 URL 上）。
 * 面板复用既有的 `.modal-backdrop` / `.create-modal`（全站所有表单都是这个壳），
 * 只把宽度放宽到 960px —— 里面要同时摆站点表和会话表。
 *
 * <p>四个接口各司其职：资料（`PATCH /api/admin/users/{id}`）、
 * 站点（`GET .../sites`，含已删除）、会话（`GET .../sessions`）、
 * 对话内容（`GET /api/admin/sessions/{id}/messages`）。
 */
const detail = ref<AdminUser | null>(null);
/** 他的站点：含软删除的，`deleted=true` 的行只展示、不给动作 */
const detailSites = ref<AdminUserSite[]>([]);
/** 他的会话：按最近更新倒序，最多 200 条（后端上限） */
const detailSessions = ref<AdminSessionSummary[]>([]);
const detailLoading = ref(false);
const detailError = ref("");
/** 资料表单的两个可编辑字段（上限写成 `string | number`：`<input type=number>` 会把值转成 number） */
const nicknameInput = ref("");
const limitInput = ref<string | number>("");
const savingDetail = ref(false);

/** 正在看哪个会话的对话内容；`null` = 显示会话列表 */
const detailSession = ref<AdminSessionSummary | null>(null);
const messages = ref<AdminSessionMessage[]>([]);
const messagesLoading = ref(false);
const messagesError = ref("");

function openDetail(user: AdminUser) {
  detail.value = user;
  detailSites.value = [];
  detailSessions.value = [];
  detailError.value = "";
  nicknameInput.value = user.nickname;
  limitInput.value = user.siteLimit;
  quotaOpen.value = false;
  closeSession();
  void loadDetail();
}

function closeDetail() {
  detail.value = null;
  // 详情关了，压在它上面的额度弹窗也必须一起关：它的内容全靠 detail
  quotaOpen.value = false;
  closeSession();
}

/**
 * 拉这个人的站点与会话。
 *
 * <p>两个请求并行：两份独立数据，串行只会让面板多等一个来回。
 * 失败只写进面板里的 `detailError`（不弹 toast）：管理员正看着这个人，
 * 错误留在原地说清"哪一半没拉到"比一条飘过去的提示有用。
 */
async function loadDetail() {
  const user = detail.value;
  if (!user) return;
  detailLoading.value = true;
  detailError.value = "";
  try {
    const [sites, sessions] = await Promise.all([
      api<AdminUserSite[]>(`/api/admin/users/${user.id}/sites`),
      api<AdminSessionSummary[]>(`/api/admin/users/${user.id}/sessions`)
    ]);
    detailSites.value = sites;
    detailSessions.value = sessions;
  } catch (e) {
    detailError.value = e instanceof ApiError ? e.message : "这个用户的站点与会话没拉到";
  } finally {
    detailLoading.value = false;
  }
}

/**
 * 保存资料（昵称 + 站点上限）。
 *
 * <p>后端回的是改完之后的 `AdminUserView`（带最新的已用站点数），直接换掉手里这一份，
 * 不"本地改一改就当成功了" —— 上限是配额判据，必须以服务端为准。
 */
async function saveDetail() {
  const user = detail.value;
  if (!user || savingDetail.value) return;
  const nickname = nicknameInput.value.trim();
  if (!nickname) {
    detailError.value = "昵称不能为空。";
    return;
  }
  const limit = siteLimitForSave(limitInput.value);
  if (limit == null || limit > 1000) {
    detailError.value = "站点上限要填 0-1000 的整数。";
    return;
  }
  if (limit < user.siteCount) {
    // 前端先说清楚，省一次注定 400 的请求；后端仍会独立校验（它是权威）
    detailError.value = `该用户已有 ${user.siteCount} 个站点，上限不能低于它。`;
    return;
  }
  const body: AdminUserUpdate = { siteLimit: limit, nickname };
  savingDetail.value = true;
  detailError.value = "";
  try {
    const saved = await api<AdminUser>(`/api/admin/users/${user.id}`, {
      method: "PATCH",
      body: JSON.stringify(body)
    });
    detail.value = saved;
    nicknameInput.value = saved.nickname;
    limitInput.value = saved.siteLimit;
    app.notify("已保存该用户的资料。", "success");
    // 列表里那一行的「已用 / 上限」也跟着变了；审计多了一条 UPDATE_USER
    await Promise.all([reloadPage(usersPaging, loadUsers), loadAudit()]);
  } catch (e) {
    // 后端文案（「该用户已有 N 个站点，上限不能低于它」）比任何前端措辞都准，原样显示
    detailError.value = e instanceof ApiError ? e.message : "保存失败";
  } finally {
    savingDetail.value = false;
  }
}

/**
 * 面板里的这个人被别处改过（暂停 / 强制下线）之后，把列表里的新行同步进来。
 *
 * <p>为什么不重新请求：没有「单个用户」的读接口，而这些动作本来就重拉了用户表当前页。
 * 找得到就用新数据，找不到（翻过页/不在这一页）就保持原样 ——
 * 面板里的站点与会话内容不受这些动作影响。
 */
function syncDetailRow() {
  const current = detail.value;
  if (!current) return;
  const fresh = users.value.find((u) => u.id === current.id);
  if (fresh) detail.value = fresh;
}

// ------------------------------------------------------------ token 额度（加额度）

/*
 * 额度的两件事必须分开说清楚，否则管理员会以为"加额度"是"改余额"：
 *
 *   1. 后台改的是**上限**（`users.quota_limit`），不是已用量 ——
 *      已用量永远在后台的用量账本里累加（只追加），剩余 = 上限 - 已用；
 *   2. 只有 `quota_limit` 非空时才是"专属额度"；为空表示这个用户跟着
 *      全平台的默认值走（设置项 `free-token-quota`，默认 50 万）。
 *
 * 界面上两个动作：
 *   「设置为」= PATCH quotaLimit（留空 = 恢复跟随全局默认）
 *   「增加」  = POST .../quota/grant（在当前有效额度上做加法）
 */
const quotaOpen = ref(false);
/** 'set' = 设成某个绝对值；'grant' = 在当前值上加 N */
const quotaMode = ref<"set" | "grant">("set");
/** 输入框统一用 string：`<input type=number>` 配 v-model 会把值转成 number，混着更易出错 */
const quotaInput = ref("");
const quotaReason = ref("");
const quotaSaving = ref(false);
const quotaError = ref("");
/** 「增加」的快捷按钮（管理员最常点的是 +50 万） */
const GRANT_PRESETS = [100_000, 500_000, 1_000_000];

function openQuota() {
  quotaMode.value = "set";
  // 「设置为」预填当前专属值（没有专属额度就留空 = 恢复默认，等价于什么都没做）
  quotaInput.value = detail.value?.quotaLimit != null ? String(detail.value.quotaLimit) : "";
  quotaReason.value = "";
  quotaError.value = "";
  quotaOpen.value = true;
}

function closeQuota() {
  quotaOpen.value = false;
  quotaError.value = "";
}

/**
 * 切换「设置为 / 增加」。
 *
 * <p>**必须清空输入框**：两种模式的数字含义完全不同（绝对值 vs 增量）。
 * 切过去如果留着「设置为」那栏预填的 2,000,000，管理员点一下「加额度」
 * 就真的给他加了 200 万 —— 一个只差一次点击的严重误操作。
 */
function switchQuotaMode(mode: "set" | "grant") {
  if (quotaMode.value === mode) return;
  quotaMode.value = mode;
  quotaInput.value = mode === "set"
    ? (detail.value?.quotaLimit != null ? String(detail.value.quotaLimit) : "")
    : "";
  quotaError.value = "";
}

/**
 * 「增加」的输入框 → 要加的 token 数。
 *
 * <p>留空返回 `null`（调用方据此提示"请填写"，而不是当成 0 发出去 ——
 * 后端也会拒绝 0，但让用户先看到一句人话更好）。
 */
function grantTokens(): number | null {
  const trimmed = String(quotaInput.value ?? "").trim();
  if (!trimmed) return null;
  const parsed = Number(trimmed);
  if (!Number.isFinite(parsed) || parsed <= 0) return null;
  return Math.round(parsed);
}

/** 「设置为」的输入框 → `{quotaLimit}`；留空 = 恢复全局默认（显式传 null） */
function setQuotaBody(): { quotaLimit: number | null } | null {
  const trimmed = String(quotaInput.value ?? "").trim();
  if (!trimmed) return { quotaLimit: null };
  const parsed = Number(trimmed);
  if (!Number.isFinite(parsed) || parsed < 0) return null;
  return { quotaLimit: Math.round(parsed) };
}

/**
 * 保存额度（两种模式走两条接口）。
 *
 * <p>成功之后：换掉手里的 `detail`（后端返回的是改完之后的 `AdminUserView`），
 * 重拉用户表当前页（那一列「额度」变了）与审计（多了一条 UPDATE_USER / GRANT_QUOTA）。
 */
async function saveQuota() {
  const user = detail.value;
  if (!user || quotaSaving.value) return;
  quotaError.value = "";
  quotaSaving.value = true;
  try {
    if (quotaMode.value === "grant") {
      const tokens = grantTokens();
      if (tokens == null) {
        quotaError.value = "请填一个大于 0 的整数（要加多少 tokens）。";
        return;
      }
      const body: AdminQuotaGrant = { tokens };
      const reason = quotaReason.value.trim();
      if (reason) body.reason = reason;
      const saved = await api<AdminUser>(`/api/admin/users/${user.id}/quota/grant`, {
        method: "POST",
        body: JSON.stringify(body)
      });
      detail.value = saved;
      app.notify(`已给 ${saved.nickname} 加了 ${tokens.toLocaleString()} tokens。`, "success");
    } else {
      const body = setQuotaBody();
      if (body == null) {
        quotaError.value = "额度要填 0-100,000,000 的整数；留空表示恢复平台默认值。";
        return;
      }
      const saved = await api<AdminUser>(`/api/admin/users/${user.id}`, {
        method: "PATCH",
        body: JSON.stringify(body)
      });
      detail.value = saved;
      app.notify(
        body.quotaLimit == null
          ? "额度已恢复为跟随平台默认值。"
          : `额度已设为 ${body.quotaLimit.toLocaleString()} tokens。`,
        "success"
      );
    }
    // 资料表单里的两个字段也要跟着新对象走（后端可能顺带回填了它们）
    nicknameInput.value = detail.value.nickname;
    limitInput.value = detail.value.siteLimit;
    closeQuota();
    await Promise.all([reloadPage(usersPaging, loadUsers), loadAudit()]);
  } catch (e) {
    // 后端文案（「该用户已用 N tokens，额度不能低于它」）比前端措辞更准，原样显示
    quotaError.value = e instanceof ApiError ? e.message : "保存失败";
  } finally {
    quotaSaving.value = false;
  }
}

/** 千分位；负数（全平台不限额度的运维开关）不显示成一串负号 */
function quotaText(value: number | null | undefined): string {
  if (value == null) return "—";
  return value < 0 ? "不限" : value.toLocaleString();
}

/** 详情里那一行：`1,000,000（专属）` / `500,000（全局默认）` */
function quotaLabelOf(user: AdminUser): string {
  const source = user.quotaLimit == null ? "全局默认" : "专属";
  return `${quotaText(user.effectiveQuotaLimit)}（${source}）`;
}

/** 列表里那一列：数值 + 一个「专属」角标（能一眼看出谁被开过小灶） */
function quotaBadge(user: AdminUser): string {
  return user.quotaLimit == null ? "" : "专属";
}

/**
 * 「增加」模式下的一行预演：`500,000 + 500,000 = 1,000,000`。
 *
 * <p>为什么不直接把数字发给后端让它算：管理员需要<b>先看到结果</b>再点保存 ——
 * 加错一个 0（50 万写成 500 万）在提交前就能看出来。
 * 计算口径与后端一致：从当前有效额度起步，负数（全平台不限）按 0 起。
 */
const grantPreview = computed(() => {
  const user = detail.value;
  if (!user) return "";
  const tokens = grantTokens();
  const base = Math.max(0, user.effectiveQuotaLimit);
  if (tokens == null) return `在当前有效额度 ${quotaText(base)} 上加`;
  return `${quotaText(base)} + ${tokens.toLocaleString()} = ${(base + tokens).toLocaleString()}`;
});

/** 快捷按钮的文案：`+100k` / `+500k` / `+1M` */
function presetLabel(preset: number): string {
  return preset >= 1_000_000 ? `+${preset / 1_000_000}M` : `+${preset / 1000}k`;
}

/** 打开某个会话的对话内容（同一个面板内切换，不叠第二层弹窗） */
async function openSession(session: AdminSessionSummary) {
  detailSession.value = session;
  messages.value = [];
  messagesError.value = "";
  messagesLoading.value = true;
  try {
    messages.value = await api<AdminSessionMessage[]>(
      `/api/admin/sessions/${session.id}/messages`
    );
  } catch (e) {
    messagesError.value = e instanceof ApiError ? e.message : "会话内容没拉到";
  } finally {
    messagesLoading.value = false;
  }
}

/** 回到会话列表 */
function closeSession() {
  detailSession.value = null;
  messages.value = [];
  messagesError.value = "";
}

/*
 * 四张表的列宽（只覆盖网格列数，不新增样式类 —— 与 `republishCols` / `deploymentCols`
 * 是同一套做法）。用户表多了一列「管理」入口、又多了一列「额度」，默认的 6 列宽对不上了。
 */
const userCols = { gridTemplateColumns: "1.8fr .5fr .5fr .45fr .8fr .7fr 1.2fr" };
/** 详情面板：站点 / 状态 / 访问 / 版本 / 创建 / 操作 */
const detailSiteCols = { gridTemplateColumns: "1.7fr .7fr .5fr .5fr .9fr .9fr" };
/** 详情面板：标题 / 引擎·模型 / 消息 / token / 最近更新 / 操作 */
const detailSessionCols = { gridTemplateColumns: "1.8fr 1.1fr .5fr .5fr .9fr .8fr" };
/** 平台设置：键 / 值 / 说明 / 默认 / 更新时间 */
const settingCols = { gridTemplateColumns: "1.5fr .6fr 1.8fr .6fr .8fr" };

/** 会话标题可能为空（无标题的老会话），显示占位而不是一片空白 */
function sessionTitle(session: { title: string | null }): string {
  return session.title?.trim() || "（未命名会话）";
}

/** 引擎 / 模型：目录没拉到时 `app.*Name` 会退回 id，不编名字 */
function engineAndModel(agentId: string, modelId: string): string {
  return `${app.agentName(agentId)} / ${app.modelName(modelId)}`;
}

// ------------------------------------------------------------ 自助注册开关

/** 设置项的键名（后端 `AppSetting.REGISTRATION_ENABLED`，默认 false） */
const REGISTRATION_KEY = "registration.enabled";

/**
 * `registration.enabled` 的当前值；`null` = 还没拉到（按钮置灰、不猜一个状态出来）。
 *
 * <p>值是唯一事实来源：读 `GET /api/admin/settings`，写 `PATCH /api/admin/settings/{key}`。
 * 改完立刻生效 —— 登录页的注册入口读的是 `/api/public/config`，同一次请求就变。
 */
const registrationOpen = ref<boolean | null>(null);
const registrationSaving = ref(false);

/**
 * 全部可调设置项（`GET /api/admin/settings`）。
 *
 * <p>「平台设置」那一块用：`registration.enabled` 有自己的开关行，
 * 其余（免费额度、超时、上限…）在这里只读展示 —— 它们都有各自的业务入口与校验，
 * 不该由这张表随手改；但管理员需要能看见"平台现在是多少"。
 */
const settingsRows = ref<AdminSetting[]>([]);
/** 除「自助注册」以外的设置项（那一项在上面有开关，不重复列） */
const otherSettings = computed(() => settingsRows.value.filter((s) => s.key !== REGISTRATION_KEY));

async function loadSettings() {
  try {
    const rows = await api<AdminSetting[]>("/api/admin/settings");
    settingsRows.value = rows;
    const row = rows.find((item) => item.key === REGISTRATION_KEY);
    registrationOpen.value = row ? row.value === "true" : null;
  } catch (e) {
    app.notify(e instanceof ApiError ? e.message : "设置项加载失败", "error");
  }
}

/**
 * 一键开关自助注册。
 *
 * <p>为什么这个开关归「平台管理」：它决定"账号从哪来"，是全平台的一个开关，
 * 而不是某一个用户的属性。打开 = 登录页出现注册入口；关闭 = 只能由管理员在
 * 「用户管理」里新建用户。
 */
async function toggleRegistration() {
  const current = registrationOpen.value;
  if (registrationSaving.value || current === null) return;
  const next = !current;
  registrationSaving.value = true;
  try {
    const saved = await api<AdminSetting>(`/api/admin/settings/${REGISTRATION_KEY}`, {
      method: "PATCH",
      body: JSON.stringify({ value: String(next) })
    });
    registrationOpen.value = saved.value === "true";
    app.notify(
      next ? "已开放自助注册：登录页会出现注册入口。" : "已关闭自助注册：账号改为由管理员创建。",
      "success"
    );
    // 改设置会落一条审计（UPDATE_SETTING）；顺手把设置清单与审计表都刷新
    await Promise.all([loadSettings(), loadAudit()]);
  } catch (e) {
    app.notify(e instanceof ApiError ? e.message : "设置没改成", "error");
  } finally {
    registrationSaving.value = false;
  }
}

// ------------------------------------------------------------ 新建用户

/**
 * 管理员手工建用户（`POST /api/admin/users`）。
 *
 * <p>为什么要有这个表单：自助注册是<b>默认关闭</b>的（设置项
 * `registration.enabled`），关了之后管理台就是唯一的开户入口。
 * 所以这里的字段与规则必须和自助注册一致：邮箱（唯一）、昵称（必填）、
 * 密码（10-100 位，后端用 BCrypt 哈希落库，<b>不会</b>回显）。
 */
const userOpen = ref(false);
const userSaving = ref(false);
const userForm = reactive({
  email: "",
  nickname: "",
  password: "",
  /** 站点上限：留空 = 用平台默认（设置项 `default-site-limit`），不在前端编一个数字 */
  siteLimit: "" as string | number,
  /** 是否管理员：默认普通用户 */
  admin: false
});

function openUser() {
  // 每次都从干净状态开始：上一次建完的邮箱/密码不能残留在表单里
  userForm.email = "";
  userForm.nickname = "";
  userForm.password = "";
  userForm.siteLimit = "";
  userForm.admin = false;
  userOpen.value = true;
}

/**
 * 「站点上限」输入框 → 请求字段。
 *
 * <p>留空返回 `null`（= 不传，后端用 `default-site-limit`）。参数类型写成
 * `string | number`：`<input type="number">` 配 v-model 时 Vue 会把值转成 number，
 * 再调 `.trim()` 会抛 TypeError（同 `tokensForSave` 那个坑）。
 */
function siteLimitForSave(value: string | number | null | undefined): number | null {
  const trimmed = String(value ?? "").trim();
  if (!trimmed) return null;
  const parsed = Number(trimmed);
  if (!Number.isFinite(parsed) || parsed < 0) return null;
  return Math.round(parsed);
}

async function saveUser() {
  // 任何"点了没反应"都要给原因：静默 return 是最难排查的失败
  if (userSaving.value) return;
  const email = userForm.email.trim();
  const nickname = userForm.nickname.trim();
  const password = userForm.password;
  if (!email) {
    app.notify("邮箱不能为空。", "error");
    return;
  }
  if (!nickname) {
    app.notify("昵称不能为空。", "error");
    return;
  }
  // 与后端（以及自助注册）保持同一条规则：10-100 位
  if (password.length < 10) {
    app.notify("密码至少 10 位。", "error");
    return;
  }
  const body: AdminUserCreate = { email, nickname, password, admin: userForm.admin };
  const siteLimit = siteLimitForSave(userForm.siteLimit);
  // 留空就不传：让后端用 default-site-limit，而不是在这里编一个数
  if (siteLimit != null) body.siteLimit = siteLimit;

  userSaving.value = true;
  try {
    const created = await api<AdminUser>("/api/admin/users", {
      method: "POST",
      body: JSON.stringify(body)
    });
    userOpen.value = false;
    app.notify(`已创建用户 ${created.nickname || created.email}。`, "success");
    // 用户表多了一行（当前页 + 总数都对不上了）、审计多了一条、概览的「用户」数也变了
    await Promise.all([reloadPage(usersPaging, loadUsers), loadAudit(), loadOverview()]);
  } catch (e) {
    // 邮箱已存在是 409，消息直接说清楚了；原样显示，别改写成"操作失败"
    app.notify(e instanceof ApiError ? e.message : "创建失败", "error");
  } finally {
    userSaving.value = false;
  }
}

async function offline(siteId: string) {
  const reason = askReason("强制下线站点");
  if (!reason) return;
  busy.value = siteId;
  try {
    await api(`/api/admin/sites/${siteId}/offline`, {
      method: "POST",
      body: JSON.stringify({ reason })
    });
    app.notify("站点已强制下线。", "success");
    // 下线改了站点状态：部署记录那一行（站点状态胶囊）变了、公开站点数变了、审计多一条
    await Promise.all([reloadPage(deployPaging, loadDeployments), loadOverview(), loadAudit()]);
    // 用户详情面板里的那条站点也变成了 BLOCKED —— 它开着就顺手刷新
    if (detail.value) void loadDetail();
  } catch (e) {
    app.notify(e instanceof ApiError ? e.message : "操作失败", "error");
  } finally { busy.value = ""; }
}

// ------------------------------------------------------------ 待审核的重新上线申请

/**
 * 这块表格比通用 `.admin-row` 多一列（要同时摆下线原因与申请说明），
 * 只覆盖网格列宽，不新增样式类，也不动 `base.css`。
 */
const republishCols = { gridTemplateColumns: "1.3fr .8fr 1.5fr .7fr .7fr 1.4fr 1fr" };

/**
 * 待审核的重新上线申请（`GET /api/admin/sites/pending-republish?page&size`，分页）。
 *
 * <p>这条路是给「站点被下线」准备的：被下线的站点产物可能已被撤除，
 * 用户自己点「发布」只会得到一条「站点还没有产物」的错误，
 * 所以改成用户写说明申请、管理员决定要不要恢复。
 */
async function loadPendingRepublish(page = republishPaging.page): Promise<PendingRepublish[] | null> {
  republishFetching.value = true;
  try {
    const res = await api<PageResult<PendingRepublish>>(
      `/api/admin/sites/pending-republish${pageQuery({ ...republishPaging, page })}`
    );
    republish.value = adoptPage(republishPaging, res);
    return republish.value;
  } catch (e) {
    app.notify(e instanceof ApiError ? e.message : "重新上线申请加载失败", "error");
    return null;
  } finally {
    republishFetching.value = false;
  }
}

/**
 * 审核完一条申请要刷新的三份数据：待审核列表（少了一条）、总览（站点状态变了）、审计（多了一条记录）。
 * 别只刷列表 —— 否则「公开站点」数字和审计日志会跟列表对不上。
 *
 * <p>列表走 `reloadPage`：如果删掉的正好是当前页最后一条，会回退一页，
 * 而不是把管理员晾在一张空表上。
 */
async function refreshRepublish() {
  await Promise.all([
    reloadPage(republishPaging, loadPendingRepublish), loadOverview(), loadAudit()
  ]);
}

async function approveRepublish(item: PendingRepublish) {
  busy.value = `republish:${item.siteId}`;
  try {
    await api(`/api/admin/sites/${item.siteId}/approve-republish`, { method: "POST", body: "{}" });
    app.notify("站点已重新上线", "success");
    await refreshRepublish();
  } catch (e) {
    // 产物缺失之类的原因只有后端知道，原样显示（失败时站点仍是 BLOCKED）
    app.notify(e instanceof ApiError ? e.message : "重新上线失败", "error");
  } finally {
    busy.value = "";
  }
}

async function rejectRepublish(item: PendingRepublish) {
  // askReason 返回 null = 管理员点了取消；理由必填，空着也中止，绝不发请求
  const reason = askReason("驳回重新上线申请");
  if (!reason) return;
  busy.value = `republish:${item.siteId}`;
  try {
    await api(`/api/admin/sites/${item.siteId}/reject-republish`, {
      method: "POST",
      body: JSON.stringify({ reason })
    });
    app.notify("已驳回申请，站点保持下线。", "success");
    await refreshRepublish();
  } catch (e) {
    app.notify(e instanceof ApiError ? e.message : "操作失败", "error");
  } finally {
    busy.value = "";
  }
}

// ------------------------------------------------------------ 引擎表单

/** 新建引擎时的默认色，只是表单初值，创建后存的是管理员选定的值 */
const DEFAULT_ACCENT = "#C9F06B";

const engineOpen = ref(false);
const engineSaving = ref(false);
const engineEditing = ref<AdminAgent | null>(null);
const engineForm = reactive({
  name: "",
  vendor: "",
  version: "",
  description: "",
  accent: DEFAULT_ACCENT,
  protocols: [] as string[],
  capabilities: "",
  enabled: true,
  /** llm = 直接调模型 API；cli = 起外部 harness 进程 */
  kind: "llm" as EngineKind,
  /** 仅 kind='cli'：harness 启动命令（管理员配置，不来自用户输入） */
  command: ""
});

function openEngine(agent: AdminAgent | null) {
  engineEditing.value = agent;
  engineForm.name = agent?.name ?? "";
  engineForm.vendor = agent?.vendor ?? "";
  engineForm.version = agent?.version ?? "";
  engineForm.description = agent?.description ?? "";
  engineForm.accent = agent?.accent || DEFAULT_ACCENT;
  engineForm.protocols = [...(agent?.protocols ?? [])];
  engineForm.capabilities = (agent?.capabilities ?? []).join(", ");
  engineForm.enabled = agent?.enabled ?? true;
  engineForm.kind = agent?.kind ?? "llm";
  // 只有管理端目录下发 command；普通目录与公开接口都没有它
  engineForm.command = agent?.command ?? "";
  engineOpen.value = true;
}

function toggleProtocol(protocol: string) {
  const index = engineForm.protocols.indexOf(protocol);
  if (index >= 0) engineForm.protocols.splice(index, 1);
  else engineForm.protocols.push(protocol);
}

/** 逗号分隔的能力标签 → 数组 */
function splitTags(value: string): string[] {
  return value
    .split(/[,，]/)
    .map((item) => item.trim())
    .filter(Boolean);
}

async function saveEngine() {
  // 同 saveModel：宁可弹一句"名称不能为空"，也不要静默什么都不做
  if (engineSaving.value) return;
  if (!engineForm.name.trim()) {
    app.notify("名称不能为空。", "error");
    return;
  }
  if (!engineForm.protocols.length) {
    // 后端约定：引擎至少要支持一个协议，否则根本没法推导可驱动的模型
    app.notify("至少选一个协议。", "error");
    return;
  }
  // Harness（kind=cli）必须给启动命令；后端也会拦，但前端先说清楚，省一次无用请求
  if (engineForm.kind === "cli" && !engineForm.command.trim()) {
    app.notify("Harness 必须填写启动命令。", "error");
    return;
  }
  const body: AgentInput = {
    name: engineForm.name.trim(),
    vendor: engineForm.vendor.trim(),
    version: engineForm.version.trim(),
    description: engineForm.description.trim(),
    accent: engineForm.accent,
    protocols: [...engineForm.protocols],
    capabilities: splitTags(engineForm.capabilities),
    enabled: engineForm.enabled,
    kind: engineForm.kind,
    // kind=llm 时不发命令：后端会把这一列清空
    command: engineForm.kind === "cli" ? engineForm.command.trim() : null
  };
  engineSaving.value = true;
  try {
    if (engineEditing.value) {
      await api(`/api/admin/catalog/engines/${engineEditing.value.id}`, {
        method: "PATCH",
        body: JSON.stringify(body)
      });
      app.notify("引擎已更新。", "success");
    } else {
      await api("/api/admin/catalog/engines", { method: "POST", body: JSON.stringify(body) });
      app.notify("引擎已创建。", "success");
    }
    engineOpen.value = false;
    await refreshCatalog();
  } catch (e) {
    app.notify(e instanceof ApiError ? e.message : "保存失败", "error");
  } finally {
    engineSaving.value = false;
  }
}

async function toggleEngine(agent: Agent) {
  busy.value = `engine:${agent.id}`;
  try {
    await api(`/api/admin/catalog/engines/${agent.id}`, {
      method: "PATCH",
      body: JSON.stringify({ enabled: !agent.enabled })
    });
    app.notify(agent.enabled ? "引擎已停用。" : "引擎已启用。", "success");
    await refreshCatalog();
  } catch (e) {
    app.notify(e instanceof ApiError ? e.message : "操作失败", "error");
  } finally { busy.value = ""; }
}

// ------------------------------------------------------------ 模型表单

const modelOpen = ref(false);
const modelSaving = ref(false);
const modelEditing = ref<Model | null>(null);
const modelForm = reactive({
  id: "",
  name: "",
  /** 上游模型名 = 请求体里的 `model`；空 = 回退到 id（老库迁移后的行也可能为空） */
  upstreamModel: "",
  provider: "",
  protocols: [] as string[],
  baseUrl: "",
  /** 只写字段：后端从不回显 Key，编辑时留空表示不修改 */
  apiKey: "",
  contextWindow: "" as string | number,
  maxOutputTokens: "" as string | number,
  supportsVision: false,
  note: "",
  enabled: true
});

function openModel(model: Model | null) {
  modelEditing.value = model;
  modelForm.id = model?.id ?? "";
  modelForm.name = model?.name ?? "";
  // 编辑时预填"现在实际会发给厂商的那个 model"：没填过就回退到 id
  modelForm.upstreamModel = model ? (model.upstreamModel?.trim() || model.id) : "";
  modelForm.provider = model?.provider ?? "";
  modelForm.protocols = [...(model?.protocols ?? [])];
  modelForm.baseUrl = model?.baseUrl ?? "";
  modelForm.apiKey = "";
  modelForm.contextWindow = model?.contextWindow == null ? "" : String(model.contextWindow);
  modelForm.maxOutputTokens = model?.maxOutputTokens == null ? "" : String(model.maxOutputTokens);
  modelForm.supportsVision = model?.supportsVision ?? false;
  modelForm.note = model?.note ?? "";
  modelForm.enabled = model?.enabled ?? true;
  modelOpen.value = true;
  if (!model && !modelForm.protocols.length && protocolOptions.value.length) {
    modelForm.protocols = [protocolOptions.value[0].id];
  }
}

function toggleModelProtocol(id: string) {
  const index = modelForm.protocols.indexOf(id);
  if (index >= 0) modelForm.protocols.splice(index, 1);
  else modelForm.protocols.push(id);
}

/**
 * 留空就是「还没填 / 用后端全局配置」，不要编一个数字出来。
 *
 * 注意更新语义：PATCH 里 `null` 表示「本次不改」，而 `0` 表示「清空」。
 * 所以编辑已有模型时留空要上送 0，否则管理员永远清不掉一个填错的数字。
 *
 * 参数类型必须是 `string | number`：`<input type="number">` 配 v-model 时
 * Vue 会把值转成 number，此时再调 `.trim()` 会抛 TypeError，
 * 而这个函数在 try 块外面被调用 —— 表现就是"点保存毫无反应"。
 */
function tokensForSave(
  value: string | number | null | undefined,
  editing: boolean
): number | null {
  const trimmed = String(value ?? "").trim();
  const parsed = trimmed ? Number(trimmed) : NaN;
  if (!Number.isFinite(parsed) || parsed <= 0) return editing ? 0 : null;
  return Math.round(parsed);
}

async function saveModel() {
  // 任何"点了没反应"都要给出原因：静默 return 是最难排查的一种失败
  if (modelSaving.value) return;
  if (!modelForm.name.trim()) {
    app.notify("名称不能为空。", "error");
    return;
  }
  if (!modelEditing.value && !modelForm.id.trim()) {
    app.notify("新建平台模型需要填 id。", "error");
    return;
  }
  if (!modelForm.upstreamModel.trim()) {
    // 留空会被后端回退到 id —— id 只是站内标识，上游厂商不认识它
    app.notify("「模型名（上游）」必须填，要和厂商文档里的模型名一致，例如 deepseek-chat。", "error");
    return;
  }
  if (/\s/.test(modelForm.upstreamModel.trim())) {
    app.notify("「模型名（上游）」不能包含空格。", "error");
    return;
  }
  if (!modelForm.protocols.length) {
    // 后端约定：模型至少要声明一个协议，否则没有引擎能推导出它
    app.notify("至少选一个协议。", "error");
    return;
  }
  const editing = !!modelEditing.value;
  const body: ModelInput = {
    name: modelForm.name.trim(),
    upstreamModel: modelForm.upstreamModel.trim(),
    provider: modelForm.provider.trim() || null,
    protocols: [...modelForm.protocols],
    baseUrl: modelForm.baseUrl.trim() || null,
    contextWindow: tokensForSave(modelForm.contextWindow, editing),
    maxOutputTokens: tokensForSave(modelForm.maxOutputTokens, editing),
    supportsVision: modelForm.supportsVision,
    note: modelForm.note.trim(),
    enabled: modelForm.enabled
  };
  // apiKey 是只写字段：留空就不上送，避免把「不修改」写成「清空」
  const apiKey = modelForm.apiKey.trim();
  if (apiKey) body.apiKey = apiKey;
  modelSaving.value = true;
  try {
    if (modelEditing.value) {
      // 编辑时 id 只读，绝不上送，避免改动引用
      await api(`/api/admin/catalog/models/${modelEditing.value.id}`, {
        method: "PATCH",
        body: JSON.stringify(body)
      });
      app.notify("平台模型已更新。", "success");
    } else {
      await api("/api/admin/catalog/models", {
        method: "POST",
        body: JSON.stringify({ ...body, id: modelForm.id.trim() })
      });
      app.notify("平台模型已创建。", "success");
    }
    modelOpen.value = false;
    await refreshCatalog();
  } catch (e) {
    // 先落到控制台，再提示 —— 提示组件本身出问题时至少还有迹可循
    console.error("[admin] 保存模型失败", e);
    app.notify(e instanceof ApiError ? e.message : "保存失败", "error");
  } finally {
    modelSaving.value = false;
  }
}

async function toggleModel(model: Model) {
  busy.value = `model:${model.id}`;
  try {
    await api(`/api/admin/catalog/models/${model.id}`, {
      method: "PATCH",
      body: JSON.stringify({ enabled: !model.enabled })
    });
    app.notify(model.enabled ? "平台模型已停用。" : "平台模型已启用。", "success");
    await refreshCatalog();
  } catch (e) {
    app.notify(e instanceof ApiError ? e.message : "操作失败", "error");
  } finally { busy.value = ""; }
}

// ------------------------------------------------------------ 删除（被引用时 409 → 强制删除）

type CatalogKind = "engine" | "model";

const pendingDelete = ref<{
  kind: CatalogKind;
  id: string;
  label: string;
  /** 后端消息里带的引用数；解析不到就退化成只显示原文 */
  references: number | null;
  message: string;
} | null>(null);
const deleting = ref(false);

function basePath(kind: CatalogKind) {
  return kind === "engine" ? "/api/admin/catalog/engines" : "/api/admin/catalog/models";
}

/**
 * 从 409 的 message 里抠出引用数。
 *
 * 后端文案是「引擎「DSH」还被 3 个会话引用…」，这里只认「N 个会话」，
 * 避免模型名里带数字（如 GPT-5.1）时取错。
 */
function referencesOf(message: string): number | null {
  const match = message.match(/(\d+)\s*个会话/);
  return match ? Number(match[1]) : null;
}

async function removeEntry(kind: CatalogKind, id: string, label: string, force = false) {
  if (deleting.value) return;
  deleting.value = true;
  const url = `${basePath(kind)}/${encodeURIComponent(id)}`;
  try {
    await api(force ? `${url}?force=true` : url, { method: "DELETE" });
    pendingDelete.value = null;
    app.notify(`「${label}」已删除。`, "success");
    await refreshCatalog();
  } catch (e) {
    if (e instanceof ApiError && e.status === 409 && !force) {
      // 被会话引用：先问一句，确认后带 force=true 重试
      pendingDelete.value = { kind, id, label, references: referencesOf(e.message), message: e.message };
      return;
    }
    app.notify(e instanceof ApiError ? e.message : "删除失败", "error");
  } finally {
    deleting.value = false;
  }
}

function confirmForceDelete() {
  const pending = pendingDelete.value;
  if (!pending) return;
  void removeEntry(pending.kind, pending.id, pending.label, true);
}

function stamp(value?: string | null) {
  if (!value) return "—";
  return new Date(value).toLocaleString("zh-CN", { month: "2-digit", day: "2-digit", hour: "2-digit", minute: "2-digit" });
}

function size(bytes: number) {
  if (!bytes) return "—";
  return bytes >= 1024 ? `${Math.round(bytes / 1024)} KB` : `${bytes} B`;
}

/**
 * 部署记录那块表格的列宽。
 *
 * <p>比通用 `.admin-row` 多两列（主人、站点状态、上线次数），只覆盖网格列宽，
 * 不新增样式类，也不动 `base.css`（和 `republishCols` 同一套做法）。
 */
const deploymentCols = { gridTemplateColumns: "1.7fr .8fr .8fr .8fr .8fr .5fr .8fr .5fr" };

/**
 * 「最新上线」：`v2 · LIVE`。
 *
 * <p>只剩撤除记录（发布过又取消公开、或从没成功上线过）的站点显示「从未上线」——
 * 不拿那条 version=0 的 REMOVED 标记冒充一次上线。
 */
function latestDeploy(d: DeploymentEntry): string {
  if (!d.latestStatus) return "从未上线";
  return `v${d.latestVersion ?? "—"} · ${d.latestStatus}`;
}

/** 「文件 · 体积」：没有真实上线记录时没有体积可言，显示 — 而不是「0 个 · —」 */
function deploySize(d: DeploymentEntry): string {
  if (!d.latestStatus) return "—";
  return `${d.files} 个 · ${size(d.bytes)}`;
}
</script>

<template>
  <div class="admin-page">
    <header class="page-head">
      <div>
        <p class="eyebrow">ADMIN / CONTROL ROOM</p>
        <h1>把边界，<br /><em>握在手里。</em></h1>
        <p class="page-lede">用户、会话、站点与部署。所有敏感操作都会留下审计记录。</p>
      </div>
      <span class="admin-badge"><span class="live-dot" /> 管理员模式</span>
    </header>

    <!--
      区块切换：用户管理 / 平台管理。
      状态记在 URL query（`?tab=users` / `?tab=platform`），刷新与直接访问都回到同一块；
      默认进「用户管理」—— 管理员日常最常做的事是找人，不是改目录。
      视觉沿用既有的 chip 药丸（`.chip` + `.active`），不新造控件。
    -->
    <nav class="chip-row" style="margin: 0 0 34px; gap: 8px" aria-label="管理区块">
      <button
        class="chip"
        :class="{ active: tab === 'users' }"
        :aria-current="tab === 'users' ? 'page' : undefined"
        style="display: inline-flex; align-items: center; gap: 6px"
        @click="switchTab('users')"
      ><Users :size="13" /> 用户管理</button>
      <button
        class="chip"
        :class="{ active: tab === 'platform' }"
        :aria-current="tab === 'platform' ? 'page' : undefined"
        style="display: inline-flex; align-items: center; gap: 6px"
        @click="switchTab('platform')"
      ><Boxes :size="13" /> 平台管理</button>
    </nav>

    <!-- ==================== 平台管理 ==================== -->
    <div v-if="data && tab === 'platform'" class="admin-stats">
      <div><Users :size="16" /><b>{{ data.users }}</b><span>用户</span></div>
      <div><Globe2 :size="16" /><b>{{ data.sites }}</b><span>站点</span></div>
      <div><MessageSquare :size="16" /><b>{{ data.sessions }}</b><span>会话</span></div>
      <div><ShieldAlert :size="16" /><b>{{ data.publicSites }}</b><span>公开站点</span></div>
      <div><Boxes :size="16" /><b>{{ data.deployments }}</b><span>部署站点</span></div>
    </div>

    <section v-if="tab === 'platform'" class="admin-section">
      <div class="section-title">
        <div><span class="eyebrow">CATALOG / ENGINES · 共 {{ engines.length }} 个（含停用）</span><h2>引擎。</h2></div>
        <button class="btn ghost sm" @click="openEngine(null)"><Plus :size="13" /> 新建引擎</button>
      </div>
      <p class="settings-note">
        引擎只声明支持的协议（{{ protocolOptions.map((p) => p.displayName).join(" / ") || "—" }}），能驱动哪些模型由后端按协议交集推导，不需要白名单。
        停用后不会出现在造站弹窗与 Agent 工坊。
      </p>
      <div class="admin-table">
        <div class="admin-row admin-head-row"><span>引擎</span><span>协议</span><span>类型</span><span>模型</span><span>状态</span><span>操作</span></div>
        <div v-for="e in engines" :key="e.id" class="admin-row">
          <div class="admin-user">
            <span class="avatar avatar-sm" :style="{ background: e.accent }">{{ e.name.slice(0, 1) }}</span>
            <div><b>{{ e.name }}</b><small>{{ e.id }} · {{ e.vendor }} · v{{ e.version }}</small></div>
          </div>
          <span class="mono">{{ e.protocols.map((p) => app.protocolName(p)).join(" / ") || "—" }}</span>
          <!-- 类型 + 是否装得上：cli 引擎的命令解析不到时标「未安装」 -->
          <span>
            <span class="mini-tag" :class="{ muted: e.kind !== 'cli' }">{{ app.engineKindLabel(e.kind) }}</span>
            <span v-if="!e.available" class="mini-tag muted">未安装</span>
          </span>
          <span class="mono">{{ e.models.length }}</span>
          <span class="status-pill" :class="e.enabled ? 'status-running' : 'status-draft'"><i /> {{ e.enabled ? "启用" : "停用" }}</span>
          <div class="admin-actions">
            <button class="icon-button" title="编辑引擎" @click="openEngine(e)"><Pencil :size="14" /></button>
            <button
              class="icon-button"
              :title="e.enabled ? '停用引擎' : '启用引擎'"
              :disabled="busy === `engine:${e.id}`"
              @click="toggleEngine(e)"
            ><Power :size="14" /></button>
            <button
              class="icon-button"
              title="删除引擎"
              :disabled="deleting"
              @click="removeEntry('engine', e.id, e.name)"
            ><Trash2 :size="14" /></button>
          </div>
        </div>
        <div v-if="!engines.length" class="manage-empty">目录里还没有引擎。</div>
      </div>
    </section>

    <section v-if="tab === 'platform'" class="admin-section">
      <div class="section-title">
        <div><span class="eyebrow">CATALOG / MODELS · 共 {{ catalogModels.length }} 个（含停用）</span><h2>平台模型。</h2></div>
        <button class="btn ghost sm" @click="openModel(null)"><Plus :size="13" /> 新建平台模型</button>
      </div>
      <p class="settings-note">
        这里的模型由<b>平台提供、所有用户共享</b>（额度走平台的免费额度，Key 也由平台出）；
        用户自己加的模型在「设置 → 我的模型」里，不在这里。
        上下文窗口与输出上限按供应商官方文档填写，留空就是「未填写」，后端不猜也不编。
        协议可以多选（一个模型可能同时说 OpenAI 与 Anthropic 两种协议）。
        Key 是只写字段，列表里只显示「已配置 / 未配置」。删除被会话引用的条目时会先问一句，确认后再强制删除。
      </p>
      <div class="admin-table">
        <div class="admin-row admin-head-row"><span>模型</span><span>供应商</span><span>协议</span><span>上下文</span><span>状态</span><span>操作</span></div>
        <div v-for="m in catalogModels" :key="m.id" class="admin-row">
          <div class="admin-user">
            <div>
              <b>{{ m.name }}</b>
              <small>
                {{ m.id }} · 上游 <span class="mono">{{ m.upstreamModel?.trim() || m.id }}</span>
                <template v-if="!m.upstreamModel?.trim()">（回退到 id）</template>
                · 输出 {{ m.maxOutputTokens ?? "未填写" }} · Key {{ m.hasApiKey ? "已配置" : "未配置" }}<template v-if="m.supportsVision"> · 识图</template>
              </small>
            </div>
          </div>
          <span>
            <!--
              徽标只认 category，不认"在哪个页面建的"：
              管理员在这里建的通常是 platform（system），但接口允许他建某个用户的模型（user），
              那种情况必须显示「我的模型」—— 说明它属于那个用户，不属于平台。
            -->
            <span class="mini-tag" :class="{ muted: m.category === 'user' }">
              {{ app.modelCategoryLabel(m) }}
            </span>
            <span class="mono muted"> {{ m.provider ?? "—" }}</span>
          </span>
          <span class="mono">{{ m.protocols.map((p) => app.protocolName(p)).join(" / ") || "—" }}</span>
          <span class="mono">{{ m.contextWindowLabel ?? "未填写" }}</span>
          <span class="status-pill" :class="m.enabled ? 'status-running' : 'status-draft'"><i /> {{ m.enabled ? "启用" : "停用" }}</span>
          <div class="admin-actions">
            <button class="icon-button" title="编辑模型" @click="openModel(m)"><Pencil :size="14" /></button>
            <button
              class="icon-button"
              :title="m.enabled ? '停用模型' : '启用模型'"
              :disabled="busy === `model:${m.id}`"
              @click="toggleModel(m)"
            ><Power :size="14" /></button>
            <button
              class="icon-button"
              title="删除模型"
              :disabled="deleting"
              @click="removeEntry('model', m.id, m.name)"
            ><Trash2 :size="14" /></button>
          </div>
        </div>
        <div v-if="!catalogModels.length" class="manage-empty">目录里还没有平台模型。</div>
      </div>
    </section>

    <!--
      待审核的重新上线申请。
      被下线的站点产物可能已被撤除，作者点「发布」只会拿到「站点还没有产物」，
      所以恢复的路是：作者写说明申请 → 管理员在这里同意或驳回。
      同意会重新发布并清空下线字段；驳回保持 BLOCKED，理由写进审计。
    -->
    <section v-if="tab === 'platform'" class="admin-section">
      <div class="section-title">
        <div>
          <span class="eyebrow">REPUBLISH / 待审核 {{ republishPaging.total }} 条</span>
          <h2>重新上线申请。</h2>
        </div>
        <span class="muted small">同意会重新发布站点；驳回要求填理由，站点保持下线。两个动作都会落审计。</span>
      </div>
      <div class="admin-table">
        <div class="admin-row admin-head-row" :style="republishCols">
          <span>站点</span><span>主人</span><span>下线原因</span><span>下线时间</span><span>申请时间</span><span>申请说明</span><span>操作</span>
        </div>
        <div v-for="r in republish" :key="r.siteId" class="admin-row" :style="republishCols">
          <div class="admin-user">
            <div><b>{{ r.name }}</b><small>{{ r.slug }}</small></div>
          </div>
          <span>{{ r.ownerNickname }}</span>
          <!-- 原因和说明都是管理员/用户手写的长文本：格子窄，所以带 title 兜底 -->
          <span class="muted" :title="r.offlineReason ?? ''">{{ r.offlineReason || "管理员未填写原因" }}</span>
          <span class="mono muted">{{ stamp(r.offlineAt) }}</span>
          <span class="mono muted">{{ stamp(r.republishRequestedAt) }}</span>
          <span class="muted" :title="r.republishNote ?? ''">{{ r.republishNote || "—" }}</span>
          <div class="admin-actions" style="gap: 6px">
            <button
              class="btn ghost sm"
              :disabled="busy === `republish:${r.siteId}`"
              @click="approveRepublish(r)"
            >同意</button>
            <button
              class="btn danger sm"
              :disabled="busy === `republish:${r.siteId}`"
              @click="rejectRepublish(r)"
            >驳回</button>
          </div>
        </div>
        <div v-if="!republish.length" class="manage-empty">没有待审核的申请</div>
      </div>
      <PagerBar
        :busy="republishFetching"
        :page="republishPaging.page"
        :pages="republishPaging.pages"
        :total="republishPaging.total"
        @change="loadPendingRepublish"
      />
    </section>

    <!-- ==================== 用户管理 ==================== -->
    <section v-if="tab === 'users'" class="admin-section">
      <div class="section-title">
        <div>
          <span class="eyebrow">USERS · 共 {{ usersPaging.total }} 位</span>
          <h2>所有人</h2>
        </div>
        <div style="display: flex; align-items: center; gap: 14px; flex-wrap: wrap">
          <span class="muted small">每一行都能点「管理」看他的站点与会话；暂停 / 强制下线 / 重置密码同样会吊销会话并落审计。</span>
          <!-- 自助注册默认关闭：账号由管理员在这里建 -->
          <button class="btn ghost sm" @click="openUser"><Plus :size="13" /> 新建用户</button>
        </div>
      </div>
      <p class="settings-note">
        自助注册关闭时，账号只能在这里创建（密码由管理员设定，落库即哈希，之后不再显示）。
        站点上限留空就用平台默认值；勾选「管理员」会得到一个能和这里看见同样东西的账号，请谨慎。
        开关「自助注册」在<b>平台管理 → 平台设置</b>里。
      </p>
      <div class="admin-table">
        <div class="admin-row admin-head-row" :style="userCols">
          <span>用户</span><span>角色</span><span>站点（已用 / 上限）</span><span>会话</span><span>额度</span><span>状态</span><span>操作</span>
        </div>
        <div v-for="u in users" :key="u.id" class="admin-row" :style="userCols">
          <div class="admin-user"><span class="avatar avatar-sm">{{ u.nickname.slice(0, 1) }}</span><div><b>{{ u.nickname }}</b><small>{{ u.email }}</small></div></div>
          <span class="mini-tag">{{ u.role }}</span>
          <!-- 已用 / 上限成对显示：只给一个数字看不出还能不能再建站 -->
          <span class="mono">{{ u.siteCount }} / {{ u.siteLimit }}</span>
          <span class="mono">{{ u.sessionCount }}</span>
          <!--
            有效额度（窄列）：开过小灶的加一个「专属」角标 ——
            不然"谁在用平台默认值、谁被单独加过"在列表里看不出来。
          -->
          <span class="mono" :title="u.quotaLimit == null ? '跟随平台默认额度' : '专属额度'">
            {{ quotaText(u.effectiveQuotaLimit) }}<template v-if="quotaBadge(u)"> <span class="mini-tag">专属</span></template>
          </span>
          <span class="status-pill" :class="u.suspended ? 'status-failed' : 'status-running'"><i /> {{ u.suspended ? "已暂停" : "正常" }}</span>
          <div class="admin-actions" style="gap: 6px">
            <!-- 详情入口：站点 / 会话 / 对话内容 / 资料编辑都在里面 -->
            <button class="btn ghost sm" title="查看并管理这个用户" @click="openDetail(u)">管理</button>
            <!--
              列表上的三个快捷动作保留（详情面板里也有同样三个）：
              「找出这个人」和「马上踢他下线」是两种节奏，后者不该逼人先开面板。
            -->
            <button class="icon-button" title="强制下线" :disabled="busy === u.id" @click="forceLogout(u.id)"><LogOut :size="14" /></button>
            <button class="icon-button" :title="u.suspended ? '恢复账号' : '暂停账号'" :disabled="busy === u.id" @click="suspend(u)"><Ban :size="14" /></button>
            <!-- 自己那一行不给重置：会把自己也踢下线，改自己的密码走设置页 -->
            <button
              class="icon-button"
              :title="u.id === app.state.user?.id ? '改自己的密码请到设置页' : '重置密码'"
              :disabled="u.id === app.state.user?.id"
              @click="openReset(u)"
            ><KeyRound :size="14" /></button>
          </div>
        </div>
        <div v-if="!users.length" class="manage-empty">还没有用户。</div>
      </div>
      <PagerBar
        :busy="usersFetching"
        :page="usersPaging.page"
        :pages="usersPaging.pages"
        :total="usersPaging.total"
        @change="loadUsers"
      />
    </section>

    <!--
      部署记录：一个站点一行。
      部署记录不是版本库 —— 某一版的内容与回滚在站点详情的 git 时间线里
      （POST /api/sites/{id}/rollback），这里只回答"最近一次上线成没成、一共上线过几次"。
      所以这里没有 REMOVED 撤除标记、同一个站点也不会出现多行。
      站点已删除的记录后端不下发：对它没有任何可执行的动作
      （以前那种行点「下线」会走到后端然后报「找不到站点」）。
      「下线」只在站点当前是 PUBLISHED 时出现，BLOCKED / READY / DRAFT 都不显示。
    -->
    <section v-if="tab === 'platform'" class="admin-section">
      <div class="section-title">
        <div>
          <span class="eyebrow">DEPLOYMENTS · 共 {{ deployPaging.total }} 个站点</span>
          <h2>一个站点，一行。</h2>
        </div>
        <span class="muted small">每个站点一行，只记录最近一次上线结果。版本内容与回滚在站点详情的 git 时间线里。</span>
      </div>
      <div class="admin-table">
        <div class="admin-row admin-head-row" :style="deploymentCols">
          <span>站点</span><span>主人</span><span>站点状态</span><span>最新上线</span>
          <span>文件 · 体积</span><span>上线次数</span><span>最后上线时间</span><span>操作</span>
        </div>
        <div v-for="d in deployments" :key="d.siteId" class="admin-row" :style="deploymentCols">
          <div class="admin-user"><div><b>{{ d.name }}</b><small>{{ d.slug }}</small></div></div>
          <span>{{ d.ownerNickname || "—" }}</span>
          <span class="admin-site-status">
            <span class="status-pill" :class="'status-' + app.statusTone(d.siteStatus)"><i /> {{ app.statusLabel(d.siteStatus) }}</span>
            <!--
              发布漂移角标：库里 PUBLISHED，但磁盘上没有 deploy/s/<slug>/index.html。
              只标记，不给操作 —— 修不修、怎么修由管理员决定（后端也不会自动重发）。
              悬停看原因（driftReason 可能是 undefined：后端的 non_null 序列化会省掉空值）。
            -->
            <span
              v-if="d.drift"
              class="mini-tag drift-tag"
              :title="d.driftReason || '磁盘上没有发布产物（deploy/s/<slug>/index.html）'"
            >产物漂移</span>
          </span>
          <span class="mono">{{ latestDeploy(d) }}</span>
          <span class="mono">{{ deploySize(d) }}</span>
          <span class="mono">{{ d.deployCount }}</span>
          <span class="mono muted">{{ stamp(d.lastDeployedAt) }}</span>
          <div class="admin-actions">
            <button
              v-if="d.siteStatus === 'PUBLISHED'"
              class="icon-button"
              title="强制下线站点"
              :disabled="busy === d.siteId"
              @click="offline(d.siteId)"
            ><Power :size="14" /></button>
            <span v-else class="muted small">—</span>
          </div>
        </div>
        <div v-if="!deployments.length" class="manage-empty">还没有部署记录。</div>
      </div>
      <PagerBar
        :busy="deployFetching"
        :page="deployPaging.page"
        :pages="deployPaging.pages"
        :total="deployPaging.total"
        @change="loadDeployments"
      />
    </section>

    <section v-if="tab === 'platform'" class="admin-section">
      <div class="section-title">
        <div>
          <span class="eyebrow">AUDIT LOG · 共 {{ auditPaging.total }} 条</span>
          <h2>谁在什么时候，动了什么。</h2>
        </div>
        <span class="muted small">全部管理动作，按时间倒序；一页 20 条。</span>
      </div>
      <div class="admin-table">
        <div class="admin-row admin-head-row"><span>操作人</span><span>动作</span><span>类型</span><span>目标</span><span>原因</span><span>时间</span></div>
        <div v-for="a in audit" :key="a.id" class="admin-row">
          <div class="admin-user"><div><b>{{ a.actorName }}</b><small>{{ a.actorId }}</small></div></div>
          <span class="mini-tag">{{ a.action }}</span>
          <span class="mono">{{ a.targetType }}</span>
          <span class="mono">{{ a.targetLabel || a.targetId }}</span>
          <span class="muted">{{ a.reason || "—" }}</span>
          <span class="mono muted">{{ stamp(a.createdAt) }}</span>
        </div>
        <div v-if="!audit.length" class="manage-empty">还没有审计记录。</div>
      </div>
      <PagerBar
        :busy="auditFetching"
        :page="auditPaging.page"
        :pages="auditPaging.pages"
        :total="auditPaging.total"
        @change="loadAudit"
      />
    </section>

    <!--
      平台设置：全平台生效的开关与参数（`app_settings`）。
      「自助注册」有自己的开关行（它决定账号从哪来，管理员最常动它）；
      其余键只读展示 —— 它们各有各的业务入口与校验，不该由这张表随手改，
      但"平台现在是多少"必须看得见。
    -->
    <section v-if="tab === 'platform'" class="admin-section">
      <div class="section-title">
        <div>
          <span class="eyebrow">PLATFORM / SETTINGS · 共 {{ settingsRows.length }} 项</span>
          <h2>平台设置。</h2>
        </div>
        <span class="muted small">改完立刻生效，不需要重启。</span>
      </div>
      <div class="toggle-row">
        <span>
          <b>开放自助注册</b>
          <small>
            {{ registrationOpen === null
              ? "正在读取设置项…"
              : registrationOpen
                ? "当前开放：登录页会出现注册入口，任何人都能自己注册。"
                : "当前关闭：默认状态，登录页没有注册入口，账号只能由管理员在「用户管理」里创建。" }}
          </small>
        </span>
        <button
          class="switch"
          :class="{ on: registrationOpen === true }"
          :disabled="registrationSaving || registrationOpen === null"
          title="改完立刻生效：登录页的注册入口读的是同一个设置项"
          @click.prevent="toggleRegistration"
        ><i /></button>
      </div>
      <p class="settings-note">
        下面这些是全平台生效的参数，由后端在每次请求时读取（改库即生效）。
        它们各自有明确的所有者与校验，这里只做展示；要改请走对应的入口。
      </p>
      <div class="admin-table">
        <div class="admin-row admin-head-row" :style="settingCols">
          <span>键</span><span>当前值</span><span>说明</span><span>默认值</span><span>更新时间</span>
        </div>
        <div v-for="s in otherSettings" :key="s.key" class="admin-row" :style="settingCols">
          <span class="mono">{{ s.key }}</span>
          <span class="mono">{{ s.value }}</span>
          <span class="muted" :title="s.description ?? ''">{{ s.description || "—" }}</span>
          <span class="mono muted">{{ s.defaultValue ?? "—" }}</span>
          <span class="mono muted">{{ stamp(s.updatedAt) }}</span>
        </div>
        <div v-if="!otherSettings.length" class="manage-empty">没有其它可调设置项。</div>
      </div>
    </section>

    <aside class="admin-note"><AlertTriangle :size="17" /> 所有写操作（新建用户、暂停、强制下线、站点下线、目录与开关改动）都会落审计记录，包含原因与操作人。</aside>

    <!--
      用户详情面板（「管理」入口）。
      壳沿用既有的 `.modal-backdrop` / `.create-modal`，只把宽度放宽到 960px：
      里面要同时摆站点表与会话表。内容分两层 ——
        第一层：资料（昵称 / 站点上限可编辑）+ 快捷动作 + 他的站点 + 他的会话；
        第二层：点会话进来看对话内容（工具事件折叠复用 RunBlocks），可退回列表。
      「上限可编辑」是这次补的能力：原来只有建用户时能设，之后管理员改不了。
    -->
    <Teleport to="body">
      <div v-if="detail" class="modal-backdrop" @mousedown.self="closeDetail">
        <section
          class="create-modal"
          role="dialog"
          aria-modal="true"
          aria-label="用户详情"
          style="width: min(960px, 100%)"
        >
          <button class="modal-x icon-button" aria-label="关闭" @click="closeDetail"><X :size="18" /></button>
          <div class="modal-head">
            <span class="eyebrow">USER / {{ detail.role }} · {{ detail.id }}</span>
            <h2>{{ detail.nickname }}</h2>
            <p>{{ detail.email }} · 注册于 {{ stamp(detail.createdAt) }}</p>
          </div>

          <!-- 第二层：某个会话的对话内容 -->
          <div v-if="detailSession" class="modal-body">
            <div style="display: flex; align-items: center; gap: 12px; flex-wrap: wrap; margin-bottom: 14px">
              <button class="btn ghost sm" @click="closeSession"><ChevronLeft :size="13" /> 返回会话列表</button>
              <span class="muted small">
                {{ sessionTitle(detailSession) }} · {{ engineAndModel(detailSession.agentId, detailSession.modelId) }}
                · {{ detailSession.messageCount }} 条消息 · {{ detailSession.tokens }} tokens
              </span>
            </div>
            <div v-if="messagesLoading" class="page-loading"><Loader2 :size="16" class="spin" /> 正在读取会话内容…</div>
            <p v-else-if="messagesError" class="form-error">{{ messagesError }}</p>
            <div v-else style="max-height: 52vh; overflow: auto; padding-right: 6px">
              <template v-for="m in messages" :key="m.id">
                <div v-if="m.role === 'user'" class="msg-user">
                  <p>{{ m.content }}</p>
                  <span>#{{ m.seq }} · {{ stamp(m.createdAt) }}</span>
                </div>
                <div v-else class="msg-assistant">
                  <!-- 正文 Markdown + 工具事件折叠：与铸造台用的是同一个组件，样式与行为完全一致 -->
                  <RunBlocks :tools="m.events" :content="m.content" />
                  <span class="muted small" style="display: block; margin-top: 6px">{{ "#" + m.seq }} · {{ stamp(m.createdAt) }}</span>
                </div>
              </template>
              <div v-if="!messages.length" class="manage-empty">这个会话还没有消息。</div>
            </div>
          </div>

          <!-- 第一层：资料 + 站点 + 会话 -->
          <div v-else class="modal-body">
            <div style="display: flex; gap: 8px; flex-wrap: wrap; margin-bottom: 18px">
              <span class="mini-tag">{{ detail.role }}</span>
              <span class="mini-tag muted">站点 {{ detail.siteCount }} / {{ detail.siteLimit }}</span>
              <span class="mini-tag muted">会话 {{ detail.sessionCount }}</span>
              <span class="mini-tag muted">额度 {{ quotaLabelOf(detail) }}</span>
              <span class="status-pill" :class="detail.suspended ? 'status-failed' : 'status-running'"><i /> {{ detail.suspended ? "已暂停" : "正常" }}</span>
            </div>

            <div style="display: grid; grid-template-columns: 1fr 1fr; gap: 14px">
              <label class="field">
                <span>昵称</span>
                <input v-model="nicknameInput" maxlength="40" placeholder="显示名" />
              </label>
              <label class="field">
                <span>站点上限（0-1000）</span>
                <input v-model="limitInput" type="number" min="0" max="1000" step="1" :placeholder="String(detail.siteLimit)" />
                <small class="field-hint">
                  不能低于他现有的 {{ detail.siteCount }} 个站点（软删除的不算）。改完会落一条 UPDATE_USER 审计。
                </small>
              </label>
            </div>

            <!--
              token 额度：只显示「有效额度 + 来源」，改它走单独的弹窗。
              为什么不和上面的昵称/上限共用一个"保存"：
              额度是"每个平台模型一份"的上限，且有一条"不能低于已用量"的规则，
              混在一次提交里出错时很难说清是哪一项被拒了。
            -->
            <div class="setting-line" style="align-items: center">
              <span>
                额度（每个平台模型一份）
                <small class="muted" style="display: block; font-size: 10px">
                  {{ detail.quotaLimit == null
                    ? "当前跟着平台默认值走，没给他单独设过"
                    : "这是单独给他设的专属额度" }}
                  · 已用量在用量账本里单独累计，改额度不会动它
                </small>
              </span>
              <span style="display: flex; align-items: center; gap: 8px">
                <b class="mono">{{ quotaLabelOf(detail) }}</b>
                <button class="btn ghost sm" :disabled="quotaSaving" @click="openQuota">
                  <Gauge :size="13" /> 修改
                </button>
              </span>
            </div>

            <p v-if="detailError" class="form-error">{{ detailError }}</p>
            <div style="display: flex; gap: 8px; flex-wrap: wrap; margin: 2px 0 20px">
              <button class="btn primary sm" :disabled="savingDetail" @click="saveDetail">
                <Loader2 v-if="savingDetail" :size="13" class="spin" />{{ savingDetail ? "正在保存…" : "保存资料" }}
              </button>
              <button class="btn ghost sm" :disabled="busy === detail.id" @click="forceLogout(detail.id)">
                <LogOut :size="13" /> 强制下线
              </button>
              <button class="btn ghost sm" :disabled="busy === detail.id" @click="suspend(detail)">
                <Ban :size="13" /> {{ detail.suspended ? "恢复账号" : "暂停账号" }}
              </button>
              <!-- 自己不给重置：会把自己也踢下线，改自己的密码走设置页 -->
              <button
                class="btn ghost sm"
                :disabled="detail.id === app.state.user?.id"
                :title="detail.id === app.state.user?.id ? '改自己的密码请到设置页' : '重置这个用户的密码'"
                @click="openReset(detail)"
              ><KeyRound :size="13" /> 重置密码</button>
            </div>

            <p class="eyebrow">SITES · 共 {{ detailSites.length }} 个（含已删除）</p>
            <div class="admin-table" style="margin-bottom: 22px">
              <div class="admin-row admin-head-row" :style="detailSiteCols">
                <span>站点</span><span>状态</span><span>访问</span><span>版本</span><span>创建时间</span><span>操作</span>
              </div>
              <div v-for="s in detailSites" :key="s.id" class="admin-row" :style="detailSiteCols">
                <div class="admin-user">
                  <div>
                    <b>{{ s.name }}</b>
                    <small>{{ s.slug }} · {{ s.category || "未分类" }}</small>
                  </div>
                </div>
                <span>
                  <span class="status-pill" :class="'status-' + app.statusTone(s.status)"><i /> {{ app.statusLabel(s.status) }}</span>
                  <!-- 软删除的行只展示：对它下线没有任何意义 -->
                  <span v-if="s.deleted" class="mini-tag muted">已删除</span>
                </span>
                <span class="mono">{{ s.visits }}</span>
                <span class="mono">{{ s.deployVersion ? "v" + s.deployVersion : "—" }}</span>
                <span class="mono muted">{{ stamp(s.createdAt) }}</span>
                <div class="admin-actions">
                  <button
                    v-if="s.status === 'PUBLISHED' && !s.deleted"
                    class="icon-button"
                    title="强制下线这个站点"
                    :disabled="busy === s.id"
                    @click="offline(s.id)"
                  ><Power :size="14" /></button>
                  <span v-else class="muted small">—</span>
                </div>
              </div>
              <div v-if="!detailSites.length" class="manage-empty">他还没有建过站点。</div>
            </div>

            <p class="eyebrow">SESSIONS · 共 {{ detailSessions.length }} 个（最近更新的在前，最多 200 条）</p>
            <div class="admin-table">
              <div class="admin-row admin-head-row" :style="detailSessionCols">
                <span>会话</span><span>引擎 / 模型</span><span>消息</span><span>tokens</span><span>最近更新</span><span>操作</span>
              </div>
              <div v-for="s in detailSessions" :key="s.id" class="admin-row" :style="detailSessionCols">
                <div class="admin-user">
                  <div><b>{{ sessionTitle(s) }}</b><small>{{ s.id }}</small></div>
                </div>
                <span class="mono">{{ engineAndModel(s.agentId, s.modelId) }}</span>
                <span class="mono">{{ s.messageCount }}</span>
                <span class="mono">{{ s.tokens }}</span>
                <span class="mono muted">{{ stamp(s.updatedAt) }}</span>
                <div class="admin-actions">
                  <button class="btn ghost sm" title="查看对话内容" @click="openSession(s)">查看</button>
                </div>
              </div>
              <div v-if="!detailSessions.length" class="manage-empty">他还没有会话。</div>
            </div>
            <p v-if="detailLoading" class="muted small" style="margin-top: 10px">正在读取他的站点与会话…</p>
          </div>

          <div class="modal-actions" style="justify-content: flex-end; padding-top: 4px">
            <button class="btn ghost sm" @click="closeDetail">关闭</button>
          </div>
        </section>
      </div>
    </Teleport>

    <!--
      额度弹窗（用户详情里的「修改」入口）。
      两种操作写在同一个弹窗里，因为它们改的是同一个数字：
        「设置为」= 绝对值（留空 = 恢复跟随平台默认值）
        「增加」  = 在当前有效额度上加 N（管理员最常用；不需要先查他现在是多少）
      分成两个弹窗反而要多一次"我该点哪个"的判断。
    -->
    <Teleport to="body">
      <div v-if="quotaOpen && detail" class="modal-backdrop" @mousedown.self="closeQuota">
        <section
          class="create-modal"
          role="dialog"
          aria-modal="true"
          aria-label="修改 token 额度"
          style="width: min(560px, 100%)"
        >
          <button class="modal-x icon-button" aria-label="关闭" @click="closeQuota"><X :size="18" /></button>
          <div class="modal-head">
            <span class="eyebrow">QUOTA / {{ detail.id }}</span>
            <h2>{{ detail.nickname }} 的额度</h2>
            <p>
              当前有效额度 <b>{{ quotaLabelOf(detail) }}</b>。额度是<b>上限</b>而不是余额：
              已用量在用量账本里单独累计（只追加），改额度不会清空消耗记录，也推得出剩余。
            </p>
          </div>
          <div class="modal-body">
            <div class="chip-row" style="margin-bottom: 14px">
              <button class="chip" :class="{ active: quotaMode === 'set' }" @click="switchQuotaMode('set')">设置为</button>
              <button class="chip" :class="{ active: quotaMode === 'grant' }" @click="switchQuotaMode('grant')">增加</button>
            </div>

            <label class="field">
              <span>
                {{ quotaMode === "set" ? "额度（token 数）" : "要加多少（token 数）" }}
              </span>
              <input
                v-model="quotaInput"
                type="number"
                min="0"
                step="1"
                :placeholder="quotaMode === 'set' ? '例如 2000000 · 留空 = 恢复平台默认值' : '例如 500000'"
              />
              <small v-if="quotaMode === 'set'" class="field-hint">
                0 - 100,000,000；<b>留空表示恢复平台默认值</b>，并且不能低于他已经在平台模型上用掉的 token。
              </small>
              <small v-else class="field-hint">{{ grantPreview }}</small>
            </label>

            <!-- 快捷按钮：管理员最常说"再加 50 万"，不该逼他数 0 -->
            <div v-if="quotaMode === 'grant'" class="chip-row" style="margin-bottom: 12px">
              <button
                v-for="preset in GRANT_PRESETS"
                :key="preset"
                class="chip"
                @click="quotaInput = String(preset)"
              >{{ presetLabel(preset) }}</button>
            </div>

            <label v-if="quotaMode === 'grant'" class="field">
              <span>说明（可选，只写进审计）</span>
              <input v-model="quotaReason" maxlength="200" placeholder="例如：活动补偿" />
            </label>

            <p v-if="quotaError" class="form-error">{{ quotaError }}</p>
            <div class="modal-actions" style="justify-content: flex-end">
              <button class="btn ghost sm" :disabled="quotaSaving" @click="closeQuota">取消</button>
              <button class="btn primary sm" :disabled="quotaSaving" @click="saveQuota">
                <Loader2 v-if="quotaSaving" :size="13" class="spin" />
                {{ quotaSaving ? "正在保存…" : quotaMode === "set" ? "保存额度" : "加额度" }}
              </button>
            </div>
          </div>
        </section>
      </div>
    </Teleport>


    <Teleport to="body">
      <div v-if="engineOpen" class="modal-backdrop" @mousedown.self="engineOpen = false">
        <section class="create-modal" role="dialog" aria-modal="true" aria-label="编辑引擎">
          <button class="modal-x icon-button" aria-label="关闭" @click="engineOpen = false"><X :size="18" /></button>
          <div class="modal-head">
            <span class="eyebrow">{{ engineEditing ? "EDIT ENGINE" : "NEW ENGINE" }}</span>
            <h2>{{ engineEditing ? engineEditing.name : "新建引擎" }}</h2>
            <p>引擎声明支持的协议，能驱动的模型由后端按协议交集推导。id 为 {{ engineEditing?.id ?? "由后端生成" }}。</p>
          </div>
          <div class="modal-body">
            <label class="field">
              <span>名称</span>
              <input v-model="engineForm.name" maxlength="40" placeholder="例如：DSH" />
            </label>
            <label class="field">
              <span>厂商</span>
              <input v-model="engineForm.vendor" maxlength="60" placeholder="例如：DeepSeek Harness" />
            </label>
            <label class="field">
              <span>版本</span>
              <input v-model="engineForm.version" maxlength="20" placeholder="例如：1.0" />
            </label>
            <label class="field">
              <span>描述</span>
              <textarea v-model="engineForm.description" rows="3" maxlength="300" placeholder="一句话说清它擅长什么。" />
            </label>
            <label class="field">
              <span>强调色</span>
              <input v-model="engineForm.accent" type="color" />
            </label>
            <div class="field">
              <span>支持的协议（至少选一个）</span>
              <div class="chip-row">
                <button
                  v-for="p in protocolOptions"
                  :key="p.id"
                  class="chip"
                  :class="{ active: engineForm.protocols.includes(p.id) }"
                  @click="toggleProtocol(p.id)"
                >{{ p.displayName }}</button>
                <span v-if="!protocolOptions.length" class="muted small">正在读取协议…</span>
              </div>
            </div>
            <div class="field">
              <span>执行方式</span>
              <div class="chip-row">
                <button
                  class="chip"
                  :class="{ active: engineForm.kind === 'llm' }"
                  @click="engineForm.kind = 'llm'"
                >自研 Loop</button>
                <button
                  class="chip"
                  :class="{ active: engineForm.kind === 'cli' }"
                  @click="engineForm.kind = 'cli'"
                >Harness</button>
              </div>
              <small class="muted">
                {{ engineForm.kind === "cli"
                  ? "平台会起一个外部进程，由它自己读写站点目录（需要在这台服务器上装好）。"
                  : "平台自己拼提示词、直接调用模型 HTTP API，并跑一个自研工具循环（只有文件读写，不能执行命令），不需要在服务器上装任何东西。" }}
              </small>
            </div>
            <label v-if="engineForm.kind === 'cli'" class="field">
              <span>harness 启动命令</span>
              <input
                v-model="engineForm.command"
                maxlength="500"
                spellcheck="false"
                placeholder="例如：dsh --profile headless"
              />
              <small class="muted">
                命令直接交给进程执行，<b>不</b>经过 shell —— 不要写 <code>;</code> <code>|</code> <code>&amp;&amp;</code>。
                用户提示词默认从 stdin 传入；命令里写 <code>{prompt}</code> 则作为单个参数传入
                （仅限可直接执行的程序，<code>.cmd</code> / <code>cmd.exe</code> 不行）。
              </small>
              <small v-if="engineEditing && !engineEditing.available" class="muted">
                当前状态：<b>未安装</b> —— 这台服务器上解析不到这条命令，用户暂时用不了这个引擎。
              </small>
            </label>
            <label class="field">
              <span>能力（逗号分隔）</span>
              <input v-model="engineForm.capabilities" maxlength="200" placeholder="例如：long_task, tools, vision" />
            </label>
            <label class="toggle-row">
              <span><b>启用</b><small>停用后不会出现在造站弹窗与 Agent 工坊</small></span>
              <button class="switch" :class="{ on: engineForm.enabled }" @click.prevent="engineForm.enabled = !engineForm.enabled"><i /></button>
            </label>
          </div>
          <div class="modal-actions">
            <button class="btn primary sm" :disabled="engineSaving || !engineForm.name.trim()" @click="saveEngine">
              <Loader2 v-if="engineSaving" :size="13" class="spin" />{{ engineSaving ? "正在保存…" : "保存引擎" }}
            </button>
            <button class="btn ghost sm" :disabled="engineSaving" @click="engineOpen = false">取消</button>
          </div>
        </section>
      </div>
    </Teleport>

    <Teleport to="body">
      <div v-if="modelOpen" class="modal-backdrop" @mousedown.self="modelOpen = false">
        <section class="create-modal" role="dialog" aria-modal="true" aria-label="编辑平台模型">
          <button class="modal-x icon-button" aria-label="关闭" @click="modelOpen = false"><X :size="18" /></button>
          <div class="modal-head">
            <span class="eyebrow">{{ modelEditing ? "EDIT PLATFORM MODEL" : "NEW PLATFORM MODEL" }}</span>
            <h2>{{ modelEditing ? modelEditing.name : "新建平台模型" }}</h2>
            <!-- 说清因果：在这里建的是"平台出的模型"，不是"给你的账号加一个模型" -->
            <p>
              {{ modelEditing
                ? "这是平台模型：所有用户共享，id 只读（它被会话引用着，改 id 等于换一个模型）。"
                : "在这里建的是平台模型 —— 所有用户共享、消耗平台的免费额度、Key 由平台出。id 是站内标识，创建后不可修改；发给厂商的模型名在下面单独填。" }}
            </p>
          </div>
          <div class="modal-body">
            <label class="field">
              <span>ID（站内标识）</span>
              <input v-model="modelForm.id" :readonly="!!modelEditing" maxlength="60" placeholder="例如：deepseek-flash" />
              <small class="field-hint">只在本站内部用来标识这一行，<b>不是</b>发给厂商的模型名。</small>
            </label>
            <label class="field">
              <span>名称</span>
              <input v-model="modelForm.name" maxlength="60" placeholder="例如：DeepSeek Flash" />
            </label>
            <label class="field">
              <span>模型名（上游）· 必填</span>
              <input v-model="modelForm.upstreamModel" maxlength="120" spellcheck="false" autocomplete="off" placeholder="deepseek-chat" />
              <small class="field-hint">发给模型厂商的 model 参数，必须和厂商文档一致。留空则用上面的 ID —— 但那个 ID 是按名字自动生成的，厂商不认识它。</small>
            </label>
            <label class="field">
              <span>供应商（可留空）</span>
              <input v-model="modelForm.provider" list="admin-provider-options" maxlength="40" placeholder="例如：DEEPSEEK" />
              <datalist id="admin-provider-options">
                <option v-for="p in providerOptions" :key="p" :value="p">{{ p }}</option>
              </datalist>
            </label>
            <div class="field">
              <span>协议（至少选一个）</span>
              <div class="chip-row">
                <button
                  v-for="p in protocolOptions"
                  :key="p.id"
                  class="chip"
                  :class="{ active: modelForm.protocols.includes(p.id) }"
                  @click="toggleModelProtocol(p.id)"
                >{{ p.displayName }}</button>
                <span v-if="!protocolOptions.length" class="muted small">正在读取协议…</span>
              </div>
            </div>
            <label class="field">
              <span>Base URL（可留空，留空则用后端全局配置）</span>
              <input v-model="modelForm.baseUrl" spellcheck="false" autocomplete="off" placeholder="接口地址，通常形如 https://&lt;host&gt;/v1" />
            </label>
            <label class="field">
              <span>API Key（只写，不回显）</span>
              <input
                v-model="modelForm.apiKey"
                type="password"
                autocomplete="off"
                spellcheck="false"
                :placeholder="modelEditing ? '留空表示不修改' : '留空表示用后端全局配置'"
              />
            </label>
            <label class="field">
              <span>上下文窗口（token 数，可留空）</span>
              <input v-model="modelForm.contextWindow" type="number" min="1" step="1" placeholder="例如：128000" />
            </label>
            <label class="field">
              <span>最大输出 token（可留空）</span>
              <input v-model="modelForm.maxOutputTokens" type="number" min="1" step="1" :placeholder="modelEditing ? '留空则清空（用后端全局配置）' : '留空则用后端全局配置'" />
            </label>
            <label class="field">
              <span>备注</span>
              <input v-model="modelForm.note" maxlength="200" placeholder="例如：响应快，适合日常改版" />
            </label>
            <label class="toggle-row">
              <span><b>支持识图</b><small>勾选后会话里可以上传参考图</small></span>
              <button class="switch" :class="{ on: modelForm.supportsVision }" @click.prevent="modelForm.supportsVision = !modelForm.supportsVision"><i /></button>
            </label>
            <label class="toggle-row">
              <span><b>启用</b><small>停用后不会出现在模型目录</small></span>
              <button class="switch" :class="{ on: modelForm.enabled }" @click.prevent="modelForm.enabled = !modelForm.enabled"><i /></button>
            </label>
          </div>
          <div class="modal-actions">
            <button class="btn primary sm" :disabled="modelSaving || !modelForm.name.trim()" @click="saveModel">
              <Loader2 v-if="modelSaving" :size="13" class="spin" />{{ modelSaving
                ? "正在保存…"
                : modelEditing ? "保存平台模型" : "创建平台模型" }}
            </button>
            <button class="btn ghost sm" :disabled="modelSaving" @click="modelOpen = false">取消</button>
          </div>
        </section>
      </div>
    </Teleport>

    <!--
      新建用户：自助注册关闭（registration.enabled=false，默认）时的唯一开户入口。
      密码是"只写"字段 —— 建完就没了，后端只存 BCrypt 哈希，任何接口都不会回显。
    -->
    <Teleport to="body">
      <div v-if="userOpen" class="modal-backdrop" @mousedown.self="userOpen = false">
        <section class="create-modal" role="dialog" aria-modal="true" aria-label="新建用户">
          <button class="modal-x icon-button" aria-label="关闭" @click="userOpen = false"><X :size="18" /></button>
          <div class="modal-head">
            <span class="eyebrow">NEW USER</span>
            <h2>新建用户</h2>
            <p>账号由管理员创建，密码至少 10 位。建好后把邮箱与密码线下交给本人，让他自己在设置里改。</p>
          </div>
          <div class="modal-body">
            <label class="field">
              <span>邮箱（登录名）</span>
              <input v-model="userForm.email" type="email" autocomplete="off" maxlength="120" placeholder="例如：lin@loom.local" />
            </label>
            <label class="field">
              <span>昵称</span>
              <input v-model="userForm.nickname" maxlength="40" placeholder="例如：林知夏" />
            </label>
            <label class="field">
              <span>密码（10-100 位，创建后不再显示）</span>
              <input v-model="userForm.password" type="password" autocomplete="new-password" minlength="10" maxlength="100" placeholder="至少 10 位" />
            </label>
            <label class="field">
              <span>站点上限（留空则用平台默认值）</span>
              <input v-model="userForm.siteLimit" type="number" min="0" step="1" placeholder="留空 = 用 default-site-limit" />
            </label>
            <label class="toggle-row">
              <span><b>管理员</b><small>能看到并操作这个管理台的全部内容；默认是普通用户</small></span>
              <button class="switch" :class="{ on: userForm.admin }" @click.prevent="userForm.admin = !userForm.admin"><i /></button>
            </label>
          </div>
          <div class="modal-actions">
            <button class="btn primary sm" :disabled="userSaving || !userForm.email.trim() || !userForm.nickname.trim()" @click="saveUser">
              <Loader2 v-if="userSaving" :size="13" class="spin" />{{ userSaving ? "正在创建…" : "创建用户" }}
            </button>
            <button class="btn ghost sm" :disabled="userSaving" @click="userOpen = false">取消</button>
          </div>
        </section>
      </div>
    </Teleport>

    <!--
      重置密码：管理员替别人换一个新密码（对方忘了密码、平台又没有自助找回时的唯一出路）。
      输入框是 type=password，且刻意不用 window.prompt —— 那个会把明文回显在屏幕上。
      提交后后端递增 sessionVersion，对方所有会话立刻失效；审计里只写「管理员重置了密码」。
    -->
    <Teleport to="body">
      <div v-if="resetTarget" class="modal-backdrop" @mousedown.self="closeReset">
        <section class="create-modal" role="dialog" aria-modal="true" aria-label="重置密码">
          <button class="modal-x icon-button" aria-label="关闭" @click="closeReset"><X :size="18" /></button>
          <div class="modal-head">
            <span class="eyebrow">RESET PASSWORD</span>
            <h2>重置「{{ resetTarget.nickname }}」的密码</h2>
            <p>
              {{ resetTarget.email }} 现有的登录会立刻失效，他需要用这个新密码重新登录。
              密码不会回显，也不会写进审计：换完把它线下交给本人，让他登录后自己再改一次。
            </p>
          </div>
          <div class="modal-body">
            <label class="field">
              <span>新密码（10-100 位，提交后不再显示）</span>
              <input
                v-model="resetSecret"
                type="password"
                autocomplete="new-password"
                minlength="10"
                maxlength="100"
                placeholder="至少 10 位"
              />
            </label>
            <p v-if="resetError" class="form-error">{{ resetError }}</p>
          </div>
          <div class="modal-actions">
            <button class="btn primary sm" :disabled="resetSaving || resetSecret.length < 10" @click="saveResetPassword">
              <Loader2 v-if="resetSaving" :size="13" class="spin" />{{ resetSaving ? "正在重置…" : "重置密码" }}
            </button>
            <button class="btn ghost sm" :disabled="resetSaving" @click="closeReset">取消</button>
          </div>
        </section>
      </div>
    </Teleport>

    <Teleport to="body">
      <div v-if="pendingDelete" class="modal-backdrop" @mousedown.self="pendingDelete = null">
        <div class="confirm-modal">
          <button class="modal-x icon-button" aria-label="关闭" @click="pendingDelete = null"><X :size="18" /></button>
          <span class="danger-icon"><AlertTriangle :size="22" /></span>
          <h2>删除「{{ pendingDelete.label }}」？</h2>
          <p v-if="pendingDelete.references != null">
            它被 {{ pendingDelete.references }} 个会话引用，直接删除会让那些会话失去可用的
            {{ pendingDelete.kind === "engine" ? "引擎" : "模型" }}。确认后会强制删除。
          </p>
          <p v-else>{{ pendingDelete.message }}</p>
          <div class="confirm-actions">
            <button class="btn ghost" :disabled="deleting" @click="pendingDelete = null">取消</button>
            <button class="btn danger" :disabled="deleting" @click="confirmForceDelete">强制删除</button>
          </div>
        </div>
      </div>
    </Teleport>
  </div>
</template>
