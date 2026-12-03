<script setup lang="ts">
import { onMounted, ref } from "vue";
import { Users, Globe2, MessageSquare, ShieldAlert, LogOut, Ban, Power, AlertTriangle, Check } from "lucide-vue-next";
import { app } from "@/stores/app";
import { api, ApiError } from "@/lib/api";
import type { AdminOverview } from "@/types";

const data = ref<AdminOverview | null>(null);
const loading = ref(true);
const busy = ref("");

async function load() {
  loading.value = true;
  try {
    data.value = await api<AdminOverview>("/api/admin/overview");
  } catch (e) {
    app.notify(e instanceof ApiError ? e.message : "管理数据加载失败", "error");
  } finally {
    loading.value = false;
  }
}

onMounted(load);

async function forceLogout(id: string) {
  busy.value = id;
  try {
    await api(`/api/admin/users/${id}/force-logout`, { method: "POST", body: "{}" });
    app.notify("已强制下线该用户。", "success");
    await load();
  } catch (e) {
    app.notify(e instanceof ApiError ? e.message : "操作失败", "error");
  } finally { busy.value = ""; }
}

async function suspend(id: string) {
  busy.value = id;
  try {
    await api(`/api/admin/users/${id}/suspend`, { method: "POST", body: "{}" });
    app.notify("用户状态已更新。", "success");
    await load();
  } catch (e) {
    app.notify(e instanceof ApiError ? e.message : "操作失败", "error");
  } finally { busy.value = ""; }
}

async function offline(siteId: string) {
  busy.value = siteId;
  try {
    await api(`/api/admin/sites/${siteId}/offline`, { method: "POST", body: "{}" });
    app.notify("站点已强制下线。", "success");
    await load();
  } catch (e) {
    app.notify(e instanceof ApiError ? e.message : "操作失败", "error");
  } finally { busy.value = ""; }
}
</script>

<template>
  <div class="admin-page">
    <header class="page-head">
      <div>
        <p class="eyebrow">ADMIN / CONTROL ROOM</p>
        <h1>把边界，<br /><em>握在手里。</em></h1>
        <p class="page-lede">用户、会话、风险与站点。所有敏感操作都会留下审计记录。</p>
      </div>
      <span class="admin-badge"><span class="live-dot" /> 管理员模式</span>
    </header>

    <div v-if="data" class="admin-stats">
      <div><Users :size="16" /><b>{{ data.users }}</b><span>用户</span></div>
      <div><Globe2 :size="16" /><b>{{ data.sites }}</b><span>站点</span></div>
      <div><MessageSquare :size="16" /><b>{{ data.runs }}</b><span>会话</span></div>
      <div><ShieldAlert :size="16" /><b>{{ data.risks.length }}</b><span>风险标记</span></div>
      <div><span class="cost">¥{{ data.estimatedCost.toFixed(2) }}</span><span>本月模型估算</span></div>
    </div>

    <section class="admin-section">
      <div class="section-title">
        <div><span class="eyebrow">USERS</span><h2>所有人</h2></div>
        <span class="muted small">强制下线会吊销登录会话；封禁会阻止新运行。</span>
      </div>
      <div class="admin-table">
        <div class="admin-row admin-head-row"><span>用户</span><span>角色</span><span>站点</span><span>会话</span><span>状态</span><span>操作</span></div>
        <div v-for="u in data?.userList" :key="u.id" class="admin-row">
          <div class="admin-user"><span class="avatar avatar-sm">{{ u.name.slice(0, 1) }}</span><div><b>{{ u.name }}</b><small>{{ u.email }}</small></div></div>
          <span class="mini-tag">{{ u.role }}</span>
          <span class="mono">{{ u.siteCount }}</span>
          <span class="mono">{{ u.sessionCount }}</span>
          <span class="status-pill" :class="u.suspended ? 'status-failed' : 'status-running'"><i /> {{ u.suspended ? "已暂停" : "正常" }}</span>
          <div class="admin-actions">
            <button class="icon-button" title="强制下线" :disabled="busy === u.id" @click="forceLogout(u.id)"><LogOut :size="14" /></button>
            <button class="icon-button" title="暂停/恢复" :disabled="busy === u.id" @click="suspend(u.id)"><Ban :size="14" /></button>
          </div>
        </div>
      </div>
    </section>

    <section class="admin-section">
      <div class="section-title">
        <div><span class="eyebrow">RISK QUEUE</span><h2>AI 标记，人工决定。</h2></div>
        <span class="muted small">风险分数只是信号，不会自动封禁。</span>
      </div>
      <div class="risk-list">
        <article v-for="r in data?.risks" :key="r.id" class="risk-card">
          <span class="risk-score" :class="{ high: r.score > 60 }">{{ r.score }}</span>
          <div class="risk-main"><b>{{ r.user }} · {{ r.site }}</b><p>{{ r.reason }}</p><small>{{ new Date(r.createdAt).toLocaleString("zh-CN") }}</small></div>
          <div class="risk-actions">
            <button class="btn ghost sm" @click="app.notify('已标记为误报（演示）。')"><Check :size="13" /> 误报</button>
            <button class="btn danger sm" @click="offline('site_noise')"><Power :size="13" /> 下线站点</button>
          </div>
        </article>
      </div>
    </section>

    <aside class="admin-note"><AlertTriangle :size="17" /> 查看用户会话需要填写原因并写入审计。当前演示版只提供概览与操作入口。</aside>
  </div>
</template>
