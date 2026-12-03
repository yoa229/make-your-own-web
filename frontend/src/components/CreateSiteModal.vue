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
const idea = ref("");

const form = reactive({
  name: "",
  category: "生活方式",
  agentId: "dsh",
  modelId: "deepseek-v3.2",
  visibility: "PRIVATE"
});

const categories = ["生活方式", "咖啡与食物", "音乐文化", "建筑空间", "数字艺术", "阅读出版", "个人作品"];
const models = computed(() => app.models.value.filter((m) => {
  const agent = app.agents.value.find((a) => a.id === form.agentId);
  return agent?.models.includes(m.id);
}));
const selectedAgent = computed(() => app.agents.value.find((a) => a.id === form.agentId));
const selectedModel = computed(() => app.models.value.find((m) => m.id === form.modelId));
const canSubmit = computed(() => form.name.trim().length > 0 && idea.value.trim().length > 0);

watch(() => form.agentId, () => {
  if (!models.value.some((m) => m.id === form.modelId) && models.value[0]) {
    form.modelId = models.value[0].id;
  }
});

watch(() => props.open, (open) => {
  if (open) {
    step.value = 1;
    error.value = "";
    created.value = null;
    if (props.initialIdea) idea.value = props.initialIdea;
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
    step.value = 3;
    sessionStorage.setItem(`loom.autostart.${res.sessionId}`, idea.value);
    await app.refresh();
    emit("created", res.site);
  } catch (e) {
    error.value = e instanceof ApiError ? e.message : "创建失败，请稍后再试";
  } finally {
    submitting.value = false;
  }
}

function goStudio() {
  if (!created.value?.mainSessionId) return;
  emit("close");
  router.push(`/studio/${created.value.mainSessionId}`);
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
                  v-for="a in app.agents.value"
                  :key="a.id"
                  class="agent-choice"
                  :class="{ active: form.agentId === a.id }"
                  :style="{ '--agent-accent': a.accent }"
                  @click="form.agentId = a.id"
                >
                  <span class="agent-mark">{{ a.name.slice(0, 1) }}</span>
                  <div>
                    <b>{{ a.name }}</b>
                    <small>{{ a.vendor }}</small>
                    <p>{{ a.description }}</p>
                  </div>
                  <Check v-if="form.agentId === a.id" :size="16" class="agent-check" />
                </button>
              </div>
              <div class="field">
                <span>模型 · {{ selectedAgent?.name }}</span>
                <div class="model-list">
                  <button
                    v-for="m in models"
                    :key="m.id"
                    class="model-choice"
                    :class="{ active: form.modelId === m.id }"
                    @click="form.modelId = m.id"
                  >
                    <div>
                      <b>{{ m.name }}</b>
                      <small>{{ m.provider }} · {{ m.context }} · {{ m.protocol }}</small>
                    </div>
                    <span v-if="m.platformFree" class="mini-tag">免费额度</span>
                    <span v-else class="mini-tag muted">BYOK</span>
                  </button>
                </div>
              </div>
              <p v-if="selectedModel?.supportsVision" class="hint"><Sparkles :size="13" /> 这个模型支持识图，可以在会话里上传参考图。</p>
            </div>

            <div v-if="error" class="form-error">{{ error }}</div>
            <div class="modal-foot">
              <span class="quota-note">你将使用 {{ app.quota.value?.sitesUsed ?? 0 }} / 2 个站点位置</span>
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
                <span>{{ created?.visibility === "PUBLIC" ? "公开网址" : "私有预览" }}</span>
                <code>{{ created?.visibility === "PUBLIC" ? created?.url : "仅你登录后可查看" }}</code>
              </div>
              <button class="btn primary lg" @click="goStudio">进入铸造台 <ArrowRight :size="16" /></button>
            </div>
          </template>
        </section>
      </div>
    </Transition>
  </Teleport>
</template>
