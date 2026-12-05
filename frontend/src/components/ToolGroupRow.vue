<script setup lang="ts">
import { computed, ref, watch } from "vue";
import {
  Check, ChevronRight, Circle, FileCode2, Loader2, ShieldCheck, Terminal, TriangleAlert
} from "lucide-vue-next";
import type { ToolEvent } from "@/types";

/**
 * 一次运行里的**全部**工具调用，合成一个可折叠区块。
 *
 * <p>为什么要有它：一次真运行会吐十几条 `tool` 事件（启动 harness、读文件、写文件、
 * 跑检查…）。一条一张卡铺开，正文就被挤到屏幕外面去了 —— 用户想看的是"改成了什么"，
 * 不是"改的每一步都长什么样"。所以这里<b>对外只留一行摘要</b>：
 *
 * ```
 * ▸ 工具调用 · 14 步
 * ```
 *
 * <p>四条显示规则：
 * <ol>
 *   <li><b>默认收起</b>。展开后每条一行，仍然是原来那张 `tool-card` 的样子。</li>
 *   <li><b>运行中</b>（`live`）额外露尾部 2 条已完成步骤当作"在动"的证据，
 *       其余仍然折叠 —— 既看得见进度，又不至于把正文顶下去。</li>
 *   <li><b>没正常结束</b>（`status !== 'done'`）的步骤<b>不参与折叠</b>：
 *       失败的红边加警告图标，还在跑的转圈，一律直接摊在摘要下面。
 *       出了问题必须一眼看见，不能藏在折叠里。</li>
 *   <li>一轮结束（`live` 由真变假）时自动收回折叠态，只留那一行摘要。</li>
 * </ol>
 *
 * <p>开合状态由组件自己持有：父组件不需要替它记着开没开。
 */
const props = defineProps<{
  /** 按到达顺序排列的工具事件（同一次运行的连续事件合成这一块） */
  tools: ToolEvent[];
  /** 这一轮还在跑：显示尾部预览 */
  live?: boolean;
}>();

/** 用户是否展开了全部步骤（默认收起） */
const open = ref(false);

/** 运行中亮出的尾部条数：够看出"在动"，又不足以挤走正文 */
const TAIL_SIZE = 2;

/** 没正常结束的步骤（失败 / 还在跑）：<b>不折叠</b>，永远摊在外面 */
const surfaced = computed(() => props.tools.filter((t) => t.status !== "done"));
/** 失败的条数："跑着"和"失败了"是两件事，摘要行上不能混成一句话 */
const failed = computed(() => props.tools.filter((t) => t.status === "failed"));
/** 还在跑的条数 */
const running = computed(() => props.tools.filter((t) => t.status === "running"));
/** 正常完成的步骤：只有这部分参与折叠 */
const finished = computed(() => props.tools.filter((t) => t.status === "done"));
/**
 * 收起状态下还能看见的尾部预览。
 *
 * <p>只从 `finished` 里取：正在跑的那条已经在 {@link surfaced} 里露过了，
 * 再取一遍就会在界面上出现两次。
 */
const tail = computed(() => (props.live ? finished.value.slice(-TAIL_SIZE) : []));

// 一轮结束 = 全部收起：收尾之后用户要看的正文，不是十四行过程
watch(
  () => props.live,
  (live) => { if (!live) open.value = false; }
);

function toggle() {
  open.value = !open.value;
}

/** 事件类型 → 图标（沿用原来那条 tool-card 的语义，不在这里发明新的） */
function iconOf(kind: string) {
  if (kind === "read" || kind === "write") return FileCode2;
  if (kind === "check") return ShieldCheck;
  if (kind === "run") return Terminal;
  return Circle;
}

/** 步骤时长：没有（还没跑完）就空着，不编一个 0ms 出来 */
function duration(event: ToolEvent) {
  return event.duration == null ? "" : `${event.duration}ms`;
}
</script>

<template>
  <div class="tool-stack">
    <!-- 摘要行：一整轮十几条事件，对外就只露这一行 -->
    <div
      class="tool-card tool-group-head"
      role="button"
      tabindex="0"
      :aria-expanded="open"
      :title="open ? '收起工具调用' : '展开全部工具调用'"
      @click="toggle"
      @keydown.enter.prevent="toggle"
      @keydown.space.prevent="toggle"
    >
      <span class="tool-icon">
        <ChevronRight :size="13" class="tool-group-arrow" :class="{ open }" />
      </span>
      <div>
        <b>工具调用 · {{ tools.length }} 步</b>
        <small v-if="failed.length">{{ failed.length }} 步失败</small>
        <small v-else-if="running.length">正在执行…</small>
        <small v-else>{{ finished.length }} 步已完成</small>
      </div>
      <span class="tool-duration">{{ open ? "收起" : "展开" }}</span>
    </div>

    <!-- 失败 / 还在跑：一条都不藏，永远摊在摘要下面 -->
    <div
      v-for="event in surfaced"
      :key="'step-' + event.id"
      class="tool-card"
      :class="event.status === 'failed' ? 'failed' : 'live-card'"
      :title="event.detail ?? ''"
    >
      <span class="tool-icon">
        <Loader2 v-if="event.status === 'running'" :size="13" class="spin" />
        <TriangleAlert v-else :size="13" />
      </span>
      <div>
        <b>{{ event.title }}</b>
        <small>{{ event.detail || (event.status === "running" ? "进行中…" : "未完成") }}</small>
      </div>
      <span class="tool-duration">{{ event.status === "running" ? "进行中" : duration(event) }}</span>
    </div>

    <!-- 展开：全部已完成的步骤，一条一行 -->
    <template v-if="open">
      <div v-for="event in finished" :key="event.id" class="tool-card" :title="event.detail ?? ''">
        <span class="tool-icon"><component :is="iconOf(event.kind)" :size="14" /></span>
        <div>
          <b>{{ event.title }}</b>
          <small>{{ event.detail }}</small>
        </div>
        <span class="tool-duration">{{ duration(event) }}</span>
        <Check :size="13" class="tool-check" />
      </div>
    </template>

    <!-- 收起但还在跑：只露尾部两条，让人看得见它在动 -->
    <template v-else-if="tail.length">
      <div
        v-for="event in tail"
        :key="'tail-' + event.id"
        class="tool-card live-card"
        :title="event.detail ?? ''"
      >
        <span class="tool-icon"><component :is="iconOf(event.kind)" :size="14" /></span>
        <div>
          <b>{{ event.title }}</b>
          <small>{{ event.detail }}</small>
        </div>
        <span class="tool-duration">{{ duration(event) }}</span>
      </div>
    </template>
  </div>
</template>
