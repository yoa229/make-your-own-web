<script setup lang="ts">
import { computed } from "vue";
import { useRoute } from "vue-router";
import {
  LayoutDashboard, Compass, Globe2, Sparkles, Settings,
  ShieldCheck, LogOut, X, ArrowUpRight, Plus,
  PanelLeftClose, PanelLeftOpen
} from "lucide-vue-next";
import { app } from "@/stores/app";

/**
 * `open` —— 窄屏抽屉是否滑出（≤860px，老逻辑不变）。
 * `collapsed` —— 宽屏下的收起状态：248px/220px 压到 64px 窄条，只留图标。
 *                状态由 `App.vue` 持有并写入 localStorage，这里只负责呈现。
 */
defineProps<{ open: boolean; collapsed?: boolean }>();
const emit = defineEmits<{ close: []; toggle: [] }>();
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

/**
 * 收起态下文字整行隐藏，名称靠 `title`（原生提示）+ `data-label`
 * （`base.css` 里的轻量 tooltip）兜住；徽标数字也跟着进 tooltip，
 * 不然「我的站点 2/3」在窄条里就丢了。
 */
function hintOf(label: string, badge?: string) {
  return badge ? `${label} · ${badge}` : label;
}
</script>

<template>
  <aside
    id="app-sidebar"
    class="sidebar"
    :class="{ 'is-open': open, 'is-collapsed': collapsed }"
    aria-label="站点导航"
  >
    <div class="sidebar-head">
      <RouterLink to="/" class="brand" :title="collapsed ? '织站 · 工作台' : undefined" @click="emit('close')">
        <span class="brand-mark"><i /><i /><i /><i /></span>
        <span class="brand-type">织站<small>LOOM</small></span>
      </RouterLink>
      <button class="icon-button sidebar-close" type="button" aria-label="关闭导航" @click="emit('close')">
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
        :title="collapsed ? hintOf(item.label, item.badge) : undefined"
        :aria-label="collapsed ? hintOf(item.label, item.badge) : undefined"
        :data-label="hintOf(item.label, item.badge)"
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
        :title="collapsed ? '管理后台' : undefined"
        :aria-label="collapsed ? '管理后台' : undefined"
        data-label="管理后台"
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

    <!--
      收起 / 展开键：两种状态共用同一位置（用户卡片正上方，靠底），
      收起后按钮也跟着变成 44px 居中的窄键 —— 位置对得上，不会找不到。
      窄屏（≤860px）走抽屉，这一排由 CSS 隐藏。
    -->
    <div class="side-collapse-row">
      <button
        v-if="!collapsed"
        class="side-collapse"
        type="button"
        title="收起侧栏"
        aria-label="收起侧栏"
        aria-controls="app-sidebar"
        aria-expanded="true"
        @click="emit('toggle')"
      >
        <PanelLeftClose :size="16" />
        <span class="side-collapse-label">收起侧栏</span>
      </button>
      <button
        v-else
        class="side-collapse"
        type="button"
        title="展开侧栏"
        aria-label="展开侧栏"
        aria-controls="app-sidebar"
        aria-expanded="false"
        data-label="展开侧栏"
        @click="emit('toggle')"
      >
        <PanelLeftOpen :size="16" />
      </button>
    </div>

    <div class="side-user">
      <span
        class="avatar"
        :title="collapsed ? `${app.state.user?.nickname}${app.state.user?.username ? ` (@${app.state.user?.username})` : ''}` : undefined"
      >{{ app.state.user?.initial }}</span>
      <div>
        <b>{{ app.state.user?.nickname }}</b>
        <small v-if="app.state.user?.username">@{{ app.state.user?.username }}</small>
      </div>
      <button class="icon-button" type="button" title="退出登录" aria-label="退出登录" @click="app.logout()">
        <LogOut :size="16" />
      </button>
    </div>
  </aside>
  <div v-if="open" class="sidebar-scrim" @click="emit('close')" />
</template>
