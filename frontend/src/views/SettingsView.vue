<script setup lang="ts">
import { computed, onMounted, reactive, ref } from "vue";
import {
  Mail, ShieldCheck, Sparkles, LogOut, X, Cpu, Lock, Trash2, Loader2,
  Plus, Pencil, AlertTriangle, RefreshCw, Gauge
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

/* ------------------------------------------------------------------ token 额度 */

/**
 * 每个模型的 token 额度（`GET /api/users/me/usage`）。
 *
 * <p>来源只有后端：没拉到就什么都不显示，不编一个"剩余很多"出来。
 * `unlimited` 是用户自建模型的标志（走自己的 Key，不受平台免费额度限制）。
 */
const usage = computed(() => app.usage.value);
const usageLoading = ref(false);

/** 已用百分比；额度为 0 或自建模型时不画进度 */
function usagePercent(u: ModelUsage): number {
  if (u.unlimited || !u.quotaTokens) return 0;
  return Math.min(100, Math.max(0, Math.round((u.tokensUsed / u.quotaTokens) * 100)));
}

/**
 * 归属只看「这一页自己的模型列表」：`/api/users/me/models` 里的就是我的，
 * 不在里面的按 `unlimited` 反推（自建模型才不限额度）。
 *
 * <p>刻意<b>不</b>去读 `app.models`（目录）：设置页显示几个数字不需要拉整份模型目录。
 */
function usageIsMine(u: ModelUsage): boolean {
  const model = models.value.find((m) => m.id === u.modelId);
  return model ? true : u.unlimited;
}

async function refreshUsage(force = false) {
  usageLoading.value = true;
  try {
    await app.loadUsage(force);
  } finally {
    usageLoading.value = false;
  }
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
});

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
      <section class="settings-card">
        <div class="settings-head"><span class="eyebrow">ACCOUNT</span><h2>账号</h2></div>
        <div class="account-row">
          <span class="avatar avatar-lg">{{ app.state.user?.initial }}</span>
          <div>
            <b>{{ app.state.user?.nickname }}</b>
            <small v-if="app.state.user?.username">@{{ app.state.user?.username }}</small>
            <small>{{ app.state.user?.email }}</small>
          </div>
          <span class="mini-tag">{{ app.state.user?.role === "ADMIN" ? "管理员" : "创作者" }}</span>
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
        <p class="settings-note">站点位置是账号级上限。token 额度按模型算（见下面的「用量」）：平台模型自带一份免费额度，用满后要么换模型，要么自己加一个模型 —— 用自己的 Base URL + Key，不限额。</p>
        <div class="setting-line"><span><Sparkles :size="15" /> 已用位置</span><b>{{ quota?.sitesUsed ?? 0 }} / {{ app.siteLimit.value }}</b></div>
        <div class="setting-line"><span><Cpu :size="15" /> 可选模型</span><b>{{ modelCount ?? "—" }} 个</b></div>
        <div class="setting-line"><span><Pencil :size="15" /> 我添加的模型</span><b>{{ models.length }} 个</b></div>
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

      <section class="settings-card wide">
        <div class="settings-head">
          <div><span class="eyebrow">USAGE</span><h2>用量</h2></div>
          <button class="btn ghost sm" :disabled="usageLoading" @click="refreshUsage(true)">
            <RefreshCw :size="13" :class="{ spin: usageLoading }" /> 刷新
          </button>
        </div>
        <p class="settings-note">
          每个平台模型各有一份免费 token 额度，用满后这个模型就暂时不能再跑了。
          「我的」标签是自己添加的模型，用你自己的 Key，不占平台额度，所以显示「不限额」。
        </p>
        <div class="my-model-list">
          <div v-for="u in usage" :key="u.modelId" class="my-model-row">
            <span class="my-model-mark"><Gauge :size="13" /></span>
            <div>
              <b>{{ u.modelName }}</b>
              <small v-if="u.unlimited">{{ u.tokensUsed.toLocaleString() }} tokens 已用 · 不限额</small>
              <small v-else>
                已用 {{ u.tokensUsed.toLocaleString() }} / {{ u.quotaTokens.toLocaleString() }}
                · 剩余 {{ u.remainingTokens.toLocaleString() }}
              </small>
              <div v-if="!u.unlimited" class="quota-track large"><i :style="{ width: usagePercent(u) + '%' }" /></div>
            </div>
            <span class="mini-tag" :class="{ muted: usageIsMine(u) }">{{ usageIsMine(u) ? "我的" : "平台" }}</span>
          </div>
          <div v-if="!usage.length" class="manage-empty">
            {{ usageLoading ? "正在读取用量…" : "还没有可用的额度信息。" }}
          </div>
        </div>
      </section>

      <section class="settings-card wide">
        <div class="settings-head">
          <div><span class="eyebrow">MY MODELS</span><h2>我的模型</h2></div>
          <button class="btn ghost sm" @click="formOpen ? closeForm() : openForm()">
            <Plus :size="14" /> {{ formOpen ? "收起" : "添加模型" }}
          </button>
        </div>
        <p class="settings-note">
          自己的模型就是一条 Base URL 加一个 Key，再加上它说哪种协议 —— 不限供应商，想加几个加几个。
          Key 只写不读：保存后这里只显示「已配置」或「未配置」，明文不会回到浏览器。
        </p>

        <div v-if="formOpen" class="model-form">
          <p v-if="isEditing" class="hint"><Pencil :size="13" /> 正在编辑「{{ editing?.name }}」，API Key 留空表示不修改。</p>
          <label class="field">
            <span>名称</span>
            <input v-model="form.name" maxlength="60" placeholder="给它一个你认得出来的名字" />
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
              <small>{{ m.baseUrl ?? "—" }}</small>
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
            {{ modelsLoading ? "正在读取…" : "还没有添加自己的模型。平台模型不需要配置，直接就能用。" }}
          </div>
        </div>

        <p class="settings-hint"><Lock :size="13" /> 一个模型只要能算出「协议 + Base URL + Key」，就会被造站弹窗里对应协议的引擎看到。</p>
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
