<script setup lang="ts">
import { computed, onMounted, ref, watch } from "vue";
import { useRoute } from "vue-router";
import { app } from "@/stores/app";
import AppSidebar from "@/components/AppSidebar.vue";
import AppTopbar from "@/components/AppTopbar.vue";
import PublicNav from "@/components/PublicNav.vue";
import ToastStack from "@/components/ToastStack.vue";

const route = useRoute();
const sidebarOpen = ref(false);
const authPage = computed(() => ["login", "magic"].includes(String(route.name)));
const showShell = computed(() => !!app.state.user && !authPage.value);

/**
 * 侧栏收起状态 —— 纯前端本地偏好，不进任何接口。
 *
 * <p>收起只是把侧栏从 248px（≤1080px 时 220px）压到 64px 的窄条、只留图标，
 * 宽度和图标态写在 `base.css` 的 `.sidebar.is-collapsed` 里；这里是唯一的状态源，
 * 主内容区是 `flex: 1` 的兄弟节点，会自己跟着让位，不需要额外算宽度。
 *
 * <p>存 `localStorage`，刷新 / 切路由都保持（`App` 不随路由重建）。
 * 窄屏（≤860px）侧栏本来就走抽屉，收起状态在那边由 CSS 的
 * `@media (min-width: 861px)` 挡掉，不跟抽屉打架。
 */
const SIDEBAR_COLLAPSE_KEY = "loom.sidebar.collapsed";

function readSidebarCollapsed() {
  try {
    return window.localStorage.getItem(SIDEBAR_COLLAPSE_KEY) === "1";
  } catch {
    return false; // 存储被禁用（隐私模式）时退回展开，功能本身照常可用
  }
}

const sidebarCollapsed = ref(readSidebarCollapsed());

watch(sidebarCollapsed, (collapsed) => {
  try {
    window.localStorage.setItem(SIDEBAR_COLLAPSE_KEY, collapsed ? "1" : "0");
  } catch {
    /* 存不下就算了：本次会话内依然生效，不弹错 */
  }
});

onMounted(() => app.init());

/**
 * 布局常驻组件（侧边栏 / 顶栏）只消费一份数据：站点位置配额。
 *
 * <p>由布局在拿到登录态之后拉一次，`AppSidebar` / `AppTopbar` 自己不再发请求；
 * 各页面需要配额时也调 `loadQuota()`，同一时刻的重复调用由 store 去重。
 */
watch(
  () => app.state.user?.id,
  (id) => {
    if (id) void app.loadQuota();
  },
  { immediate: true }
);
</script>

<template>
  <div v-if="showShell" class="app-shell">
    <AppSidebar
      :open="sidebarOpen"
      :collapsed="sidebarCollapsed"
      @close="sidebarOpen = false"
      @toggle="sidebarCollapsed = !sidebarCollapsed"
    />
    <div class="app-main">
      <AppTopbar @menu="sidebarOpen = true" />
      <main class="app-content" :class="{ 'studio-content': route.name === 'studio' }">
        <RouterView />
      </main>
    </div>
  </div>
  <div v-else class="public-shell">
    <PublicNav v-if="!authPage" />
    <RouterView />
  </div>
  <ToastStack />
</template>
