<script setup lang="ts">
import { computed, onMounted, ref } from "vue";
import { Sparkles, ArrowUpRight, Cpu, Eye, Plus, AlertTriangle } from "lucide-vue-next";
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

/** 不可用的引擎（命令解析不到）不能造站 —— 这里统一判断，模板里只读结果 */
function usable(agent: Agent): boolean {
  return agent.enabled && app.isEngineAvailable(agent);
}

/**
 * 这个引擎是不是<b>不受平台沙箱限制</b>的 harness。
 *
 * <p>判据只有后端下发的 `sandboxed`：`kind='cli'` 的引擎如果命令里没有工具白名单 /
 * 权限模式 / 平台受限设置，它就是一个普通的子进程 —— 能读写<b>整台机器</b>的文件，
 * 不只是当前站点目录。`kind='llm'` 不在这里（平台自己发 HTTP 请求，没有进程可越界）。
 *
 * <p>为什么单独拿出来：这是平台里唯一一处"配置本身带着安全风险"的提示，
 * 用户必须在使用前看到，而不是靠"没看到角标"去推断。
 */
function unrestricted(agent: Agent): boolean {
  return agent.kind === "cli" && !agent.sandboxed;
}

/** 卡片右上角的状态：未安装 > 停用 > 在线 */
function stateLabel(agent: Agent): string {
  if (!app.isEngineAvailable(agent)) return "未安装";
  return agent.enabled ? "在线" : "离线";
}

function stateClass(agent: Agent): string {
  if (!app.isEngineAvailable(agent)) return "status-draft";
  return agent.enabled ? "status-running" : "status-draft";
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
      <article
        v-for="agent in agents"
        :key="agent.id"
        class="agent-card"
        :class="{ 'agent-card-disabled': !usable(agent) }"
        :style="{ '--agent-accent': agent.accent }"
      >
        <div class="agent-card-top">
          <span class="agent-big-mark">{{ agent.name.slice(0, 1) }}</span>
          <span class="status-pill" :class="stateClass(agent)"><i /> {{ stateLabel(agent) }}</span>
        </div>
        <span class="eyebrow">{{ agent.vendor }} / V{{ agent.version }}</span>
        <h2>{{ agent.name }}</h2>
        <!-- 引擎类型：真 harness（起外部进程）还是平台直连模型 API -->
        <span class="mini-tag" :class="{ muted: agent.kind !== 'cli' }">{{ app.engineKindLabel(agent.kind) }}</span>
        <!--
          受限模式：命令里下发了工具白名单 / 权限模式 / 平台受限设置（sandboxed）。
          只给文件工具、站外写入由 harness 直接拒绝；平台跑完还会核查站点目录之外有没有被改动。
          后端没给这个字段时不显示 —— 不编造"已经关住了"。
        -->
        <span
          v-if="agent.sandboxed"
          class="mini-tag sandboxed-tag"
          title="受限模式：只给文件工具（无 Bash / 无网络），站外写入直接拒绝；平台跑完还会核查站点目录之外是否被改动"
        >受限模式</span>
        <span
          v-else-if="unrestricted(agent)"
          class="mini-tag muted"
          title="没有下发工具白名单 / 权限模式 / 平台受限设置：这个 harness 是一个普通子进程"
        >不受沙箱限制</span>
        <p>{{ agent.description }}</p>
        <!--
          不受限的 harness 必须显式警告：它会以服务进程的身份跑在这台机器上，
          能读到站点目录之外的一切（源码、配置、数据库口令、其他用户的数据）。
          这里不禁用它 —— 该不该用是管理员/用户的决定，平台的责任是把风险说清楚。
          用 div 而不是 p：`.agent-card > p` 是描述文字的弱化样式（muted / min-height），
          而这条提示要显眼 —— 它是唯一一处"配置自带安全风险"的提示。
        -->
        <div v-if="unrestricted(agent)" class="form-error" style="display: flex; gap: 7px; align-items: flex-start">
          <AlertTriangle :size="13" style="flex: 0 0 auto; margin-top: 2px" />
          <span>该引擎不受平台沙箱限制，运行时可访问整台机器的文件。仅建议在容器内使用。</span>
        </div>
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
        <p v-if="!usable(agent)" class="muted small">
          这个引擎的 harness 还没装在这台服务器上（{{ app.engineKindLabel(agent.kind) }}），暂时不能用来造站。
        </p>
        <button class="btn ghost full" :disabled="!usable(agent)" @click="modal = true">
          {{ usable(agent) ? `用 ${agent.name} 造站` : "未安装" }} <ArrowUpRight :size="14" />
        </button>
      </article>
    </div>

    <section class="models-section">
      <div class="section-title">
        <div><span class="eyebrow">MODEL CATALOG</span><h2>模型是原料。</h2></div>
        <span class="muted small">兼容性由协议推导：引擎声明 protocols，模型也声明 protocols，有交集就能搭配。列表里既有<b>平台模型</b>（平台提供、所有人共享），也有你在设置页添加的<b>我的模型</b>。</span>
      </div>
      <div class="model-table">
        <div class="model-row model-head"><span>模型</span><span>供应商</span><span>协议</span><span>上下文</span><span>能力</span><span>输出上限</span></div>
        <div v-for="m in models" :key="m.id" class="model-row">
          <div class="model-name">
            <Cpu :size="14" /><b>{{ m.name }}</b>
            <!-- 徽标只认 category：平台模型所有人可用（平台出 Key、走平台额度）；我的模型走自己的 Key -->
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
      <p>
        Agent 跑在自己的工作区里，正常情况下只写当前站点，看不到宿主文件、其他用户、Docker 或数据库。
        标了「不受沙箱限制」的引擎是例外：它就是个能碰整台机器的进程，只建议放在容器里跑。
      </p>
    </aside>

    <CreateSiteModal :open="modal" @close="modal = false" @created="modal = false" />
  </div>
</template>
