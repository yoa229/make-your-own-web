<script setup lang="ts">
import { computed, onMounted, ref, watch } from "vue";
import { useRoute, useRouter } from "vue-router";
import { ArrowRight, Check, Cpu, KeyRound, Lock, Mail, Loader2 } from "lucide-vue-next";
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
 * 登录页只用公开接口，只有两样：公开引擎（`GET /api/public/agents`）与平台开关
 * （`GET /api/public/config`）。
 *
 * <p>没有为它拉整份目录 —— 引擎 / 模型是登录后的 `/api/agents`、`/api/models`，
 * 这一页只要引擎的<b>名字</b>，公开接口就够了。
 *
 * <p><b>刻意不读 `GET /api/public/demo`</b>：那个接口会把种子管理员的邮箱与密码
 * 原样吐出来，摆在登录页上等于把后台凭据交给任何打开这一页的人。账号怎么来，
 * 由平台开关（能不能自助注册）和「已有账号」这两种情形说清楚就够。
 */
onMounted(() => {
  void app.loadPublicAgents();
  void app.loadPublicConfig();
});

/**
 * 自助注册是否开放：后端设置项 `registration.enabled`（<b>默认关闭</b>）。
 *
 * <p>关闭时这一页<b>不出现</b>注册入口，只留一行「需要账号请联系管理员」——
 * 账号由管理员在后台手动创建。这不是写死的前端开关：管理员在后台打开这一项，
 * 下一个进来的人就能重新看到注册表单（`GET /api/public/config`）。
 * 拿不到这个接口时 {@link app.registrationEnabled} 是 `false`，即保持关闭。
 */
const canRegister = computed(() => app.registrationEnabled.value);

/**
 * 公开引擎（`GET /api/public/agents`）：只含启用中的引擎，顺序按后端的来。
 *
 * <p>空数组就整块不显示 —— 拿不到引擎名就不写引擎名，不编。
 */
const publicAgents = computed(() => app.publicAgents.value);

const title = computed(() => mode.value === "login" ? "回来继续织。" : mode.value === "register" ? "开一个自己的位置。" : "用一封邮件进来。");
const next = computed(() => String(route.query.next ?? "/"));

/**
 * 开关到位时不要在注册态里停留。
 *
 * <p>典型时序：用户点开注册页 → 管理员这时把开关关掉 → 下一个请求就注册不了了。
 * 这时把 `mode` 拨回登录，而不是留一个"点提交必定失败"的表单（也不会留下脏的
 * `name` / `password` 状态，切回去时它们已经随表单一起不再渲染）。
 */
watch(
  canRegister,
  (open) => {
    if (!open && mode.value === "register") mode.value = "login";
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
          <!--
            自助注册关闭时<b>整个</b>入口隐藏（不是置灰）：入口摆在那里，
            用户就会一直点、一直失败。开关由后端设置项 registration.enabled 决定，
            管理员打开后这一页下一次进来就会重新出现「注册」。
          -->
          <button v-if="canRegister" :class="{ active: mode === 'register' }" @click="mode = 'register'; error = ''">注册</button>
          <button :class="{ active: mode === 'magic' }" @click="mode = 'magic'; error = ''">魔法链接</button>
        </div>

        <div class="auth-head">
          <span class="eyebrow">{{ mode === 'login' ? 'WELCOME BACK' : mode === 'register' ? 'NEW ACCOUNT' : 'PASSWORDLESS' }}</span>
          <h2>{{ title }}</h2>
          <p v-if="mode === 'login'">{{ canRegister ? "还没有账号就先注册一个。" : "账号由管理员创建。" }}</p>
          <p v-else-if="mode === 'register'">站点位置数量按账号配额分配。注册后可以在设置里看剩余位置。</p>
          <p v-else>我们会发一封一次性邮件。开发环境会直接给你链接，不发邮件。</p>
          <!-- 自助注册关闭时唯一的一行说明：账号从哪来、该找谁 -->
          <div v-if="!canRegister" class="hint" style="margin: -12px 0 20px">
            <Lock :size="12" /> 自助注册已关闭，需要账号请联系管理员。
          </div>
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

        <!--
          页脚：一行「先去看看」的出口。
          这里原来还有一整块「一键进入 + 把邮箱和密码印在下面」的区块，已经整块删掉 ——
          登录页不该把任何一组凭据摆在屏幕上。现在只剩这个链接，
          一行文字 + 一个链接正好填满 .auth-small 的两栏（不会留下空白块）。
        -->
        <div class="auth-small">
          <span>还没想好？先看看别人织的站。</span>
          <RouterLink to="/center">先看网站中心 →</RouterLink>
        </div>
      </div>
    </section>
  </div>
</template>
