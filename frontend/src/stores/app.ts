import { reactive, computed } from "vue";
import { api, ApiError, clearCsrf } from "@/lib/api";
import { pageQuery } from "@/lib/paging";
import type {
  Agent, CenterQuery, CenterResponse, EngineKind, Meta, Model, ModelUsage,
  ProtocolDetail, PublicAgent, PublicSite, Quota, Site, Session, SiteStatusMeta, Stats, User
} from "@/types";

interface Toast {
  id: number;
  message: string;
  kind: "info" | "success" | "error";
}

/**
 * 配额还没到（首帧 / 未登录）时的展示兜底，只影响占位数字，
 * 不是业务配置 —— 真实上限永远取 `GET /api/users/me/quota` 的 `siteLimit`。
 */
const FALLBACK_SITE_LIMIT = 2;

/*
 * 数据加载的原则：<b>一个接口一份数据，每个页面只请求它自己需要的数据</b>。
 *
 * <p>这里没有「一把拉齐」的聚合函数 —— 每个 `loadXxx()` 只负责一个接口，
 * 由用到它的页面（`onMounted`）自己调用。唯一全局都要的是两样：
 * 身份（`/api/auth/me`）与<b>静态元数据</b>（`/api/meta`：协议 / 状态 / 分类），
 * 它们由 `init()` 各拉一次。
 *
 * <p>数据按性质分三类，分别缓存，互不连带：
 * <ul>
 *   <li>静态元数据：`meta` —— 体积极小，任何页面都可能用（状态胶囊、分类提示）；</li>
 *   <li>目录：`agents` / `models` —— 只有造站、铸造台、Agent 工坊、设置、站点详情要；</li>
 *   <li>用户数据：`sites` / `sessions` / `quota` / `usage` / 公开中心。</li>
 * </ul>
 * `xxxLoaded` 这组标志就是「这份数据已经在内存里了，别再请求一遍」，
 * 写操作之后想拿最新数据时传 `force = true` 显式刷新。
 */
const state = reactive({
  user: null as User | null,
  /** `GET /api/sites`：我的站点列表 */
  sites: [] as Site[],
  /** `/api/sites` 是否已经拉到过（决定要不要再请求，不是业务状态） */
  sitesLoaded: false,
  /** `GET /api/sessions`：我的会话列表 */
  sessions: [] as Session[],
  /** `/api/sessions` 是否已经拉到过 */
  sessionsLoaded: false,
  /**
   * `GET /api/users/me/quota`：站点位置（已用 / 上限 / 剩余）与会话数。
   *
   * 位置展示只看这一个对象 —— 不要用 `sites.length` 反推"已用"，
   * 列表口径与配额口径不是一回事（软删除、历史数据）。
   */
  quota: null as Quota | null,
  /**
   * `GET /api/meta`（未登录是 `GET /api/public/meta`）：静态元数据。
   *
   * 协议 / 站点状态 / 气质分类都是「取值全集」，一个会话内不会变，
   * 所以启动时拉一次即可。它<b>不</b>含引擎与模型 —— 那些各有各的接口。
   */
  meta: null as Meta | null,
  /** `/api/meta` 是否已经拉到过 */
  metaLoaded: false,
  /** `GET /api/agents`：引擎目录（登录后可见） */
  agents: [] as Agent[],
  agentsLoaded: false,
  /**
   * `GET /api/public/agents`：公开引擎列表（免登录，只含启用中的引擎）。
   *
   * <p>与上面的 `agents`（登录后的完整目录，含停用项与可驱动的模型）是<b>两个接口</b>：
   * 未登录的落地页 / 登录页只能用它显示真实引擎名；已经登录的页面也能拿它兜底
   * （例如工作台那行「引擎 · 协议」）。同一个页面只请求其中一个，别为了同一个名字发两条。
   */
  publicAgents: [] as PublicAgent[],
  /** `/api/public/agents` 是否已经拉到过 */
  publicAgentsLoaded: false,
  /** `GET /api/models`：模型目录 = 平台模型 + 我自己添加的模型 */
  models: [] as Model[],
  modelsLoaded: false,
  /**
   * `GET /api/public/config`：平台开关（目前只有「自助注册」一项）。
   *
   * <p>初值 {@code false} 是<b>安全的那一侧</b>：还没拉到 / 请求失败时宁可藏掉注册入口，
   * 也不能因为一次网络失败就把"谁都能注册"放出来。
   * 真实值来自后端设置项 {@code registration.enabled}（默认关闭）。
   */
  registrationEnabled: false,
  /** `/api/public/config` 是否已经拉到过 */
  registrationConfigLoaded: false,
  /** `GET /api/public/center`：公开站点（首页精选用第 0 页） */
  publicSites: [] as PublicSite[],
  /** `GET /api/public/center`：公开站点数与今日运行数 */
  publicStats: null as Stats | null,
  /** `/api/public/center` 是否已经拉到过 */
  centerLoaded: false,
  /**
   * `GET /api/public/categories`：<b>确实有已公开站点</b>的分类（免登录）。
   *
   * <p>网站中心的分类筛选条用这份，<b>不是</b> {@link state.meta} 里的
   * `categories`（那是"可选清单"，含用户私有分类与一个站点都没有的分类），
   * 也不是从当前页的站点里推导（分页之后那样会丢分类）。
   */
  publicCategories: [] as string[],
  /** `/api/public/categories` 是否已经拉到过 */
  publicCategoriesLoaded: false,
  /**
   * `GET /api/users/me/usage`：每个模型上的 token 额度（平台模型 + 我的模型各一行）。
   *
   * 懒加载（设置页 / 铸造台需要时才拉），没拉到时是空数组，
   * 页面上按「不知道额度」处理，不编一个数字出来。
   *
   * <p>★ 每一项都带 `category`：判断"是不是我的模型"只看它。
   * 平台模型即使一次都没跑过也会有一行（`tokensUsed === 0`），
   * 否则「平台还有多少免费额度」在界面上永远看不见。
   */
  usage: [] as ModelUsage[],
  usageLoaded: false,
  loading: false,
  initialized: false,
  toasts: [] as Toast[]
});

let initPromise: Promise<void> | null = null;
let toastId = 1;

/**
 * 同一个接口在同一时刻只发一次。
 *
 * <p>布局（`App.vue` 要配额）和页面（`SitesView` 也要配额）会在同一帧里都要同一份数据，
 * 缓存标志这时还是空的 —— 没有这层去重，Network 面板里就会出现两条一模一样的请求。
 */
const inflight = new Map<string, Promise<unknown>>();

function singleFlight<T>(key: string, run: () => Promise<T>): Promise<T> {
  const pending = inflight.get(key) as Promise<T> | undefined;
  if (pending) return pending;
  const task = run().finally(() => inflight.delete(key));
  inflight.set(key, task);
  return task;
}

/**
 * 兼容 `buildsToday` 这个旧字段名：v2 的 stats 用 `runsToday`，
 * 中心接口若还留着旧名字也能正常渲染。
 */
function normalizeStats(raw: unknown): Stats {
  const value = (raw ?? {}) as Partial<Stats> & { buildsToday?: number };
  return {
    publicSites: value.publicSites ?? 0,
    runsToday: value.runsToday ?? value.buildsToday ?? 0
  };
}

/**
 * 辅助数据的失败一律只 warn（401 也一样，它是"没登录"，不是故障）：
 * 一份数据挂了不该把整站打成白屏。
 */
function warnUnlessUnauthorized(message: string, e: unknown) {
  if (!(e instanceof ApiError) || e.status !== 401) {
    console.warn(message, e);
  }
}

/**
 * 登出 / 登录失败时把"跟账号走"的数据清干净，别让下一个账号看到上一个的快照。
 *
 * <p>静态元数据也算在内：登录版的 `categories` 含着我的私有分类，
 * 清掉之后未登录流程会重新拉公开版（只有公共分类）。
 */
function clearAccountData() {
  state.sites = [];
  state.sitesLoaded = false;
  state.sessions = [];
  state.sessionsLoaded = false;
  state.quota = null;
  state.meta = null;
  state.metaLoaded = false;
  state.agents = [];
  state.agentsLoaded = false;
  // 公开引擎（`/api/public/agents`）不在这里清：它跟账号无关，未登录的落地页/登录页
  // 下一帧还要用它显示引擎名，清掉就是白白重发一次同样的请求。
  state.models = [];
  state.modelsLoaded = false;
  state.usage = [];
  state.usageLoaded = false;
}

/** 静态元数据里的一条状态；没拉到或后端新增了前端还不认识的状态时给 undefined */
function statusMeta(id: string | null | undefined): SiteStatusMeta | undefined {
  if (!id) return undefined;
  return (state.meta?.statuses ?? []).find((s) => s.id === id);
}

export const app = {
  state,
  isAuthed: computed(() => !!state.user),
  /** 我的站点（`GET /api/sites`）；数量请用 `quota.sitesUsed`，不要数这个数组 */
  sites: computed(() => state.sites),
  /** 我的会话（`GET /api/sessions`） */
  sessions: computed(() => state.sessions),
  quota: computed(() => state.quota),
  /** 站点位置上限：唯一来源是后端配额，未加载时才用兜底值 */
  siteLimit: computed(() => state.quota?.siteLimit ?? FALLBACK_SITE_LIMIT),
  /** 已用位置：同样只信后端配额 */
  sitesUsed: computed(() => state.quota?.sitesUsed ?? 0),
  /** 剩余位置（后端已经夹过零）；配额还没到时按兜底上限显示 */
  slotsLeft: computed(() => state.quota?.siteSlotsLeft ?? FALLBACK_SITE_LIMIT),
  /** 引擎目录（`GET /api/agents`，只有需要目录的页面才拉） */
  agents: computed(() => state.agents),
  /**
   * 公开引擎（`GET /api/public/agents`）：只含启用中的引擎，顺序按后端给的来。
   *
   * <p>没拉到就是空数组 —— 页面据此整块隐藏引擎名，不要编一个出来。
   */
  publicAgents: computed(() => state.publicAgents),
  /** 模型目录（`GET /api/models`，只有需要目录的页面才拉） */
  models: computed(() => state.models),
  /** 网站中心的公开站点数与今日运行数（`GET /api/public/center`） */
  stats: computed(() => state.publicStats),
  /**
   * 网站中心可选的分类（`GET /api/public/categories`）：只含**确实有已公开站点**的那些。
   *
   * <p>没拉到时是空数组 —— 筛选条就只剩「全部」，不编分类。
   */
  publicCategories: computed(() => state.publicCategories),

  /** 静态元数据整体（协议 / 状态 / 分类）；还没拉到时为 null */
  meta: computed(() => state.meta),
  /** 站点气质分类，例如 ["生活方式", …] */
  categories: computed(() => state.meta?.categories ?? []),
  /** 协议 id 列表，例如 ["OPENAI","ANTHROPIC"] */
  protocols: computed(() => state.meta?.protocols ?? []),
  /** 协议 id + 展示名 */
  protocolDetails: computed<ProtocolDetail[]>(() => state.meta?.protocolDetails ?? []),
  /** 站点状态的文案与配色语义 */
  statuses: computed<SiteStatusMeta[]>(() => state.meta?.statuses ?? []),
  /**
   * 自助注册是否开放（后端设置项 `registration.enabled`，默认关闭）。
   *
   * <p>登录页据此二选一：开放 → 显示注册入口；关闭 → 只留一行「请联系管理员」。
   * 没拉到（或接口挂了）时是 `false`：**关着**是安全的一侧。
   */
  registrationEnabled: computed(() => state.registrationEnabled),

  /** 站点位置配额（token 额度不在这里，见 `usage`） */
  quotaPercent: computed(() => {
    const q = state.quota;
    if (!q || !q.siteLimit) return 0;
    return Math.min(100, Math.round((q.sitesUsed / q.siteLimit) * 100));
  }),

  /**
   * 各模型的 token 额度（`GET /api/users/me/usage`）。
   *
   * <p>没拉过或后端还没就绪时是空数组 —— 前端一律当成「不知道」，
   * 不显示额度、也不弹额度相关的提示。
   */
  usage: computed(() => state.usage),

  /** 某个模型的额度；没有这个模型（或还没拉到）时返回 undefined */
  usageOf(modelId?: string | null): ModelUsage | undefined {
    if (!modelId) return undefined;
    return state.usage.find((u) => u.modelId === modelId);
  },

  /**
   * 额度的来源文案：`专属额度` / `平台默认额度`。
   *
   * <p>只有后端能回答"这个数字是给**我**的，还是全平台的默认值"（`quotaSource`），
   * 前端不靠猜（例如"和 500000 相等就当成默认"，管理员把默认值改过就错了）。
   * 没有额度数字的行（我的模型 / 运维关掉额度）返回空串，界面不显示这个标签。
   */
  quotaSourceLabel(u: Pick<ModelUsage, "quotaSource"> | null | undefined): string {
    if (!u) return "";
    if (u.quotaSource === "user") return "专属额度";
    if (u.quotaSource === "global") return "平台默认额度";
    return "";
  },

  /**
   * 平台模型判定：只看 `category`。
   *
   * <p>不要再用 `ownerId === null` —— 平台模型的 `ownerId` 现在指向管理员 id。
   */
  isSystemModel(model: Pick<Model, "category"> | null | undefined): boolean {
    return model?.category === "system";
  },

  /**
   * 模型归属的徽标文案。
   *
   * <p>全前端只有这一张对照表，界面上的词都从这里取：
   * {@code category='system'} → **平台模型**（平台提供、所有用户共享）；
   * {@code category='user'} → **我的模型**（我在设置页自己加的）。
   *
   * <p>只用「平台模型」「我的模型」这两个词：不说术语化的叫法（太技术），
   * 也不说"所有权"那种会让人以为平台模型是私产的说法 —— 平台模型是全平台共享的。
   */
  modelCategoryLabel(model: Pick<Model, "category"> | null | undefined): string {
    return app.isSystemModel(model) ? "平台模型" : "我的模型";
  },

  /**
   * 这个模型现在能不能真的跑起来。
   *
   * <p>唯一判据是后端的 `hasApiKey`：没有 Key 的模型选中、说完一句话之后只会拿到
   * `60001 KEY_NOT_CONFIGURED`。这是"点了才知道不行"，必须在选择的那一刻就说清楚
   * —— 见 {@link modelUnusableHint}。
   *
   * <p>老响应里没有这个字段时按"能用"处理（`!== false`），不要凭空禁掉整个目录。
   */
  isModelUsable(model: Pick<Model, "hasApiKey"> | null | undefined): boolean {
    return !!model && model.hasApiKey !== false;
  },

  /**
   * 模型不可用时的提示文案，分两档（和 `KeyRouter` 的错误消息同一个口径）：
   * 平台模型的 Key 用户改不了 → 找管理员；我的模型 → 去设置页填。
   */
  modelUnusableHint(model: Pick<Model, "category"> | null | undefined): string {
    return app.isSystemModel(model) ? "未配置 Key · 请联系管理员" : "未配置 Key · 去设置页填写";
  },

  /**
   * 拉取 token 额度（幂等：已拉过就直接返回，`force` 强制重取）。
   *
   * <p>接口挂了只警告、不抛错：额度是辅助信息，不该把设置页打成白屏。
   */
  async loadUsage(force = false): Promise<ModelUsage[]> {
    if (!state.user) return [];
    if (state.usageLoaded && !force) return state.usage;
    return singleFlight("usage", async () => {
      try {
        const data = await api<ModelUsage[]>("/api/users/me/usage");
        state.usage = Array.isArray(data) ? data : [];
        state.usageLoaded = true;
      } catch (e) {
        warnUnlessUnauthorized("usage unavailable", e);
      }
      return state.usage;
    });
  },

  /**
   * 应用启动：<b>只确认身份 + 拉一次静态元数据</b>。
   *
   * <p>以前这里会顺手把目录 / 站点 / 会话 / 公开中心一起拉回来，结果
   * 「我的站点」也会请求引擎与会话 —— 页面用不到的数据不该由启动流程代劳。
   * 现在只有两件事是全局的：我是谁（`/api/auth/me`）与那些"取值全集"
   * （`/api/meta`：状态文案、分类提示）。其余由页面按需加载。
   *
   * <p>`/api/auth/me` 的 401 在这里落成「未登录」，元数据换成公开版
   * （只有公共分类）。公开站点不在这里预取 —— 需要它的页面（落地页、网站中心）
   * 自己会调 `loadCenter()`。
   */
  async init(force = false) {
    if (state.initialized && !force) return;
    if (initPromise && !force) return initPromise;
    initPromise = (async () => {
      state.loading = true;
      // 换账号（登录 / 登录失败）后，上一个账号留下的快照必须作废
      if (force) clearAccountData();
      try {
        await app.loadUser();
        // 静态元数据跟着身份走：登录版含我的私有分类，所以放在这里而不是并行发
        await app.loadMeta();
      } catch (e) {
        if (!(e instanceof ApiError) || e.status !== 401) {
          console.warn("init failed", e);
        }
        state.user = null;
        clearAccountData();
        await app.loadMeta();
      } finally {
        state.loading = false;
        state.initialized = true;
      }
    })();
    return initPromise;
  },

  /**
   * `GET /api/auth/me`：当前用户。
   *
   * <p>唯一一个<b>不吞错</b>的加载函数：401 是"没登录"的信号，
   * 必须抛给 `init()` 决定要不要跳登录页 / 回落到公开数据。
   *
   * <p>也正因如此它<b>刻意不做缓存</b>：把一次 401 缓存下来，就会把已经登录的
   * 会话误判成未登录；重复调用由 `init()` 的 `initialized` / `initPromise` 挡住。
   */
  async loadUser() {
    state.user = await api<User>("/api/auth/me");
  },

  /**
   * `GET /api/meta`（未登录时 `GET /api/public/meta`）：静态元数据。
   *
   * <p>两个接口同形，差别只有分类口径（登录版含我的私有分类）。
   * 体积极小、几乎每个页面都要，所以由 `init()` 拉一次并全局复用 ——
   * 「我的站点」靠它显示状态胶囊的中文文案与配色，不需要为此拉引擎 / 模型。
   */
  async loadMeta(force = false): Promise<Meta | null> {
    if (state.metaLoaded && state.meta && !force) return state.meta;
    const path = state.user ? "/api/meta" : "/api/public/meta";
    return singleFlight(`meta:${path}`, async () => {
      try {
        state.meta = await api<Meta>(path);
        state.metaLoaded = true;
      } catch (e) {
        warnUnlessUnauthorized("meta unavailable", e);
      }
      return state.meta;
    });
  },

  /**
   * `GET /api/agents`：引擎目录。
   *
   * <p>只有真的要用目录的页面才调它：Agent 工坊、铸造台、站点详情、造站弹窗。
   * 失败只警告：目录挂了不该把整站打成白屏。
   */
  async loadAgents(force = false): Promise<Agent[]> {
    if (!state.user) return [];
    if (state.agentsLoaded && !force) return state.agents;
    return singleFlight("agents", async () => {
      try {
        const data = await api<Agent[]>("/api/agents");
        state.agents = Array.isArray(data) ? data : [];
        state.agentsLoaded = true;
      } catch (e) {
        warnUnlessUnauthorized("agents unavailable", e);
      }
      return state.agents;
    });
  },

  /**
   * `GET /api/public/agents`：公开引擎（免登录，只含启用中的引擎）。
   *
   * <p>未登录的落地页 / 登录页用它显示真实引擎名；登录后的工作台也可以用它兜底。
   * 它和 `/api/agents`（登录后的完整目录）是两份数据，<b>同一个页面只请求一个</b> ——
   * 已经拉过 `/api/agents` 的页面不要再调这个。
   *
   * <p>失败只 warn，并且<b>不</b>打「已加载」标志：拿不到引擎名就不显示引擎名，
   * 下一次进页面还会再试。绝不编一个引擎名出来。
   */
  async loadPublicAgents(force = false): Promise<PublicAgent[]> {
    if (state.publicAgentsLoaded && !force) return state.publicAgents;
    return singleFlight("publicAgents", async () => {
      try {
        const data = await api<PublicAgent[]>("/api/public/agents");
        state.publicAgents = Array.isArray(data) ? data : [];
        state.publicAgentsLoaded = true;
      } catch (e) {
        console.warn("public agents unavailable", e);
      }
      return state.publicAgents;
    });
  },

  /**
   * `GET /api/models`：模型目录 = 平台模型 + 我自己添加的模型。
   *
   * <p>合并的动作在后端做完了，前端不把两个来源拼在一起；
   * 增删改自己的模型之后把缓存作废（`invalidateAgentsAndModels()`），
   * 下一个需要目录的页面自然会重取。
   */
  async loadModels(force = false): Promise<Model[]> {
    if (!state.user) return [];
    if (state.modelsLoaded && !force) return state.models;
    return singleFlight("models", async () => {
      try {
        const data = await api<Model[]>("/api/models");
        state.models = Array.isArray(data) ? data : [];
        state.modelsLoaded = true;
      } catch (e) {
        warnUnlessUnauthorized("models unavailable", e);
      }
      return state.models;
    });
  },

  /**
   * 目录（引擎 / 模型）作废，让下一个需要目录的页面自己去拉。
   *
   * <p>管理端改完目录、用户在设置页增删自己的模型之后用它：不该为了"顺手刷新缓存"
   * 就地打一遍 `GET /api/agents` / `GET /api/models`。
   * 静态元数据不在这里 —— 它不随账号的目录变动。
   */
  invalidateAgentsAndModels() {
    state.agentsLoaded = false;
    state.modelsLoaded = false;
  },

  /**
   * `GET /api/sites`：我的站点列表（配额不看数组长度，见 `loadQuota`）。
   *
   * <p>拉过一次就复用；`force` 用于增删改之后的显式刷新。
   * 失败只 warn，并且<b>不</b>打上"已加载"标志 —— 下次进页面会再试一次。
   */
  async loadSites(force = false): Promise<Site[]> {
    if (state.sitesLoaded && !force) return state.sites;
    return singleFlight("sites", async () => {
      try {
        const data = await api<Site[]>("/api/sites");
        state.sites = Array.isArray(data) ? data : [];
        state.sitesLoaded = true;
      } catch (e) {
        warnUnlessUnauthorized("sites unavailable", e);
      }
      return state.sites;
    });
  },

  /** `GET /api/sessions`：我的会话列表（铸造台用；其它页面不该请求它） */
  async loadSessions(force = false): Promise<Session[]> {
    if (state.sessionsLoaded && !force) return state.sessions;
    return singleFlight("sessions", async () => {
      try {
        const data = await api<Session[]>("/api/sessions");
        state.sessions = Array.isArray(data) ? data : [];
        state.sessionsLoaded = true;
      } catch (e) {
        warnUnlessUnauthorized("sessions unavailable", e);
      }
      return state.sessions;
    });
  },

  /**
   * `GET /api/users/me/quota`：站点位置的唯一来源。
   *
   * <p>`sitesUsed` / `siteLimit` / `siteSlotsLeft` 全部由后端算好，
   * 前端直接展示 —— 不在这里自己减数组长度。
   *
   * <p>布局常驻组件（侧边栏 / 顶栏）靠它显示位置，所以登录后由 `App.vue` 拉一次。
   */
  async loadQuota(force = false): Promise<Quota | null> {
    if (state.quota && !force) return state.quota;
    return singleFlight("quota", async () => {
      try {
        state.quota = await api<Quota>("/api/users/me/quota");
      } catch (e) {
        warnUnlessUnauthorized("quota unavailable", e);
      }
      return state.quota;
    });
  },

  /**
   * `GET /api/public/config`：平台开关（免登录可读）。
   *
   * <p>只回答"自助注册开没开"。为什么要一个接口而不是写死在前端：
   * 这个开关是<b>临时</b>的 —— 管理员在后台打开 `registration.enabled`，
   * 登录页下一次进来就该重新出现注册入口，不需要改前端、也不需要发版。
   *
   * <p>失败只 warn，并且<b>不</b>打"已加载"标志：拿不到就保持关闭状态，
   * 下一次进页面还会再试。
   */
  async loadPublicConfig(force = false): Promise<boolean> {
    if (state.registrationConfigLoaded && !force) return state.registrationEnabled;
    return singleFlight("publicConfig", async () => {
      try {
        const data = await api<{ registrationEnabled?: boolean }>("/api/public/config");
        // 只有明确的 true 才算开：字段缺失 / null 一律按关闭处理
        state.registrationEnabled = data?.registrationEnabled === true;
        state.registrationConfigLoaded = true;
      } catch (e) {
        console.warn("public config unavailable", e);
      }
      return state.registrationEnabled;
    });
  },

  /**
   * `GET /api/public/center`：<b>第 0 页</b>公开站点 + 全站统计。
   *
   * <p>给"只要几张卡片"的地方用（首页公开精选、未登录落地页），拉过就复用。
   * 需要按分类 / 排序 / 翻页的页面（网站中心）用 {@link loadCenterPage} ——
   * 那里的参数一变结果就变，缓存没有意义。
   *
   * <p>响应形状是 {@link CenterResponse}：列表在 `items` 里（不再是 `sites`）。
   */
  async loadCenter(force = false): Promise<PublicSite[]> {
    if (state.centerLoaded && !force) return state.publicSites;
    return singleFlight("center", async () => {
      try {
        const data = await api<CenterResponse>("/api/public/center");
        state.publicSites = Array.isArray(data.items) ? data.items : [];
        state.publicStats = normalizeStats(data.stats);
        state.centerLoaded = true;
      } catch (e) {
        console.warn("public center unavailable", e);
      }
      return state.publicSites;
    });
  },

  /**
   * `GET /api/public/center?page&size&category&sort`：网站中心的<b>一页</b>。
   *
   * <p>三件刻意做的事：
   * <ul>
   *   <li><b>不缓存</b>，也不写 `publicSites` —— 那是首页精选那份快照，
   *       拿一页筛选后的结果去覆盖它，首页的"别人织的"就会莫名其妙变少；</li>
   *   <li>把响应里的 `stats` 同步到 `publicStats`：统计是<b>全站</b>口径，
   *       不随分类 / 页码变化，所以这里覆盖它永远是更准的；</li>
   *   <li>失败返回 `null`（只 warn）：调用方据此显示"这一页没拿到"，
   *       绝不把失败伪装成"0 条"。</li>
   * </ul>
   */
  async loadCenterPage(query: CenterQuery): Promise<CenterResponse | null> {
    const search = pageQuery(query, { category: query.category, sort: query.sort });
    try {
      const data = await api<CenterResponse>(`/api/public/center${search}`);
      state.publicStats = normalizeStats(data.stats);
      return { ...data, items: Array.isArray(data.items) ? data.items : [] };
    } catch (e) {
      warnUnlessUnauthorized("public center unavailable", e);
      return null;
    }
  },

  /**
   * `GET /api/public/categories`：分类筛选条的选项（免登录，`string[]`）。
   *
   * <p>口径是"确实有已公开站点的分类"（后端 `SELECT DISTINCT category`），
   * 所以点进去一定不是空列表。跟账号无关（只看已公开站点），
   * 换账号不必作废，登出也不必清空。
   */
  async loadPublicCategories(force = false): Promise<string[]> {
    if (state.publicCategoriesLoaded && !force) return state.publicCategories;
    return singleFlight("publicCategories", async () => {
      try {
        const data = await api<string[]>("/api/public/categories");
        state.publicCategories = Array.isArray(data) ? data : [];
        state.publicCategoriesLoaded = true;
      } catch (e) {
        console.warn("public categories unavailable", e);
      }
      return state.publicCategories;
    });
  },

  /**
   * 未登录需要的公开数据：静态元数据 + 公开站点（并行）。
   *
   * <p>不碰 `GET /api/public/demo`：登录页已经不再展示任何一组种子凭据
   * （那组账号是真实的管理员），所以前端没有任何一处需要那份数据。
   */
  async loadPublic(force = false) {
    await Promise.all([app.loadMeta(force), app.loadCenter(force)]);
  },

  async login(email: string, password: string) {
    await api("/api/auth/login", {
      method: "POST",
      body: JSON.stringify({ email, password })
    });
    clearCsrf();
    await app.init(true);
  },

  /**
   * `POST /api/auth/password`：改<b>自己</b>的密码（要当前密码）。
   *
   * <p>改完<b>不用重新登录</b>：后端递增 `sessionVersion` 让其他设备上的会话立刻失效，
   * 同时把新版本号写回当前这个会话 —— 所以这里刻意不调 `init(true)`：
   * 身份没变，为一次改密码再拉一遍 `/api/auth/me` 只是多一条请求。
   *
   * <p>失败原样抛 {@link ApiError}（「当前密码不正确」等文案由后端给，前端不改写）。
   */
  async changePassword(currentPassword: string, newPassword: string) {
    await api("/api/auth/password", {
      method: "POST",
      body: JSON.stringify({ currentPassword, newPassword })
    });
  },

  /**
   * `PATCH /api/users/me`：改<b>自己</b>的昵称。
   *
   * <h3>为什么改完必须把返回体写回 `state.user`</h3>
   * 侧栏、顶栏、设置页的账号块都从 {@link state}.user 读名字。只发请求不更新它，
   * 后端已经变了、界面上却还是旧昵称 —— 用户会以为没保存成功，然后再点一次。
   * 这里直接采用<b>服务端返回的</b>投影（含它算好的 `initial` 首字母），
   * 不在前端自己截字符串。
   *
   * <p>只改昵称、不重新登录：昵称不是凭据，后端也不会吊销会话。
   * 失败原样抛 {@link ApiError}（「昵称不能为空」「昵称最长 40 字」由后端给）。
   */
  async updateProfile(nickname: string): Promise<User> {
    const updated = await api<User>("/api/users/me", {
      method: "PATCH",
      body: JSON.stringify({ nickname })
    });
    state.user = updated;
    return updated;
  },

  async register(email: string, password: string, name: string) {    await api("/api/auth/register", {
      method: "POST",
      body: JSON.stringify({ email, password, name })
    });
    clearCsrf();
    await app.init(true);
  },

  async magicLink(email: string): Promise<string> {
    const res = await api<{ devLink: string }>("/api/auth/magic-link", {
      method: "POST",
      body: JSON.stringify({ email })
    });
    return res.devLink;
  },

  async consumeMagic(token: string) {
    await api("/api/auth/magic-link/consume", {
      method: "POST",
      body: JSON.stringify({ token })
    });
    clearCsrf();
    await app.init(true);
  },

  async logout() {
    try {
      await api("/api/auth/logout", { method: "POST", body: "{}" });
    } catch {}
    clearCsrf();
    state.user = null;
    clearAccountData();
    await app.loadPublic();
    location.href = "/";
  },

  /**
   * 写入操作之后的<b>显式刷新</b>（建站 / 发布 / 回滚 / 删除之后调用）。
   *
   * <p>规则：只重取「这次操作可能改到」并且「当前已经在内存里」的数据 ——
   * 也就是说，不替别的页面预取它自己的数据，但也不让手里的旧快照继续骗人。
   * 配额是无条件重取的：它是站点位置判定（能不能再建一个站）的唯一依据，
   * 而布局常驻组件本来就一直持有它。
   *
   * <p>没拉过的那些数据（比如从没进过网站中心）不会被这里顺手拉起来，
   * 等用户真的打开那个页面时再按需加载。
   */
  async refresh(): Promise<void> {
    if (!state.user) {
      await app.loadPublic(true);
      return;
    }
    const jobs: Promise<unknown>[] = [app.loadQuota(true)];
    if (state.sitesLoaded) jobs.push(app.loadSites(true));
    if (state.sessionsLoaded) jobs.push(app.loadSessions(true));
    if (state.centerLoaded) jobs.push(app.loadCenter(true));
    // 发布 / 取消公开可能让某个分类"从有站点变成没有"（或反过来）：
    // 中心页拉过分类清单就一并重取，否则筛选条上会留一个点进去是空的分类。
    if (state.publicCategoriesLoaded) jobs.push(app.loadPublicCategories(true));
    await Promise.all(jobs);
  },

  site(id: string): Site | undefined {
    return state.sites.find((s) => s.id === id);
  },

  /** 网站中心里的公开站点（不含 status / previewUrl 等私有字段） */
  publicSite(id: string): PublicSite | undefined {
    return state.publicSites.find((s) => s.id === id);
  },

  session(id: string): Session | undefined {
    return state.sessions.find((s) => s.id === id);
  },

  /** 引擎 id → 名字。目录没拉到时退回 id，不编一个名字出来 */
  agentName(id?: string | null): string {
    if (!id) return "—";
    return state.agents.find((a) => a.id === id)?.name ?? id;
  },

  /** 模型 id → 名字。目录没拉到时同样退回 id */
  modelName(id?: string | null): string {
    if (!id) return "—";
    return state.models.find((m) => m.id === id)?.name ?? id;
  },

  /**
   * 某个引擎能驱动的模型。
   *
   * <p>规则是唯一的：引擎的 `protocols` 与模型的 `protocols` 有交集。
   * 后端也会在 `agent.models` 里给一份按同样规则推导的 id 列表，
   * 但用户自己加的模型不一定进了那份快照，所以造站 / 工坊一律走这里现算。
   */
  modelsForEngine(agent: Agent | null | undefined): Model[] {
    if (!agent) return [];
    const engineProtocols = new Set(agent.protocols ?? []);
    return state.models.filter(
      (m) => m.enabled && (m.protocols ?? []).some((p) => engineProtocols.has(p))
    );
  },

  /**
   * 这个引擎能不能真的跑起来。
   *
   * <p>`kind='cli'` 的引擎只有命令解析得到才算可用（后端 `available`）；
   * 解析不到时它是「未安装」，界面上要置灰 —— 让用户点了再看到报错是误导。
   */
  isEngineAvailable(agent: Agent | null | undefined): boolean {
    if (!agent) return false;
    // 老后端的响应里没有 available 字段：按"可用"处理，不要凭空禁掉整个目录
    return agent.available !== false;
  },

  /**
   * 引擎类型的展示文案。
   *
   * <p>`cli` = 起外部 harness 进程 → 「Harness」；
   * `llm` = 平台自己的工具循环（api-direct）→ 「自研 Loop」。
   * 这里<b>只是文案</b>：协议兼容性由 protocols 的交集推导，跟它无关。
   */
  engineKindLabel(kind?: EngineKind | null): string {
    return kind === "cli" ? "Harness" : "自研 Loop";
  },

  /** 协议 id → 展示名（如 OPENAI → "OpenAI 兼容"）；查不到就把 id 原样返回 */
  protocolName(id?: string | null): string {
    if (!id) return "—";
    return (state.meta?.protocolDetails ?? []).find((p) => p.id === id)?.displayName ?? id;
  },

  /**
   * 站点状态文案。来源是静态元数据里的 `statuses`；
   * 元数据还没到、或者后端新增了前端还不认识的状态时，原样返回 id，不编文案。
   */
  statusLabel(id?: string | null): string {
    if (!id) return "—";
    return statusMeta(id)?.label ?? id;
  },

  /**
   * 站点状态的配色语义（拼给 `.status-pill.status-<tone>`）。
   * 找不到对应 tone 时同样原样返回 id —— 样式类对不上就退化成无配色，不猜。
   */
  statusTone(id?: string | null): string {
    if (!id) return "—";
    return statusMeta(id)?.tone ?? id;
  },

  notify(message: string, kind: Toast["kind"] = "info") {
    const id = toastId++;
    state.toasts.push({ id, message, kind });
    setTimeout(() => {
      const i = state.toasts.findIndex((t) => t.id === id);
      if (i >= 0) state.toasts.splice(i, 1);
    }, 3600);
  }
};
