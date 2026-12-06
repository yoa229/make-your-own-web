<script setup lang="ts">
import { computed, onMounted, reactive, ref, watch } from "vue";
import {
  Mail, ShieldCheck, Sparkles, LogOut, X, Cpu, Lock, Trash2, Loader2,
  Plus, Pencil, AlertTriangle, RefreshCw, Gauge, UserRound, Check
} from "lucide-vue-next";
import { app } from "@/stores/app";
import { api, ApiError } from "@/lib/api";
import type { Model, ModelUsage, UserModelCreate, UserModelUpdate } from "@/types";

const quota = computed(() => app.quota.value);
const pct = computed(() => app.quotaPercent.value);
/**
 * 可选模型数：直接数 `GET /api/users/me/usage` 的行数 ——
 * 那个接口本来就是「当前用户能看到的每一个模型」一条，
 * 所以设置页不必为了一个数字再去拉 `/api/models`。还没拉到就是 `null`（显示「—」）。
 */
const modelCount = computed(() => (app.state.usageLoaded ? app.usage.value.length : null));
const reduced = ref(false);

/* ------------------------------------------------------------------ 个人资料 */

/**
 * 「个人资料」：只有<b>昵称</b>能改，其余是只读。
 *
 * <p>为什么只给昵称：邮箱是登录凭据、角色/站点上限/token 额度/封禁状态都是
 * 管理员权限。后端 `PATCH /api/users/me` 的请求体里也只有 `nickname`，
 * 多传的键会被忽略 —— 所以这里<b>不提供</b>任何别的输入框，不给用户一个
 * "填了也没用"的期望。
 *
 * <p>保存成功后必须同步 store（`app.updateProfile` 会做）：侧栏/顶栏读的是
 * `app.state.user`，不同步就会出现"这页改了、侧栏还是旧名字"。
 */
const profile = reactive({ nickname: "" });
const profileSaving = ref(false);
const profileError = ref("");

/** 昵称有没有真的改动（没改就让保存按钮保持禁用，省一次注定无意义的请求） */
const nicknameChanged = computed(() => {
  const trimmed = profile.nickname.trim();
  return trimmed.length > 0 && trimmed !== (app.state.user?.nickname ?? "");
});

function resetProfileForm() {
  profile.nickname = app.state.user?.nickname ?? "";
  profileError.value = "";
}

async function saveProfile() {
  if (profileSaving.value) return;
  const nickname = profile.nickname.trim();
  if (!nickname) {
    profileError.value = "昵称不能为空。";
    return;
  }
  if (nickname.length > 40) {
    profileError.value = "昵称最长 40 字。";
    return;
  }
  profileSaving.value = true;
  profileError.value = "";
  try {
    const updated = await app.updateProfile(nickname);
    profile.nickname = updated.nickname;
    app.notify("昵称已更新。", "success");
  } catch (e) {
    // 后端文案（「昵称不能为空」「昵称最长 40 字」）比前端措辞更准，原样显示
    profileError.value = e instanceof ApiError ? e.message : "保存失败，请稍后再试";
  } finally {
    profileSaving.value = false;
  }
}

/** 注册时间：ISO → 本地日期。没有这个字段（老响应）时显示「—」，不编一个时间 */
function joinedAt(): string {
  const raw = app.state.user?.createdAt;
  if (!raw) return "—";
  const date = new Date(raw);
  if (Number.isNaN(date.getTime())) return "—";
  return date.toLocaleDateString("zh-CN", { year: "numeric", month: "2-digit", day: "2-digit" });
}

/** 角色文案：全站只有「管理员 / 普通用户」两个词，不另造说法 */
function roleLabel(): string {
  return app.state.user?.role === "ADMIN" ? "管理员" : "普通用户";
}

/* ------------------------------------------------------------------ token 额度 */

/**
 * 每个模型的 token 额度（`GET /api/users/me/usage`）。
 *
 * <p>来源只有后端：没拉到就什么都不显示，不编一个"剩余很多"出来。
 *
 * <p>★ <b>分块只看 `category`</b>：`system` = 平台模型（平台提供，所有用户共享），
 * `user` = 我的模型（我在这一页自己加的）。
 * `unlimited` <b>不参与分块</b>，它只决定"画不画进度条 / 拦不拦" ——
 * 平台模型的 Key 恰好由管理员出的时候（`model_owner`）同样是 `unlimited=true`，
 * 但它是平台模型，额度照样要显示出来。
 */
const usage = computed(() => app.usage.value);
const usageLoading = ref(false);

/** 平台模型（平台提供）：只读，显示平台额度 */
const platformUsage = computed(() => usage.value.filter((u) => u.category === "system"));

/**
 * 已用百分比；额度为 0 / 没有额度（平台把额度关了）时不画进度。
 *
 * <p>`quotaTokens` 可能是 `null`（后端只在"有额度"时回填），所以先判空再算。
 */
function usagePercent(u: ModelUsage): number {
  if (!u.quotaTokens || u.quotaTokens <= 0) return 0;
  return Math.min(100, Math.max(0, Math.round((u.tokensUsed / u.quotaTokens) * 100)));
}

/** 有具体额度数字可显示（平台模型且额度没被关掉） */
function hasQuota(u: ModelUsage): boolean {
  return u.quotaTokens != null && u.remainingTokens != null;
}

/**
 * 额度那一行的文字：`专属额度 1,000,000 · 已用 X · 剩余 Y`。
 *
 * <p>前缀取后端的 `quotaSource`：`user` = 管理员给<b>你</b>单独设的额度
 * （说「专属额度」），`global` = 全平台默认值（说「平台默认额度」）。
 * 前端<b>不要</b>自己猜（例如"和 500000 相等就是默认"）：
 * 管理员把默认值改过之后那种推断就会说谎。
 *
 * <p>格式化成字符串而不是在模板里做 `quotaTokens!.toLocaleString()`：
 * 这两个字段是可空的（`null` = 平台没设额度），模板里做非空断言
 * 在 `vue-tsc` 下是多余又脆弱的写法，写到函数里一眼能看出空值怎么处理。
 */
function quotaLine(u: ModelUsage): string {
  const quota = u.quotaTokens ?? 0;
  const remaining = u.remainingTokens ?? 0;
  const source = u.quotaSource === "user" ? "专属额度" : "平台额度";
  return `${source} ${quota.toLocaleString()} · 已用 ${u.tokensUsed.toLocaleString()}`
    + ` · 剩余 ${remaining.toLocaleString()}`;
}

/** 我的模型已用的 token（来自 usage 视图；没有这一行说明还没用过） */
function usedText(model: Model): string {
  const row = usage.value.find((u) => u.modelId === model.id);
  return row ? ` · 已用 ${row.tokensUsed.toLocaleString()} tokens` : "";
}

/**
 * 平台模型那一行的归属说明。
 *
 * <p>三种情况说清三件不同的事，不都写成"不限额"：
 * <ul>
 *   <li>{@code model_owner} → 这个平台模型的 Key 是<b>管理员自己出的</b>；
 *       说「你是它的维护者，自己使用不限额」——"维护者"是角色，"不限额"只针对
 *       他个人，两者分开说，不然整块看起来像私产（这就是用户被误导的地方）；</li>
 *   <li>{@code byok} → 平台把额度关了（运维开关）；</li>
 *   <li>其余 → 正常消耗平台免费额度。</li>
 * </ul>
 */
function platformQuotaNote(u: ModelUsage): string {
  if (u.unlimitedReason === "model_owner") {
    return "平台模型 · 你是它的维护者，自己使用不限额";
  }
  if (u.unlimited) {
    return "平台模型 · 平台未启用额度限制";
  }
  return "平台模型 · 消耗平台免费额度";
}

/**
 * 不限额时的灰字说明 —— <b>用它替掉进度条</b>（不限额还画一条满条只会更糊涂）。
 *
 * <p>这里只说"为什么不画条"，归属与"你是维护者"已经写在上一行
 * {@link platformQuotaNote} 里了，不重复。
 *
 * <p>只处理平台模型这一侧：`user_model` 那类压根不会出现在这个块里（按 `category` 分块）。
 */
function unlimitedNote(u: ModelUsage): string {
  if (u.unlimitedReason === "model_owner") {
    return "不限额，所以这里不画进度条";
  }
  return "平台未启用额度限制";
}

/**
 * 平台模型没配 Key：现在<b>跑不了</b>（一跑就报 60001）。
 *
 * <p>Key 属于平台侧，普通用户改不了 —— 所以这里不引导他去填，而是说清"找谁"。
 * 管理员看到这句就知道该干什么：管理台 → 模型 → 填 Key，或者部署时给
 * {@code LOOM_PLATFORM_API_KEY}。
 */
function platformKeyMissing(u: ModelUsage): boolean {
  return !u.hasApiKey;
}

async function refreshUsage(force = false) {
  usageLoading.value = true;
  try {
    await app.loadUsage(force);
  } finally {
    usageLoading.value = false;
  }
}

/**
 * 一个模型实际发给厂商的 `model` 参数：填了上游模型名就用它，没填回退到站内标识。
 *
 * <p>列表里两者都显示，排错时一眼看得出"界面上的这个名字，实际发的是哪个 model"。
 */
function upstreamOf(model: Pick<Model, "id" | "upstreamModel">): string {
  return model.upstreamModel?.trim() || model.id;
}

/** 协议选项：取值与展示名都来自静态元数据（`/api/meta`），不随目录再下一份 */
const protocolOptions = computed(() => app.protocolDetails.value);
const protocolIds = computed(() => app.protocols.value);

/* ------------------------------------------------------------------ 我的模型 */

/**
 * 「我的模型」= 当前用户自己添加的模型（`/api/users/me/models`）。
 *
 * <p>平台模型不在这里管理：它们由管理员配在目录里，用户直接用。
 * 一个模型 = 协议 + Base URL + Key，跟具体是哪家供应商无关，所以不再有「按供应商配 Key」。
 */
const models = ref<Model[]>([]);
const modelsLoading = ref(false);
const formOpen = ref(false);
const saving = ref(false);
const editing = ref<Model | null>(null);
const formError = ref("");
const deleting = ref("");
/** 删除遇到 409（被会话引用）时的确认状态 */
const pendingDelete = ref<{ model: Model; references: number | null; message: string } | null>(null);

const form = reactive({
  name: "",
  /**
   * 上游模型名 = 请求体里的 `model`（例如 `deepseek-chat`）。
   *
   * <p>表单**必填**：留空时后端会回退到自动生成的 id，而那个 id 上游根本不认识 ——
   * 那正是线上踩过的坑。新建时没有 id 可回退，所以要求用户照厂商文档填。
   */
  upstreamModel: "",
  protocols: [] as string[],
  baseUrl: "",
  /** 只写字段：编辑时留空表示不修改，后端永远不会把它回显回来 */
  apiKey: "",
  contextWindow: "" as string | number,
  maxOutputTokens: "" as string | number,
  supportsVision: false,
  note: ""
});

const isEditing = computed(() => !!editing.value);

onMounted(() => {
  // 三份互不依赖，一起发出去：协议选项（静态元数据）、token 额度、我的模型。
  // 引擎与模型目录不在这里 —— 这一页只用得上协议与我自己建的模型。
  void app.loadMeta();
  void refreshUsage();
  void loadModels();
  // 昵称输入框的初值来自 store（`/api/auth/me` 在启动时已经拉过）
  resetProfileForm();
});

// 换账号（登录/登出）时把表单重置成新账号的昵称：别让上一个账号的名字留在输入框里
watch(() => app.state.user?.id, () => resetProfileForm());

async function loadModels() {
  modelsLoading.value = true;
  try {
    models.value = await api<Model[]>("/api/users/me/models");
  } catch (e) {
    app.notify(e instanceof ApiError ? e.message : "我的模型加载失败", "error");
  } finally {
    modelsLoading.value = false;
  }
}

function openForm(model: Model | null = null) {
  editing.value = model;
  form.name = model?.name ?? "";
  // 编辑已有模型时把「实际会用到的上游名」预填进表单（没填过就回退 id），
  // 这样用户看到的就是现在真正发给厂商的那个值，而不是一个空框
  form.upstreamModel = model ? upstreamOf(model) : "";
  form.protocols = [...(model?.protocols ?? [])];
  form.baseUrl = model?.baseUrl ?? "";
  // 编辑时永远从空白开始：Key 不回显，留空就是「不改」
  form.apiKey = "";
  form.contextWindow = model?.contextWindow == null ? "" : String(model.contextWindow);
  form.maxOutputTokens = model?.maxOutputTokens == null ? "" : String(model.maxOutputTokens);
  form.supportsVision = model?.supportsVision ?? false;
  form.note = model?.note ?? "";
  formError.value = "";
  formOpen.value = true;
  if (!model && !form.protocols.length && protocolIds.value.length) {
    form.protocols = [protocolIds.value[0]];
  }
}

function closeForm() {
  formOpen.value = false;
  formError.value = "";
}

function toggleProtocol(id: string) {
  const index = form.protocols.indexOf(id);
  if (index >= 0) form.protocols.splice(index, 1);
  else form.protocols.push(id);
}

/**
 * 留空就是「没填」，不要编一个数字出来；填了就得是正整数。
 *
 * 参数类型必须是 `string | number`：`<input type="number">` 配 v-model 时
 * Vue 会把值转成 number，此时再调 `.trim()` 会抛 TypeError，
 * 而这个函数在 try 块外面被调用 —— 表现就是"点保存毫无反应"。
 */
function tokensOrNull(value: string | number | null | undefined): number | null {
  const trimmed = String(value ?? "").trim();
  if (!trimmed) return null;
  const parsed = Number(trimmed);
  if (!Number.isFinite(parsed) || parsed <= 0) return null;
  return Math.round(parsed);
}

async function saveModel() {
  if (saving.value) return;
  if (!form.name.trim()) {
    formError.value = "给它一个名字。";
    return;
  }
  if (!form.upstreamModel.trim()) {
    // 留空会被后端回退到自动生成的标识 —— 那个名字上游不认识，等于必然失败
    formError.value = "「模型名（上游）」必须填：它要和你用的模型厂商文档里的模型名完全一致，例如 deepseek-chat。";
    return;
  }
  if (/\s/.test(form.upstreamModel.trim())) {
    formError.value = "「模型名（上游）」不能包含空格。";
    return;
  }
  if (!form.protocols.length) {
    formError.value = "至少选一个协议，否则没有引擎能驱动它。";
    return;
  }
  if (!form.baseUrl.trim()) {
    formError.value = "自己的模型必须填 Base URL。";
    return;
  }
  if (!isEditing.value && !form.apiKey.trim()) {
    formError.value = "新建模型需要填 API Key。";
    return;
  }

  const base = {
    name: form.name.trim(),
    upstreamModel: form.upstreamModel.trim(),
    protocols: [...form.protocols],
    baseUrl: form.baseUrl.trim(),
    contextWindow: tokensOrNull(form.contextWindow),
    maxOutputTokens: tokensOrNull(form.maxOutputTokens),
    supportsVision: form.supportsVision,
    note: form.note.trim()
  };

  saving.value = true;
  formError.value = "";
  try {
    if (editing.value) {
      // PATCH 是局部更新：apiKey 传空字符串表示「不修改」，传新值表示替换
      const body: UserModelUpdate = { ...base, apiKey: form.apiKey.trim() };
      await api(`/api/users/me/models/${editing.value.id}`, {
        method: "PATCH",
        body: JSON.stringify(body)
      });
      app.notify("模型已更新。", "success");
    } else {
      const body: UserModelCreate = { ...base, apiKey: form.apiKey.trim() };
      await api("/api/users/me/models", {
        method: "POST",
        body: JSON.stringify(body)
      });
      app.notify("模型已添加，现在可以在造站时选它。", "success");
    }
    closeForm();
    // 列表以服务端为准：契约只约定了 GET 的形状，不假设 POST / PATCH 的响应体。
    // 目录（/api/models）里也有我的模型，缓存这时肯定过期了 —— 作废，
    // 让真正需要目录的页面（造站弹窗 / 工坊）自己去重取，这里不替它拉一遍。
    app.invalidateAgentsAndModels();
    await Promise.all([loadModels(), refreshUsage(true)]);
  } catch (e) {
    formError.value = e instanceof ApiError ? e.message : "保存失败，请稍后再试";
  } finally {
    saving.value = false;
  }
}

/**
 * 从 409 的 message 里抠出引用数。
 *
 * <p>后端文案形如「模型「xx」还被 3 个会话引用…」，这里只认「N 个会话」，
 * 避免模型名里带数字时取错；抠不到就退化成显示原始消息。
 */
function referencesOf(message: string): number | null {
  const match = message.match(/(\d+)\s*个会话/);
  return match ? Number(match[1]) : null;
}

async function removeModel(model: Model, force = false) {
  if (deleting.value) return;
  deleting.value = model.id;
  const url = `/api/users/me/models/${encodeURIComponent(model.id)}`;
  try {
    await api(force ? `${url}?force=true` : url, { method: "DELETE" });
    models.value = models.value.filter((m) => m.id !== model.id);
    pendingDelete.value = null;
    app.notify(`「${model.name}」已删除。`, "success");
    app.invalidateAgentsAndModels();
    await refreshUsage(true);
  } catch (e) {
    if (e instanceof ApiError && e.status === 409 && !force) {
      // 被会话引用：先把引用数摆出来，确认后再带 force=true 重试
      pendingDelete.value = { model, references: referencesOf(e.message), message: e.message };
      return;
    }
    app.notify(e instanceof ApiError ? e.message : "删除失败", "error");
  } finally {
    deleting.value = "";
  }
}

function confirmForceDelete() {
  const pending = pendingDelete.value;
  if (!pending) return;
  void removeModel(pending.model, true);
}

/* ------------------------------------------------------------------ 修改密码 */

/**
 * 修改<b>自己</b>的密码（`POST /api/auth/password`）。
 *
 * <p>为什么非要填当前密码：光有会话不足以换掉密码 —— 一台没锁屏的浏览器
 * 不该等于"谁坐下来都能把账号密码改掉"。
 *
 * <p>为什么改完不跳登录页：后端递增 `sessionVersion` 会让<b>其他设备</b>上的会话
 * 在下一个请求时失效，同时把新版本号写回<b>当前</b>会话。所以这一台继续能用，
 * 这里也就不重跑 `init()`、不清表单以外的任何状态。
 *
 * <p>「新密码不能与当前密码相同」前端先拦一次（省一次往返、错误也更早出现），
 * 后端仍然会再判一次 —— 校验的唯一事实来源始终是后端。
 */
const pwd = reactive({ current: "", next: "", confirm: "" });
const pwdSaving = ref(false);
const pwdError = ref("");

async function changePassword() {
  if (pwdSaving.value) return;
  pwdError.value = "";
  if (!pwd.current) {
    pwdError.value = "请先填当前密码。";
    return;
  }
  if (pwd.next.length < 10) {
    pwdError.value = "新密码至少 10 位（10-100 位）。";
    return;
  }
  if (pwd.next !== pwd.confirm) {
    pwdError.value = "两次输入的新密码不一致。";
    return;
  }
  if (pwd.next === pwd.current) {
    pwdError.value = "新密码不能与当前密码相同。";
    return;
  }
  pwdSaving.value = true;
  try {
    await app.changePassword(pwd.current, pwd.next);
    pwd.current = "";
    pwd.next = "";
    pwd.confirm = "";
    app.notify("密码已更新，其他设备上的登录已失效。", "success");
  } catch (e) {
    // 「当前密码不正确」这类文案由后端给（400），原样显示，不改写成通用错误
    pwdError.value = e instanceof ApiError ? e.message : "修改失败，请稍后再试";
  } finally {
    pwdSaving.value = false;
  }
}
</script>

<template>
  <div class="settings-page">
    <header class="page-head">
      <div>
        <p class="eyebrow">SETTINGS / PERSONAL</p>
        <h1>你的账号，<br /><em>你的边界。</em></h1>
      </div>
    </header>

    <div class="settings-grid">
      <!--
        个人资料：放在最前面 —— 进来先看到"我是谁"，再往下才是额度与模型。
        只有昵称可改；邮箱 / 角色 / 注册时间都是只读（它们的归属见下面注释）。
      -->
      <section class="settings-card wide">
        <div class="settings-head">
          <div><span class="eyebrow">PROFILE</span><h2>个人资料</h2></div>
          <button class="btn ghost sm" :disabled="!nicknameChanged || profileSaving" @click="resetProfileForm">
            <X :size="13" /> 重置
          </button>
        </div>
        <p class="settings-note">
          这里只能改<b>昵称</b> —— 它是显示名，不参与登录、也不是唯一键。
          邮箱 / 角色 / 站点上限 / token 额度都属于管理员权限：要改请找管理员
          （管理员在「用户管理 → 用户详情」里改，会留审计记录）。
        </p>

        <div class="account-row">
          <span class="avatar avatar-lg">{{ app.state.user?.initial }}</span>
          <div>
            <b>{{ app.state.user?.nickname }}</b>
            <small v-if="app.state.user?.username">@{{ app.state.user?.username }}</small>
            <small>{{ app.state.user?.email }}</small>
          </div>
          <span class="mini-tag">{{ roleLabel() }}</span>
        </div>

        <div style="display: grid; grid-template-columns: repeat(3, minmax(0, 1fr)); gap: 0 14px; align-items: start">
          <label class="field">
            <span>昵称（1-40 字）</span>
            <input
              v-model="profile.nickname"
              maxlength="40"
              placeholder="显示名，别人看到的就是它"
              @keyup.enter="saveProfile"
            />
            <small class="field-hint">保存后侧栏与顶栏的名字会立刻跟着变。</small>
          </label>
          <div class="setting-line" style="align-self: center">
            <span><Mail :size="15" /> 邮箱</span><b>{{ app.state.user?.email ?? "—" }}</b>
          </div>
          <div class="setting-line" style="align-self: center">
            <span><ShieldCheck :size="15" /> 角色</span><b>{{ roleLabel() }}</b>
          </div>
        </div>
        <div class="setting-line"><span><UserRound :size="15" /> 注册时间</span><b>{{ joinedAt() }}</b></div>

        <p v-if="profileError" class="form-error">{{ profileError }}</p>
        <div class="modal-actions" style="justify-content: flex-start">
          <button class="btn primary sm" :disabled="!nicknameChanged || profileSaving" @click="saveProfile">
            <Loader2 v-if="profileSaving" :size="13" class="spin" /><Check v-else :size="13" />
            {{ profileSaving ? "正在保存…" : "保存昵称" }}
          </button>
          <span v-if="!nicknameChanged" class="muted small">改了才会启用保存。</span>
        </div>
      </section>

      <section class="settings-card">
        <div class="settings-head"><span class="eyebrow">ACCOUNT</span><h2>账号</h2></div>
        <div class="account-row">
          <span class="avatar avatar-lg">{{ app.state.user?.initial }}</span>
          <div>
            <b>{{ app.state.user?.nickname }}</b>
            <small v-if="app.state.user?.username">@{{ app.state.user?.username }}</small>
            <small>{{ app.state.user?.email }}</small>
          </div>
          <!-- 角色文案与上面的「个人资料」共用 roleLabel()：同一页里不该出现两套叫法 -->
          <span class="mini-tag">{{ roleLabel() }}</span>
        </div>
        <div class="setting-line"><span><Mail :size="15" /> 登录方式</span><b>邮箱密码</b></div>
        <div class="setting-line"><span><ShieldCheck :size="15" /> 会话安全</span><b>HttpOnly Cookie · CSRF</b></div>
        <button class="btn ghost sm" @click="app.logout()"><LogOut :size="14" /> 退出登录</button>
      </section>

      <section class="settings-card">
        <div class="settings-head"><span class="eyebrow">QUOTA</span><h2>站点位置</h2></div>
        <div class="quota-big">
          <b>{{ quota?.siteSlotsLeft ?? 0 }}</b>
          <span>/ {{ app.siteLimit.value }} 个位置剩余</span>
        </div>
        <div class="quota-track large"><i :style="{ width: pct + '%' }" /></div>
        <p class="settings-note">站点位置是账号级上限。token 额度按模型算（见下面的「模型与额度」）：平台模型自带一份平台额度，用满后要么换模型，要么自己加一个模型 —— 用自己的 Base URL + Key，不受平台额度限制。</p>
        <div class="setting-line"><span><Sparkles :size="15" /> 已用位置</span><b>{{ quota?.sitesUsed ?? 0 }} / {{ app.siteLimit.value }}</b></div>
        <div class="setting-line"><span><Cpu :size="15" /> 可选模型</span><b>{{ modelCount ?? "—" }} 个</b></div>
        <div class="setting-line"><span><Pencil :size="15" /> 我的模型</span><b>{{ models.length }} 个</b></div>
      </section>

      <section class="settings-card wide">
        <div class="settings-head"><span class="eyebrow">SECURITY</span><h2>修改密码</h2></div>
        <p class="settings-note">
          管理员给的初始密码应该<b>第一次登录就在这里换掉</b>。改完其他设备上的登录会
          <b>立刻失效</b>，当前这一台保持登录。新密码 10-100 位，且不能与当前密码相同。
        </p>
        <form
          style="display: grid; grid-template-columns: repeat(3, minmax(0, 1fr)); gap: 0 14px; align-items: start"
          @submit.prevent="changePassword"
        >
          <label class="field">
            <span>当前密码</span>
            <input v-model="pwd.current" type="password" autocomplete="current-password" placeholder="现在用的密码" />
          </label>
          <label class="field">
            <span>新密码</span>
            <input v-model="pwd.next" type="password" autocomplete="new-password" minlength="10" maxlength="100" placeholder="至少 10 位" />
          </label>
          <label class="field">
            <span>确认新密码</span>
            <input v-model="pwd.confirm" type="password" autocomplete="new-password" minlength="10" maxlength="100" placeholder="再输入一次" />
          </label>
          <p v-if="pwdError" class="form-error" style="grid-column: 1 / -1">{{ pwdError }}</p>
          <div class="modal-actions" style="grid-column: 1 / -1">
            <button class="btn primary sm" type="submit" :disabled="pwdSaving || !pwd.current || !pwd.next">
              <Loader2 v-if="pwdSaving" :size="13" class="spin" />{{ pwdSaving ? "正在修改…" : "修改密码" }}
            </button>
          </div>
        </form>
      </section>

      <!--
        模型区分成两块，<b>按 category 分</b>（不是按 unlimited）：
        上面是「平台模型」（平台提供、所有人共享、只读、显示平台额度），
        下面才是「我的模型」（我在这一页自己加的，用我自己的 Key，不限额）。
        平台模型的 Key 由管理员出时也是"不限额"，但那不等于它是私产 —— 它仍然是平台模型。
      -->
      <section class="settings-card wide">
        <div class="settings-head">
          <div><span class="eyebrow">MODELS / USAGE</span><h2>模型与额度</h2></div>
          <button class="btn ghost sm" :disabled="usageLoading" @click="refreshUsage(true)">
            <RefreshCw :size="13" :class="{ spin: usageLoading }" /> 刷新
          </button>
        </div>
        <p class="settings-note">
          每个<b>平台模型</b>各有一份免费 token 额度（平台默认 50 万；管理员也可以给某个用户单独设一份，
          那叫「专属额度」，见下面每行的标注）。用满后这个模型就暂时不能再跑了。
          下面两块是<b>两种东西</b>：平台模型由平台提供、所有用户共享、这里只读；
          「我的模型」是你自己加的，用你自己的 Base URL + Key，不受平台额度限制。
        </p>

        <div class="model-block">
          <div class="model-block-head">
            <div>
              <b>平台模型（平台提供）</b>
              <small>所有用户共享 · 只读 · 消耗平台的免费额度</small>
            </div>
          </div>
          <div class="my-model-list">
            <div v-for="u in platformUsage" :key="u.modelId" class="my-model-row">
              <span class="my-model-mark"><Gauge :size="13" /></span>
              <div>
                <b>{{ u.modelName }}</b>
                <small class="mono">{{ u.modelId }} · {{ platformQuotaNote(u) }}</small>
                <small v-if="hasQuota(u)">{{ quotaLine(u) }}</small>
                <small v-else>{{ u.tokensUsed.toLocaleString() }} tokens 已用 · 平台未设额度上限</small>
                <!-- 「专属额度」：管理员给我单独设的上限（quotaSource=user），不是平台默认值 -->
                <span v-if="u.quotaSource === 'user'" class="chip-row">
                  <span class="mini-tag">专属额度 · 管理员单独给你设的</span>
                </span>
                <!-- 不限额就把进度条换成一句灰字：画一条满条只会让人更糊涂 -->
                <small v-if="u.unlimited" class="muted">{{ unlimitedNote(u) }}</small>
                <div v-else-if="hasQuota(u)" class="quota-track large">
                  <i :style="{ width: usagePercent(u) + '%' }" />
                </div>
                <!-- 没配 Key = 这个模型现在跑不了。Key 是平台侧的，用户改不了，只说清找谁 -->
                <small v-if="platformKeyMissing(u)" class="form-error" style="font-size: 9px">
                  未配置 Key，现在无法使用 —— 管理员可以在管理台填写，或在部署时用
                  <code>LOOM_PLATFORM_API_KEY</code> 注入
                </small>
              </div>
              <span class="mini-tag" :class="{ muted: platformKeyMissing(u) }">
                {{ platformKeyMissing(u) ? "未配置 Key" : "平台模型" }}
              </span>
            </div>
            <div v-if="!platformUsage.length" class="manage-empty">
              {{ usageLoading ? "正在读取额度…" : "还没有平台模型。请联系管理员配置。" }}
            </div>
          </div>
        </div>

        <div class="model-block">
          <div class="model-block-head">
            <div>
              <b>我的模型（自建，不限额）</b>
              <small>用你自己的 Key，不受平台额度限制 · 可增删改</small>
            </div>
            <button class="btn ghost sm" @click="formOpen ? closeForm() : openForm()">
              <Plus :size="14" /> {{ formOpen ? "收起" : "添加模型" }}
            </button>
          </div>

          <!--
            这一块的数据源是 `GET /api/users/me/models`，后端只回
            `category='user'` + `owner_id=我` 的行 —— 所以它天然就是「我的模型」。
            （平台模型不在这里：它们只能由管理员在管理台改。）
          -->
          <div v-if="formOpen" class="model-form">
            <p v-if="isEditing" class="hint"><Pencil :size="13" /> 正在编辑「{{ editing?.name }}」，API Key 留空表示不修改。</p>
            <label class="field">
              <span>名称</span>
              <input v-model="form.name" maxlength="60" placeholder="给它一个你认得出来的名字，例如「我的 DeepSeek」" />
            </label>
            <label class="field">
              <span>模型名（上游）· 必填</span>
              <input v-model="form.upstreamModel" maxlength="120" spellcheck="false" autocomplete="off" placeholder="deepseek-chat" />
              <small class="field-hint">发给模型厂商的 model 参数，必须和厂商文档一致。留空则用上面的标识 —— 但那个标识是按名字自动生成的，厂商不认识它。</small>
            </label>
            <div class="field">
              <span>协议（至少选一个）</span>
              <div class="chip-row">
                <button
                  v-for="p in protocolOptions"
                  :key="p.id"
                  class="chip"
                  :class="{ active: form.protocols.includes(p.id) }"
                  @click="toggleProtocol(p.id)"
                >{{ p.displayName }}</button>
                <span v-if="!protocolOptions.length" class="muted small">正在读取协议…</span>
              </div>
            </div>
            <label class="field">
              <span>Base URL</span>
              <input v-model="form.baseUrl" spellcheck="false" autocomplete="off" placeholder="接口地址，通常形如 https://&lt;host&gt;/v1" />
            </label>
            <label class="field">
              <span>API Key</span>
              <input
                v-model="form.apiKey"
                type="password"
                autocomplete="off"
                spellcheck="false"
                :placeholder="isEditing ? '留空表示不修改' : '粘贴 Key，保存后只显示「已配置」'"
              />
            </label>
            <label class="field">
              <span>上下文窗口（token 数，可留空）</span>
              <input v-model="form.contextWindow" type="number" min="1" step="1" placeholder="不知道就留空，系统不猜" />
            </label>
            <label class="field">
              <span>输出上限（token 数，可留空）</span>
              <input v-model="form.maxOutputTokens" type="number" min="1" step="1" placeholder="不知道就留空，用后端全局配置" />
            </label>
            <label class="toggle-row">
              <span><b>支持识图</b><small>勾选后会话里可以上传参考图</small></span>
              <button class="switch" :class="{ on: form.supportsVision }" @click.prevent="form.supportsVision = !form.supportsVision"><i /></button>
            </label>
            <label class="field">
              <span>备注（可留空）</span>
              <input v-model="form.note" maxlength="200" placeholder="给自己留一句话，例如「公司内网的兼容网关」" />
            </label>
            <p v-if="formError" class="form-error">{{ formError }}</p>
            <div class="modal-actions">
              <button class="btn primary sm" :disabled="saving || !form.name.trim()" @click="saveModel">
                <Loader2 v-if="saving" :size="13" class="spin" /><Plus v-else :size="13" />
                {{ saving ? "正在保存…" : isEditing ? "保存修改" : "添加模型" }}
              </button>
              <button class="btn ghost sm" :disabled="saving" @click="closeForm">取消</button>
            </div>
          </div>

          <div class="my-model-list">
            <div v-for="m in models" :key="m.id" class="my-model-row">
              <span class="my-model-mark">{{ m.name.slice(0, 1) }}</span>
              <div>
                <b>{{ m.name }}</b>
                <small class="mono">
                  {{ m.upstreamModel?.trim() || m.id }}<template v-if="!m.upstreamModel?.trim()">（回退到标识）</template>
                  · {{ m.baseUrl ?? "—" }}
                </small>
                <small>用你自己的 Key，不受平台额度限制{{ usedText(m) }}</small>
                <span class="chip-row">
                  <span v-for="p in m.protocols" :key="p" class="protocol-pill" :class="p.toLowerCase()">{{ app.protocolName(p) }}</span>
                  <span class="mini-tag muted">{{ app.modelCategoryLabel(m) }}</span>
                  <span class="mini-tag" :class="{ muted: !m.hasApiKey }">{{ m.hasApiKey ? "已配置" : "未配置" }}</span>
                  <span class="mini-tag muted">{{ m.contextWindowLabel ?? "上下文未填写" }}</span>
                  <span v-if="m.supportsVision" class="mini-tag">识图</span>
                  <span v-if="!m.enabled" class="mini-tag muted">已停用</span>
                </span>
              </div>
              <button class="icon-button" title="编辑模型" @click="openForm(m)"><Pencil :size="14" /></button>
              <button
                class="icon-button"
                title="删除模型"
                :disabled="deleting === m.id"
                @click="removeModel(m)"
              ><Loader2 v-if="deleting === m.id" :size="14" class="spin" /><Trash2 v-else :size="14" /></button>
            </div>
            <div v-if="!models.length" class="manage-empty">
              {{ modelsLoading ? "正在读取…" : "还没有我的模型。平台模型不需要配置，直接就能用。" }}
            </div>
          </div>

          <p class="settings-hint"><Lock :size="13" /> 一个模型只要能算出「协议 + Base URL + 上游模型名 + Key」，就会被造站弹窗里对应协议的引擎看到。</p>
        </div>
      </section>

      <section class="settings-card">
        <div class="settings-head"><span class="eyebrow">PREFERENCES</span><h2>界面</h2></div>
        <label class="toggle-row">
          <span><b>减少动效</b><small>关闭页面的位移与循环动画</small></span>
          <button class="switch" :class="{ on: reduced }" @click="reduced = !reduced"><i /></button>
        </label>
        <div class="setting-line"><span>语言</span><b>简体中文</b></div>
        <!-- 引擎数量不在这里：那是 `/api/agents` 的事，设置页不为一个数字去拉整份目录 -->
        <div class="setting-line"><span>支持的协议</span><b>{{ protocolOptions.length }} 种</b></div>
      </section>

      <section class="settings-card danger-card">
        <div class="settings-head"><span class="eyebrow">DATA</span><h2>数据与离开</h2></div>
        <p class="settings-note">删除账号会清理你的站点、会话和 Git 仓库。当前版本请先在「我的站点」里删除站点，再联系管理员。</p>
        <button class="btn danger sm" @click="app.notify('账号删除会在正式版提供；当前请先删除站点。', 'error')"><X :size="14" /> 删除账号</button>
      </section>
    </div>

    <Teleport to="body">
      <div v-if="pendingDelete" class="modal-backdrop" @mousedown.self="pendingDelete = null">
        <div class="confirm-modal">
          <button class="modal-x icon-button" aria-label="关闭" @click="pendingDelete = null"><X :size="18" /></button>
          <span class="danger-icon"><AlertTriangle :size="22" /></span>
          <h2>删除「{{ pendingDelete.model.name }}」？</h2>
          <p v-if="pendingDelete.references != null">
            它现在被 {{ pendingDelete.references }} 个会话引用，直接删除会让那些会话失去可用的模型。确认后会强制删除。
          </p>
          <p v-else>{{ pendingDelete.message }}</p>
          <div class="confirm-actions">
            <button class="btn ghost" :disabled="!!deleting" @click="pendingDelete = null">取消</button>
            <button class="btn danger" :disabled="!!deleting" @click="confirmForceDelete">
              <Loader2 v-if="deleting" :size="13" class="spin" />强制删除
            </button>
          </div>
        </div>
      </div>
    </Teleport>
  </div>
</template>
