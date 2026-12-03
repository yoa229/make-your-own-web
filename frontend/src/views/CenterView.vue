<script setup lang="ts">
import { computed, ref } from "vue";
import { Search, SlidersHorizontal, ArrowUpRight, X } from "lucide-vue-next";
import { app } from "@/stores/app";
import SiteCard from "@/components/SiteCard.vue";

const query = ref("");
const category = ref("全部");
const sort = ref<"latest" | "popular">("latest");
const categories = computed(() => ["全部", ...new Set(app.state.publicSites.map((s) => s.category))]);
const filtered = computed(() => {
  const q = query.value.trim().toLowerCase();
  let list = app.state.publicSites.filter((s) => {
    const matchesCategory = category.value === "全部" || s.category === category.value;
    const matchesQuery = !q || [s.name, s.tagline, s.description, s.ownerName, s.category].join(" ").toLowerCase().includes(q);
    return matchesCategory && matchesQuery;
  });
  if (sort.value === "popular") list = [...list].sort((a, b) => b.visits - a.visits);
  else list = [...list].sort((a, b) => new Date(b.publishedAt ?? b.updatedAt).getTime() - new Date(a.publishedAt ?? a.updatedAt).getTime());
  return list;
});
const count = computed(() => app.state.publicStats?.publicSites ?? app.state.publicSites.length);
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
        <p>公开站点由创作者主动发布。私有站点不会出现在这里，只有所有者登录后才能预览。</p>
        <div class="center-count"><b>{{ count }}</b><span>个公开网站</span></div>
      </div>
    </header>

    <div class="center-toolbar">
      <div class="filter-row">
        <button v-for="c in categories" :key="c" class="filter-chip" :class="{ active: category === c }" @click="category = c">
          {{ c }}
        </button>
      </div>
      <div class="center-tools">
        <label class="search-input">
          <Search :size="15" />
          <input v-model="query" placeholder="搜名字、气质、作者" />
          <button v-if="query" aria-label="清除" @click="query = ''"><X :size="13" /></button>
        </label>
        <button class="sort-button" @click="sort = sort === 'latest' ? 'popular' : 'latest'">
          <SlidersHorizontal :size="14" /> {{ sort === "latest" ? "最新" : "最多访问" }}
        </button>
      </div>
    </div>

    <div v-if="filtered.length" class="center-grid">
      <SiteCard v-for="site in filtered" :key="site.id" :site="site" />
    </div>
    <div v-else class="center-empty">
      <span class="empty-mark">∅</span>
      <h2>没有找到相关网站。</h2>
      <p>换个词，或者清除筛选再看看。</p>
      <button class="btn ghost" @click="query = ''; category = '全部'">清除筛选</button>
    </div>

    <footer class="center-footer">
      <span>织站 / 网站中心</span>
      <p>只收录公开、运行中、通过安全检查的站点。</p>
      <RouterLink v-if="!app.state.user" to="/login">也想造一个 <ArrowUpRight :size="14" /></RouterLink>
      <RouterLink v-else to="/">回到工作台 <ArrowUpRight :size="14" /></RouterLink>
    </footer>
  </div>
</template>
