<script setup lang="ts">
import { RouterLink } from "vue-router";
import { ArrowUpRight, Menu, X } from "lucide-vue-next";
import { ref } from "vue";

const open = ref(false);
</script>

<template>
  <header class="public-nav">
    <RouterLink to="/" class="brand public-brand">
      <span class="brand-mark"><i /><i /><i /><i /></span>
      <span class="brand-type">织站<small>LOOM</small></span>
    </RouterLink>
    <nav :class="{ open }">
      <RouterLink to="/center" @click="open = false">网站中心</RouterLink>
      <a href="/#how" @click="open = false">怎么造站</a>
      <RouterLink to="/login" class="nav-login" @click="open = false">进入工作台 <ArrowUpRight :size="14" /></RouterLink>
    </nav>
    <button class="icon-button public-menu" aria-label="菜单" @click="open = !open">
      <X v-if="open" :size="20" /><Menu v-else :size="20" />
    </button>
  </header>
</template>
