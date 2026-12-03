<script setup lang="ts">
import { onMounted, ref } from "vue";
import { useRoute, useRouter } from "vue-router";
import { Loader2, AlertTriangle } from "lucide-vue-next";
import { app } from "@/stores/app";
import { ApiError } from "@/lib/api";

const route = useRoute();
const router = useRouter();
const error = ref("");

onMounted(async () => {
  const token = String(route.query.token ?? "");
  if (!token) {
    error.value = "链接不完整，请重新获取。";
    return;
  }
  try {
    await app.consumeMagic(token);
    router.replace("/");
  } catch (e) {
    error.value = e instanceof ApiError ? e.message : "链接已失效，请重新获取。";
  }
});
</script>

<template>
  <div class="magic-page">
    <div v-if="!error" class="magic-state">
      <Loader2 :size="24" class="spin" />
      <h1>正在打开你的工作台…</h1>
      <p>验证一次性链接，只需要一秒钟。</p>
    </div>
    <div v-else class="magic-state">
      <AlertTriangle :size="24" />
      <h1>这个链接没有打开。</h1>
      <p>{{ error }}</p>
      <RouterLink to="/login" class="btn primary">回到登录</RouterLink>
    </div>
  </div>
</template>
