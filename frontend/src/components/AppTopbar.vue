<script setup lang="ts">
import { computed, ref } from "vue";
import { useRoute } from "vue-router";
import { Menu, Search, ChevronDown, Command, Bell } from "lucide-vue-next";
import { app } from "@/stores/app";

const emit = defineEmits<{ menu: [] }>();
const route = useRoute();
const menuOpen = ref(false);

const title = computed(() => {
  if (route.name === "studio") return "铸造台";
  if (route.name === "site") return "站点详情";
  if (route.name === "sites") return "我的站点";
  if (route.name === "center") return "网站中心";
  if (route.name === "agents") return "Agent 工坊";
  if (route.name === "settings") return "设置";
  if (route.name === "admin") return "管理后台";
  return "工作台";
});

/** 位置数字全部来自 `/api/users/me/quota` */
const used = computed(() => app.sitesUsed.value);
const limit = computed(() => app.siteLimit.value);
const slotsLeft = computed(() => app.slotsLeft.value);
const pct = computed(() => Math.min(100, Math.round((used.value / Math.max(1, limit.value)) * 100)));
</script>

<template>
  <header class="topbar-app">
    <div class="topbar-left">
      <button class="icon-button menu-button" aria-label="打开导航" @click="emit('menu')">
        <Menu :size="19" />
      </button>
      <span class="crumb">织站 <i>/</i> {{ title }}</span>
    </div>

    <div class="topbar-right">
      <button class="search-pill" @click="app.notify('全局搜索正在做，先用网站中心和站点列表。')">
        <Search :size="15" />
        <span>搜索站点、会话</span>
        <kbd><Command :size="11" /> K</kbd>
      </button>
      <div class="token-pill" :title="`站点位置还剩 ${slotsLeft} 个`">
        <span>站点位置</span>
        <b>{{ used }}/{{ limit }}</b>
        <i :style="{ width: pct + '%' }" />
      </div>
      <button class="icon-button" aria-label="通知" @click="app.notify('通知还没有接上后端，先不编一个未读数。')">
        <Bell :size="18" />
      </button>
      <div class="user-menu">
        <button class="user-trigger" @click="menuOpen = !menuOpen">
          <span class="avatar avatar-sm">{{ app.state.user?.initial }}</span>
          <ChevronDown :size="14" />
        </button>
        <div v-if="menuOpen" class="user-pop">
          <div class="user-pop-head">
            <b>{{ app.state.user?.nickname }}</b>
            <small>{{ app.state.user?.email }}</small>
          </div>
          <RouterLink to="/settings" @click="menuOpen = false">设置</RouterLink>
          <RouterLink v-if="app.state.user?.role === 'ADMIN'" to="/admin" @click="menuOpen = false">管理后台</RouterLink>
          <button @click="app.logout()">退出登录</button>
        </div>
      </div>
    </div>
  </header>
</template>
