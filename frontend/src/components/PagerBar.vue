<script setup lang="ts">
import { computed } from "vue";

/**
 * 通用翻页条：`‹ 上一页　第 1 / 3 页（共 12 条）　下一页 ›`。
 *
 * <p>管理台四张表（用户 / 审计 / 部署 / 待审核申请）与网站中心共用这一个组件，
 * 样式只用既有 class 拼（`.btn.ghost.sm` + `.muted.small`），
 * 不新增样式类、也不动 `base.css` 的样式体系。
 *
 * <p>页码一律是<b>后端契约的 0 基</b>：`page` / `pages` 原样传进来，组件内部只在
 * 显示时 +1，并单独处理 `total === 0`（此时后端 `pages` 是 0，不能显示"第 1 / 0 页"）。
 *
 * <p>组件自己<b>不发请求</b>：它只 `emit('change', 目标页码)`，由页面决定拉哪块数据。
 */
const props = defineProps<{
  /** 当前页，0 基 */
  page: number;
  /** 总页数（后端 `pages`；`total === 0` 时是 0） */
  pages: number;
  /** 过滤后的总条数（后端 `total`，不是本页行数） */
  total: number;
  /** 正在请求：两个按钮都先禁用，避免连点把翻页串成一串请求 */
  busy?: boolean;
}>();

const emit = defineEmits<{ change: [page: number] }>();

/** 显示用的页码：total 为 0 时是 0，而不是硬说"第 1 页" */
const current = computed(() => (props.total > 0 ? props.page + 1 : 0));
const canPrev = computed(() => !props.busy && props.page > 0);
const canNext = computed(() => !props.busy && props.page < props.pages - 1);

function goto(target: number) {
  if (props.busy || target < 0 || target === props.page) return;
  emit("change", target);
}
</script>

<template>
  <!--
    只覆盖这一行的排布，用的是内联样式（和 .admin-row 的列宽覆盖同一套做法）：
    组件库之外不新增样式类，也不往 base.css 里塞东西。
  -->
  <div
    style="display: flex; align-items: center; justify-content: flex-end; gap: 10px; padding: 12px 4px 2px"
  >
    <button class="btn ghost sm" :disabled="!canPrev" @click="goto(page - 1)">‹ 上一页</button>
    <span class="muted small">第 {{ current }} / {{ pages }} 页（共 {{ total }} 条）</span>
    <button class="btn ghost sm" :disabled="!canNext" @click="goto(page + 1)">下一页 ›</button>
  </div>
</template>
