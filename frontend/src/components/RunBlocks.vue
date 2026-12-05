<script setup lang="ts">
import { computed, ref, watch } from "vue";
import { Loader2 } from "lucide-vue-next";
import { renderMarkdown } from "@/lib/markdown";
import type { ToolEvent } from "@/types";
import ThinkingRow from "@/components/ThinkingRow.vue";
import ToolGroupRow from "@/components/ToolGroupRow.vue";

/**
 * 一条 assistant 回复的**完整渲染**：思考 / 工具 / 正文三类块，一次组装。
 *
 * <p>为什么要有这个组件：同一段输出在两个地方渲染 —— 运行中的 live 气泡（SSE 边到边追加）
 * 和运行结束后落库的 assistant 消息。以前这两处各写了一套模板，改一处忘一处。
 * 现在两边都只放一个 `<RunBlocks>`，长得必然一样。
 *
 * <p>块的顺序是 思考 → 工具 → 正文：
 * <ul>
 *   <li>思考与工具都是<b>过程</b>，折成一行放上面（各自组件内部管开合）；</li>
 *   <li>正文是<b>结果</b>，永远是主体，走 {@link renderMarkdown} 渲染成真正的
 *       HTML（标题、列表、代码块…），而不是把 `##`、`**` 这些原始字符怼在屏幕上。</li>
 * </ul>
 *
 * <p>三类块之间用一条虚线分开（样式在 `base.css` 的 `.run-blocks`），
 * 一屏里三层信息不至于糊成一坨。
 *
 * <p><b>安全</b>：正文的 `v-html` 只吃 {@link renderMarkdown} 的输出 ——
 * 那个函数先转义再替换，标签只可能来自它自己的模板。**不要**在这里改传原文。
 */
const props = withDefaults(
  defineProps<{
    /** 模型吐的思考内容（后端不持久化，只在本次运行内有效） */
    thinking?: string;
    /** 工具事件，按到达顺序 */
    tools?: ToolEvent[];
    /** 正文原文（Markdown） */
    content?: string;
    /** 这一轮还在跑 */
    live?: boolean;
    /** 运行中的阶段文案（`正在理解你的想法`…），只有 live 时有意义 */
    status?: string;
  }>(),
  {
    thinking: "",
    tools: () => [],
    content: "",
    live: false,
    status: ""
  }
);

/** 思考行是否展开。跟着这一轮走：运行结束就收回去，正文才是主角 */
const thinkingOpen = ref(false);

/** 正文 HTML。纯函数渲染，每来一个 delta 全量重算也没问题（半截围栏按没收尾处理） */
const html = computed(() => renderMarkdown(props.content));

// 一轮结束 = 思考行默认收起（落库后挂到 assistant 消息上也是新的组件实例，同样从这里收）
watch(
  () => props.live,
  (live) => { if (!live) thinkingOpen.value = false; }
);
</script>

<template>
  <div v-if="thinking || tools.length || html || (live && status)" class="run-blocks">
    <!-- 1. 思考：默认一行，点开看全文 -->
    <ThinkingRow
      v-if="thinking"
      :text="thinking"
      :open="thinkingOpen"
      @toggle="thinkingOpen = !thinkingOpen"
    />

    <!-- 2. 工具：十几条事件合成一个折叠块（失败的单独提出来，不藏） -->
    <ToolGroupRow v-if="tools.length" :tools="tools" :live="live" />

    <!-- 3. 正文：Markdown 渲染成 HTML。内容来自上面的纯函数，安全 -->
    <div v-if="html" class="md-body" v-html="html" />

    <!-- 运行中的阶段行：让人知道它在动，而不是卡住了 -->
    <p v-if="live && status" class="agent-thinking">
      <Loader2 :size="14" class="spin" /> {{ status }}<span class="thinking-dots">…</span>
    </p>
  </div>
</template>
