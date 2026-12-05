<script setup lang="ts">
import { computed, onMounted, reactive, ref } from "vue";
import { Search, SlidersHorizontal, ArrowUpRight, X } from "lucide-vue-next";
import { app } from "@/stores/app";
import SiteCard from "@/components/SiteCard.vue";
import PagerBar from "@/components/PagerBar.vue";
import { adoptPage, pagingState } from "@/lib/paging";
import type { CenterSort, PublicSite } from "@/types";

/**
 * 一页 12 个站点：网格是 3 列（`.center-grid`），正好 4 整行。
 *
 * <p>页大小交给后端也没关系（默认 20、上限 100、越界自动夹紧），
 * 但 12 是"最后一行也填满"的那个数。
 */
const PAGE_SIZE = 12;

/** 分类筛选条里"不筛"的那一项。它<b>不是</b>一个分类，所以不会作为 category 参数发出去 */
const ALL = "全部";

/** 这一页的站点（`GET /api/public/center` 的 `items`），不是全量 */
const items = ref<PublicSite[]>([]);
const paging = reactive(pagingState(PAGE_SIZE));
const loading = ref(false);
const category = ref<string>(ALL);
const sort = ref<CenterSort>("latest");
/** 只对<b>这一页</b>生效的关键字过滤（后端没有搜索参数，见下方 `visible` 的说明） */
const query = ref("");

/**
 * 分类筛选条的选项：`GET /api/public/categories`（免登录）。
 *
 * <p>口径是"确实有已公开站点的分类"。以前是从当前页的站点里推导的 ——
 * 分页之后那样会丢分类：第 2 页只出现 2 个分类，筛选条就只剩 2 个可点了。
 * 也<b>不是</b>静态元数据里的 `meta.categories`：那是"可选清单"，
 * 含用户私有分类与一个站点都没有的分类，点进去会是空列表。
 */
const categories = computed(() => [ALL, ...app.publicCategories.value]);

/** 全站统计（不受分类 / 页码影响）：头部"共 N 个公开网站"用它，拿不到时才退回本页 total */
const count = computed(() => app.stats.value?.publicSites ?? paging.total);

/**
 * 本页可见的站点：在<b>当前页</b>内再按关键字收窄。
 *
 * <p>后端没有全文搜索参数，所以搜索只能是"本页内搜索"——
 * 分页与筛选一律由服务端做（见 `load`），这里只过滤已经到手的那 12 条，
 * 绝不假装自己搜了全站。
 */
const visible = computed(() => {
  const q = query.value.trim().toLowerCase();
  if (!q) return items.value;
  return items.value.filter((s) =>
    [s.name, s.tagline, s.description, s.ownerName, s.category]
      .join(" ")
      .toLowerCase()
      .includes(q)
  );
});

/**
 * 拉一页：`GET /api/public/center?page&size&category&sort`。
 *
 * <p>四个参数永远一起发：分类切换、排序切换、翻页都是"带当前参数重新请求"，
 * 不做"前端再筛一遍"（那样一翻页就露馅：筛的是这一页，不是全部）。
 * 返回 `null` 表示请求失败，此时不覆盖列表、也不改页码。
 */
async function load(page = paging.page): Promise<PublicSite[] | null> {
  loading.value = true;
  try {
    const res = await app.loadCenterPage({
      page,
      size: paging.size,
      category: category.value === ALL ? null : category.value,
      sort: sort.value
    });
    if (!res) return null;
    items.value = adoptPage(paging, res);
    return items.value;
  } finally {
    loading.value = false;
  }
}

/** 切分类：页码回到第 0 页再请求（留着旧页码只会落在新分类的空页上） */
function pickCategory(next: string) {
  if (next === category.value) return;
  category.value = next;
  void load(0);
}

/** 切排序：同样回到第 0 页 —— 排序一变，第 N 页的内容就完全不是原来那批了 */
function toggleSort() {
  sort.value = sort.value === "latest" ? "visits" : "latest";
  void load(0);
}

function clearFilters() {
  query.value = "";
  if (category.value === ALL) return;
  category.value = ALL;
  void load(0);
}

/**
 * 这一页只需要公开站点 + 分类清单。
 * 目录、我的站点、会话都跟网站中心无关，一个都不请求。
 */
onMounted(() => {
  void app.loadPublicCategories();
  void load(0);
});

/**
 * 空列表文案（三种情况分开说，别让"筛空了"和"平台还没有内容"混成一句）：
 * <ul>
 *   <li>`total === 0` 且没筛分类 → 平台还没有公开站点；</li>
 *   <li>`total === 0` 但选了分类 → 这个分类下还没有公开站点；</li>
 *   <li>`total > 0` 却一个都没渲染 → 只可能是本页关键字没命中。</li>
 * </ul>
 */
const emptyTitle = computed(() => {
  if (query.value.trim()) return "这一页没有匹配的站点";
  if (paging.total === 0) {
    return category.value === ALL ? "还没有公开的站点" : "这个分类下还没有公开站点";
  }
  return "这一页没有站点";
});

const emptyHint = computed(() => {
  if (query.value.trim()) return "搜索只在本页内进行；换个词，或者清除搜索翻着看。";
  if (paging.total === 0) {
    return category.value === ALL
      ? "等第一个站点被公开，它就会出现在这里。"
      : "换个分类，或者看看全部。";
  }
  return "回到第一页再看看。";
});
</script>

<template>
  <div class="center-page">
    <header class="center-head">
      <div>
        <p class="eyebrow">INDEX / {{ String(count).padStart(3, "0") }} · OPEN CALL</p>
        <h1>正在发生的<br /><em>网站。</em></h1>
        <p class="center-sub">由不同的人与 Agent 共同织成。点开一个，去他们的地方坐一会儿。</p>
      </div>
      <div class="center-side">
        <span class="center-rule" />
        <p>公开站点由创作者主动发布。私有站点不会出现在这里，只有站点作者登录后才能预览。</p>
        <div class="center-count"><b>{{ count }}</b><span>个公开网站</span></div>
      </div>
    </header>

    <div class="center-toolbar">
      <div class="filter-row">
        <button
          v-for="c in categories"
          :key="c"
          class="filter-chip"
          :class="{ active: category === c }"
          @click="pickCategory(c)"
        >
          {{ c }}
        </button>
      </div>
      <div class="center-tools">
        <label class="search-input">
          <Search :size="15" />
          <input v-model="query" placeholder="在本页内搜名字、气质、作者" />
          <button v-if="query" aria-label="清除" @click="query = ''"><X :size="13" /></button>
        </label>
        <button class="sort-button" @click="toggleSort">
          <SlidersHorizontal :size="14" /> {{ sort === "latest" ? "最新" : "最多访问" }}
        </button>
      </div>
    </div>

    <div v-if="visible.length" class="center-grid">
      <SiteCard v-for="site in visible" :key="site.id" :site="site" />
    </div>
    <div v-else class="center-empty">
      <span class="empty-mark">∅</span>
      <h2>{{ emptyTitle }}</h2>
      <p>{{ emptyHint }}</p>
      <button
        v-if="query || category !== ALL"
        class="btn ghost"
        :disabled="loading"
        @click="clearFilters"
      >清除筛选</button>
      <button
        v-else-if="paging.total > 0 && paging.page > 0"
        class="btn ghost"
        :disabled="loading"
        @click="load(0)"
      >回到第一页</button>
    </div>

    <!--
      翻页条与管理台共用同一个组件，视觉一致；这里传的 page / pages / total
      全部来自后端响应（`adoptPage` 已经把夹紧后的值写回 paging）。
    -->
    <PagerBar
      :page="paging.page"
      :pages="paging.pages"
      :total="paging.total"
      :busy="loading"
      @change="load"
    />

    <footer class="center-footer">
      <span>织站 / 网站中心</span>
      <p>只收录公开的站点。私有站点不会出现在这里，只有站点作者登录后才能预览。</p>
      <RouterLink v-if="!app.state.user" to="/login">也想造一个 <ArrowUpRight :size="14" /></RouterLink>
      <RouterLink v-else to="/">回到工作台 <ArrowUpRight :size="14" /></RouterLink>
    </footer>
  </div>
</template>
