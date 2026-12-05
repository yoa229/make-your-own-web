<script setup lang="ts">
import { computed, onMounted, reactive, ref } from "vue";
import {
  Users, Globe2, MessageSquare, ShieldAlert, LogOut, Ban, Power, AlertTriangle, Boxes,
  Pencil, Plus, Trash2, X, Loader2
} from "lucide-vue-next";
import { app } from "@/stores/app";
import { api, ApiError } from "@/lib/api";
import { adoptPage, pageQuery, pagingState, reloadPage } from "@/lib/paging";
import PagerBar from "@/components/PagerBar.vue";
import type {
  AdminCatalog, AdminOverview, AdminUser, Agent, AgentInput, AuditEntry, DeploymentEntry,
  Model, ModelInput, PageResult, PendingRepublish, ProtocolDetail
} from "@/types";

/*
 * 四张表（用户 / 审计 / 部署 / 待审核申请）各自一份分页状态。
 *
 * <p>刻意<b>不共用</b>同一个 `page`：翻审计日志不该把用户表也翻过去，
 * 而且它们的页大小也不一样（管理台表格行高较大，默认 10；审计一行只占一条，
 * 用 20）。分页状态、请求、翻页条都是同一套写法，见 `@/lib/paging`。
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

async function load() {
  loading.value = true;
  try {
    await loadOverview();
    await Promise.all([
      loadUsers(), loadAudit(), loadDeployments(), loadCatalog(), loadPendingRepublish()
    ]);
  } finally {
    loading.value = false;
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

onMounted(load);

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
  } catch (e) {
    app.notify(e instanceof ApiError ? e.message : "操作失败", "error");
  } finally { busy.value = ""; }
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
const engineEditing = ref<Agent | null>(null);
const engineForm = reactive({
  name: "",
  vendor: "",
  version: "",
  description: "",
  accent: DEFAULT_ACCENT,
  protocols: [] as string[],
  capabilities: "",
  enabled: true
});

function openEngine(agent: Agent | null) {
  engineEditing.value = agent;
  engineForm.name = agent?.name ?? "";
  engineForm.vendor = agent?.vendor ?? "";
  engineForm.version = agent?.version ?? "";
  engineForm.description = agent?.description ?? "";
  engineForm.accent = agent?.accent || DEFAULT_ACCENT;
  engineForm.protocols = [...(agent?.protocols ?? [])];
  engineForm.capabilities = (agent?.capabilities ?? []).join(", ");
  engineForm.enabled = agent?.enabled ?? true;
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
  const body: AgentInput = {
    name: engineForm.name.trim(),
    vendor: engineForm.vendor.trim(),
    version: engineForm.version.trim(),
    description: engineForm.description.trim(),
    accent: engineForm.accent,
    protocols: [...engineForm.protocols],
    capabilities: splitTags(engineForm.capabilities),
    enabled: engineForm.enabled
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
    app.notify("新建模型需要填 id。", "error");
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
      app.notify("模型已更新。", "success");
    } else {
      await api("/api/admin/catalog/models", {
        method: "POST",
        body: JSON.stringify({ ...body, id: modelForm.id.trim() })
      });
      app.notify("模型已创建。", "success");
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
    app.notify(model.enabled ? "模型已停用。" : "模型已启用。", "success");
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

    <div v-if="data" class="admin-stats">
      <div><Users :size="16" /><b>{{ data.users }}</b><span>用户</span></div>
      <div><Globe2 :size="16" /><b>{{ data.sites }}</b><span>站点</span></div>
      <div><MessageSquare :size="16" /><b>{{ data.sessions }}</b><span>会话</span></div>
      <div><ShieldAlert :size="16" /><b>{{ data.publicSites }}</b><span>公开站点</span></div>
      <div><Boxes :size="16" /><b>{{ data.deployments }}</b><span>部署站点</span></div>
    </div>

    <section class="admin-section">
      <div class="section-title">
        <div><span class="eyebrow">CATALOG / ENGINES · 共 {{ engines.length }} 个（含停用）</span><h2>引擎。</h2></div>
        <button class="btn ghost sm" @click="openEngine(null)"><Plus :size="13" /> 新建引擎</button>
      </div>
      <p class="settings-note">
        引擎只声明支持的协议（{{ protocolOptions.map((p) => p.displayName).join(" / ") || "—" }}），能驱动哪些模型由后端按协议交集推导，不需要白名单。
        停用后不会出现在造站弹窗与 Agent 工坊。
      </p>
      <div class="admin-table">
        <div class="admin-row admin-head-row"><span>引擎</span><span>协议</span><span>能力</span><span>模型</span><span>状态</span><span>操作</span></div>
        <div v-for="e in engines" :key="e.id" class="admin-row">
          <div class="admin-user">
            <span class="avatar avatar-sm" :style="{ background: e.accent }">{{ e.name.slice(0, 1) }}</span>
            <div><b>{{ e.name }}</b><small>{{ e.id }} · {{ e.vendor }} · v{{ e.version }}</small></div>
          </div>
          <span class="mono">{{ e.protocols.map((p) => app.protocolName(p)).join(" / ") || "—" }}</span>
          <span class="muted">{{ e.capabilities.join(" · ") || "—" }}</span>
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

    <section class="admin-section">
      <div class="section-title">
        <div><span class="eyebrow">CATALOG / MODELS · 共 {{ catalogModels.length }} 个（含停用）</span><h2>模型。</h2></div>
        <button class="btn ghost sm" @click="openModel(null)"><Plus :size="13" /> 新建模型</button>
      </div>
      <p class="settings-note">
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
                {{ m.id }} · 输出 {{ m.maxOutputTokens ?? "未填写" }} · Key {{ m.hasApiKey ? "已配置" : "未配置" }}<template v-if="m.supportsVision"> · 识图</template>
                <template v-if="m.category === 'user'"> · 用户自建</template>
              </small>
            </div>
          </div>
          <span>{{ m.provider ?? "—" }}</span>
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
        <div v-if="!catalogModels.length" class="manage-empty">目录里还没有模型。</div>
      </div>
    </section>

    <!--
      待审核的重新上线申请。
      被下线的站点产物可能已被撤除，作者点「发布」只会拿到「站点还没有产物」，
      所以恢复的路是：作者写说明申请 → 管理员在这里同意或驳回。
      同意会重新发布并清空下线字段；驳回保持 BLOCKED，理由写进审计。
    -->
    <section class="admin-section">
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

    <section class="admin-section">
      <div class="section-title">
        <div>
          <span class="eyebrow">USERS · 共 {{ usersPaging.total }} 位</span>
          <h2>所有人</h2>
        </div>
        <span class="muted small">强制下线会吊销登录会话；暂停会阻止新的运行。今天有 {{ data?.activeToday ?? 0 }} 位活跃用户。</span>
      </div>
      <div class="admin-table">
        <div class="admin-row admin-head-row"><span>用户</span><span>角色</span><span>站点</span><span>会话</span><span>状态</span><span>操作</span></div>
        <div v-for="u in users" :key="u.id" class="admin-row">
          <div class="admin-user"><span class="avatar avatar-sm">{{ u.nickname.slice(0, 1) }}</span><div><b>{{ u.nickname }}</b><small>{{ u.email }}</small></div></div>
          <span class="mini-tag">{{ u.role }}</span>
          <span class="mono">{{ u.siteCount }}</span>
          <span class="mono">{{ u.sessionCount }}</span>
          <span class="status-pill" :class="u.suspended ? 'status-failed' : 'status-running'"><i /> {{ u.suspended ? "已暂停" : "正常" }}</span>
          <div class="admin-actions">
            <button class="icon-button" title="强制下线" :disabled="busy === u.id" @click="forceLogout(u.id)"><LogOut :size="14" /></button>
            <button class="icon-button" :title="u.suspended ? '恢复账号' : '暂停账号'" :disabled="busy === u.id" @click="suspend(u)"><Ban :size="14" /></button>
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
    <section class="admin-section">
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
          <span class="status-pill" :class="'status-' + app.statusTone(d.siteStatus)"><i /> {{ app.statusLabel(d.siteStatus) }}</span>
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

    <section class="admin-section">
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

    <aside class="admin-note"><AlertTriangle :size="17" /> 所有写操作（暂停、强制下线、站点下线、目录改动）都会落审计记录，包含原因与操作人。</aside>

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
        <section class="create-modal" role="dialog" aria-modal="true" aria-label="编辑模型">
          <button class="modal-x icon-button" aria-label="关闭" @click="modelOpen = false"><X :size="18" /></button>
          <div class="modal-head">
            <span class="eyebrow">{{ modelEditing ? "EDIT MODEL" : "NEW MODEL" }}</span>
            <h2>{{ modelEditing ? modelEditing.name : "新建模型" }}</h2>
            <p>{{ modelEditing ? "id 只读：它被会话引用着，改 id 等于换一个模型。" : "id 是调用供应商时用的模型名，创建后不可修改。" }}</p>
          </div>
          <div class="modal-body">
            <label class="field">
              <span>ID</span>
              <input v-model="modelForm.id" :readonly="!!modelEditing" maxlength="60" placeholder="例如：deepseek-flash" />
            </label>
            <label class="field">
              <span>名称</span>
              <input v-model="modelForm.name" maxlength="60" placeholder="例如：DeepSeek Flash" />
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
              <Loader2 v-if="modelSaving" :size="13" class="spin" />{{ modelSaving ? "正在保存…" : "保存模型" }}
            </button>
            <button class="btn ghost sm" :disabled="modelSaving" @click="modelOpen = false">取消</button>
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
