<script setup lang="ts">
import { computed, ref } from "vue";
import { Sparkles, ArrowUpRight, Cpu, Eye, Check, Plus } from "lucide-vue-next";
import { app } from "@/stores/app";
import CreateSiteModal from "@/components/CreateSiteModal.vue";

const modal = ref(false);
const agents = computed(() => app.agents.value);
const models = computed(() => app.models.value);
</script>

<template>
  <div class="agents-page">
    <header class="page-head">
      <div>
        <p class="eyebrow">AGENT WORKSHOP / 02</p>
        <h1>谁来替你<br /><em>把想法做出来？</em></h1>
        <p class="page-lede">不自研 Agent。用 DSH 或 Claude Code，配上 OpenAI / Anthropic 协议的模型。你只需要选，不需要装环境。</p>
      </div>
      <button class="btn primary" @click="modal = true"><Plus :size="16" /> 用它们造站</button>
    </header>

    <div class="agent-cards">
      <article v-for="agent in agents" :key="agent.id" class="agent-card" :style="{ '--agent-accent': agent.accent }">
        <div class="agent-card-top">
          <span class="agent-big-mark">{{ agent.name.slice(0, 1) }}</span>
          <span class="status-pill status-running"><i /> {{ agent.status === "ready" ? "在线" : "离线" }}</span>
        </div>
        <span class="eyebrow">{{ agent.vendor }} / V{{ agent.version }}</span>
        <h2>{{ agent.name }}</h2>
        <p>{{ agent.description }}</p>
        <div class="strength-row">
          <span v-for="s in agent.strengths" :key="s" class="mini-tag">{{ s }}</span>
        </div>
        <div class="agent-model-list">
          <span class="eyebrow">支持模型</span>
          <div v-for="m in models.filter(x => agent.models.includes(x.id))" :key="m.id" class="agent-model-row">
            <span>{{ m.name }}</span><small>{{ m.protocol }} · {{ m.context }}</small>
          </div>
        </div>
        <button class="btn ghost full" @click="modal = true">用 {{ agent.name }} 造站 <ArrowUpRight :size="14" /></button>
      </article>
    </div>

    <section class="models-section">
      <div class="section-title">
        <div><span class="eyebrow">MODEL CATALOG</span><h2>模型是原料。</h2></div>
        <span class="muted small">平台免费额度只覆盖标注「免费额度」的模型；其余需要 BYOK。</span>
      </div>
      <div class="model-table">
        <div class="model-row model-head"><span>模型</span><span>供应商</span><span>协议</span><span>上下文</span><span>能力</span><span>费用</span></div>
        <div v-for="m in models" :key="m.id" class="model-row">
          <div class="model-name"><Cpu :size="14" /><b>{{ m.name }}</b><small>{{ m.note }}</small></div>
          <span>{{ m.provider }}</span>
          <span class="protocol-pill" :class="m.protocol.toLowerCase()">{{ m.protocol }}</span>
          <span class="mono">{{ m.context }}</span>
          <span class="capability"><Eye v-if="m.supportsVision" :size="13" /> {{ m.supportsVision ? "识图" : "文字" }}</span>
          <span class="mini-tag" :class="{ muted: !m.platformFree }">{{ m.platformFree ? "免费额度" : "BYOK" }}</span>
        </div>
      </div>
    </section>

    <aside class="agents-note">
      <Sparkles :size="18" />
      <p>Agent 跑在独立工作区里，只能写当前站点。它看不到宿主文件、其他用户、Docker 或数据库。发布前还会过一遍安全检查。</p>
    </aside>

    <CreateSiteModal :open="modal" @close="modal = false" @created="modal = false" />
  </div>
</template>
