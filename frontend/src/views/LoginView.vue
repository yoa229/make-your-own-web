<script setup lang="ts">
import { computed, onMounted, ref, watch } from "vue";
import { useRoute, useRouter } from "vue-router";
import { ArrowRight, Check, Cpu, KeyRound, Mail, Sparkles, Loader2 } from "lucide-vue-next";
import { app } from "@/stores/app";
import { ApiError } from "@/lib/api";

const route = useRoute();
const router = useRouter();
const mode = ref<"login" | "register" | "magic">("login");
const email = ref("");
const password = ref("");
const name = ref("");
const loading = ref(false);
const error = ref("");
const magicLink = ref("");
const sent = ref(false);

/**
 * 登录页只用公开接口，只有两样：演示账号（`GET /api/public/demo`）与公开引擎
 * （`GET /api/public/agents`）。
 *
 * <p>没有为它拉整份目录 —— 引擎 / 模型是登录后的 `/api/agents`、`/api/models`，
 * 这一页只要引擎的<b>名字</b>，公开接口就够了。
 */
onMounted(() => {
  void app.loadDemo();
  void app.loadPublicAgents();
});

/** 演示账号来自 `GET /api/public/demo`；后端没配就是 null */
const demo = computed(() => app.demoAccount.value);
/**
 * 公开引擎（`GET /api/public/agents`）：只含启用中的引擎，顺序按后端的来。
 *
 * <p>空数组就整块不显示 —— 拿不到引擎名就不写引擎名，不编。
 */
const publicAgents = computed(() => app.publicAgents.value);

const title = computed(() => mode.value === "login" ? "回来继续织。" : mode.value === "register" ? "开一个自己的位置。" : "用一封邮件进来。");
const next = computed(() => String(route.query.next ?? "/"));

/** 演示账号是异步到的：到了再把演示账号填进表单，不覆盖用户已经输入的内容 */
watch(
  demo,
  (account) => {
    if (!account) return;
    if (!email.value) email.value = account.email;
    if (!password.value) password.value = account.password;
  },
  { immediate: true }
);

async function submit() {
  if (loading.value) return;
  loading.value = true;
  error.value = "";
  magicLink.value = "";
  try {
    if (mode.value === "login") await app.login(email.value, password.value);
    else if (mode.value === "register") await app.register(email.value, password.value, name.value);
    else {
      magicLink.value = await app.magicLink(email.value);
      sent.value = true;
      return;
    }
    router.push(next.value);
  } catch (e) {
    error.value = e instanceof ApiError ? e.message : "出了点问题，请稍后再试";
  } finally {
    loading.value = false;
  }
}

async function demoLogin() {
  loading.value = true;
  error.value = "";
  try {
    await app.demoLogin();
    router.push("/");
  } catch (e) {
    error.value = e instanceof ApiError ? e.message : "演示账号暂时进不去";
  } finally {
    loading.value = false;
  }
}
</script>

<template>
  <div class="auth-page">
    <section class="auth-art">
      <RouterLink to="/" class="brand auth-brand">
        <span class="brand-mark"><i /><i /><i /><i /></span>
        <span class="brand-type">织站<small>LOOM</small></span>
      </RouterLink>
      <div class="auth-art-copy">
        <span class="eyebrow">A QUIET PLACE TO MAKE A WEBSITE</span>
        <h1>先做一个<br /><em>小的。</em></h1>
        <p>不用等到准备好。网站可以反复修改，像一张永远没写完的稿纸。</p>
      </div>
      <!-- 纯几何装饰：只有浏览器窗口和色块，没有任何编造的站名 / 域名 -->
      <div class="auth-art-card" aria-hidden="true">
        <div class="auth-browser"><i /><i /><i /></div>
        <div class="auth-mini-site">
          <span class="auth-line" />
          <div class="auth-dots"><i /><i /><i /></div>
        </div>
      </div>
      <p class="auth-footnote">© 2026 Loom · 一个个人造站工坊</p>
    </section>

    <section class="auth-panel">
      <div class="auth-form">
        <div class="auth-tabs">
          <button :class="{ active: mode === 'login' }" @click="mode = 'login'; error = ''">登录</button>
          <button :class="{ active: mode === 'register' }" @click="mode = 'register'; error = ''">注册</button>
          <button :class="{ active: mode === 'magic' }" @click="mode = 'magic'; error = ''">魔法链接</button>
        </div>

        <div class="auth-head">
          <span class="eyebrow">{{ mode === 'login' ? 'WELCOME BACK' : mode === 'register' ? 'NEW ACCOUNT' : 'PASSWORDLESS' }}</span>
          <h2>{{ title }}</h2>
          <p v-if="mode === 'login'">{{ demo ? "演示账号已经填好，也可以直接点下面的按钮进入。" : "还没有账号就先注册一个。" }}</p>
          <p v-else-if="mode === 'register'">站点位置数量按账号配额分配。注册后可以在设置里看剩余位置。</p>
          <p v-else>我们会发一封一次性邮件。开发环境会直接给你链接，不发邮件。</p>
        </div>

        <!-- 引擎名来自公开接口 `GET /api/public/agents`；拿不到就整块不显示，不编引擎名 -->
        <div v-if="publicAgents.length" class="composer-pills" style="margin-bottom: 18px">
          <span v-for="agent in publicAgents" :key="agent.id" class="mini-pill"><Cpu :size="13" /> {{ agent.name }}</span>
        </div>

        <form @submit.prevent="submit">
          <label v-if="mode === 'register'" class="field">
            <span>怎么称呼你</span>
            <input v-model="name" required maxlength="40" placeholder="例如：林知夏" autocomplete="name" />
          </label>
          <label class="field">
            <span>邮箱</span>
            <div class="input-with-icon"><Mail :size="15" /><input v-model="email" type="email" required autocomplete="email" placeholder="you@example.com" /></div>
          </label>
          <label v-if="mode !== 'magic'" class="field">
            <span>密码</span>
            <div class="input-with-icon"><KeyRound :size="15" /><input v-model="password" type="password" required :minlength="mode === 'register' ? 10 : undefined" autocomplete="current-password" :placeholder="mode === 'register' ? '至少 10 位' : '输入密码'" /></div>
          </label>
          <p v-if="error" class="form-error">{{ error }}</p>
          <button class="btn primary lg full" :disabled="loading">
            <Loader2 v-if="loading" :size="16" class="spin" />
            <span v-else>{{ mode === 'login' ? '登录' : mode === 'register' ? '创建账号' : '给我链接' }}</span>
            <ArrowRight :size="16" />
          </button>
        </form>

        <div v-if="mode === 'magic' && sent" class="magic-result">
          <Check :size="16" />
          <div>
            <b>链接已生成</b>
            <small>开发环境不发送邮件，直接点这个链接进入：</small>
            <a :href="magicLink">打开魔法链接 →</a>
          </div>
        </div>

        <!-- 演示账号来自公开接口 `/api/public/demo`；后端没配时连入口都不出现 -->
        <template v-if="demo">
          <div class="auth-divider"><span>或者</span></div>
          <button class="btn ghost lg full" :disabled="loading" @click="demoLogin">
            <Sparkles :size="16" /> 用演示账号进入
          </button>
          <div class="auth-small">
            <span>演示账号：{{ demo.displayName }} · {{ demo.email }} / {{ demo.password }}</span>
            <RouterLink to="/center">先看网站中心 →</RouterLink>
          </div>
        </template>

        <div v-else class="auth-small">
          <span>还没有演示账号，注册一个就能开始。</span>
          <RouterLink to="/center">先看网站中心 →</RouterLink>
        </div>
      </div>
    </section>
  </div>
</template>
