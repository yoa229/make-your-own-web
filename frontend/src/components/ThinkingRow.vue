<script setup lang="ts">
import { computed } from "vue";
import { Sparkles } from "lucide-vue-next";

/**
 * 模型的「思考过程」，默认折成一行。
 *
 * <p>Anthropic 的 thinking 块 / DeepSeek 的 `reasoning_content` 都会实时推到
 * `StudioView`，在这里渲染成 `▸ 思考过程（1,842 字）`，点一下展开全文、再点收起。
 *
 * <p>展开状态由父组件持有（`open` + `toggle`）：思考行在流式阶段和落库后渲染在
 * 两个不同的位置，状态放在这里会随着组件重新挂载被重置。
 *
 * <p>文案统一成一行 `思考过程 · 1,842 字` —— 和工具块的 `工具调用 · 14 步`
 * 是同一个句式，两条折叠行并排时读起来才是一套东西。
 *
 * <p>样式全部复用 `base.css` 里已有的对话卡片类（`tool-stack` / `tool-card` /
 * `tool-icon` / `tool-duration` / `assistant-text`），不引入新的视觉风格。
 *
 * <p>思考内容**只用于展示**：它不是站点代码，绝不写进任何文件。
 */
const props = defineProps<{
  /** 已收到的思考内容（边收边变长） */
  text: string;
  /** 是否展开全文 */
  open: boolean;
}>();

const emit = defineEmits<{ (e: "toggle"): void }>();

const chars = computed(() => props.text.length.toLocaleString());
</script>

<template>
  <div v-if="text" class="tool-stack">
    <div
      class="tool-card"
      role="button"
      tabindex="0"
      :aria-expanded="open"
      @click="emit('toggle')"
      @keydown.enter.prevent="emit('toggle')"
      @keydown.space.prevent="emit('toggle')"
    >
      <span class="tool-icon"><Sparkles :size="14" /></span>
      <div>
        <b>思考过程 · {{ chars }} 字</b>
        <small>{{ open ? "已展开全文" : "不是正文" }}</small>
      </div>
      <span class="tool-duration">{{ open ? "收起" : "展开" }}</span>
    </div>
    <p v-if="open" class="assistant-text" v-text="text" />
  </div>
</template>
