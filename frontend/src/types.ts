/**
 * v2 后端契约的镜像类型。
 *
 * 所有非 SSE 接口都包在统一响应信封里（`{code,message,data,traceId,timestamp}`），
 * 这里声明的都是信封里的 `data` 部分 —— 拆壳由 `lib/api.ts` 统一负责。
 */

/**
 * 站点状态机。PUBLISHED 就是「公开」，不再有独立的 visibility 字段。
 *
 * <p>注意：协议（protocols）与供应商（provider）<b>不在前端枚举</b> ——
 * 协议取值来自 `GET /api/meta`，这里统一用 `string` 承载，
 * 后端加一个协议，前端零改动。
 */
export type SiteStatus = "DRAFT" | "READY" | "PUBLISHED" | "BLOCKED" | "DELETED";

/**
 * 当前登录用户（后端 `UserView`）。
 *
 * <p>两个容易搞混的字段：`nickname` 是显示名（例如「林知夏」），
 * `username` 是账号标识（例如「lin」，可能为 `null`）。
 *
 * <p>★ 这个接口**只能读**。唯一能自己改的是 `nickname`
 * （`PATCH /api/users/me`，见 `app.updateProfile`）；邮箱 / 角色 / 站点上限 /
 * token 额度 / 封禁状态都属于管理员权限，用户端没有入口，后端也会忽略多传的键。
 */
export interface User {
  id: string;
  email: string;
  /** 昵称 / 显示名，例如「林知夏」 */
  nickname: string;
  /** 账号标识，例如「lin」；后端可能为 null */
  username: string | null;
  initial: string;
  role: "USER" | "ADMIN";
  siteLimit: number;
  suspended: boolean;
  /**
   * 注册时间（ISO-8601，UTC）。设置页的「个人资料」用它显示"什么时候来的"。
   * 老后端没有这个字段时为 `null`，界面显示「—」，不编一个时间出来。
   */
  createdAt?: string | null;
}

/**
 * 引擎类型。
 *
 * - `llm`：平台自己拼提示词、直接调模型 HTTP API（不用在服务器上装任何东西）；
 * - `cli`：起一个外部 harness 进程（`dsh` / `claude` …），由它自己读写站点目录。
 */
export type EngineKind = "llm" | "cli";

/**
 * 引擎（Agent）。不再挂「可用模型白名单」，改成声明支持的协议。
 *
 * <p>兼容性由协议推导：引擎的 `protocols` 与模型的 `protocols` 有交集就能搭配。
 */
export interface Agent {
  id: string;
  name: string;
  vendor: string;
  version: string;
  description: string;
  accent: string;
  /** 支持的请求协议，例如 ["OPENAI","ANTHROPIC"] */
  protocols: string[];
  /** 该引擎能驱动的模型 id —— 后端推导出来的只读字段，不是配置 */
  models: string[];
  capabilities: string[];
  enabled: boolean;
  /**
   * 怎么执行：`cli` = 起外部 harness 进程，`llm` = 平台自己的工具循环（自研 loop）。
   *
   * <p>只用于展示与文案（「Harness」/「自研 Loop」），**不**决定协议兼容性。
   */
  kind: EngineKind;
  /**
   * 这台机器上能不能用。`kind='cli'` 时表示后端能否解析到启动命令 ——
   * 解析不到就是「未安装」，界面必须置灰，不能让用户点了才报错。
   * `kind='llm'` 恒为 true（有没有配 Key 是另一回事，见 `Model.hasApiKey`）。
   */
  available: boolean;
  /**
   * 平台能不能保证「它写不出站点目录」—— 不再是「命令里有没有限制参数」。
   *
   * <p>三种取值对应三种引擎（详见后端 `EngineSandbox`）：
   * - `claude-code`：`true` —— 工具白名单 + 站外写入直接拒绝，**连命令都执行不了**（最严）；
   * - `dsh`：`true` —— 有自己的文件写入沙箱（写站外会拿到
   *   `[sandbox: file access denied under workspace-write mode]`），但**能执行任意命令**；
   * - `api-direct`（`kind='llm'`）：`false` 且没有说明文案 —— 平台自己发 HTTP 请求，
   *   没有子进程，界面整块不显示。
   *
   * <p>所以**不要**再从 `sandboxed === false` 推出「可以访问整台机器的文件」：
   * 那句话曾经把 `dsh` 误报成危险的引擎。文案一律取 `sandboxNote`。
   *
   * <p>可选：老响应里没有这个字段时按 false 处理，界面不贴角标（不编造"已关住"）。
   */
  sandboxed?: boolean;
  /**
   * 限制程度的一句话说明，由后端下发（`受限 · …` / `未限制 · …`）；
   * `null` / 缺省 = **不涉及**（`kind='llm'`），界面不显示。
   *
   * <p>前端**不要自己编**这类文案：说错一句话，用户就不敢用本来能用的引擎。
   * 后端还会在跑完之后核查站点目录之外有没有被改动（设置项 `harness.outside-check`），
   * 两件事互相独立。
   */
  sandboxNote?: string | null;
}

/**
 * 公开引擎（`GET /api/public/agents`，免登录）。
 *
 * <p>字段与 {@link Agent} 基本一致，差别只有两处：
 * <ul>
 *   <li><b>没有 `models`</b> —— 那是登录后按协议推导出来的只读字段，公开接口不下发；
 *       这里标成可选，后端以后若补上（或给空数组）也不会让前端报错，前端不依赖它。</li>
 *   <li><b>只含启用中的引擎</b>，顺序就是后端给的顺序，前端不再排序、不再过滤。</li>
 * </ul>
 * 未登录的落地页 / 登录页靠它显示真实引擎名；拿不到就整块不显示，不编一个引擎名出来。
 * 它<b>不含</b>任何模型与 Key 信息 —— 公开接口也不该有。
 */
export interface PublicAgent {
  id: string;
  name: string;
  vendor: string;
  version: string;
  description: string;
  accent: string;
  /** 支持的请求协议，例如 ["OPENAI","ANTHROPIC"] */
  protocols: string[];
  /** 公开接口可能不下发（或给空数组）；前端不用这个字段 */
  models?: string[];
  capabilities: string[];
  /** 公开列表里的引擎都是启用中的；后端若带上 enabled 也认 */
  enabled?: boolean;
  /**
   * 引擎类型。公开接口只给 `kind`，**永远不给 `command`** —— 那是服务器上的路径与命令。
   */
  kind?: EngineKind;
  /** 平台能不能保证「它写不出站点目录」；语义见 {@link Agent.sandboxed} */
  sandboxed?: boolean;
  /** 限制程度的一句话说明（`受限 · …` / `未限制 · …`）；`null` = 不涉及，界面不显示 */
  sandboxNote?: string | null;
}

/**
 * 模型归属。
 *
 * <p>`system` = 平台模型（所有人可用，管理员维护）；`user` = 某个用户自己加的。
 * <b>判断「是不是平台模型」只看这个字段</b>，不要再看 `ownerId === null` ——
 * 平台模型的 `ownerId` 现在指向维护它的管理员 id，不再是 `null`。
 */
export type ModelCategory = "system" | "user";

/**
 * 模型。
 *
 * <p>**平台模型**（`category='system'`）和**我的模型**（`category='user'`）是同一个形状，
 * 区别只在 `category` 与 `ownerId`：平台模型的 `ownerId` 是维护它的管理员 id，
 * 我的模型的是我自己的 id。
 *
 * <p>★ 两个"名字"不要混：`id` 是**站内标识**（我的模型如果不填，就按显示名生成），
 * `upstreamModel` 才是**发给模型厂商的 `model` 参数**。定位一个大模型需要
 * `baseUrl + hasApiKey + upstreamModel` 三样。`upstreamModel` 为 `null` 表示没填，
 * 真正发请求时回退到 `id`。
 *
 * <p>`contextWindow` / `maxOutputTokens` / `contextWindowLabel` 都可能是 `null`：
 * 后端的原则是「不猜、不编」，没填就是没填，前端显示「未填写」。
 * `hasApiKey` 只回答「配没配」，后端永远不回显 Key 本身（也就没有末四位可用）。
 */
export interface Model {
  id: string;
  name: string;
  /**
   * 上游模型名 = 请求体里的 `model`，例如 `deepseek-chat`；`null` = 没填，回退到 `id`。
   *
   * <p>非敏感字段，后端会回显。界面显示「实际会用哪一个」时一律按
   * `upstreamModel ?? id` 算，不要自己编一个。
   */
  upstreamModel: string | null;
  /** 平台模型还是我的模型 —— 判断归属只认这个字段 */
  category: ModelCategory;
  /** 归属者 id：平台模型是维护它的管理员 id，我的模型是我自己 */
  ownerId: string | null;

  /** 供应商，例如 DEEPSEEK / OPENAI；可为空 */
  provider: string | null;
  /** 支持的请求协议，例如 ["OPENAI"] 或 ["OPENAI","ANTHROPIC"] */
  protocols: string[];
  /** 我的模型的请求地址；平台模型一般是 null（走后端全局配置） */
  baseUrl: string | null;
  /** 只回显「有没有配 Key」，不回显 Key 本身 */
  hasApiKey: boolean;
  /** 上下文窗口（token 数）；null = 还没填 */
  contextWindow: number | null;
  /** 后端算好的人读写法，例如 "128K"；null 同上 */
  contextWindowLabel: string | null;
  /** 单次最大输出 token 数；null = 用后端全局配置 */
  maxOutputTokens: number | null;
  supportsVision: boolean;
  note: string;
  enabled: boolean;
}

/** 模型实际会发给上游的 `model` 参数：填了就用自己的，没填回退 id */
export function effectiveUpstreamModel(
  model: Pick<Model, "id" | "upstreamModel"> | null | undefined
): string {
  if (!model) return "";
  const value = model.upstreamModel?.trim();
  return value ? value : model.id;
}

/**
 * 用户自己添加一个模型（`POST /api/users/me/models`）的请求体。
 *
 * <p>协议取值来自 `meta.protocols`；`baseUrl` 与 `apiKey` 必填。
 * `upstreamModel` 后端不强制（留空回退 `id`），但表单必填并预填 `id`。
 */
export interface UserModelCreate {
  name: string;
  /** 发给厂商的 `model` 参数，例如 `deepseek-chat` */
  upstreamModel?: string | null;
  protocols: string[];
  baseUrl: string;
  apiKey: string;
  provider?: string | null;
  contextWindow?: number | null;
  maxOutputTokens?: number | null;
  supportsVision?: boolean;
  note?: string;
}

/**
 * 局部更新自己的模型（`PATCH /api/users/me/models/{id}`）。
 *
 * <p>语义：`apiKey` 传空字符串表示「不修改」，传新值表示替换。
 * `upstreamModel` 不传表示「不修改」，传空字符串表示「清空」（回到用 `id`）。
 */
export interface UserModelUpdate {
  name?: string;
  upstreamModel?: string | null;
  protocols?: string[];
  baseUrl?: string;
  apiKey?: string;
  provider?: string | null;
  contextWindow?: number | null;
  maxOutputTokens?: number | null;
  supportsVision?: boolean;
  note?: string;
}

/** 协议 id + 展示名。展示名由后端给，前端不再维护映射表。 */
export interface ProtocolDetail {
  id: string;
  displayName: string;
}

/**
 * 某个模型上的 token 额度（`GET /api/users/me/usage` 的元素）。
 *
 * <p>★ `unlimited=true` **不等于**“这是我的模型”。<b>分块/归属只看 `category`</b>：
 * `system` = 平台模型（平台提供、所有用户共享），`user` = 我的模型（我自己加的）。
 * `unlimited` 只回答“要不要显示额度条 / 拦不拦”，`unlimitedReason` 说明是哪一种：
 *
 * - `user_model` —— 我的模型（`category='user'`），自己出 Key，额度为 `null`；
 * - `model_owner` —— 平台模型，但这把 Key 是调用者自己出的（`ownerId === 我`）：
 *   **额度照常回填**，界面上写「平台模型 · 你是它的维护者，自己使用不限额」，进度条不画；
 * - `byok` —— 平台把免费额度配成负数（运维开关），全平台不设限，额度为 `null`；
 * - `null` —— 正常受限（`unlimited === false`），按已用 / 剩余显示。
 *
 * <p>平台模型即使一次都没跑过也会返回一行（`tokensUsed === 0`），
 * 否则「平台还有多少免费额度」在界面上永远看不见。
 *
 * <p>★ `quotaSource` 说明那个额度数字**从哪来**：
 * - `user` —— 管理员给**你**单独设的专属额度（`users.quota_limit`）。
 *   界面要标一句「专属额度」，不能把它说成"平台默认"；
 * - `global` —— 全平台默认值（设置项 `free-token-quota`，默认 50 万）；
 * - `null` —— 这一行没有额度数字可显示（我的模型 / 平台把额度关了）。
 *
 * <p>前端只做展示：额度判定与拒绝（`FREE_QUOTA_EXHAUSTED`）都在后端。
 */
export interface ModelUsage {
  modelId: string;
  modelName: string;
  /** `system` = 平台模型，`user` = 我的模型。判断「是不是我的」只看它 */
  category: ModelCategory;
  /**
   * 这个模型配了 Key 没有（只回布尔值，不泄密）。
   *
   * <p>`false` = **现在跑不了**：选它一定会拿到 `60001 KEY_NOT_CONFIGURED`。
   * 所以界面必须提前置灰并写清原因，而不是让用户选完、说完一句话才看到报错。
   * 平台模型没 Key 时用户改不了，只有管理员能填。
   */
  hasApiKey: boolean;
  tokensUsed: number;
  /** 平台免费额度；我的模型或「额度被关掉」时为 `null` */
  quotaTokens: number | null;
  /** 剩余额度 = max(0, 额度 - 已用)；同上为 `null` */
  remainingTokens: number | null;
  /** true = 不受平台额度限制（我的模型 / 平台模型但 Key 是我的 / 运维关掉了额度） */
  unlimited: boolean;
  /** `user_model` / `model_owner` / `byok`；`unlimited === false` 时为 `null` */
  unlimitedReason: string | null;
  /**
   * 额度来源：`user` = 给你的专属额度；`global` = 全平台默认值；
   * `null` = 这一行没有额度数字（我的模型 / 平台关掉了额度）。
   */
  quotaSource: "user" | "global" | null;
}

/**
 * 站点状态的文案与配色语义。
 *
 * @param tone 前端既有色板里的语义色：draft / ready / running / blocked，
 *             直接拼给 `.status-pill` 的 `status-<tone>` 类名
 */
/**
 * 站点下的一个会话（`GET /api/sites/{id}/sessions` 的一行）。
 *
 * <p>一个站点可以有多个会话，它们<b>共用同一个工作目录</b>（`public/` + `.git`），
 * 所以列表里除了"聊了什么"还要一眼看出两件事：
 * - `running`：它现在是不是正在跑。同一站点<b>同时只有一个</b>（站点级运行锁），
 *   所以列表里最多一条是 `true`；
 * - `main`：它是站点的<b>默认会话</b>（`sites.main_session_id`）。新建会话**不会**改变它 ——
 *   主会话是"这个站点从哪儿开始"的记录。
 *
 * <p>`contextUsed` 与会话详情同一个口径（最近一次模型调用的 token 数），
 * 不是百分比，也不是累计值（累计值在 `tokens` 里）。
 */
export interface SiteSession {
  id: string;
  /** 会话标题；历史数据可能为空 */
  title: string | null;
  agentId: string;
  modelId: string;
  /** 这个会话里有多少条消息（用户 + Agent 各算一条） */
  messageCount: number;
  /** 累计 token（额度口径，只增不减） */
  tokens: number;
  /** 上下文占用（最近一次模型调用的 token 数）；0 = 还没跑过 */
  contextUsed: number;
  /** 现在是不是正在跑（同一站点最多一条为 true） */
  running: boolean;
  /** 是不是站点的默认会话（主会话） */
  main: boolean;
  createdAt: string;
  updatedAt: string;
}

/**
 * 这个站点现在在跑什么（`GET /api/sites/{id}/run`）。
 *
 * <p>回答的是<b>站点级别</b>的事实："这个目录正被哪个会话写"。
 * 用户在会话 B 里撞上「这个站点正在另一个会话里运行」时，靠它知道该切到哪儿去停。
 *
 * <p>没在跑时 `running === false` 且其余字段为 `null`（**不是** 404）。
 */
export interface SiteRunState {
  running: boolean;
  /** 占着这个站点的会话 id；空闲时为 null */
  sessionId: string | null;
  /** 那个会话的标题；空闲时为 null */
  sessionTitle: string | null;
  startedAt: string | null;
  /** 已经跑了多少秒 */
  elapsedSeconds: number;
  /** 当前阶段（后端 `sink.status(...)` 的原文）；还没报过时为 null */
  phase: string | null;
}

export interface SiteStatusMeta {
  id: string;
  label: string;
  tone: string;
}

/**
 * 静态元数据（登录：`GET /api/meta`；未登录：`GET /api/public/meta`）。
 *
 * <p>只是一堆<b>取值全集</b>：协议、站点状态、气质分类。体积极小、一个会话内不会变，
 * 由 `app.loadMeta()` 在启动时拉一次，之后所有页面直接查表 —— 所以「我的站点」
 * 不需要再拉引擎 / 模型，也能显示状态胶囊的中文文案与配色。
 *
 * <p>两个接口<b>同形</b>，唯一差别是 `categories` 的口径：登录版是「公共 + 我的私有」，
 * 公开版只有公共分类。
 */
export interface Meta {
  /** 协议 id 列表，例如 ["OPENAI","ANTHROPIC"] */
  protocols: string[];
  /** 协议 id + 展示名 */
  protocolDetails: ProtocolDetail[];
  /** 站点状态的文案与配色语义 */
  statuses: SiteStatusMeta[];
  /** 气质分类展示名，例如 ["生活方式", …] */
  categories: string[];
}

/** `GET /api/admin/catalog`：管理端视图，含停用项 */
export interface AdminCatalog {
  engines: AdminAgent[];
  models: Model[];
  protocols: string[];
}

/**
 * 管理端目录里的引擎：比普通目录多一个 `command`。
 *
 * <p>只有管理员能看到启动命令（服务器上装了什么、装在哪）；普通目录与公开接口都不下发。
 */
export interface AdminAgent extends Agent {
  /** 仅 `kind='cli'` 有值；`llm` 恒为 null */
  command: string | null;
}

/** 管理端新建 / 编辑引擎的请求体（`id` 由后端生成，`models` 是推导字段不收） */
export interface AgentInput {
  name: string;
  vendor: string;
  version: string;
  description: string;
  accent: string;
  protocols: string[];
  capabilities: string[];
  enabled: boolean;
  /** `cli` = 起外部 harness 进程；不传时后端按 `llm`（自研 loop）处理 */
  kind?: EngineKind;
  /**
   * 仅 `kind='cli'` 有意义：harness 启动命令，**管理员配置**。
   *
   * <p>`kind='cli'` 时不填会被后端拒绝；命令里可以写 `{prompt}` 表示提示词作为单个参数传入，
   * 不写就走 stdin。改成 `llm` 时后端会把这一列清空。
   */
  command?: string | null;
}

/**
 * 管理端新建 / 编辑模型的请求体；`id` 只在新建时提交。
 *
 * <p>`apiKey` 是只写字段：后端从不回显 Key 本身，编辑时留空表示不修改。
 * `upstreamModel` 是**发给厂商的 `model` 参数**（例如 `deepseek-chat`），
 * 与站内标识 `id` 不是一回事；不传 = 不改，传空串 = 清空（回退到 `id`）。
 */
export interface ModelInput {
  id?: string;
  name: string;
  upstreamModel?: string | null;
  provider: string | null;
  protocols: string[];
  baseUrl: string | null;
  apiKey?: string;
  contextWindow: number | null;
  maxOutputTokens: number | null;
  supportsVision: boolean;
  note: string;
  enabled: boolean;
}

/** `GET /api/sites` 返回的元素（我的站点列表） */
export interface Site {
  id: string;
  name: string;
  slug: string;
  /** 一句话简介。建站时留空，由用户或真实模型填写 —— 系统不编 */
  tagline: string | null;
  description: string;
  category: string;
  status: SiteStatus;
  agentId: string | null;
  modelId: string | null;
  mainSessionId: string | null;
  url: string;
  previewUrl: string;
  ownerId: string;
  /** 每次成功发布 +1；0 表示还从没发布过 */
  deployVersion: number;
  /**
   * 访问次数，由后端统计。
   *
   * <p>后端<b>不统计站点主人自己的访问</b>，前端只原样显示这个字段：
   * 不要本地 `+1`、也不要累加，否则作者刷新几次就自己把数字刷上去了。
   */
  visits: number;
  createdAt: string;
  updatedAt: string;
  publishedAt: string | null;

  /*
   * 下线 / 重新上线。四个字段都可能为 null。
   *
   * <p>被管理员强制下线后站点是 `BLOCKED`，产物可能已被撤除，所以「发布」对它没意义
   * —— 正确的路是：让作者看到下线原因，再由作者提交申请、管理员审核。
   */
  /** 管理员下线时填的原因；为空表示管理员没填（显示「管理员未填写原因」，不要替后端编） */
  offlineReason: string | null;
  /** 被下线的时间 */
  offlineAt: string | null;
  /** 非 null = 作者已提交重新上线申请、正等管理员审核 */
  republishRequestedAt: string | null;
  /** 作者申请时填的说明（可选，后端限制 200 字） */
  republishNote: string | null;
}

/** 网站中心卡片。字段比 Site 少，但多了作者名 */
export interface PublicSite {
  id: string;
  name: string;
  slug: string;
  tagline: string | null;
  description: string;
  category: string;
  url: string;
  /** 访问次数，同样由后端统计（不含站点主人自己的访问），前端只显示 */
  visits: number;
  publishedAt: string | null;
  ownerName: string;
}

export interface ToolEvent {
  id: string;
  kind: "read" | "write" | "run" | "check";
  title: string;
  detail?: string;
  status: "running" | "done" | "failed";
  duration?: number;
}

/**
 * 一张随消息发出去的图片（后端 `AgentDtos.AttachmentView`）。
 *
 * <p>**只有 `url`，没有 base64。** 一张图最大 8 MB（base64 后 10.7 MB），
 * 一个会话可能有几十张 —— 把它们塞进会话 JSON 里，浏览器打开页面就会卡死。
 * 所以后端只下发一个地址，由 `<img src>` 自己按需去取：
 * 那个接口带一年 + immutable 的缓存头，翻历史消息不会重复下载。
 *
 * <p>`url` 不是公开链接：`GET /api/attachments/{id}` 每次都要过会话归属校验，
 * 别人的会话一律 404。所以**不要**把 uploads 目录当成静态站点用。
 *
 * <p>`mime` 是后端**按文件头判出来**的类型（jpeg/png/gif/webp），不是上传时声明的那个；
 * 拿它填 `Content-Type` 才有意义。
 */
export interface Attachment {
  id: string;
  /** 用户上传时的文件名，仅用于展示（不参与任何路径） */
  filename: string;
  /** 判定出来的 MIME，例如 `image/png` */
  mime: string;
  bytes: number;
  /** 读图地址，例如 `/api/attachments/att_ab12cd34ef56` */
  url: string;
}

export interface Message {
  id: string;
  seq: number;
  role: "user" | "assistant" | "system";
  content: string;
  createdAt: string;
  events: ToolEvent[];
  /**
   * 这条消息带的图片。
   *
   * <p>后端**只会在 `role === 'user'` 的消息上下发它**：厂商对 `assistant` 带图直接回 400，
   * 回灌历史时 assistant 的附件一律被忽略。所以这里拿到非空值时，那个气泡一定是用户的。
   */
  attachments?: Attachment[];
}

/**
 * 一轮运行的现场快照（`GET /api/sessions/{id}/run`）。
 *
 * <p>为什么需要它：**SSE 流归页面组件所有** —— 切到别的页面，组件卸载、流就断了，
 * 而服务端的 harness 还在跑（一次真运行要 60-120 秒）。回到页面时先问这个接口：
 * `running === true` 就用它渲染现场并轮询，`false` 就按正常加载会话。
 *
 * <p>三种状态共用同一份结构，前端不需要区分 404 与空状态：
 * - `running === true`：`text` / `thinking` / `tools` 是**到目前为止累积的**现场；
 * - `running === false` 且 `startedAt !== null`：刚跑完，其余字段是最终状态
 *   （`error` 非空表示失败或被取消）；
 * - `running === false` 且 `startedAt === null`：这个会话从没跑过。
 */
export interface RunState {
  running: boolean;
  /** 开始时间（ISO-8601）；从没跑过时为 null */
  startedAt: string | null;
  /** 已经跑了多少秒（结束之后冻结在那个值） */
  elapsedSeconds: number;
  /**
   * 最近一次模型调用的 token 数（= 上下文占用）；0 = 这一轮还没报过。
   *
   * <p>轮询接续那条路靠它把上下文指示刷到实时 —— 那条路上没有 SSE，
   * 也就收不到 `usage` 事件。
   */
  contextUsed: number;
  /** 当前阶段，例如「harness 正在处理 styles.css」 */
  phase: string | null;
  /** 累积的正文（`delta` 拼起来的） */
  text: string;
  /** 累积的思考内容（只用于展示，后端不持久化） */
  thinking: string;
  /** 累积的工具事件；服务端每轮最多保留 50 条（超出丢最早的） */
  tools: ToolEvent[];
  /** 失败 / 被取消的原因；正常结束或还在跑时为 null */
  error: string | null;
}

export interface Session {
  id: string;
  siteId: string;
  title: string;
  agentId: string;
  modelId: string;
  systemPrompt: string;
  status: string;
  /** 这个会话累计用掉的 token（额度口径，一直往上加） */
  tokens: number;
  /**
   * 上下文占用：**最近一次模型调用的真实 token 数**（输入 + 输出）。
   *
   * <p>它<b>不是</b>百分比：要显示占用率就和当前模型的 `contextWindow` 相除
   * （模型没填窗口时只显示绝对值）。跟 {@link tokens} 是两个完全不同的量 ——
   * 一个是"现在占了多少上下文"，一个是"这个会话一共花了多少额度"。
   */
  contextUsed: number;
  createdAt: string;
  updatedAt: string;
  messages: Message[];
}

/**
 * 站点配额（`GET /api/users/me/quota`）。
 *
 * <p>位置的<b>唯一权威来源</b>：数字全部由后端算好，前端不复述业务规则 ——
 * 尤其不要用 `sites.length` 当"已用数量"（列表可能含状态不一致的历史数据）。
 * `siteSlotsLeft` 后端已经夹过零，永远不会是负数。
 *
 * <p>token 额度是另一本账，走 `/api/users/me/usage`（见 {@link ModelUsage}）。
 */
export interface Quota {
  /** 已用位置：后端 `countByOwner`，已软删除的站点不计 */
  sitesUsed: number;
  /** 账号上限 */
  siteLimit: number;
  /** 我的会话数 */
  sessions: number;
  /** 剩余位置 = max(0, siteLimit - sitesUsed) */
  siteSlotsLeft: number;
}

export interface Stats {
  publicSites: number;
  runsToday: number;
}

/**
 * 统一分页形状（后端 `PageResult<T>`，所有列表类接口共用）。
 *
 * ```json
 * { "items": [...], "total": 123, "page": 0, "size": 20, "pages": 7 }
 * ```
 *
 * <p>三条口径，前端不要自己再算一遍：
 * <ul>
 *   <li>`page` 从 <b>0</b> 开始 —— 直接就是前端页码，不要再 ±1；</li>
 *   <li>`total` 是<b>过滤后的总行数</b>，不是本页行数（`items.length` 永远 ≤ size）；</li>
 *   <li>`pages = ceil(total/size)`，`total === 0` 时是 <b>0</b> 而不是 1。</li>
 * </ul>
 *
 * <p>`page` 越界<b>不是错误</b>：`items` 是空数组，`total` / `pages` 照常。
 * 请求参数 `?page=&size=`：`size` 默认 20、上限 100，后端会夹紧，
 * 所以落状态时一律以<b>响应</b>里的 `page` / `size` 为准。
 */
export interface PageResult<T> {
  items: T[];
  total: number;
  page: number;
  size: number;
  pages: number;
}

/**
 * 网站中心的排序方式（`GET /api/public/center?sort=`）。
 *
 * <p>`latest` = 最新公开在前（默认）；`visits` 与 `hot` 同义，都是最多访问在前。
 * 后端对其它的值（含 null）一律按 `latest` 处理，不报错。
 */
export type CenterSort = "latest" | "visits" | "hot";

/** `GET /api/public/center` 的查询参数 */
export interface CenterQuery {
  /** 0 基页码 */
  page: number;
  /** 页大小；后端默认 20、上限 100（越界自动夹紧） */
  size: number;
  /** 分类 label，精确匹配；null / 省略表示不筛 */
  category?: string | null;
  /** 排序；null / 省略表示最新公开在前 */
  sort?: CenterSort | null;
}

/**
 * 网站中心 `data`：一页公开站点 + <b>全站</b>统计。
 *
 * <p>形状就是 `PageResult<PublicSite>` 外面多挂一份 `stats`：列表那半套字段
 * （`items` / `total` / `page` / `size` / `pages`）与管理端列表完全一致，
 * 分页条可以用同一套逻辑渲染。注意列表字段叫 `items`，不再是 `sites`。
 *
 * <p>`stats` 的口径是<b>全站</b>：筛了某个分类、翻到第 3 页，头部的
 * 「共 N 个公开网站」仍然是 N —— 它回答的是"平台上一共有多少个公开站点"，
 * 不是"当前筛选命中多少条"（后者看 `total`）。
 */
export interface CenterResponse extends PageResult<PublicSite> {
  stats: Stats;
}

/** Git 版本检查点（v1 里叫 GitCommit） */
export interface Version {
  sha: string;
  shortSha: string;
  message: string;
  createdAt: string;
  files: number;
  insertions: number;
  deletions: number;
}

/*
 * 独立的 API Key 实体已经删掉了：Key 挂在「我的模型」上（`/api/users/me/models`），
 * 前端只拿到 `Model.hasApiKey` 这个布尔值，没有末四位、也没有明文。
 */

/**
 * 管理端看到的用户 —— `GET /api/admin/users?page&size` 的一行（分页）。
 *
 * <p>这份列表原来是 `GET /api/admin/overview` 里的 `userList`，现在单独一个接口，
 * 响应是 {@link PageResult}<AdminUser>。
 */
export interface AdminUser {
  id: string;
  email: string;
  /** 昵称 / 显示名（与 `User.nickname` 同义） */
  nickname: string;
  /** 账号标识，可能为 null */
  username: string | null;
  role: string;
  suspended: boolean;
  /** 已用站点数（软删除的不计，与用户端配额口径一致） */
  siteCount: number;
  /**
   * 站点数上限（`users.site_limit`）。管理员可以在用户详情里改
   * （`PATCH /api/admin/users/{id}`），所以「已用 / 上限」要成对显示。
   */
  siteLimit: number;
  sessionCount: number;
  createdAt: string;
  /**
   * token 额度**覆盖值**（`users.quota_limit`）：
   * `null` = 该用户跟着全局默认走，数字 = 管理员给他开过小灶。
   *
   * <p>注意后端全局是 `spring.jackson.default-property-inclusion: non_null`，
   * 所以 `null` 时这个键可能**整个不出现** —— 判"有没有专属额度"用 `== null`，
   * 不要用 `!('quotaLimit' in u)`。
   */
  quotaLimit?: number | null;
  /**
   * 解析后的实际生效额度（专属值，或全平台的默认值）。列表/详情直接显示它；
   * 负数表示全平台不限额度（运维开关）。
   */
  effectiveQuotaLimit: number;
}

/**
 * 改某个用户的账号参数（`PATCH /api/admin/users/{id}`）的请求体。
 *
 * <p>**每一项都是「不传 = 不改」**：只传 `siteLimit` 就只动上限，只传 `nickname`
 * 就只动昵称。一个都不传后端会回 400（一次什么都没改的"更新"没有意义）。
 *
 * <p>`siteLimit` 的规则由后端强制：0-1000 的整数，且**不能小于该用户当前的站点数**
 * （否则界面上会出现「已用 5 / 上限 2」这种自相矛盾的状态）。
 *
 * <p>★ `quotaLimit` 是**三态**，前端只有两种情况会用到"显式 null"：
 * - 不传（`undefined`）→ 不改额度：只改昵称/上限时千万别顺手带上它；
 * - `null` → 恢复"跟随全局默认"（清掉专属额度）；
 * - 数字 → 设成它（0-100000000，且不能小于他已用掉的 token）。
 */
export interface AdminUserUpdate {
  siteLimit?: number;
  nickname?: string;
  quotaLimit?: number | null;
}

/**
 * 给某个用户**加**额度（`POST /api/admin/users/{id}/quota/grant`）的请求体。
 *
 * <p>语义是"在他当前有效额度上再加 N"，不是"设成 N"：
 * 他还没有专属额度时从全平台默认值起步，已经有了就从专属值叠加。
 * 这是管理员最常用的操作（"再给他加 50 万"），不需要先读一次当前值。
 */
export interface AdminQuotaGrant {
  /** 要加多少（&gt; 0，且加完不能超过 1 亿） */
  tokens: number;
  /** 可选说明，只进审计 */
  reason?: string;
}

/**
 * 某个用户名下的一个站点（`GET /api/admin/users/{id}/sites` 的元素）。
 *
 * <p>与别的列表不同，这里**包含软删除的站点**（`deleted=true`）：
 * 管理员看的是"他名下到底有什么、删过什么"。已删除的行只展示、不给「下线」动作。
 *
 * <p>`status` 复用站点状态机（DRAFT / READY / PUBLISHED / BLOCKED / DELETED），
 * 渲染胶囊时走既有的 `app.statusLabel()` / `app.statusTone()`，不要另起文案表。
 */
export interface AdminUserSite {
  id: string;
  slug: string;
  name: string;
  status: string;
  visits: number;
  /** 每次成功发布 +1；0 = 从没上线过 */
  deployVersion: number;
  category: string | null;
  createdAt: string;
  publishedAt: string | null;
  /** 软删除标记；此时 `status` 通常也是 DELETED */
  deleted: boolean;
}

/**
 * 某个用户的会话（`GET /api/admin/users/{id}/sessions` 的元素）。
 *
 * <p>按 `updatedAt` 倒序、**最多 200 条**（不分页）：一个用户通常几十个会话；
 * 上限是防止极端账号把整张表拉进内存。
 */
export interface AdminSessionSummary {
  id: string;
  title: string | null;
  agentId: string;
  modelId: string;
  siteId: string;
  /** 该会话的消息条数 */
  messageCount: number;
  /** 会话级累计 token（不是消息级） */
  tokens: number;
  createdAt: string;
  updatedAt: string;
}

/**
 * 会话里的一个消息（`GET /api/admin/sessions/{id}/messages` 的元素），按 `seq` 升序。
 *
 * <p>**没有 `tokens` 字段**：`messages` 表只存正文与工具事件，每条消息的 token
 * 用量根本没有落库（累计值在 {@link AdminSessionSummary.tokens} 上）。
 * 前端不要为此自己估一个数字出来。
 *
 * <p>`events` 是工具事件数组，折叠展示复用 `RunBlocks` / `ToolGroupRow`。
 */
export interface AdminSessionMessage {
  id: string;
  seq: number;
  role: "user" | "assistant";
  content: string;
  events: ToolEvent[];
  createdAt: string;
}

/**
 * 管理员手工建用户（`POST /api/admin/users`）的请求体。
 *
 * <p>自助注册关掉（设置项 `registration.enabled=false`，默认就是关）之后，
 * 这是**唯一**的开户入口，所以它的规则与自助注册完全一致：
 * 邮箱唯一、昵称必填、密码 10-100 位。
 *
 * <p>两个"不传就是默认"的字段刻意写成可选，而不是必填：
 * - `siteLimit` 不传 → 后端用设置项 `default-site-limit`（**不要**在前端编一个数字）；
 * - `admin` 不传 → 普通用户。
 *
 * <p>密码是**只写**字段：后端落库前做 BCrypt 哈希，响应里没有任何密码/哈希字段。
 */
export interface AdminUserCreate {
  email: string;
  nickname: string;
  password: string;
  /** 站点数上限；不传则用平台默认（`default-site-limit`） */
  siteLimit?: number;
  /** 是否管理员；不传就是普通用户 */
  admin?: boolean;
}

/**
 * 管理端的一项可调设置（`GET /api/admin/settings` 的元素）。
 *
 * <p>值一律是字符串，类型由 `valueType`（INT / LONG / BOOLEAN / STRING）说明 ——
 * 这是后端的存法，前端按类型解释。
 */
export interface AdminSetting {
  key: string;
  value: string;
  valueType: string;
  description: string | null;
  updatedAt: string | null;
  /** 代码里登记的默认值（手工往表里加的未知键为 null） */
  defaultValue: string | null;
}

/**
 * 管理端总览（`GET /api/admin/overview`）：<b>只有数字，没有列表</b>。
 *
 * <p>用户列表已经挪到 {@link AdminUser} 的独立分页接口
 * （`GET /api/admin/users?page&size`）—— 打开仪表盘不该把整张用户表拉下来，
 * 一屏也放不下。
 */
export interface AdminOverview {
  users: number;
  sites: number;
  sessions: number;
  publicSites: number;
  activeToday: number;
  /**
   * 有部署记录的**站点数**（不是 `deployments` 表的记录数）。
   * 与按站点聚合的部署记录列表同口径：列表几行，这个数字就是几。
   */
  deployments: number;
}

/**
 * 待审核的重新上线申请（`GET /api/admin/sites/pending-republish` 的元素）。
 *
 * <p>只有 `republishRequestedAt` 非空（作者提交过申请）的站点会出现在这份列表里，
 * 所以这里把它收敛成必填 `string`；下线侧那几个字段仍可能为空。
 */
export interface PendingRepublish {
  siteId: string;
  name: string;
  slug: string;
  /** 站点主人昵称（后端拼好的显示名，不是邮箱） */
  ownerNickname: string;
  /** 当初被下线的原因；空表示管理员没填 */
  offlineReason: string | null;
  offlineAt: string | null;
  republishRequestedAt: string;
  /** 作者申请时填的说明 */
  republishNote: string | null;
}

export interface AuditEntry {
  id: string;
  actorId: string;
  actorName: string;
  action: string;
  targetType: string;
  targetId: string;
  targetLabel: string;
  reason: string;
  createdAt: string;
}

/**
 * 管理端部署记录的一行 —— **一个站点一行**，不是一次上线一行
 * （`GET /api/admin/deployments`）。
 *
 * <p>部署记录不是版本库：某一版的内容与回滚由 git 负责
 * （站点详情的时间线 + `POST /api/sites/{id}/rollback`），
 * 这里只回答"最近一次上线成没成、一共上线过几次"。
 * 站点已软删除的记录后端不会下发 —— 对已删站点没有任何可执行的动作。
 */
export interface DeploymentEntry {
  siteId: string;
  slug: string;
  name: string;
  /** 站点主人昵称（后端拼好的显示名，不是邮箱） */
  ownerNickname: string;
  /** 站点当前状态（DRAFT / READY / PUBLISHED / BLOCKED）；只有 `PUBLISHED` 能「下线」 */
  siteStatus: string;
  /**
   * 最新一条非 REMOVED 记录的版本号；只有撤除记录（发布过又取消公开）时为 `null`。
   * 后端的 `non_null` 序列化会把这种空值整个省掉，所以判空一律用 `== null`。
   */
  latestVersion: number | null;
  /** 同上那条记录的状态：DEPLOYING / LIVE / FAILED */
  latestStatus: string | null;
  files: number;
  bytes: number;
  /** 真正上线过几次（非 REMOVED 记录数），撤除标记不算 */
  deployCount: number;
  /** 最近一次上线的时间；只有撤除记录时为 `null` */
  lastDeployedAt: string | null;
  /**
   * 发布漂移：站点状态是 `PUBLISHED`，但磁盘上没有 `deploy/s/{slug}/index.html`。
   *
   * <p>成因：手工清过产物目录 / 换机器只恢复了数据库 / 卷挂载掉了……
   * 后端**只报告、不自动修复**（自动重发可能把用户没准备好的内容推上线）。
   */
  drift: boolean;
  /**
   * 漂移的具体原因（一句话）；一致时是 `null`，后端的 `non_null` 序列化会整个省掉，
   * 所以判空用 `== null` / 可选判断，别拿它当"一定有值"。
   */
  driftReason?: string | null;
}

/** 站点卡片既可能拿到自己的 Site，也可能拿到中心的 PublicSite */
export type SiteLike = Site | PublicSite;

/** 有 status 字段的就是自己的站点视图 */
export function isOwnedSite(site: SiteLike): site is Site {
  return "status" in site;
}

/** 公开的等价条件：status === 'PUBLISHED' */
export function isPublished(site: SiteLike): boolean {
  return isOwnedSite(site) ? site.status === "PUBLISHED" : true;
}

/**
 * 站点还没有任何页面产物。
 *
 * <p>后端建站时<b>不</b>生成任何初始页面（`public/` 是空的），第一个版本要等真实模型跑完：
 * 只有一轮成功运行之后，站点才会从 `DRAFT` 变成 `READY` 并留下 Git 检查点。
 * 所以「仍是 DRAFT」+「一个提交都没有」= 预览地址一定是 404，
 * 这种时候要显示空状态，而不是把 iframe 指向一个不存在的页面。
 */
export function isSiteEmpty(site: Pick<Site, "status">, versionCount: number): boolean {
  return site.status === "DRAFT" && versionCount === 0;
}

/*
 * 站点状态的中文文案与配色语义<b>不再写在这里</b>：
 * 后端 `GET /api/meta`（未登录是 `/api/public/meta`）会下发 `statuses: [{id,label,tone}]`，
 * 前端统一走 `app.statusLabel(id)` / `app.statusTone(id)` 查表，查不到就把 id 原样返回。
 */

export interface StreamHandlers {
  onStatus?: (message: string) => void;
  onTool?: (event: ToolEvent) => void;
  onDelta?: (delta: string) => void;
  /**
   * 思考内容增量（SSE 事件 `thinking`，payload `{text}`）。
   *
   * <p>Anthropic 的 thinking 块 / DeepSeek 的 `reasoning_content` 都会走到这里。
   * 它**只用于展示**（默认折叠的"思考过程"），不是正文 —— 别拼进对话内容。
   */
  onThinking?: (text: string) => void;
  /**
   * 模型用量（SSE 事件 `usage`，payload `{tokens}`）。
   *
   * <p>`tokens` 是**这一次模型调用**的输入 + 输出 token 数（不是累计值）——
   * agent 每循环一次就推一条，所以它同时是**上下文占用的实时值**。
   * 拿它和当前模型的 `contextWindow` 相除就是占用率；别往会话的 `tokens` 上累加，
   * 那是额度账本，后端自己会算。
   */
  onUsage?: (tokens: number) => void;
  /** done 的 payload 是 `{site?, sessionId}`，site 不一定存在 */
  onDone?: (site: Site | undefined, sessionId: string) => void;
  /**
   * error 的 payload 是 `{code, message}`。
   *
   * <p>`message` 是后端写好的可读文案，必须**原样展示**（例如额度用尽时的
   * `FREE_QUOTA_EXHAUSTED` 引导语），不要改写或吞掉。
   * `code` 既可能是数字错误码，也可能是字符串错误标识。
   */
  onError?: (message: string, code?: number | string) => void;
}
