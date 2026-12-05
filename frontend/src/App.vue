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
    <AppSidebar :open="sidebarOpen" @close="sidebarOpen = false" />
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
