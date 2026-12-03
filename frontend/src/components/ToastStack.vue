<script setup lang="ts">
import { app } from "@/stores/app";
import { CheckCircle2, AlertTriangle, Info, X } from "lucide-vue-next";
</script>

<template>
  <div class="toast-stack" aria-live="polite">
    <div v-for="toast in app.state.toasts" :key="toast.id" class="toast" :class="'toast-' + toast.kind">
      <CheckCircle2 v-if="toast.kind === 'success'" :size="17" />
      <AlertTriangle v-else-if="toast.kind === 'error'" :size="17" />
      <Info v-else :size="17" />
      <span>{{ toast.message }}</span>
      <button class="toast-x" @click="app.state.toasts.splice(app.state.toasts.findIndex(t => t.id === toast.id), 1)">
        <X :size="13" />
      </button>
    </div>
  </div>
</template>
