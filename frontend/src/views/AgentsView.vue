<script setup lang="ts">
import { computed, onMounted, ref } from "vue";
import { Sparkles, ArrowUpRight, Cpu, Eye, Plus } from "lucide-vue-next";
import { app } from "@/stores/app";
import CreateSiteModal from "@/components/CreateSiteModal.vue";
import type { Agent } from "@/types";

const modal = ref(false);
const agents = computed(() => app.agents.value);
const models = computed(() => app.models.value);
/** 协议 id + 展示名，都由后端目录给，前端不维护映射表 */
const protocols = computed(() => app.protocolDetails.value);

/**
 * 这一页的内容就是目录本身（引擎 / 模型）；站点、会话、配额都不属于它。
 *
 * <p>引擎与模型是两个接口：`GET /api/agents` 与 `GET /api/models`。
 * 协议展示名来自静态元数据（启动时已拉过），不随目录再下一份。
 */
onMounted(() => {
  void app.loadAgents();
  void app.loadModels();
});

/** 协议 id 列表 → 展示名，用 " / " 连起来 */
function protocolNames(ids: string[]): string {
  return ids.map((id) => app.protocolName(id)).join(" / ") || "—";
}

/** 该引擎能驱动的模型：引擎协议与模型协议有交集（规则只有这一条） */
function modelsOf(agent: Agent) {
  return app.modelsForEngine(agent);
}

/** 协议标签的配色类名由协议 id 推导，不写死协议表 */
function protocolClass(protocol: string) {
  return protocol.toLowerCase();
}
</script>

<template>
  <div class="agents-page">
    <header class="page-head">
      <div>
        <p class="eyebrow">AGENT WORKSHOP</p>
        <h1>谁来替你<br /><em>把想法做出来？</em></h1>
        <p class="page-lede">
          不自研 Agent。用现成的引擎，配上
          {{ protocols.map((p) => p.displayName).join(" / ") || "—" }}
          协议的模型。你只需要选，不需要装环境。
        </p>
      </div>
      <button class="btn primary" @click="modal = true"><Plus :size="16" /> 用它们造站</button>
    </header>

    <div class="agent-cards">
      <article v-for="agent in agents" :key="agent.id" class="agent-card" :style="{ '--agent-accent': agent.accent }">
        <div class="agent-card-top">
          <span class="agent-big-mark">{{ agent.name.slice(0, 1) }}</span>
          <span class="status-pill" :class="agent.enabled ? 'status-running' : 'status-draft'"><i /> {{ agent.enabled ? "在线" : "离线" }}</span>
        </div>
        <span class="eyebrow">{{ agent.vendor }} / V{{ agent.version }}</span>
        <h2>{{ agent.name }}</h2>
        <p>{{ agent.description }}</p>
        <div class="strength-row">
          <span v-for="p in agent.protocols" :key="p" class="protocol-pill" :class="protocolClass(p)">{{ app.protocolName(p) }}</span>
        </div>
        <div class="strength-row">
          <span v-for="s in agent.capabilities" :key="s" class="mini-tag">{{ s }}</span>
        </div>
        <div class="agent-model-list">
          <span class="eyebrow">支持模型</span>
          <div v-for="m in modelsOf(agent)" :key="m.id" class="agent-model-row">
            <span>{{ m.name }}</span>
            <small>{{ protocolNames(m.protocols) }} · {{ m.contextWindowLabel ?? "未填写" }} · 输出 {{ m.maxOutputTokens ?? "未填写" }}</small>
          </div>
          <div v-if="!modelsOf(agent).length" class="agent-model-row"><span class="muted">暂无可用模型</span></div>
        </div>
        <button class="btn ghost full" @click="modal = true">用 {{ agent.name }} 造站 <ArrowUpRight :size="14" /></button>
      </article>
    </div>

    <section class="models-section">
      <div class="section-title">
        <div><span class="eyebrow">MODEL CATALOG</span><h2>模型是原料。</h2></div>
        <span class="muted small">兼容性由协议推导：引擎声明 protocols，模型也声明 protocols，有交集就能搭配。列表里既有平台配好的模型，也有你自己在设置里添加的模型。</span>
      </div>
      <div class="model-table">
        <div class="model-row model-head"><span>模型</span><span>供应商</span><span>协议</span><span>上下文</span><span>能力</span><span>输出上限</span></div>
        <div v-for="m in models" :key="m.id" class="model-row">
          <div class="model-name">
            <Cpu :size="14" /><b>{{ m.name }}</b>
            <!-- 归属只看 category：平台模型所有人可用，我的模型走自己的 Key 与额度 -->
            <span class="mini-tag" :class="{ muted: !app.isSystemModel(m) }">{{ app.modelCategoryLabel(m) }}</span>
            <small>{{ m.note }}</small>
          </div>
          <span>{{ m.provider ?? "—" }}</span>
          <span class="chip-row">
            <span v-for="p in m.protocols" :key="p" class="protocol-pill" :class="protocolClass(p)">{{ app.protocolName(p) }}</span>
          </span>
          <span class="mono">{{ m.contextWindowLabel ?? "未填写" }}</span>
          <span class="capability"><Eye v-if="m.supportsVision" :size="13" /> {{ m.supportsVision ? "识图" : "文字" }}</span>
          <span class="mono">{{ m.maxOutputTokens ?? "未填写" }}</span>
        </div>
        <div v-if="!models.length" class="manage-empty">目录里还没有启用的模型。</div>
      </div>
    </section>

    <aside class="agents-note">
      <Sparkles :size="18" />
      <p>Agent 跑在独立工作区里，只能写当前站点。它看不到宿主文件、其他用户、Docker 或数据库。发布前还会过一遍安全检查。</p>
    </aside>

    <CreateSiteModal :open="modal" @close="modal = false" @created="modal = false" />
  </div>
</template>
