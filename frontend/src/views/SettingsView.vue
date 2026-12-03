<script setup lang="ts">
import { computed, ref } from "vue";
import { KeyRound, Mail, ShieldCheck, Sparkles, LogOut, Check, X, Cpu, Lock } from "lucide-vue-next";
import { app } from "@/stores/app";

const quota = computed(() => app.quota.value);
const pct = computed(() => app.quotaPercent.value);
const reduced = ref(false);
const showKeys = ref(false);

const providers = [
  { id: "deepseek", name: "DeepSeek", protocol: "OpenAI", note: "平台免费额度默认供应商", free: true },
  { id: "qwen", name: "阿里云百炼", protocol: "OpenAI", note: "Qwen3 Coder", free: true },
  { id: "anthropic", name: "Anthropic", protocol: "Anthropic", note: "Claude Code 默认", free: false },
  { id: "openai", name: "OpenAI", protocol: "OpenAI", note: "GPT-5.1", free: false }
];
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
          <div><b>{{ app.state.user?.name }}</b><small>@{{ app.state.user?.handle }} · {{ app.state.user?.email }}</small></div>
          <span class="mini-tag">{{ app.state.user?.role === "ADMIN" ? "管理员" : "创作者" }}</span>
        </div>
        <div class="setting-line"><span><Mail :size="15" /> 登录方式</span><b>邮箱密码 + 魔法链接</b></div>
        <div class="setting-line"><span><ShieldCheck :size="15" /> 会话安全</span><b>HttpOnly Cookie · CSRF</b></div>
        <button class="btn ghost sm" @click="app.logout()"><LogOut :size="14" /> 退出登录</button>
      </section>

      <section class="settings-card">
        <div class="settings-head"><span class="eyebrow">QUOTA</span><h2>平台额度</h2></div>
        <div class="quota-big"><b>{{ quota ? Math.round(quota.remaining / 1000) : 500 }}k</b><span>/ {{ quota ? Math.round(quota.freeTokens / 1000) : 500 }}k tokens 剩余</span></div>
        <div class="quota-track large"><i :style="{ width: pct + '%' }" /></div>
        <p class="settings-note">额度用完后，需要添加自己的 API Key 才能继续。平台不收费，也不做订阅。</p>
        <div class="setting-line"><span><Sparkles :size="15" /> 本月已用</span><b>{{ quota?.usedTokens.toLocaleString() ?? 0 }} tokens</b></div>
        <div class="setting-line"><span><Cpu :size="15" /> 站点位置</span><b>{{ quota?.sitesUsed ?? 0 }} / {{ quota?.siteLimit ?? 2 }}</b></div>
      </section>

      <section class="settings-card wide">
        <div class="settings-head">
          <div><span class="eyebrow">MODEL ACCESS</span><h2>模型与 API Key</h2></div>
          <button class="btn ghost sm" @click="showKeys = !showKeys"><KeyRound :size="14" /> {{ showKeys ? "收起" : "管理 Key" }}</button>
        </div>
        <p class="settings-note">平台只支持 OpenAI 与 Anthropic 两种协议。平台 Key 由管理员维护；免费额度用完后，可以在这里接入自己的 Key。Key 使用 AES-GCM 加密，只显示末四位。</p>
        <div class="provider-list">
          <div v-for="p in providers" :key="p.id" class="provider-row">
            <span class="provider-mark">{{ p.name.slice(0, 1) }}</span>
            <div><b>{{ p.name }}</b><small>{{ p.protocol }} · {{ p.note }}</small></div>
            <span class="mini-tag" :class="{ muted: !p.free }">{{ p.free ? "平台额度" : "BYOK" }}</span>
            <button v-if="showKeys" class="btn ghost sm" @click="app.notify('Key 管理接口已预留，下一阶段接入 Model Gateway。')">
              <KeyRound :size="13" /> 添加 Key
            </button>
          </div>
        </div>
        <p class="settings-hint"><Lock :size="13" /> 当前版本还没有真正调用外部模型；Agent 使用本地模拟运行器，Key 不会离开这台机器。</p>
      </section>

      <section class="settings-card">
        <div class="settings-head"><span class="eyebrow">PREFERENCES</span><h2>界面</h2></div>
        <label class="toggle-row">
          <span><b>减少动效</b><small>关闭页面的位移与循环动画</small></span>
          <button class="switch" :class="{ on: reduced }" @click="reduced = !reduced"><i /></button>
        </label>
        <div class="setting-line"><span>语言</span><b>简体中文</b></div>
        <div class="setting-line"><span>默认 Agent</span><b>DSH</b></div>
      </section>

      <section class="settings-card danger-card">
        <div class="settings-head"><span class="eyebrow">DATA</span><h2>数据与离开</h2></div>
        <p class="settings-note">删除账号会清理你的站点、会话和 Git 仓库。V1 请先在「我的站点」里删除站点，再联系管理员。</p>
        <button class="btn danger sm" @click="app.notify('账号删除会在正式版提供；当前请先删除站点。', 'error')"><X :size="14" /> 删除账号</button>
      </section>
    </div>
  </div>
</template>
