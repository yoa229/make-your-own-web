<script setup lang="ts">
import { computed } from "vue";
import { useRoute } from "vue-router";
import {
  LayoutDashboard, Compass, Globe2, Sparkles, Settings,
  ShieldCheck, LogOut, X, ArrowUpRight, Plus
} from "lucide-vue-next";
import { app } from "@/stores/app";

defineProps<{ open: boolean }>();
const emit = defineEmits<{ close: [] }>();
const route = useRoute();

/** 位置数字全部来自 `/api/users/me/quota`（不数 sites.length） */
const used = computed(() => app.sitesUsed.value);
const limit = computed(() => app.siteLimit.value);
const slotsLeft = computed(() => app.slotsLeft.value);
const pct = computed(() => Math.min(100, Math.round((used.value / Math.max(1, limit.value)) * 100)));

/**
 * 引擎在线数。
 *
 * <p>优先用完整目录（`GET /api/agents`）：只有当前页面确实需要目录时才会有。
 * 没拉到时退回公开目录（`GET /api/public/agents`）—— 它只含启用中的引擎，
 * 所以这时候只能报「N 个引擎可用」，不能编一个总数出来。
 * 侧边栏自己两个都不请求：都没有时整行不显示。
 */
const agents = computed(() => app.agents.value);
const publicEngineCount = computed(() => app.publicAgents.value.length);
const engineOnline = computed(() =>
  agents.value.length ? agents.value.filter((a) => a.enabled).length : publicEngineCount.value
);

const nav = computed(() => [
  { to: "/", label: "工作台", icon: LayoutDashboard },
  { to: "/center", label: "网站中心", icon: Compass },
  { to: "/sites", label: "我的站点", icon: Globe2, badge: `${used.value}/${limit.value}` },
  { to: "/agents", label: "Agent 工坊", icon: Sparkles },
  { to: "/settings", label: "设置", icon: Settings }
]);

function isActive(path: string) {
  if (path === "/") return route.path === "/";
  return route.path.startsWith(path);
}
</script>

<template>
  <aside class="sidebar" :class="{ 'is-open': open }">
    <div class="sidebar-head">
      <RouterLink to="/" class="brand" @click="emit('close')">
        <span class="brand-mark"><i /><i /><i /><i /></span>
        <span class="brand-type">织站<small>LOOM</small></span>
      </RouterLink>
      <button class="icon-button sidebar-close" aria-label="关闭导航" @click="emit('close')">
        <X :size="18" />
      </button>
    </div>

    <nav class="side-nav" aria-label="主导航">
      <RouterLink
        v-for="item in nav"
        :key="item.to"
        :to="item.to"
        class="side-link"
        :class="{ active: isActive(item.to) }"
        @click="emit('close')"
      >
        <component :is="item.icon" :size="17" />
        <span>{{ item.label }}</span>
        <em v-if="item.badge">{{ item.badge }}</em>
      </RouterLink>
      <RouterLink
        v-if="app.state.user?.role === 'ADMIN'"
        to="/admin"
        class="side-link"
        :class="{ active: isActive('/admin') }"
        @click="emit('close')"
      >
        <ShieldCheck :size="17" />
        <span>管理后台</span>
      </RouterLink>
    </nav>

    <div class="side-spacer" />

    <section class="quota-card">
      <div class="quota-head">
        <span>站点位置</span>
        <b>{{ used }} / {{ limit }}</b>
      </div>
      <div class="quota-track"><i :style="{ width: pct + '%' }" /></div>
      <p v-if="slotsLeft > 0">还空着 {{ slotsLeft }} 个位置，留给下一个念头。</p>
      <p v-else>位置都满了。删除一个后可继续。</p>
      <RouterLink v-if="slotsLeft > 0" to="/" class="quota-link" @click="emit('close')">
        <Plus :size="14" /> 开始造站
      </RouterLink>
      <RouterLink v-else to="/sites" class="quota-link" @click="emit('close')">
        管理站点 <ArrowUpRight :size="14" />
      </RouterLink>
    </section>

    <!--
      引擎数量：完整目录（`GET /api/agents`）优先，没拉到就用公开目录
      （`GET /api/public/agents`）兜底。侧边栏自己不请求任何一个，
      两份都没有时整行不显示 —— 不编一个「0 / 0」出来。
    -->
    <div v-if="engineOnline" class="agent-status">
      <span class="live-dot" />
      <span v-if="agents.length">Agent 在线 {{ engineOnline }} / {{ agents.length }}</span>
      <span v-else>{{ engineOnline }} 个引擎可用</span>
    </div>

    <div class="side-user">
      <span class="avatar">{{ app.state.user?.initial }}</span>
      <div>
        <b>{{ app.state.user?.nickname }}</b>
        <small v-if="app.state.user?.username">@{{ app.state.user?.username }}</small>
      </div>
      <button class="icon-button" title="退出登录" @click="app.logout()">
        <LogOut :size="16" />
      </button>
    </div>
  </aside>
  <div v-if="open" class="sidebar-scrim" @click="emit('close')" />
</template>
