<script setup lang="ts">
import { computed, onMounted, ref } from "vue";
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
