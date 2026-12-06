<script setup lang="ts">
import { computed, reactive, ref, watch } from "vue";
import { useRouter } from "vue-router";
import { ArrowLeft, ArrowRight, Check, Globe2, Lock, Sparkles, X } from "lucide-vue-next";
import { app } from "@/stores/app";
import { api, ApiError } from "@/lib/api";
import type { Site } from "@/types";

const props = defineProps<{ open: boolean; initialIdea?: string }>();
const emit = defineEmits<{ close: []; created: [site: Site] }>();
const router = useRouter();
const step = ref(1);
const submitting = ref(false);
const error = ref("");
const created = ref<Site | null>(null);
const createdSessionId = ref("");
const idea = ref("");

/**
 * `visibility` 只在创建时作为「首次运行后是否自动发布」的意图传给后端。
 *
 * `category` / `agentId` / `modelId` 的默认值一律留空，等目录到了再填 ——
 * 分类、引擎、模型全是后端数据，前端不写死任何一个默认值。
 */
const form = reactive({
  name: "",
  category: "",
  agentId: "",
  modelId: "",
  visibility: "PRIVATE" as "PRIVATE" | "PUBLIC"
});

/** 气质分类：来自静态元数据（`/api/meta`）的 categories */
const categories = computed(() => app.categories.value);

/** 可选引擎：`GET /api/agents` 只下发启用中的引擎 */
const engines = computed(() => app.agents.value);

/**
 * 真正能选的引擎：`kind='cli'` 但命令解析不到（harness 没装）的不能选。
 *
 * <p>默认值也从这里挑 —— 否则会默认选中一个跑不起来的引擎，用户点「开始」才看到报错。
 */
const usableEngines = computed(() => engines.value.filter((a) => app.isEngineAvailable(a)));

const selectedAgent = computed(() => engines.value.find((a) => a.id === form.agentId));

/**
 * 选中引擎的限制程度说明，**由后端下发**（`sandboxNote`）。
 *
 * <p>取值（判据见后端 `EngineSandbox`）：
 * - 空 → 真正不涉及（只有拿不到引擎定义时才会出现），不显示；
 * - `受限 · 只给文件工具、不能执行命令` → `claude-code`（最严）；
 * - `受限 · 只能改站点目录，但可以执行命令` → `dsh`（有自己的文件写入沙箱）；
 * - `受限 · 自研工具循环：只有三个文件工具、不能执行命令、写入不出站点目录`
 *   → `api-direct`（平台自己的 loop）；
 * - `未限制 · …` → 认不出来的 harness，平台没下发限制参数，用警告色。
 *
 * <p>放在这一步而不是只放在 Agent 工坊：真正"按下开始造站"发生在这里，
 * 风险提示必须和这次选择出现在同一屏。文案<b>不再</b>写"可访问整台机器的文件" ——
 * 那句话对 `dsh` 是误报（它有文件写入沙箱，写站外会被拒）。
 *
 * <p>以前这里过滤了 `kind === "cli"`（`llm` 引擎没有沙箱可言）。自研 loop 会动文件之后
 * 那句话不成立了，所以过滤去掉：后端下发什么就显示什么。
 */
const selectedSandboxNote = computed(() => selectedAgent.value?.sandboxNote ?? "");

/**
 * 当前引擎能驱动的模型：引擎的 `protocols` 与模型的 `protocols` 有交集。
 *
 * <p>不在前端存任何「引擎 → 模型」白名单：平台模型与自己添加的模型一视同仁，
 * 谁跟这个引擎说得上话，谁就出现在列表里。
 */
const engineModels = computed(() => app.modelsForEngine(selectedAgent.value));

/**
 * 模型分两组显示：**平台模型**（平台提供、所有用户共享、消耗平台免费额度）
 * 与**我的模型**（我在设置页自己加的，用我自己的 Key）。
 *
 * <p>分组只认 `category`，<b>不看 `ownerId`</b> —— 平台模型的 owner 是管理员，
 * 不是 null。分组也只是为了让"这次花的是谁的额度"在选择的那一刻就一目了然。
 */
const engineSystemModels = computed(() => engineModels.value.filter((m) => m.category === "system"));
const engineOwnModels = computed(() => engineModels.value.filter((m) => m.category !== "system"));

/** 真正能选的模型：没配 Key 的不能选（选了也只会报 60001） */
const usableModels = computed(() => engineModels.value.filter((m) => app.isModelUsable(m)));

/**
 * 当前选中的引擎能跑的模型里，有没有一个都没配 Key 的情况。
 *
 * <p>有 → 选模型这块整体给一句"请联系管理员"，而不是让用户对着两排灰按钮发呆。
 */
const noUsableModel = computed(
  () => !!selectedAgent.value && engineModels.value.length > 0 && !usableModels.value.length
);

const selectedModel = computed(() => app.models.value.find((m) => m.id === form.modelId));
/** 选中的模型现在能不能真跑：没 Key 的一律不行 */
const selectedModelUnusable = computed(
  () => !!selectedModel.value && !app.isModelUsable(selectedModel.value)
);
const canSubmit = computed(
  () =>
    form.name.trim().length > 0 &&
    idea.value.trim().length > 0 &&
    !!form.agentId &&
    !!form.modelId &&
    // 没 Key 的模型不让提交：否则用户写完想法、点了"开始造站"才收到 60001
    !selectedModelUnusable.value
);

/**
 * 选中引擎后，从该引擎可驱动、**并且配了 Key** 的模型里取第一个。
 *
 * <p>默认值也必须过 {@link app.isModelUsable} 这道关 —— 否则会默认选中一个
 * 一跑就报 60001 的模型，用户点"开始"才看到错误。
 */
function pickDefaultModel() {
  if (usableModels.value.some((m) => m.id === form.modelId)) return;
  form.modelId = usableModels.value[0]?.id ?? "";
}

/** 目录是异步到的，打开弹窗时按后端数据补齐缺省项 */
function syncChoices() {
  if (!categories.value.includes(form.category)) {
    form.category = categories.value[0] ?? "";
  }
  if (!usableEngines.value.some((a) => a.id === form.agentId)) {
    form.agentId = usableEngines.value[0]?.id ?? "";
  }
  pickDefaultModel();
}

watch(() => form.agentId, pickDefaultModel);
watch([engines, categories], syncChoices, { immediate: true });

watch(() => props.open, (open) => {
  if (open) {
    // 造站要用三份数据，各是一个接口：分类（静态元数据）、引擎、模型。
    // 打开时才按需补，已经拉过就复用缓存 —— 不是每打开一次都发三个请求。
    void app.loadMeta();
    void app.loadAgents();
    void app.loadModels();
    step.value = 1;
    error.value = "";
    created.value = null;
    if (props.initialIdea) idea.value = props.initialIdea;
    syncChoices();
  }
});

async function submit() {
  if (!canSubmit.value || submitting.value) return;
  submitting.value = true;
  error.value = "";
  try {
    const res = await api<{ site: Site; sessionId: string }>("/api/sites", {
      method: "POST",
      body: JSON.stringify({ ...form, idea: idea.value })
    });
    created.value = res.site;
    const sessionId = res.sessionId ?? res.site.mainSessionId ?? "";
    createdSessionId.value = sessionId;
    step.value = 3;
    // 没拿到会话 id 时不往里塞一个空 key：那只会让铸造台读到一个空的"自动开始"
    if (sessionId) sessionStorage.setItem(`loom.autostart.${sessionId}`, idea.value);
    await app.refresh();
    emit("created", res.site);
    // 建站成功就直接送进铸造台：用户刚按下的是「开始造站」，AI 这一刻已经在干活了。
    // 停在原地再让他自己点一次「进入铸造台」，看到的只是又一步空操作。
    enterStudio(sessionId);
  } catch (e) {
    error.value = e instanceof ApiError ? e.message : "创建失败，请稍后再试";
  } finally {
    submitting.value = false;
  }
}

/**
 * 进这台站点对应的铸造台。
 *
 * <p>路由是 `/studio/:id`（见 `router.ts`），参数就是**会话 id** —— 铸造台自己按它加载会话，
 * 所以拿到 `sessionId` 就能直接跳，不用等会话就绪、也不该用 `setTimeout` 硬等。
 *
 * <p>拿不到 id 就不跳，也不静默：提示一句并留在成功页，那里还能走「我的站点」。
 */
function enterStudio(sessionId: string) {
  if (!sessionId) {
    app.notify("站点已创建，但没拿到会话地址，无法自动进入铸造台。请到「我的站点」里点进去。", "error");
    return;
  }
  emit("close");
  void router.push(`/studio/${sessionId}`).catch(() => {
    app.notify("自动进入铸造台失败，请到「我的站点」里点进去。", "error");
  });
}

/** 成功页上那个「进入铸造台」按钮：自动跳转失败时的手动出口 */
function goStudio() {
  const sessionId = createdSessionId.value || created.value?.mainSessionId || "";
  if (!sessionId) {
    // 连会话 id 都没有：送去「我的站点」，那儿能点进刚建的这个站
    emit("close");
    void router.push("/sites");
    return;
  }
  enterStudio(sessionId);
}
</script>

<template>
  <Teleport to="body">
    <Transition name="modal">
      <div v-if="open" class="modal-backdrop" @mousedown.self="emit('close')">
        <section class="create-modal" role="dialog" aria-modal="true" aria-label="新建站点">
          <button class="modal-x icon-button" aria-label="关闭" @click="emit('close')"><X :size="18" /></button>

          <template v-if="step < 3">
            <div class="modal-head">
              <span class="eyebrow">NEW SITE / {{ String(step).padStart(2, "0") }}</span>
              <h2>{{ step === 1 ? "想造一个什么样的地方？" : "谁来做这一版？" }}</h2>
              <p>{{ step === 1 ? "先给它一个名字，再用一句话说清楚你想表达的气质。" : "Agent 决定做事方式，模型决定它看世界的方式。" }}</p>
            </div>

            <div v-if="step === 1" class="modal-body">
              <label class="field">
                <span>站点名字</span>
                <input v-model="form.name" maxlength="40" placeholder="例如：森野花房" autofocus />
              </label>
              <label class="field">
                <span>一句话想法</span>
                <textarea v-model="idea" rows="4" maxlength="500" placeholder="例如：一间只卖当季野花的小花房，安静、克制，有一点手作感。" />
              </label>
              <div class="field">
                <span>气质分类</span>
                <div class="chip-row">
                  <button v-for="c in categories" :key="c" class="chip" :class="{ active: form.category === c }" @click="form.category = c">{{ c }}</button>
                  <span v-if="!categories.length" class="muted small">正在读取分类…</span>
                </div>
              </div>
              <div class="visibility-choice">
                <button :class="{ active: form.visibility === 'PRIVATE' }" @click="form.visibility = 'PRIVATE'">
                  <Lock :size="15" /><b>先私有</b><small>只有你能预览，满意后再公开</small>
                </button>
                <button :class="{ active: form.visibility === 'PUBLIC' }" @click="form.visibility = 'PUBLIC'">
                  <Globe2 :size="15" /><b>直接公开</b><small>完成后出现在网站中心</small>
                </button>
              </div>
            </div>

            <div v-else class="modal-body">
              <div class="agent-grid">
                <button
                  v-for="a in engines"
                  :key="a.id"
                  class="agent-choice"
                  :class="{ active: form.agentId === a.id, disabled: !app.isEngineAvailable(a) }"
                  :style="{ '--agent-accent': a.accent }"
                  :disabled="!app.isEngineAvailable(a)"
                  :title="app.isEngineAvailable(a) ? '' : '这个 harness 还没装在这台服务器上'"
                  @click="form.agentId = a.id"
                >
                  <span class="agent-mark">{{ a.name.slice(0, 1) }}</span>
                  <div>
                    <b>{{ a.name }}</b>
                    <small>
                      {{ app.engineKindLabel(a.kind) }} · {{ a.vendor }} ·
                      {{ a.protocols.map((p) => app.protocolName(p)).join(" / ") || "—" }}
                    </small>
                    <p>{{ a.description }}</p>
                    <small v-if="!app.isEngineAvailable(a)" class="muted">未安装 —— 选不了</small>
                  </div>
                  <Check v-if="form.agentId === a.id" :size="16" class="agent-check" />
                </button>
              </div>
              <p v-if="!engines.length" class="manage-empty">目录里还没有启用的引擎，请联系管理员。</p>
              <p v-else-if="!usableEngines.length" class="manage-empty">
                目录里的引擎都没装在这台服务器上（harness 缺失），请联系管理员。
              </p>
              <!--
                限制程度：文案由后端下发（`sandboxNote`）。受限的用提示色（说明它被关住了），
                未设限的用警告色（平台确实没有下发任何限制参数）。
              -->
              <p
                v-if="selectedSandboxNote"
                :class="selectedAgent?.sandboxed ? 'hint' : 'form-error'"
              >
                「{{ selectedAgent?.name }}」{{ selectedSandboxNote }}
                <template v-if="!selectedAgent?.sandboxed">，仅建议在容器内使用。</template>
              </p>
              <div class="field">
                <span>模型 · {{ selectedAgent?.name ?? "—" }}</span>
                <div class="model-list">
                  <!-- 平台模型：平台提供、所有用户共享，消耗平台免费额度；没配 Key 的置灰并写明找谁 -->
                  <template v-if="engineSystemModels.length">
                    <p class="model-group-label">平台模型（平台提供）</p>
                    <button
                      v-for="m in engineSystemModels"
                      :key="m.id"
                      class="model-choice"
                      :class="{ active: form.modelId === m.id, disabled: !app.isModelUsable(m) }"
                      :disabled="!app.isModelUsable(m)"
                      :title="app.isModelUsable(m) ? '' : app.modelUnusableHint(m)"
                      @click="form.modelId = m.id"
                    >
                      <div>
                        <b>{{ m.name }}</b>
                        <small>{{ m.provider ?? "—" }} · {{ m.contextWindowLabel ?? "未填写" }} · {{ m.protocols.map((p) => app.protocolName(p)).join(" / ") || "—" }} · 输出 {{ m.maxOutputTokens ?? "未填写" }}</small>
                        <small v-if="!app.isModelUsable(m)" class="muted">未配置 Key · 请联系管理员</small>
                      </div>
                      <span v-if="m.supportsVision" class="mini-tag">识图</span>
                    </button>
                  </template>
                  <!-- 我的模型：我在设置页自己加的，用自己的 Key，不受平台额度限制 -->
                  <template v-if="engineOwnModels.length">
                    <p class="model-group-label">我的模型（自建，不限额）</p>
                    <button
                      v-for="m in engineOwnModels"
                      :key="m.id"
                      class="model-choice"
                      :class="{ active: form.modelId === m.id, disabled: !app.isModelUsable(m) }"
                      :disabled="!app.isModelUsable(m)"
                      :title="app.isModelUsable(m) ? '' : app.modelUnusableHint(m)"
                      @click="form.modelId = m.id"
                    >
                      <div>
                        <b>{{ m.name }}</b>
                        <small>{{ m.upstreamModel?.trim() || m.id }} · {{ m.contextWindowLabel ?? "未填写" }} · {{ m.protocols.map((p) => app.protocolName(p)).join(" / ") || "—" }}</small>
                        <small v-if="!app.isModelUsable(m)" class="muted">未配置 Key · 去设置页填写</small>
                      </div>
                      <span v-if="m.supportsVision" class="mini-tag">识图</span>
                    </button>
                  </template>
                  <p v-if="selectedAgent && !engineModels.length" class="manage-empty">
                    这个引擎还没有可驱动的模型。换一个引擎，或者去设置里添加一个使用同样协议的模型。
                  </p>
                  <p v-else-if="noUsableModel" class="form-error">
                    这些模型都还没有配置 Key：
                    <template v-if="engineSystemModels.length">平台模型由管理员在管理台填写（或部署时用 <code>LOOM_PLATFORM_API_KEY</code> 注入）；</template>
                    <template v-if="engineOwnModels.length">自己的模型可以在设置页填写。</template>
                  </p>
                </div>
              </div>
              <p v-if="selectedModel?.supportsVision" class="hint"><Sparkles :size="13" /> 这个模型支持识图，可以在会话里上传参考图。</p>
            </div>

            <div v-if="error" class="form-error">{{ error }}</div>
            <div class="modal-foot">
              <span class="quota-note">你将使用 {{ app.sitesUsed.value }} / {{ app.siteLimit.value }} 个站点位置</span>
              <div class="modal-actions">
                <button v-if="step === 2" class="btn ghost" @click="step = 1"><ArrowLeft :size="15" /> 上一步</button>
                <button v-if="step === 1" class="btn primary" :disabled="!form.name.trim() || !idea.trim()" @click="step = 2">
                  下一步 <ArrowRight :size="15" />
                </button>
                <button v-else class="btn primary" :disabled="!canSubmit || submitting" @click="submit">
                  {{ submitting ? "正在创建…" : "开始造站" }} <ArrowRight :size="15" />
                </button>
              </div>
            </div>
          </template>

          <template v-else>
            <div class="created-state">
              <span class="created-icon"><Check :size="26" /></span>
              <span class="eyebrow">SITE CREATED</span>
              <h2>「{{ created?.name }}」已经开了一个头。</h2>
              <p>接下来交给 {{ selectedAgent?.name }}。它会先写第一版，右侧会实时出现预览；每次停下都会自动存进 Git。</p>
              <div class="created-url">
                <span>{{ created?.status === "PUBLISHED" ? "公开网址" : "私有预览" }}</span>
                <code>{{ created?.status === "PUBLISHED" ? created?.url : "仅你登录后可查看" }}</code>
              </div>
              <button class="btn primary lg" @click="goStudio">进入铸造台 <ArrowRight :size="16" /></button>
            </div>
          </template>
        </section>
      </div>
    </Transition>
  </Teleport>
</template>
